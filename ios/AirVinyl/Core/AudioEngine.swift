//
//  AudioEngine.swift
//  AirVinyl
//
//  和安卓版同一套思路：把音频整段解成 PCM 放进内存，然后由 AVAudioSourceNode
//  按"每帧 pos += rate"逐帧送样本。rate 为负时 pos 递减，就是真正的倒放——
//  这也是当初从网页搬到原生端的原因（浏览器 playbackRate 不能为负）。
//  频谱 / 峰值同样用 Accelerate 的 1024 点 FFT 现算。
//

import AVFoundation
import Accelerate

final class AudioEngine {

    // 和安卓版对齐的常量
    static let targetRPM = 33.3333
    static let maxRate = 4.0
    static let deadZone = 0.015

    static let fftSize = 1024
    static let bandCount = 24
    static let peakBins = 1200

    // MARK: - 状态

    private let engine = AVAudioEngine()
    private var sourceNode: AVAudioSourceNode?
    /// 只有音频图真正建好后才允许碰 engine.mainMixerNode，
    /// 否则真机上会抛 inputNode/outputNode 空指针异常直接闪退
    private var graphReady = false
    private var format: AVAudioFormat?

    /// 渐进解码的 PCM：先摊好整首长度的内存，边解边往后写，
    /// 解到前 2 秒就允许开始播放（不用等整首读完）
    private var pcm: [UnsafeMutablePointer<Float>] = []
    private var capFrames: Int = 0
    private var frames: Int = 0          // 当前已解码到的帧数
    private var totalFrames: Int = 0
    private var sampleRate: Double = 44100
    private var durationMs: Double = 0

    private let lock = NSLock()
    private var pos: Double = 0        // 当前读取位置（帧，可为小数、只在正向范围内）
    private var rate: Double = 0
    private var volume: Float = 0

    private var peaksLow: [Float] = []
    private var peaksMid: [Float] = []
    private var peaksHigh: [Float] = []

    private var bands = [Float](repeating: 0, count: bandCount)
    private var bandPeaks = [Float](repeating: 0, count: bandCount)
    private var spectrumTimer: DispatchSourceTimer?
    private let spectrumQueue = DispatchQueue(label: "gyrovinyl.spectrum", qos: .userInitiated)

    private var fftSetup: vDSP.FFT<DSPSplitComplex>?
    private var hannWindow: [Float] = []
    private var lastSpectrumPos: Double = -1

    var onPrepared: ((Double, Int, Int) -> Void)?
    var onPeaksReady: (() -> Void)?
    var onError: ((String) -> Void)?

    // MARK: - 生命周期

    init() {
        fftSetup = vDSP.FFT(log2n: 10, radix: .radix2, ofType: DSPSplitComplex.self)
        hannWindow = [Float](repeating: 0, count: AudioEngine.fftSize)
        vDSP_hann_window(&hannWindow, vDSP_Length(AudioEngine.fftSize), Int32(vDSP_HANN_NORM))
        configureSession()
    }

    private func configureSession() {
        let session = AVAudioSession.sharedInstance()
        // 横屏 DJ 场景用播放类别，静音开关不影响出声
        try? session.setCategory(.playback, mode: .default, options: [])
    }

    /// 真机上必须先把 session 激活，AVAudioEngine 才会有 outputNode，
    /// 否则 connect 时会抛 "inputNode != nullptr || outputNode != nullptr" 闪退。
    @discardableResult
    private func activateSession() -> Bool {
        let session = AVAudioSession.sharedInstance()
        if session.isOtherAudioPlaying { /* 不强制，仅提示 */ }
        do {
            try session.setCategory(.playback, mode: .default, options: [])
            try session.setActive(true)
            return true
        } catch {
            print("audio session activate: \(error)")
            return false
        }
    }

    // MARK: - 载入

    func release() {
        graphReady = false
        spectrumTimer?.cancel()
        spectrumTimer = nil
        lock.lock()
        for p in pcm { free(p) }
        pcm = []
        capFrames = 0
        frames = 0
        totalFrames = 0
        pos = 0
        rate = 0
        lock.unlock()
        engine.stop()
        if let node = sourceNode {
            engine.detach(node)
            sourceNode = nil
        }
        peaksLow = []
        peaksMid = []
        peaksHigh = []
    }

    /// 载入音频：渐进解码——先解出前 2 秒立刻开播，剩下的边播边解。
    /// 用 AVAssetReader（硬件解码），比 AVAudioFile 逐块 append 快很多。
    func prepare(url: URL) {
        release()
        let name = url.lastPathComponent
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            guard let self else { return }
            do {
                let asset = AVURLAsset(url: url)
                guard let track = asset.tracks(withMediaType: .audio).first else {
                    DispatchQueue.main.async { self.onError?("读不出音频：\(name)") }
                    return
                }
                let durSec = CMTimeGetSeconds(asset.duration)
                guard durSec.isFinite, durSec > 0.05 else {
                    DispatchQueue.main.async { self.onError?("读不出音频：\(name)") }
                    return
                }
                let sr: Double = 44100
                let total = max(1, Int(durSec * sr) + 4)
                let chCount = 2

                var ptrs: [UnsafeMutablePointer<Float>] = []
                for _ in 0..<chCount {
                    guard let p = malloc(total * MemoryLayout<Float>.size)?.assumingMemoryBound(to: Float.self) else {
                        DispatchQueue.main.async { self.onError?("内存不足：\(name)") }
                        return
                    }
                    ptrs.append(p)
                }

                let settings: [String: Any] = [
                    AVFormatIDKey: kAudioFormatLinearPCM,
                    AVLinearPCMIsFloatKey: true,
                    AVLinearPCMBitDepthKey: 32,
                    AVLinearPCMIsNonInterleaved: true,
                    AVSampleRateKey: sr,
                    AVNumberOfChannelsKey: chCount
                ]
                let reader = try AVAssetReader(asset: asset)
                let out = AVAssetReaderTrackOutput(track: track, outputSettings: settings)
                out.alwaysCopiesSampleData = false
                reader.add(out)
                guard reader.startReading() else {
                    throw NSError(domain: "AirVinyl", code: -1, userInfo: nil)
                }

                self.lock.lock()
                self.pcm = ptrs
                self.capFrames = total
                self.totalFrames = total
                self.frames = 0
                self.sampleRate = sr
                self.durationMs = durSec * 1000.0
                self.pos = 0
                self.lock.unlock()

                let fmt = AVAudioFormat(standardFormatWithSampleRate: sr, channels: 2)!
                var write = 0
                var started = false
                let startAt = Int(sr * 2.0)   // 前 2 秒就开播

                while let sb = out.copyNextSampleBuffer() {
                    defer { CMSampleBufferInvalidate(sb) }
                    guard let bb = CMSampleBufferGetDataBuffer(sb) else { continue }
                    let len = CMBlockBufferGetDataLength(bb)
                    guard len > 0 else { continue }
                    var abl = AudioBufferList()
                    var keep: CMBlockBuffer?
                    let need = MemoryLayout<AudioBufferList>.size + MemoryLayout<AudioBuffer>.size * max(0, chCount - 1)
                    let st = CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer(
                        sb, bufferListSizeNeededOut: nil,
                        bufferListOut: &abl, bufferListSize: need,
                        blockBufferAllocator: nil, blockBufferMemoryAllocator: nil,
                        flags: 0, blockBufferOut: &keep)
                    guard st == noErr else { continue }
                    let list = UnsafeMutableAudioBufferListPointer(&abl)
                    var got = 0
                    for c in 0..<chCount {
                        guard c < list.count,
                              let m = list[c].mData?.assumingMemoryBound(to: Float.self) else { continue }
                        let n = Int(list[c].mDataByteSize) / MemoryLayout<Float>.size
                        got = n
                        let room = total - write
                        let cnt = min(n, max(0, room))
                        if cnt > 0 { memcpy(ptrs[c] + write, m, cnt * MemoryLayout<Float>.size) }
                    }
                    write += got
                    self.lock.lock()
                    self.frames = min(write, total)
                    self.lock.unlock()

                    if !started && write >= startAt {
                        started = true
                        DispatchQueue.main.async {
                            self.format = fmt
                            self.buildGraph(format: fmt)
                            self.startSpectrumWorker()
                            self.onPrepared?(durSec * 1000.0, total, Int(sr))
                        }
                    }
                }

                if !started {
                    // 短音频（不到 2 秒）也要能播
                    DispatchQueue.main.async {
                        self.format = fmt
                        self.buildGraph(format: fmt)
                        self.startSpectrumWorker()
                        self.onPrepared?(durSec * 1000.0, write, Int(sr))
                    }
                }
                if reader.status == .failed {
                    DispatchQueue.main.async { self.onError?("解码失败：\(name)") }
                }
                self.buildPeaksAsync()
            } catch {
                DispatchQueue.main.async { self.onError?("读不出音频：\(name)") }
            }
        }
    }

    private func buildGraph(format: AVAudioFormat) {
        if let node = sourceNode {
            engine.stop()
            engine.detach(node)
            sourceNode = nil
        }
        // 必须激活成功才能碰 engine 节点，否则 AVFoundation 会抛 NSException 闪退
        guard activateSession() else {
            DispatchQueue.main.async { self.onError?("音频设备不可用，请重试") }
            return
        }

        let node = AVAudioSourceNode(format: format) { [weak self] _, _, frameCount, audioBufferList -> OSStatus in
            guard let self else { return noErr }
            let abl = UnsafeMutableAudioBufferListPointer(audioBufferList)

            self.lock.lock()
            var p = self.pos
            let r = self.rate
            let total = self.frames
            let chans = self.pcm
            self.lock.unlock()

            let n = Int(frameCount)
            if chans.isEmpty || total < 2 || r == 0 {
                for b in 0..<abl.count {
                    if let m = abl[b].mData {
                        memset(m, 0, Int(abl[b].mDataByteSize))
                    }
                }
                return noErr
            }

            // 关键：playhead 每帧只推进一次，两个声道共用同一组索引；
            // 之前按声道各推进一次，双声道歌会以 2 倍速跑。
            var dsts: [UnsafeMutablePointer<Float>] = []
            dsts.reserveCapacity(abl.count)
            for b in 0..<abl.count {
                if let m = abl[b].mData {
                    dsts.append(m.assumingMemoryBound(to: Float.self))
                }
            }
            let chCount = min(chans.count, max(1, dsts.count))
            let last = Double(total - 1)
            for i in 0..<n {
                let i1 = Int(p)
                if i1 >= 0 && i1 < total {
                    // 三次（Catmull-Rom）插值：搓盘、变速时不再有整数截断的沙沙声，
                    // Serato 这类软件也是靠高质量重采样让 scratch 听起来连贯
                    let frac = Float(p - Double(i1))
                    let im1 = max(0, i1 - 1)
                    let ip1 = min(total - 1, i1 + 1)
                    let ip2 = min(total - 1, i1 + 2)
                    for c in 0..<dsts.count {
                        let src = chans[min(c, chCount - 1)]
                        let xm = src[im1], x0 = src[i1], x1 = src[ip1], x2 = src[ip2]
                        let a = x1 - xm
                        let b = 2 * xm - 5 * x0 + 4 * x1 - x2
                        let cc = 3 * (x0 - x1) + x2 - xm
                        dsts[c][i] = x0 + 0.5 * frac * (a + frac * (b + frac * cc))
                    }
                } else {
                    for c in 0..<dsts.count { dsts[c][i] = 0 }
                    if p < 0 { p = 0 }
                }
                p += r
                if p < 0 { p = 0 }
                if p > last { p = last }
            }

            self.lock.lock()
            self.pos = p
            self.lock.unlock()
            return noErr
        }

        sourceNode = node
        engine.attach(node)
        engine.connect(node, to: engine.mainMixerNode, format: format)
        engine.prepare()
        engine.mainMixerNode.outputVolume = volume
        graphReady = true
    }

    func start() {
        // 没建好音频图（还没载入歌曲）时绝对不能 start，
        // 真机会抛 inputNode/outputNode 空异常并闪退
        guard graphReady, !engine.isRunning else { return }
        try? engine.start()
    }

    func stopEngine() {
        guard graphReady else { return }
        engine.stop()
    }

    var running: Bool { engine.isRunning }

    // MARK: - 播放控制

    func setRate(_ r: Double) {
        var v = r
        if v > AudioEngine.maxRate { v = AudioEngine.maxRate }
        if v < -AudioEngine.maxRate { v = -AudioEngine.maxRate }
        lock.lock()
        rate = v
        lock.unlock()
        if graphReady && v != 0 && !engine.isRunning { start() }
    }

    func getRate() -> Double {
        lock.lock(); defer { lock.unlock() }
        return rate
    }

    func setVolume(_ v: Float) {
        lock.lock()
        volume = max(0, min(1, v))
        lock.unlock()
        // 音频图未建好时只记数值，别去碰 mainMixerNode（真机会闪退）
        if graphReady {
            engine.mainMixerNode.outputVolume = max(0, min(1, v))
        }
    }

    func getVolume() -> Float {
        lock.lock(); defer { lock.unlock() }
        return volume
    }

    func seekToMs(_ ms: Double) {
        lock.lock()
        let f = ms / 1000.0 * sampleRate
        pos = max(0, min(Double(max(0, frames - 1)), f))
        lock.unlock()
    }

    func getPositionMs() -> Double {
        lock.lock(); defer { lock.unlock() }
        guard sampleRate > 0 else { return 0 }
        return pos / sampleRate * 1000.0
    }

    func getDurationMs() -> Double { durationMs }

    // MARK: - 频谱

    private func startSpectrumWorker() {
        spectrumTimer?.cancel()
        let timer = DispatchSource.makeTimerSource(queue: spectrumQueue)
        timer.schedule(deadline: .now() + .milliseconds(33), repeating: .milliseconds(33))
        timer.setEventHandler { [weak self] in self?.computeLiveBands() }
        timer.resume()
        spectrumTimer = timer
    }

    private func computeLiveBands() {
        lock.lock()
        let p = pos
        let total = frames
        let chans = pcm
        let sr = sampleRate
        lock.unlock()
        guard total > AudioEngine.fftSize, !chans.isEmpty else { return }
        let start = max(0, min(total - AudioEngine.fftSize, Int(p)))
        let mono = sliceMono(chans[0], from: start, count: AudioEngine.fftSize, stride: 1, total: total)
        let mags = magnitudeSpectrum(mono)
        let raw = bandsFromMagnitudes(mags, sampleRate: sr)

        // 和安卓版一样的平滑：新值高就立刻上去，旧值按 0.82 衰减
        lock.lock()
        for b in 0..<AudioEngine.bandCount {
            let v = raw[b]
            bands[b] = v > bands[b] ? v : bands[b] * 0.82
            bandPeaks[b] = max(bandPeaks[b] * 0.90, bands[b])
        }
        lock.unlock()
    }

    private func sliceMono(_ src: UnsafeMutablePointer<Float>, from: Int, count: Int,
                           stride: Int, total: Int) -> [Float] {
        var out = [Float](repeating: 0, count: count)
        let n = min(count, total - from)
        if n <= 0 { return out }
        if stride == 1 {
            for i in 0..<n { out[i] = src[from + i] }
        } else {
            for i in 0..<n { out[i] = src[min(total - 1, from + i * stride)] }
        }
        return out
    }

    private func magnitudeSpectrum(_ samples: [Float]) -> [Float] {
        let n = AudioEngine.fftSize
        var windowed = [Float](repeating: 0, count: n)
        var input = samples
        if input.count < n { input.append(contentsOf: [Float](repeating: 0, count: n - input.count)) }
        vDSP_vmul(input, 1, hannWindow, 1, &windowed, 1, vDSP_Length(n))

        var real = [Float](repeating: 0, count: n / 2)
        var imag = [Float](repeating: 0, count: n / 2)
        var mags = [Float](repeating: 0, count: n / 2)

        real.withUnsafeMutableBufferPointer { rp in
            imag.withUnsafeMutableBufferPointer { ip in
                var split = DSPSplitComplex(realp: rp.baseAddress!, imagp: ip.baseAddress!)
                windowed.withUnsafeBufferPointer { wp in
                    wp.baseAddress!.withMemoryRebound(to: DSPComplex.self, capacity: n / 2) { cp in
                        vDSP_ctoz(cp, 2, &split, 1, vDSP_Length(n / 2))
                    }
                }
                if let fft = fftSetup {
                    fft.forward(input: split, output: &split)
                }
                vDSP_zvabs(&split, 1, &mags, 1, vDSP_Length(n / 2))
            }
        }
        let scale = 1.0 / Float(n)
        vDSP_vsmul(mags, 1, [scale], &mags, 1, vDSP_Length(n / 2))
        return mags
    }

    /// 1024 点幅度谱 → 24 段对数频段（60Hz → min(12000, sr/2-200)），
    /// 数值映射与安卓版一致：db = 20log10(peak)，v = (db + 52) / 46
    private func bandsFromMagnitudes(_ mags: [Float], sampleRate sr: Double) -> [Float] {
        var out = [Float](repeating: 0, count: AudioEngine.bandCount)
        let binHz = sr / Double(AudioEngine.fftSize)
        let hiHz = min(12000.0, sr / 2.0 - 200.0)
        let loHz = 60.0
        for b in 0..<AudioEngine.bandCount {
            let f0 = loHz * pow(hiHz / loHz, Double(b) / Double(AudioEngine.bandCount))
            let f1 = loHz * pow(hiHz / loHz, Double(b + 1) / Double(AudioEngine.bandCount))
            var i0 = Int(f0 / binHz)
            var i1 = Int(f1 / binHz)
            i0 = max(1, min(mags.count - 1, i0))
            i1 = max(i0 + 1, min(mags.count - 1, i1))
            var peak: Float = 0
            for i in i0..<i1 { peak = max(peak, mags[i]) }
            let db = 20.0 * log10(Double(peak) + 1e-9)
            var v = Float((db + 52.0) / 46.0)
            v = max(0, min(1, v))
            out[b] = v
        }
        return out
    }

    func getBands() -> [Float] {
        lock.lock(); defer { lock.unlock() }
        return bands
    }

    func getBandPeaks() -> [Float] {
        lock.lock(); defer { lock.unlock() }
        return bandPeaks
    }

    // MARK: - 整首峰值（波形用）

    private func buildPeaksAsync() {
        lock.lock()
        let chans = pcm
        let total = frames
        let sr = sampleRate
        lock.unlock()
        guard total > AudioEngine.fftSize, !chans.isEmpty else { return }

        let bins = AudioEngine.peakBins
        DispatchQueue.global(qos: .utility).async { [weak self] in
            guard let self else { return }
            let hop = max(1, total / bins)
            var low = [Float](repeating: 0, count: bins)
            var mid = [Float](repeating: 0, count: bins)
            var high = [Float](repeating: 0, count: bins)
            let monoPtr = chans[0]

            for b in 0..<bins {
                let center = min(total - 1, b * hop + hop / 2)
                var best = [Float](repeating: 0, count: 3)
                // 每个 bin 内取 2 个窗口，避免漏掉瞬态
                for k in 0..<2 {
                    let start = max(0, min(total - AudioEngine.fftSize,
                                          center + (k == 0 ? 0 : -hop / 2)))
                    let slice = self.sliceMono(monoPtr, from: start,
                                               count: AudioEngine.fftSize, stride: 1, total: total)
                    let mags = self.magnitudeSpectrum(slice)
                    let ln = self.bandLevels(mags, sampleRate: sr)
                    for i in 0..<3 { best[i] = max(best[i], ln[i]) }
                }
                low[b] = best[0]
                mid[b] = best[1]
                high[b] = best[2]
            }

            self.lock.lock()
            self.peaksLow = low
            self.peaksMid = mid
            self.peaksHigh = high
            self.lock.unlock()
            DispatchQueue.main.async { self.onPeaksReady?() }
        }
    }

    /// 返回 {低频, 中频, 高频} 三个 0..1 的强度（300Hz / 2000Hz 为分界）
    private func bandLevels(_ mags: [Float], sampleRate sr: Double) -> [Float] {
        let binHz = sr / Double(AudioEngine.fftSize)
        var lowP: Float = 0, midP: Float = 0, highP: Float = 0
        for i in 1..<mags.count {
            let hz = Double(i) * binHz
            let m = mags[i]
            if hz < 300 { lowP = max(lowP, m) }
            else if hz < 2000 { midP = max(midP, m) }
            else if hz < sr / 2 { highP = max(highP, m) }
        }
        func norm(_ p: Float, _ gain: Float) -> Float {
            let db = 20.0 * log10(Double(p) + 1e-9)
            let v = Float((db + 52.0) / 46.0) * gain
            return max(0, min(1, v))
        }
        return [norm(lowP, 1.6), norm(midP, 1.25), norm(highP, 0.9)]
    }

    func getPeaksLow() -> [Float] { lock.lock(); defer { lock.unlock() }; return peaksLow }
    func getPeaksMid() -> [Float] { lock.lock(); defer { lock.unlock() }; return peaksMid }
    func getPeaksHigh() -> [Float] { lock.lock(); defer { lock.unlock() }; return peaksHigh }

    var hasPeaks: Bool { lock.lock(); defer { lock.unlock() }; return !peaksLow.isEmpty }

    // 诊断用（安卓版 HUD 里有 rb/we 两个计数）
    var rebuilds: Int { 0 }
    var writeErrors: Int { 0 }
}
