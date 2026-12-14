import Foundation
import Darwin
import CoreMotion

/// DVS 发送模块（iOS）：把手机陀螺仪转速通过 UDP 发给电脑上的 gyro_bridge.py。
/// 与 AirVinyl 自身的播放逻辑互不影响，只在 DVS 页面打开时运行。
final class DvsSender {

    // 状态（界面轮询读取）
    private(set) var omegaZ: Double = 0
    private(set) var rpm: Double = 0
    /// 微调之后的转速（发给电脑的就是按这个算的）
    /// 转速基准：黑胶标称 33.333 RPM（桥接按它把 ω 折算成倍率）
    static let rpmBase: Double = 33.3333
    var rpmTrimmed: Double { omegaZ * targetRpm / DvsSender.rpmBase / (2 * .pi) * 60 }
    private(set) var packets: Int = 0
    private(set) var sendFails: Int = 0
    private(set) var connected: Bool = false
    private(set) var connectErr: String = ""
    private(set) var sendErr: String = ""
    private(set) var calibrating: Bool = false
    /// 播放键按下的累计次数 / 手机端认为的播放状态（Mixxx 内部状态读不到，这里只做界面反馈）
    private(set) var playPresses: Int = 0
    private(set) var playStateOn: Bool = false

    var host: String {
        didSet { UserDefaults.standard.set(host, forKey: "dvsHost") }
    }
    var port: Int {
        didSet { UserDefaults.standard.set(port, forKey: "dvsPort") }
    }
    var deck: Int {
        didSet { UserDefaults.standard.set(deck, forKey: "dvsDeck") }
    }
    var sensitivity: Double {
        didSet { UserDefaults.standard.set(sensitivity, forKey: "dvsSens") }
    }
    /// 转速微调：以 33.333 为基准，直接填标称转速（10.00~50.00），唱机 45 档就填 45
    var targetRpm: Double {
        didSet { UserDefaults.standard.set(targetRpm, forKey: "dvsRpm") }
    }
    var engaged: Bool = true

    // ---- 时间码音频（VirtualDJ）：手机直接合成 1000Hz 正交载波，发给电脑的 tc_audio_bridge.py
    var audioMode: Bool = false
    private let tcSampleRate: UInt16 = 48000
    private let tcBlock = 240                       // 每包 5ms
    private let tcF0 = 1000.0
    private let tcOmega33 = 2 * Double.pi * 33.3333 / 60
    private let tcAmp = 0.41
    private var tcSeq: UInt32 = 0
    private var tcPhi = 0.0
    private(set) var tcPackets: Int = 0
    private(set) var tcRatio: Double = 0
    private var audioTimer: DispatchSourceTimer?
    private let audioQueue = DispatchQueue(label: "dvs.timecode", qos: .userInteractive)

    private let motion = CMMotionManager()
    private var socket: Int32 = -1
    private var target: sockaddr_in?
    private var timer: Timer?
    private var lastSample = Date()
    private var bias = SIMD3<Double>(0, 0, 0)
    private var calibSamples: [SIMD3<Double>] = []
    private lazy var probeSession: URLSession = URLSession(configuration: .ephemeral)
    private(set) var localNetText: String = ""

    init() {
        let d = UserDefaults.standard
        host = d.string(forKey: "dvsHost") ?? ""
        let p = d.integer(forKey: "dvsPort")
        port = p == 0 ? 9000 : p
        let k = d.integer(forKey: "dvsDeck")
        deck = k == 0 ? 1 : k
        let s = d.double(forKey: "dvsSens")
        sensitivity = s == 0 ? 1.0 : s
        let t = d.double(forKey: "dvsRpm")
        targetRpm = t == 0 ? DvsSender.rpmBase : min(50.0, max(10.0, t))
    }

    // MARK: - 生命周期

    func start() {
        guard socket == -1 else { return }
        engaged = true
        if motion.isGyroAvailable {
            motion.gyroUpdateInterval = 1.0 / 100.0
            motion.startGyroUpdates(to: .main) { [weak self] data, _ in
                guard let self, let d = data else { return }
                self.lastSample = Date()
                if self.calibrating {
                    self.calibSamples.append(SIMD3(d.rotationRate.x, d.rotationRate.y, d.rotationRate.z))
                    if self.calibSamples.count >= 150 {
                        let n = Double(self.calibSamples.count)
                        let sum = self.calibSamples.reduce(SIMD3<Double>(0, 0, 0)) { $0 + $1 }
                        self.bias = sum / n
                        self.calibSamples.removeAll()
                        self.calibrating = false
                    }
                    return
                }
                let z = d.rotationRate.z - self.bias.z
                self.omegaZ = self.engaged ? z : 0
                self.rpm = self.omegaZ / (2 * .pi) * 60
            }
        }
        reconnect()
        requestLocalNetworkAccess()
        if audioMode {
            if audioTimer == nil { startAudioTimer() }
        } else {
            timer = Timer.scheduledTimer(withTimeInterval: 0.01, repeats: true) { [weak self] _ in
                self?.send()
            }
        }
    }

    private func startAudioTimer() {
        let t = DispatchSource.makeTimerSource(queue: audioQueue)
        t.schedule(deadline: .now() + .milliseconds(5),
                   repeating: .milliseconds(5),
                   leeway: .microseconds(500))
        t.setEventHandler { [weak self] in
            guard let self else { return }
            self.sendAudioBlock()
        }
        audioTimer = t
        t.resume()
    }

    /// 生成并发出一个 TCV1 时间码包（240 帧 / 5ms）
    private func sendAudioBlock() {
        let age = Date().timeIntervalSince(lastSample)
        let omega = age > 0.5 ? 0 : omegaZ
        let ratio = omega * sensitivity * (targetRpm / DvsSender.rpmBase) / tcOmega33
        tcRatio = ratio

        var d = Data(capacity: 12 + tcBlock * 4)
        d.append(contentsOf: [0x54, 0x43, 0x56, 0x31])   // "TCV1"
        appendLE(&d, tcSeq)
        appendLE16(&d, UInt16(tcBlock))
        appendLE16(&d, tcSampleRate)

        let step = 2 * Double.pi * tcF0 * ratio / Double(tcSampleRate)
        var ph = tcPhi
        for _ in 0..<tcBlock {
            let l = Int16(max(-32768, min(32767, (tcAmp * sin(ph) * 32767).rounded())))
            let r = Int16(max(-32768, min(32767, (tcAmp * cos(ph) * 32767).rounded())))
            appendLE16(&d, UInt16(bitPattern: l))
            appendLE16(&d, UInt16(bitPattern: r))
            ph += step
        }
        tcPhi = ph.truncatingRemainder(dividingBy: 2 * Double.pi)
        tcSeq += 1
        if transmit(d) {
            packets += 1
            tcPackets += 1
        }
    }

    private func appendLE(_ d: inout Data, _ v: UInt32) {
        var x = v.littleEndian
        withUnsafeBytes(of: &x) { d.append(contentsOf: $0) }
    }

    private func appendLE16(_ d: inout Data, _ v: UInt16) {
        var x = v.littleEndian
        withUnsafeBytes(of: &x) { d.append(contentsOf: $0) }
    }

    func stop() {
        motion.stopGyroUpdates()
        timer?.invalidate()
        timer = nil
        audioTimer?.cancel()
        audioTimer = nil
        omegaZ = 0
        rpm = 0
        closeSocket()
    }

    func calibrate() {
        calibSamples.removeAll()
        calibrating = true
    }

    /// 校准状态文案：让界面能明确显示"有没有真的在校准 / 零偏值是多少"
    var calibText: String {
        if calibrating {
            return "校准中… 请把手机平放静止 1.6 秒（别晃）"
        }
        if calibSamples.isEmpty {
            return "未校准（点『校准零偏』后把手机平放静止 1.6 秒）"
        }
        return String(format: "已校准 · 零偏 x%+.4f y%+.4f z%+.4f rad/s",
                      bias.x, bias.y, bias.z)
    }

    // MARK: - 网络

    func reconnect() {
        closeSocket()
        connectErr = ""
        guard let addr = sockaddr_in.make(host: host, port: port) else {
            connected = false
            connectErr = "请先填电脑 IP"
            return
        }
        target = addr
        let s = Darwin.socket(AF_INET, SOCK_DGRAM, 0)
        guard s >= 0 else {
            connected = false
            connectErr = "socket errno \(errno)"
            return
        }
        var st = addr
        let rc: Int32 = withUnsafePointer(to: &st) { (ptr: UnsafePointer<sockaddr_in>) -> Int32 in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { (sa: UnsafePointer<sockaddr>) -> Int32 in
                Darwin.connect(s, sa, UInt32(MemoryLayout<sockaddr_in>.size))
            }
        }
        if rc < 0 {
            let e = errno
            connectErr = "connect errno \(e): \(String(cString: strerror(e)))"
        }
        socket = s
        connected = true
        requestLocalNetworkAccess()
    }

    private func closeSocket() {
        if socket >= 0 { close(socket); socket = -1 }
        connected = false
    }

    private func transmit(_ data: Data) -> Bool {
        guard socket >= 0 else { return false }
        var rc: Int = -1
        data.withUnsafeBytes { (raw: UnsafeRawBufferPointer) -> Void in
            guard let base = raw.baseAddress else { return }
            rc = Darwin.send(socket, base, data.count, 0)
        }
        if rc <= 0 {
            let e = errno
            let msg = "发送失败 errno \(e): \(String(cString: strerror(e)))"
            sendErr = msg
            sendFails += 1
            return false
        } else {
            if !sendErr.isEmpty { sendErr = "" }
            return true
        }
    }

    private func send() {
        let age = Date().timeIntervalSince(lastSample)
        let z = age > 0.5 ? 0 : omegaZ * targetRpm / DvsSender.rpmBase
        let json = String(format: "{\"x\":0,\"y\":0,\"z\":%.5f,\"touch\":%d,\"deck\":%d,\"s\":%.3f}",
                          z, engaged ? 1 : 0, deck, sensitivity)
        guard let data = json.data(using: .utf8) else { return }
        if transmit(data) { packets += 1 }
    }

    func pulsePlay() {
        let json = "{\"play\":1,\"deck\":\(deck)}"
        guard let data = json.data(using: .utf8) else { return }
        if transmit(data) {
            playPresses += 1
            playStateOn = !playStateOn
        }
    }

    /// iOS 对裸 BSD socket 的本地网络访问不会弹授权框，必须先用 URLSession 探一次 HTTP，
    /// 否则未授权时直接返回 EHOSTUNREACH(65)（这是独立 App 版踩过的坑）。
    func requestLocalNetworkAccess() {
        guard let url = URL(string: "http://\(host):8078/") else { return }
        var req = URLRequest(url: url)
        req.timeoutInterval = 3
        probeSession.dataTask(with: req) { [weak self] _, resp, err in
            DispatchQueue.main.async {
                guard let self else { return }
                if let err = err {
                    self.localNetText = self.audioMode
                        ? "时间码模式走 UDP，不需要 HTTP 状态页（这条提示可忽略）"
                        : "HTTP 失败: \(err.localizedDescription)"
                } else if let code = (resp as? HTTPURLResponse)?.statusCode {
                    self.localNetText = "HTTP \(code) 本地网络已授权"
                } else {
                    self.localNetText = "HTTP 无响应"
                }
            }
        }.resume()
        localNetText = "请求授权中…（如弹窗请点允许）"
    }

    /// 网络自检：TCP 连一次电脑的 8078 端口。
    func tcpProbe(completion: @escaping (String) -> Void) {
        guard let addr = sockaddr_in.make(host: host, port: 8078) else {
            completion("IP 无效")
            return
        }
        let s = Darwin.socket(AF_INET, SOCK_STREAM, 0)
        guard s >= 0 else {
            completion("socket errno \(errno)")
            return
        }
        let fl = fcntl(s, F_GETFL, 0)
        _ = fcntl(s, F_SETFL, fl | O_NONBLOCK)
        var st = addr
        let rc: Int32 = withUnsafePointer(to: &st) { (ptr: UnsafePointer<sockaddr_in>) -> Int32 in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { (sa: UnsafePointer<sockaddr>) -> Int32 in
                Darwin.connect(s, sa, UInt32(MemoryLayout<sockaddr_in>.size))
            }
        }
        if rc == 0 {
            close(s)
            completion("TCP 直连成功")
        } else if errno == EINPROGRESS {
            var pfd = pollfd(fd: s, events: Int16(POLLOUT), revents: 0)
            let pr = poll(&pfd, 1, 1500)
            if pr > 0 {
                var err: Int32 = 0
                var len = UInt32(MemoryLayout<Int32>.size)
                getsockopt(s, SOL_SOCKET, SO_ERROR, &err, &len)
                close(s)
                completion(Self.probeText(err))
            } else {
                close(s)
                completion("连不上电脑（超时）：确认同一 Wi-Fi、IP 填对")
            }
        } else {
            let e = errno
            close(s)
            completion(Self.probeText(e))
        }
    }

    /// errno 61 = ECONNREFUSED：电脑在、只是状态页端口没开，网络本身通着，不影响 UDP 搓盘。
    private static func probeText(_ e: Int32) -> String {
        switch e {
        case 0:
            return "电脑可达 · 桥接状态页在线"
        case ECONNREFUSED:
            return "电脑可达（状态页未开，不影响搓盘）"
        case ETIMEDOUT:
            return "连不上电脑（超时）：确认同一 Wi-Fi、IP 填对"
        default:
            return "连不上电脑 errno \(e): \(String(cString: strerror(e)))"
        }
    }
}

extension sockaddr_in {
    static func make(host: String, port: Int) -> sockaddr_in? {
        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = in_port_t(UInt16(port).bigEndian)
        var h = in_addr()
        guard host.withCString({ inet_pton(AF_INET, $0, &h) }) == 1 else { return nil }
        addr.sin_addr = h
        return addr
    }
}
