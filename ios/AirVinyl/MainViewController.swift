//
//  MainViewController.swift
//  AirVinyl
//
//  竖屏：歌名 / 波形（可放大 2×4×8×）/ 转盘 / 三颗圆钮 + 2×2 hotcue + TAP 音量键 / 状态 / 底部信息。
//  横屏：满屏霓虹 HUD + 四角按钮（45 / 33 / 载入 / 手动）。
//  与安卓版 v5.7 的行为保持一致：陀螺仪驱动倍速、真倒放、自动校准三个触发点。
//

import UIKit
import AVFoundation
import UniformTypeIdentifiers
import MediaPlayer

final class MainViewController: UIViewController, UIDocumentPickerDelegate, UIImagePickerControllerDelegate, UINavigationControllerDelegate {

    // MARK: - 常量

    private let ACCENT_WARM = UIColor(rgb: 0xFFFFB05C)
    private let TEXT_MAIN = UIColor(white: 0.90, alpha: 1)

    private enum Mode { case normal, gyro }
    private enum VolumeMode { case tap, hold }

    // MARK: - 引擎与传感器

    private let engine = AudioEngine()
    private let gyro = GyroDriver()

    private var driveMode: Mode = .gyro
    private var volumeMode: VolumeMode = .tap
    private var base45 = false
    /// 基准转速：33⅓ 或 45，同时决定陀螺仪倍速、搓盘倍速与盘面转速
    private var baseRPM: Double { base45 ? 45.0 : 33.3333 }

    private var biasValid = false
    private var calibrating = false
    private var calFailCount = 0
    private var lastStatus = ""

    private var trackTitle = "未载入唱片"
    private var trackURI: URL?
    private var durationMs: Double = 0
    private var pausedForPick = false

    // 手感参数（设置页可调）
    private var responseTau: Double = 0.08
    private var scratchGain: Double = 1.0
    private var masterVolume: Float = 1.0

    /// 默认开机就是「开」，不再一打开是关的
    private var litVolume = true
    private var hotcues = [Double?](repeating: nil, count: 4)

    // MARK: - 视图

    private var portraitRoot: UIView!
    private var headerView: UIView!
    private var titleLabel: UILabel!
    private var remainLabel: UILabel!
    private var waveRow: UIView!
    private var waveView: WaveView!
    private var zoomOutBtn: UIButton!
    private var zoomInBtn: UIButton!
    private var discView: DiscView!
    private var controlRow: UIView!
    private var ctlCol: UIStackView!
    private var playBtn: IconCircleView!
    private var rewindBtn: IconCircleView!
    private var normalBtn: IconCircleView!
    private var cueBox: UIView!
    private var cueButtons: [CueButton] = []
    private var volBtn: VolSquareView!
    private var statusLabel: UILabel!
    private var footView: UIView!
    private var infoLabel1: UILabel!
    private var infoLabel2: UILabel!
    private var infoLabel3: UILabel!
    private var gearBtn: IconCircleView!
    /// 设置左边的 DVS 模式入口
    private var dvsBtn: UIButton!
    private var calBtn: IconCircleView!
    private var discModeBtn: IconCircleView!

    private var hudView: LandscapeHUDView!
    private var btn45: UIButton!
    private var btn33: UIButton!
    private var press45Since: CFTimeInterval = 0
    private var press33Since: CFTimeInterval = 0
    private var bothCornerFired = false
    private var cornerTimer: Timer?
    private var btnLoadL: UIButton!
    private var btnManual: UIButton!

    private var tickTimer: Timer?
    private var displayLink: CADisplayLink?
    private var frameCount = 0
    private var waveZoom: CGFloat = 1

    /// 左侧第三颗圆钮：音量反转（和安卓 volInvert 一致）
    private var volInvert = false
    /// 刚点了 盘/手动 切换，等界面重建完自动校准一次
    private var calWhenSwitching = false

    // 手指搓盘
    private var scratching = false
    private var scratchLastAngle: CGFloat = 0
    private var scratchRate: Double = 0
    private var scratchLastTime: CFTimeInterval = 0

    // 偏好
    private var vizStyle = 0
    private var skinIdx = 0
    private var discList: [DiscEntry] = []
    /// 用户自己添加的封面（内存里保留，供设置页列表复用）
    private var customCovers: [UIImage] = []
    private var discSel = 0

    struct DiscEntry {
        var builtin: Int        // -1 表示自定义
        var imagePath: String?  // Documents 下的 png
        var image: UIImage?
    }

    // MARK: - 生命周期

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black

        engine.onPrepared = { [weak self] dur, _, _ in
            guard let self else { return }
            self.durationMs = dur
            self.engine.setVolume(self.litVolume ? 1 : 0)
            self.engine.setRate(self.driveMode == .normal ? 1.0 : Double(self.gyro.getRate()))
            self.setStatus("已载入：\(self.trackTitle)")
            self.startCalibrationIfNeeded()
        }
        engine.onError = { [weak self] msg in
            self?.setStatus(msg)
        }
        engine.onPeaksReady = { [weak self] in
            guard let self else { return }
            self.waveView.setBandPeaks(low: self.engine.getPeaksLow(),
                                       mid: self.engine.getPeaksMid(),
                                       high: self.engine.getPeaksHigh())
        }

        gyro.onUpdate = { [weak self] _ in
            guard let self else { return }
            self.applyRateFromGyro()
        }
        gyro.onCalibrationDone = { [weak self] ok, bias in
            guard let self else { return }
            if ok {
                self.biasValid = true
                self.calibrating = false
                self.setStatus("零点已校准，可以开始转唱片了")
            } else {
                self.calFailCount += 1
                let limit = self.biasValid ? 1 : 3
                if self.calFailCount >= limit {
                    self.calibrating = false
                    if !self.biasValid {
                        self.biasValid = true
                    }
                    self.setStatus("没等到静止（手机在动），已直接开陀螺仪；转起来就能放")
                }
            }
        }

        loadPrefs()
        buildUI()
        registerOrientation()
        observeAudioRoute()
        applyVolume()
        startTick()
        applySkin()
        applyDisc(discSel)
        waveView.setZoom(1)
    }

    /// 启动闪屏：logo 淡入，停留片刻后淡出，再移除露出主界面。
    private weak var splashView: UIView?
    private var splashShown = false

    private func showSplash() {
        let splash = UIView()
        splash.backgroundColor = UIColor(rgb: 0xFF1A1D24)
        splash.translatesAutoresizingMaskIntoConstraints = false

        let logo = UIImageView(image: UIImage(named: "Logo"))
        logo.contentMode = .scaleAspectFit
        logo.alpha = 0
        logo.translatesAutoresizingMaskIntoConstraints = false
        splash.addSubview(logo)
        NSLayoutConstraint.activate([
            logo.centerXAnchor.constraint(equalTo: splash.centerXAnchor),
            logo.centerYAnchor.constraint(equalTo: splash.centerYAnchor),
            logo.widthAnchor.constraint(equalTo: splash.widthAnchor, multiplier: 0.4)
        ])

        view.addSubview(splash)
        NSLayoutConstraint.activate([
            splash.topAnchor.constraint(equalTo: view.topAnchor),
            splash.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            splash.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            splash.trailingAnchor.constraint(equalTo: view.trailingAnchor)
        ])
        splashView = splash

        // 图标淡入 → 停留片刻 → 图标与遮罩一起淡出，再移除露出主界面。
        UIView.animate(withDuration: 0.5, animations: { logo.alpha = 1 }) { _ in
            DispatchQueue.main.asyncAfter(deadline: .now() + 1.0) { [weak self] in
                guard let splash = self?.splashView else { return }
                UIView.animate(withDuration: 0.5, animations: {
                    logo.alpha = 0
                    splash.alpha = 0
                }) { _ in
                    splash.removeFromSuperview()
                    self?.splashView = nil
                }
            }
        }
    }

    /// 连上蓝牙耳机 / 换输出设备后，自动再校准一次零点
    private func observeAudioRoute() {
        NotificationCenter.default.addObserver(forName: AVAudioSession.routeChangeNotification,
                                               object: nil, queue: .main) { [weak self] note in
            guard let self else { return }
            let reason = (note.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt) ?? 0
            if reason == AVAudioSession.RouteChangeReason.newDeviceAvailable.rawValue
                || reason == AVAudioSession.RouteChangeReason.oldDeviceUnavailable.rawValue {
                self.startCalibrationIfNeeded()
                self.setStatus("已切换音频设备，重新校准一次零点")
            }
        }
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        if !splashShown {
            splashShown = true
            showSplash()
        }
        if ProcessInfo.processInfo.arguments.contains("-openSettings") {
            openSettings()
        }
        if ProcessInfo.processInfo.arguments.contains("-enterLandscape") {
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { [weak self] in
                self?.enterLandscape()
            }
        }
    }

    /// 双击歌名切换横竖屏：手机开了「竖屏方向锁定」时也能进横屏
    @objc private func toggleOrientationManual() {
        let landscape = view.bounds.width > view.bounds.height
        requestOrientation(landscape ? .portrait : .landscape)
        setStatus(landscape ? "已切回竖屏" : "已切到横屏（双击歌名可换回）")
    }

    private func requestOrientation(_ mask: UIInterfaceOrientationMask) {
        if #available(iOS 16.0, *) {
            if let scene = view.window?.windowScene {
                scene.requestGeometryUpdate(.iOS(interfaceOrientations: mask)) { _ in }
            }
            setNeedsUpdateOfSupportedInterfaceOrientations()
        } else {
            let raw = mask == .portrait ? UIInterfaceOrientation.portrait.rawValue
                                        : UIInterfaceOrientation.landscapeRight.rawValue
            UIDevice.current.setValue(raw, forKey: "orientation")
        }
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        setNeedsStatusBarAppearanceUpdate()
    }

    override var prefersStatusBarHidden: Bool { true }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        let landscape = view.bounds.width > view.bounds.height
        portraitRoot.isHidden = landscape
        hudView.isHidden = !landscape
        btn45.isHidden = !landscape
        btn33.isHidden = !landscape
        btnLoadL.isHidden = !landscape
        btnManual.isHidden = !landscape

        if landscape {
            hudView.frame = view.bounds
            layoutLandscape()
        } else {
            hudView.frame = .zero
            layoutPortrait()
        }

        if calWhenSwitching {
            calWhenSwitching = false
            DispatchQueue.main.async { [weak self] in
                guard let self else { return }
                self.startCalibrationIfNeeded()
                self.applySkin()
            }
        }
    }

    // MARK: - 界面搭建

    private func buildUI() {
        portraitRoot = UIView()
        portraitRoot.frame = view.bounds
        view.addSubview(portraitRoot)

        headerView = UIView()
        titleLabel = UILabel()
        titleLabel.text = trackTitle
        titleLabel.font = UIFont.systemFont(ofSize: 13.5, weight: .semibold)
        titleLabel.textColor = TEXT_MAIN
        titleLabel.isUserInteractionEnabled = true
        titleLabel.addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(pickAudio)))
        remainLabel = UILabel()
        remainLabel.font = UIFont.systemFont(ofSize: 9.5)
        remainLabel.textColor = UIColor(white: 1, alpha: 0.42)
        remainLabel.textAlignment = .right
        remainLabel.text = "-00:00"
        headerView.addSubview(titleLabel)
        headerView.addSubview(remainLabel)
        portraitRoot.addSubview(headerView)

        waveRow = UIView()
        waveView = WaveView()
        waveView.onScrubStart = { [weak self] in self?.pausedForPick = true; self?.engine.setRate(0) }
        waveView.onSeek = { [weak self] f in
            guard let self, self.durationMs > 0 else { return }
            self.engine.seekToMs(f * self.durationMs)
        }
        waveView.onScrubEnd = { [weak self] f in
            guard let self else { return }
            self.pausedForPick = false
            self.engine.setRate(self.driveMode == .normal ? 1.0 : Double(self.gyro.getRate()))
            self.setStatus("已跳到 \(self.fmt(f * self.durationMs))")
        }
        waveRow.addSubview(waveView)

        zoomOutBtn = miniPill("−", color: TEXT_MAIN)
        zoomOutBtn.addTarget(self, action: #selector(zoomOut), for: .touchUpInside)
        zoomInBtn = miniPill("+", color: ACCENT_WARM)
        zoomInBtn.addTarget(self, action: #selector(zoomIn), for: .touchUpInside)
        waveRow.addSubview(zoomOutBtn)
        waveRow.addSubview(zoomInBtn)
        portraitRoot.addSubview(waveRow)

        discView = DiscView()
        discView.setLabelTextVisible(false)
        discView.setAccent(ACCENT_WARM, UIColor(rgb: 0xFFFF5A4E))
        discView.addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(onDiscTap)))
        // 手指搓盘：绕盘心转动 → 相对 33⅓ RPM 的倍速
        let discPan = UIPanGestureRecognizer(target: self, action: #selector(onDiscPan(_:)))
        discPan.maximumNumberOfTouches = 1
        discView.addGestureRecognizer(discPan)
        portraitRoot.addSubview(discView)

        controlRow = UIView()
        portraitRoot.addSubview(controlRow)

        let col = UIStackView()
        col.axis = .vertical
        col.distribution = .fillEqually
        col.spacing = 6
        ctlCol = col
        playBtn = IconCircleView(warm: true)
        playBtn.icon = .play
        playBtn.addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(togglePlay)))
        rewindBtn = IconCircleView(warm: false)
        rewindBtn.icon = .rewind
        rewindBtn.addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(rewindToStart)))
        normalBtn = IconCircleView(warm: false)
        normalBtn.icon = .normal
        normalBtn.caption = "正"
        normalBtn.addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(toggleVolumeInvert)))
        [playBtn!, rewindBtn!, normalBtn!].forEach { col.addArrangedSubview($0) }
        controlRow.addSubview(col)

        cueBox = UIView()
        controlRow.addSubview(cueBox)
        for i in 0..<4 {
            let b = CueButton(index: i, color: Ui.cueColors[i])
            b.addTarget(self, action: #selector(onCueTouch(_:)), for: [.touchDown])
            b.addTarget(self, action: #selector(onCueUp(_:)), for: [.touchUpInside, .touchUpOutside, .touchCancel])
            cueButtons.append(b)
            cueBox.addSubview(b)
        }

        volBtn = VolSquareView()
        volBtn.lit = true
        volBtn.isUserInteractionEnabled = true
        // 一个零时长长按手势同时覆盖两种模式：tap 模式松手即切换，hold 模式按住才通电。
        // 之前 tap 与 0 秒长按并存，长按立刻 began 把 tap 吃掉，所以 TAP 点不动。
        let press = UILongPressGestureRecognizer(target: self, action: #selector(onVolPress(_:)))
        press.minimumPressDuration = 0
        volBtn.addGestureRecognizer(press)
        controlRow.addSubview(volBtn)

        statusLabel = UILabel()
        statusLabel.font = UIFont.systemFont(ofSize: 11)
        statusLabel.textColor = UIColor(white: 1, alpha: 0.55)
        statusLabel.text = "转手机就能放；点歌名换曲"
        portraitRoot.addSubview(statusLabel)

        footView = UIView()
        portraitRoot.addSubview(footView)

        infoLabel1 = infoLine()
        infoLabel2 = infoLine()
        infoLabel3 = infoLine()
        footView.addSubview(infoLabel1)
        footView.addSubview(infoLabel2)
        footView.addSubview(infoLabel3)

        gearBtn = IconCircleView(warm: false)
        gearBtn.icon = .settings
        gearBtn.addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(openSettings)))
        calBtn = IconCircleView(warm: false)
        calBtn.icon = .calibrate
        calBtn.addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(doCalibrate)))
        discModeBtn = IconCircleView(warm: false)
        discModeBtn.icon = .disc
        discModeBtn.addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(enterLandscape)))
        dvsBtn = UIButton(type: .system)
        dvsBtn.setTitle("DVS模式", for: .normal)
        dvsBtn.setTitleColor(TEXT_MAIN, for: .normal)
        dvsBtn.titleLabel?.font = UIFont.systemFont(ofSize: 10, weight: .semibold)
        dvsBtn.backgroundColor = UIColor(white: 1, alpha: 0.08)
        dvsBtn.layer.cornerRadius = 11
        dvsBtn.addTarget(self, action: #selector(openDvs), for: .touchUpInside)
        footView.addSubview(dvsBtn)
        [gearBtn!, calBtn!, discModeBtn!].forEach { footView.addSubview($0) }

        // 横屏
        hudView = LandscapeHUDView()
        hudView.isHidden = true
        view.addSubview(hudView)

        btn45 = cornerButton("45")
        btn45.addTarget(self, action: #selector(tap45), for: .touchUpInside)
        btn33 = cornerButton("33")
        btn33.addTarget(self, action: #selector(tap33), for: .touchUpInside)
        // 45 / 33 各自挂一个长按，两个都按住满 1.5 秒才触发自动播放
        let p45 = UILongPressGestureRecognizer(target: self, action: #selector(onCornerPress(_:)))
        p45.minimumPressDuration = 0.4
        p45.cancelsTouchesInView = false
        btn45.addGestureRecognizer(p45)
        let p33 = UILongPressGestureRecognizer(target: self, action: #selector(onCornerPress(_:)))
        p33.minimumPressDuration = 0.4
        p33.cancelsTouchesInView = false
        btn33.addGestureRecognizer(p33)

        btnLoadL = cornerButton("载入")
        btnLoadL.addTarget(self, action: #selector(pickAudio), for: .touchUpInside)
        btnManual = cornerButton("手动")
        btnManual.addTarget(self, action: #selector(forcePortrait), for: .touchUpInside)
        [btn45!, btn33!, btnLoadL!, btnManual!].forEach { view.addSubview($0) }
        updatePlayIcon()
    }

    private func infoLine() -> UILabel {
        let l = UILabel()
        l.font = UIFont.monospacedDigitSystemFont(ofSize: 7.4, weight: .regular)
        l.textColor = UIColor(white: 1, alpha: 0.38)
        l.numberOfLines = 1
        return l
    }

    private func miniPill(_ title: String, color: UIColor) -> UIButton {
        let b = UIButton(type: .custom)
        b.setTitle(title, for: .normal)
        b.titleLabel?.font = UIFont.systemFont(ofSize: 16, weight: .semibold)
        b.setTitleColor(color, for: .normal)
        b.backgroundColor = UIColor(white: 1, alpha: 0.07)
        b.layer.cornerRadius = 13
        b.layer.borderWidth = 1
        b.layer.borderColor = UIColor(white: 1, alpha: 0.10).cgColor
        return b
    }

    private func cornerButton(_ title: String) -> UIButton {
        let b = UIButton(type: .custom)
        b.setTitle(title, for: .normal)
        b.setTitleColor(UIColor(white: 0.9, alpha: 1), for: .normal)
        b.titleLabel?.font = UIFont.systemFont(ofSize: 13, weight: .semibold)
        b.backgroundColor = UIColor(white: 1, alpha: 0.06)
        b.layer.cornerRadius = 23
        b.layer.borderWidth = 1
        b.layer.borderColor = UIColor(white: 1, alpha: 0.12).cgColor
        b.alpha = 0.92
        return b
    }

    // MARK: - 竖屏布局

    private func layoutPortrait() {
        let b = view.bounds
        // 避开刘海 / 灵动岛与底部小白条
        let ins = view.safeAreaInsets
        let padL = max(16, ins.left + 10)
        let padR = max(16, ins.right + 10)
        let padT = max(10, ins.top + 6)
        let padB = max(2, ins.bottom - 2)
        portraitRoot.frame = b

        headerView.frame = CGRect(x: padL, y: padT, width: b.width - padL - padR, height: 26)
        titleLabel.frame = CGRect(x: 0, y: 0, width: headerView.bounds.width - 70, height: 26)
        remainLabel.frame = CGRect(x: headerView.bounds.width - 68, y: 2, width: 68, height: 20)

        let waveY = headerView.frame.maxY + 10
        waveRow.frame = CGRect(x: padL, y: waveY, width: b.width - padL - padR, height: 60)
        // − / + 必须是正方形，否则圆角一裁就成了椭圆
        let zoomW: CGFloat = 26
        waveView.frame = CGRect(x: 0, y: 0, width: waveRow.bounds.width - zoomW - 8, height: 60)
        zoomOutBtn.frame = CGRect(x: waveRow.bounds.width - zoomW, y: 2, width: zoomW, height: zoomW)
        zoomInBtn.frame = CGRect(x: waveRow.bounds.width - zoomW, y: 32, width: zoomW, height: zoomW)

        // 底部固定区：foot 60 + status 20 + 主控 140
        let footH: CGFloat = 60
        let statusH: CGFloat = 20
        let rowH: CGFloat = 140
        let rowY = b.height - padB - footH - statusH - rowH
        controlRow.frame = CGRect(x: padL, y: rowY, width: b.width - padL - padR, height: rowH)
        statusLabel.frame = CGRect(x: padL, y: controlRow.frame.maxY + 2,
                                   width: b.width - padL - padR, height: statusH - 4)
        footView.frame = CGRect(x: padL, y: b.height - padB - footH,
                                width: b.width - padL - padR, height: footH)

        // 主控行：左列 38/124，中间 hotcue 撑满，右侧 TAP 140
        let volSide: CGFloat = 140
        // 三块（左列圆钮 / hotcue / TAP）上下边对齐，内部间距统一 6
        let bandInset: CGFloat = 8
        let bandH = rowH - bandInset * 2
        let cS = floor((bandH - 12) / 3)
        ctlCol.frame = CGRect(x: 0, y: bandInset, width: cS, height: bandH)

        volBtn.frame = CGRect(x: controlRow.bounds.width - volSide, y: bandInset,
                              width: volSide, height: bandH)

        let cueX = ctlCol.frame.maxX + 8
        let cueW = volBtn.frame.minX - 8 - cueX
        cueBox.frame = CGRect(x: cueX, y: bandInset, width: cueW, height: bandH)
        // 横竖间隙一致，四个格子才是平均分布
        let gap: CGFloat = 6
        let faceH = (cueBox.bounds.height - gap) / 2
        let faceW = (cueBox.bounds.width - gap) / 2
        for (i, c) in cueButtons.enumerated() {
            let cx = CGFloat(i % 2) * (faceW + gap)
            let cy = CGFloat(i / 2) * (faceH + gap)
            c.frame = CGRect(x: cx, y: cy, width: faceW, height: faceH)
        }

        // 底部三行信息 + 三个圆钮
        let btnS: CGFloat = 26
        let btnsW = btnS * 3 + 12
        // DVS 入口按钮放在设置齿轮左边
        let dvsW: CGFloat = 52
        let dvsH: CGFloat = 22
        let textW = footView.bounds.width - btnsW - 8 - dvsW - 8
        infoLabel1.frame = CGRect(x: 0, y: 2, width: textW, height: 11)
        infoLabel2.frame = CGRect(x: 0, y: 15, width: textW, height: 11)
        infoLabel3.frame = CGRect(x: 0, y: 28, width: textW, height: 11)
        dvsBtn.frame = CGRect(x: footView.bounds.width - btnsW - dvsW - 8,
                              y: (btnS - dvsH) / 2, width: dvsW, height: dvsH)
        gearBtn.frame = CGRect(x: footView.bounds.width - btnsW, y: 0, width: btnS, height: btnS)
        calBtn.frame = CGRect(x: footView.bounds.width - btnsW + btnS + 6, y: 0, width: btnS, height: btnS)
        discModeBtn.frame = CGRect(x: footView.bounds.width - btnsW + (btnS + 6) * 2, y: 0, width: btnS, height: btnS)

        // 转盘占中间剩余空间，中心略下移
        discView.frame = CGRect(x: 0, y: waveRow.frame.maxY + 4,
                                width: b.width, height: max(120, rowY - waveRow.frame.maxY - 8))
    }

    private func layoutLandscape() {
        let b = view.bounds
        let ins = view.safeAreaInsets
        let s: CGFloat = 46
        let padL = max(16, ins.left + 12)
        let padR = max(16, ins.right + 12)
        let padT = max(10, ins.top + 6)
        let padB = max(12, ins.bottom + 6)
        refreshCornerLamps()
        btn45.frame = CGRect(x: padL, y: padT, width: s, height: s)
        btn33.frame = CGRect(x: b.width - padR - s, y: padT, width: s, height: s)
        btnLoadL.frame = CGRect(x: padL, y: b.height - padB - s, width: s, height: s)
        btnManual.frame = CGRect(x: b.width - padR - s, y: b.height - padB - s, width: s, height: s)
    }

    // MARK: - 定时刷新

    private func startTick() {
        tickTimer?.invalidate()
        tickTimer = nil
        displayLink?.invalidate()
        let link = CADisplayLink(target: self, selector: #selector(onFrame))
        link.add(to: .main, forMode: .common)
        displayLink = link
    }

    @objc private func onFrame() {
        frameCount += 1
        // 圆盘/波形每帧走，文字与频谱每 4 帧（≈15Hz）更新，省掉重复排版
        refreshUI(heavy: frameCount % 4 == 0)
    }

    private func refreshUI(heavy: Bool) {
        let dur = engine.getDurationMs()
        let pos = engine.getPositionMs()
        let rate = engine.getRate()

        let p = dur > 0 ? min(1, max(0, pos / dur)) : 0
        waveView.setProgress(p)
        discView.setProgress(p)
        discView.baseRPM = baseRPM
        discView.setRate(rate)

        guard heavy else { return }

        let omega = gyro.omega
        let rpm = omega * 60 / (2 * .pi)
        let bands = engine.getBands()
        discView.setBands(bands)
        hudView.setBands(bands)
        hudView.title = trackTitle
        hudView.setState(rate: rate, omega: omega, rpm: rpm, posMs: pos, durMs: dur,
                         base45: base45, normalMode: driveMode == .normal)

        let remain = max(0, dur - pos)
        remainLabel.text = "-" + fmt(remain)

        infoLabel1.text = String(format: "ω %+.3f rad/s   %+.2f RPM", omega, rpm)
        infoLabel2.text = String(format: "倍速 %+.2f×   %@ / %@", rate, fmt(pos), fmt(dur))
        infoLabel3.text = "模式 " + (driveMode == .normal ? "正常播放" : "陀螺仪模式") +
            (calibrating ? "（校准中）" : "")

        // 横屏看门狗：在横屏却没在收传感器时立刻补上
        let landscape = view.bounds.width > view.bounds.height
        if landscape && driveMode == .gyro && !gyro.registered {
            gyro.start()
        }

        hudView.setDebug(String(format: "wz%+.3f b%+.4f hz%.0f", omega, gyro.bias, gyro.hz), "")
        updateCueTitles()
    }

    private func fmt(_ ms: Double) -> String {
        let total = Int(max(0, ms) / 1000)
        return String(format: "%02d:%02d", total / 60, total % 60)
    }

    // MARK: - 播放 / 倍速

    private func applyRateFromGyro() {
        guard driveMode == .gyro, !scratching else { return }
        engine.setRate(Double(gyro.getRate()))
    }

    /// 左侧第三颗圆钮：正 / 反 = 音量反转（交换 TAP 的「开」「关」）
    @objc private func toggleVolumeInvert() {
        volInvert.toggle()
        normalBtn.caption = volInvert ? "反" : "正"
        applyVolume()
        setStatus(volInvert ? "已反转：TAP 点一下 = 关" : "已反转回：TAP 点一下 = 开")
    }

    @objc private func togglePlay() {
        guard trackURI != nil else {
            setStatus("先点歌名载入一首歌，再按播放")
            return
        }
        if driveMode == .normal {
            driveMode = .gyro
            engine.setRate(0)
            gyro.start()
            setStatus("已暂停 · 陀螺仪接管：转动手机继续播放")
        } else {
            driveMode = .normal
            gyro.stop()
            engine.setRate(1.0)
            setStatus("正常播放 1.0× · 陀螺仪已关闭（再按 = 暂停）")
        }
        updatePlayIcon()
        applySkin()
    }

    private func updatePlayIcon() {
        playBtn?.icon = driveMode == .normal ? .pause : .play
    }

    @objc private func rewindToStart() {
        engine.seekToMs(0)
        setStatus("已回到开头")
    }

    /// 右下角「盘」钮：进横屏「盘动」，并自动校准一次（和安卓一致）
    @objc private func enterLandscape() {
        calWhenSwitching = true
        driveMode = .gyro
        gyro.start()
        requestOrientation(.landscape)
        setStatus("盘动：进入横屏，转手机播放")
    }

    @objc private func onDiscTap() {
        if trackURI == nil {
            pickAudio()
        }
    }

    // MARK: - 手指搓盘

    @objc private func onDiscPan(_ g: UIPanGestureRecognizer) {
        let c = discView.lastCenter
        let r = discView.lastRadius
        guard r > 8 else { return }
        let p = g.location(in: discView)
        let ang = atan2(p.y - c.y, p.x - c.x)

        switch g.state {
        case .began:
            scratching = true
            scratchRate = 0
            scratchLastAngle = ang
            scratchLastTime = CACurrentMediaTime()
        case .changed:
            let now = CACurrentMediaTime()
            var d = ang - scratchLastAngle
            if d > .pi { d -= 2 * .pi }
            if d < -.pi { d += 2 * .pi }
            var dt = now - scratchLastTime
            if dt < 0.002 { dt = 0.002 }
            if dt > 0.2 { dt = 0.2 }
            // 基准转速换算成角度：33⅓ RPM = 200°/秒，45 RPM = 270°/秒
            let degPerSec = Double(d) * 180 / .pi / dt
            var rate = degPerSec / (baseRPM * 6.0) * scratchGain
            rate = max(-4.0, min(4.0, rate))
            // 与安卓一致：新旧角速度混合，手感才顺
            scratchRate = scratchRate * 0.45 + rate * 0.55
            engine.setRate(scratchRate)
            scratchLastAngle = ang
            scratchLastTime = now
        case .ended, .cancelled, .failed:
            scratching = false
            if driveMode == .gyro {
                engine.setRate(Double(gyro.getRate()))
            } else {
                engine.setRate(1.0)
            }
        default:
            break
        }
    }

    // MARK: - 音量

    /// 连点模式：点一下开、再点一下关；断触模式：按住通电、松手归零
    @objc private func onVolPress(_ g: UILongPressGestureRecognizer) {
        switch volumeMode {
        case .tap:
            if g.state == .began {
                litVolume.toggle()
                applyVolume()
            }
        case .hold:
            switch g.state {
            case .began:
                litVolume = true
                applyVolume()
            case .ended, .cancelled, .failed:
                litVolume = false
                applyVolume()
            default:
                break
            }
        }
    }

    private func videoModeIsTap() -> Bool { volumeMode == .tap }

    private func applyVolume() {
        volBtn.lit = litVolume
        let on = volInvert ? !litVolume : litVolume
        var level = on ? masterVolume : 0
        // 横屏固定 100%，忽略竖屏的音量控制
        if view.bounds.width > view.bounds.height {
            level = masterVolume
        }
        engine.setVolume(level)
        setStatus("实时描述 音量 \(on ? "开" : "关")")
    }

    // MARK: - 载入音频

    @objc private func pickAudio() {
        let types = ["public.audio", "public.mp3", "public.mpeg-4-audio"]
        let picker = UIDocumentPickerViewController(forOpeningContentTypes:
            types.compactMap { UTType($0) }, asCopy: true)
        picker.delegate = self
        picker.allowsMultipleSelection = false
        present(picker, animated: true)
    }

    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        guard let url = urls.first else { return }
        loadAudio(url)
    }

    private func loadAudio(_ url: URL) {
        let oldRate = driveMode == .normal ? 1.0 : Double(gyro.getRate())
        trackURI = url
        trackTitle = url.deletingPathExtension().lastPathComponent
        titleLabel.text = trackTitle
        discView.setLabel(trackTitle)
        discView.setLabelTextVisible(false)
        waveView.setBandPeaks(low: [], mid: [], high: [])
        engine.prepare(url: url)
        engine.setRate(oldRate)
        if DriveModeNeedsGyro() { gyro.start() }
        setStatus("正在载入：\(trackTitle)")
        startCalibrationIfNeeded()
    }

    private func DriveModeNeedsGyro() -> Bool { driveMode == .gyro }

    // MARK: - 校准

    private func startCalibrationIfNeeded() {
        guard driveMode == .gyro else { return }
        calibrating = true
        calFailCount = 0
        gyro.startCalibration()
        setStatus("正在校准零点，把手机平放在桌面上别动…")
    }

    @objc private func doCalibrate() {
        startCalibrationIfNeeded()
    }

    private func setStatus(_ s: String) {
        lastStatus = s
        statusLabel?.text = s
    }

    // MARK: - hotcue

    @objc private func onCueTouch(_ b: CueButton) {
        b.holdWorkItem?.cancel()
        b.holdFired = false
        let item = DispatchWorkItem { [weak self, weak b] in
            guard let self, let b else { return }
            b.holdFired = true
            self.hotcues[b.index] = nil
            self.updateCueTitles()
            self.setStatus("已取消 hotcue \(b.index + 1)")
        }
        b.holdWorkItem = item
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.5, execute: item)
    }

    @objc private func onCueUp(_ b: CueButton) {
        if b.holdFired {
            // 1.5 秒长按已经取消了记录，松手不要再记录一次
            b.holdFired = false
            b.holdWorkItem = nil
            return
        }
        if b.holdWorkItem?.isCancelled == false {
            b.holdWorkItem?.cancel()
            if let ms = hotcues[b.index] {
                engine.seekToMs(ms)
                setStatus("跳到 hotcue \(b.index + 1) · \(cueText(ms))")
            } else {
                hotcues[b.index] = engine.getPositionMs()
                setStatus("记录 hotcue \(b.index + 1) · \(cueText(engine.getPositionMs()))")
            }
            updateCueTitles()
        }
        b.holdWorkItem = nil
    }

    private func cueText(_ ms: Double) -> String {
        let m = Int(ms) / 60000
        let s = (Int(ms) % 60000) / 1000
        let r = Int(ms) % 1000
        return String(format: "%02d:%02d.%03d", m, s, r)
    }

    private func updateCueTitles() {
        for (i, b) in cueButtons.enumerated() {
            if let ms = hotcues[i] {
                b.subtitle = cueText(ms)
            } else {
                b.subtitle = "—"
            }
        }
    }

    // MARK: - 波形放大

    @objc private func zoomIn() {
        waveZoom = min(8, waveZoom * 2)
        waveView.setZoom(waveZoom)
    }

    @objc private func zoomOut() {
        waveZoom = max(1, waveZoom / 2)
        waveView.setZoom(waveZoom)
    }

    // MARK: - 横屏按钮

    /// 45 / 33 基准灯：当前生效的那颗高亮（和竖屏按钮同一套视觉）
    private func refreshCornerLamps() {
        styleCorner(btn45, on: base45)
        styleCorner(btn33, on: !base45)
    }

    private func styleCorner(_ b: UIButton?, on: Bool) {
        guard let b else { return }
        b.backgroundColor = on ? Ui.volOn.alpha(0.30) : UIColor(white: 1, alpha: 0.06)
        b.layer.borderWidth = on ? 2 : 1
        b.layer.borderColor = (on ? Ui.volOn : UIColor(white: 1, alpha: 0.12)).cgColor
        b.setTitleColor(on ? .white : UIColor(white: 0.9, alpha: 1), for: .normal)
        b.alpha = on ? 1.0 : 0.92
    }

    @objc private func tap45() {
        base45 = true
        gyro.baseRPM = 45.0
        discView.baseRPM = 45.0
        refreshCornerLamps()
        setStatus("基准 45 RPM")
    }

    @objc private func tap33() {
        base45 = false
        gyro.baseRPM = GyroDriver.targetRPM
        discView.baseRPM = GyroDriver.targetRPM
        refreshCornerLamps()
        setStatus("基准 33⅓ RPM")
    }

    // 45 / 33 双键长按 1.5 秒 → 自动 1.0× 播放
    @objc private func onCornerPress(_ g: UILongPressGestureRecognizer) {
        let is45 = (g.view === btn45)
        let now = CACurrentMediaTime()
        switch g.state {
        case .began:
            if is45 { press45Since = now - g.minimumPressDuration }
            else { press33Since = now - g.minimumPressDuration }
            startCornerTimer()
        case .ended, .cancelled, .failed:
            if is45 { press45Since = 0 } else { press33Since = 0 }
            bothCornerFired = false
            startCornerTimer()
        default:
            break
        }
    }

    /// 长按手势的 .changed 只在手指移动时才回调，所以用定时器每秒检查一次
    private func startCornerTimer() {
        cornerTimer?.invalidate()
        guard press45Since > 0 || press33Since > 0 else { return }
        cornerTimer = Timer.scheduledTimer(withTimeInterval: 0.1, repeats: true) { [weak self] _ in
            guard let self else { return }
            self.checkBothCorner()
            if self.press45Since == 0 && self.press33Since == 0 {
                self.cornerTimer?.invalidate()
                self.cornerTimer = nil
            }
        }
    }

    private func checkBothCorner() {
        guard press45Since > 0, press33Since > 0, !bothCornerFired else { return }
        let base = max(press45Since, press33Since)
        guard CACurrentMediaTime() - base >= 1.5 else { return }
        bothCornerFired = true
        guard trackURI != nil else {
            setStatus("先载入一首歌")
            return
        }
        // 再按一次同样的组合 = 暂停；再按又开
        if engine.getRate() != 0 {
            engine.setRate(0)
            setStatus("已暂停（再长按 45+33 继续）")
            return
        }
        driveMode = .normal
        gyro.stop()
        engine.setRate(1.0)
        setStatus("自动播放 1.0×（用来检查横屏可视化）")
    }

    @objc private func forcePortrait() {
        calWhenSwitching = true
        requestOrientation(.portrait)
        driveMode = .gyro
        gyro.start()
        setStatus("手动：回到竖屏")
    }

    private func registerOrientation() {
        NotificationCenter.default.addObserver(self, selector: #selector(onRotate),
                                               name: UIDevice.orientationDidChangeNotification, object: nil)
        UIDevice.current.beginGeneratingDeviceOrientationNotifications()
    }

    @objc private func onRotate() {
        guard viewIfLoaded != nil else { return }
        let landscape = view.bounds.width > view.bounds.height
        if landscape {
            // 切横屏无条件把陀螺仪接上
            driveMode = .gyro
            gyro.start()
            startCalibrationIfNeeded()
        }
        view.setNeedsLayout()
    }

    override var supportedInterfaceOrientations: UIInterfaceOrientationMask { .all }

    // MARK: - 皮肤 / 偏好

    private func applySkin() {
        let skin = Skin.of(skinIdx)
        view.backgroundColor = skin.bgBot
        portraitRoot.backgroundColor = .clear
        portraitRoot.layer.sublayers?.filter { $0.name == "bg" }.forEach { $0.removeFromSuperlayer() }
        let g = CAGradientLayer()
        g.name = "bg"
        g.frame = view.bounds
        g.colors = [skin.bgTop.cgColor, skin.bgBot.cgColor]
        g.locations = [0, 0.78]
        portraitRoot.layer.insertSublayer(g, at: 0)

        discView.setAccent(skin.accent, skin.accent2)
        discView.setNeedsDisplay()
        volBtn.accent = skin.accent
        playBtn.setNeedsDisplay()
    }

    private func loadPrefs() {
        let d = UserDefaults.standard
        vizStyle = d.integer(forKey: "vizStyle")
        skinIdx = d.integer(forKey: "skin")
        waveZoom = 1
        loadDiscList()
    }

    private func loadDiscList() {
        discList.removeAll()
        for i in 0..<9 {
            discList.append(DiscEntry(builtin: i, imagePath: nil, image: nil))
        }
        discSel = min(max(0, UserDefaults.standard.integer(forKey: "discSel")), discList.count - 1)
    }

    // MARK: - DVS 模式入口

    @objc private func openDvs() {
        // 同一台设备只能有一个 CMMotionManager 在跑陀螺仪：DVS 页要用自己的一份，
        // 所以先把主界面这份停掉，退出 DVS 再恢复（否则 DVS 收不到角速度，只能发 0）。
        gyro.stop()
        let vc = DvsViewController()
        vc.modalPresentationStyle = .fullScreen
        vc.onClose = { [weak self] in
            guard let self else { return }
            if DriveModeNeedsGyro() { self.gyro.start() }
        }
        present(vc, animated: true)
    }

    // MARK: - 设置入口

    @objc private func openSettings() {
        let vc = SettingsViewController()
        vc.skinIdx = skinIdx
        vc.vizStyle = vizStyle
        vc.holdMode = (volumeMode == .hold)
        vc.responseVal = responseTau
        vc.sensVal = max(0, min(1, (scratchGain - 0.2) / 1.8))
        vc.volumeVal = Double(masterVolume)
        vc.onClose = { [weak self] in self?.applySkin() }
        vc.onSkin = { [weak self] idx in
            guard let self else { return }
            self.skinIdx = idx
            UserDefaults.standard.set(idx, forKey: "skin")
            self.applySkin()
        }
        vc.onViz = { [weak self] idx in
            guard let self else { return }
            self.vizStyle = idx
            UserDefaults.standard.set(idx, forKey: "vizStyle")
            self.hudView.style = idx
        }
        vc.discForPicker = self.discSel
        vc.discCovers = self.customCovers
        vc.onCoversChanged = { [weak self] covers in
            self?.customCovers = covers
        }
        vc.onDisc = { [weak self] idx, image in
            guard let self else { return }
            if let image { self.customCovers = self.customCovers.isEmpty ? [image] : self.customCovers }
            self.discSel = idx
            UserDefaults.standard.set(idx, forKey: "discSel")
            if idx == DiscView.DISC_CUSTOM {
                if let image { self.discView.customArt = image }
                self.discView.setDiscStyle(DiscView.DISC_CUSTOM)
            } else {
                self.discView.setDiscStyle(idx)
            }
            self.setStatus("盘面已更换")
        }
        vc.onTuning = { [weak self] response, sens, vol in
            guard let self else { return }
            self.responseTau = response
            self.scratchGain = 0.2 + sens * 1.8
            self.masterVolume = Float(vol)
            self.gyro.smoothingAlpha = 0.18 - response * 0.12
            self.applyVolume()
        }
        vc.onVolumeMode = { [weak self] hold in
            self?.volumeMode = hold ? .hold : .tap
            self?.setStatus(hold ? "断触模式：按住开、松手关" : "连点模式：点一下开、再点一下关")
        }
        let nav = UINavigationController(rootViewController: vc)
        nav.modalPresentationStyle = .fullScreen
        present(nav, animated: true)
    }

    private func applyDisc(_ idx: Int) {
        discSel = idx
        UserDefaults.standard.set(idx, forKey: "discSel")
        discView.setDiscStyle(idx)
    }
}

// MARK: - 小控件

final class CueButton: UIControl {
    let index: Int
    let color: UIColor
    var subtitle: String = "—" { didSet { setNeedsDisplay() } }
    var holdWorkItem: DispatchWorkItem?
    /// 长按是否已触发（避免松手时又记录一次）
    var holdFired = false

    init(index: Int, color: UIColor) {
        self.index = index
        self.color = color
        super.init(frame: .zero)
        backgroundColor = .clear
    }

    required init?(coder: NSCoder) { fatalError() }

    override var isHighlighted: Bool { didSet { alpha = isHighlighted ? 0.8 : 1 } }

    override func draw(_ rect: CGRect) {
        guard let ctx = UIGraphicsGetCurrentContext() else { return }
        ctx.setFillColor(UIColor(rgb: 0xFF2B3140).alpha(0.55).cgColor)
        ctx.addPath(Ui.roundRect(bounds, radius: 10).cgPath)
        ctx.fillPath()
        ctx.setStrokeColor(color.cgColor)
        ctx.setLineWidth(1.6)
        ctx.addPath(Ui.roundRect(bounds.insetBy(dx: 0.8, dy: 0.8), radius: 10).cgPath)
        ctx.strokePath()

        let n = "\(index + 1)" as NSString
        let nAttrs: [NSAttributedString.Key: Any] = [
            .font: UIFont.systemFont(ofSize: 15, weight: .bold),
            .foregroundColor: UIColor(white: 0.92, alpha: 1)
        ]
        let ns = n.size(withAttributes: nAttrs)
        n.draw(at: CGPoint(x: bounds.midX - ns.width / 2, y: bounds.midY - ns.height / 2 - 4),
               withAttributes: nAttrs)

        let s = subtitle as NSString
        let sAttrs: [NSAttributedString.Key: Any] = [
            .font: UIFont.monospacedDigitSystemFont(ofSize: 7.5, weight: .regular),
            .foregroundColor: UIColor(white: 1, alpha: 0.5)
        ]
        let ss = s.size(withAttributes: sAttrs)
        s.draw(at: CGPoint(x: bounds.midX - ss.width / 2, y: bounds.midY + 8), withAttributes: sAttrs)
    }
}
