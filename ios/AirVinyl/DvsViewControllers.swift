import UIKit

/// DVS 模式首页：三个宿主软件入口（目前只有 Mixxx 可用）。
final class DvsViewController: UIViewController {

    private let bg = UIColor(rgb: 0xFF14171D)
    private let card = UIColor(rgb: 0xFF1A1E26)
    private let accent = Ui.volOn

    /// 退出 DVS 时通知主界面恢复陀螺仪
    var onClose: (() -> Void)?

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = bg

        let head = UIStackView()
        head.axis = .horizontal
        head.alignment = .center
        head.spacing = 8

        let back = pill("‹ 返回")
        back.addTarget(self, action: #selector(close), for: .touchUpInside)
        back.translatesAutoresizingMaskIntoConstraints = false
        back.heightAnchor.constraint(equalToConstant: 32).isActive = true
        head.addArrangedSubview(back)

        let title = UILabel()
        title.text = "DVS 模式"
        title.textColor = Ui.text
        title.font = Ui.font(17, bold: true)
        title.textAlignment = .center
        head.addArrangedSubview(title)

        let spacer = UIView()
        spacer.translatesAutoresizingMaskIntoConstraints = false
        spacer.widthAnchor.constraint(equalToConstant: 62).isActive = true
        head.addArrangedSubview(spacer)

        let sub = UILabel()
        sub.text = "手机当实体转盘，把转速送到电脑上的 DJ 软件里搓盘。先选宿主软件："
        sub.textColor = Ui.textDim
        sub.font = Ui.font(12)
        sub.numberOfLines = 0

        let cardView = UIView()
        cardView.backgroundColor = card
        cardView.layer.cornerRadius = 18
        cardView.layer.borderWidth = 1
        cardView.layer.borderColor = UIColor(white: 1, alpha: 0.10).cgColor

        let cardStack = UIStackView(arrangedSubviews: [sub,
                                                       row("Mixxx", "可用", enabled: true, action: #selector(openMixxx)),
                                                       row("Traktor", "敬请期待", enabled: false, action: nil)])
        cardStack.axis = .vertical
        cardStack.spacing = 10
        cardStack.translatesAutoresizingMaskIntoConstraints = false
        cardView.addSubview(cardStack)
        NSLayoutConstraint.activate([
            cardStack.topAnchor.constraint(equalTo: cardView.topAnchor, constant: 16),
            cardStack.leadingAnchor.constraint(equalTo: cardView.leadingAnchor, constant: 16),
            cardStack.trailingAnchor.constraint(equalTo: cardView.trailingAnchor, constant: -16),
            cardStack.bottomAnchor.constraint(equalTo: cardView.bottomAnchor, constant: -16)
        ])

        let tip = UILabel()
        tip.text = "Mixxx 直连：手机把转速通过同一 Wi-Fi 发给电脑上的桥接程序；Traktor 时间码待做。"
        tip.textColor = UIColor(white: 1, alpha: 0.42)
        tip.font = Ui.font(11)
        tip.numberOfLines = 0

        let root = UIStackView(arrangedSubviews: [head, cardView, tip])
        root.axis = .vertical
        root.spacing = 16
        root.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(root)
        NSLayoutConstraint.activate([
            root.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 14),
            root.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 16),
            root.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -16)
        ])
    }

    private func pill(_ text: String) -> UIButton {
        let b = UIButton(type: .system)
        b.setTitle(text, for: .normal)
        b.setTitleColor(Ui.text, for: .normal)
        b.titleLabel?.font = Ui.font(12)
        b.backgroundColor = UIColor(white: 1, alpha: 0.08)
        b.layer.cornerRadius = 13
        b.contentEdgeInsets = UIEdgeInsets(top: 0, left: 12, bottom: 0, right: 12)
        return b
    }

    private func row(_ label: String, _ value: String, enabled: Bool, action: Selector?) -> UIView {
        let b = UIButton(type: .system)
        b.backgroundColor = UIColor(white: 1, alpha: enabled ? 0.08 : 0.04)
        b.layer.cornerRadius = 14
        b.heightAnchor.constraint(equalToConstant: 50).isActive = true
        if enabled, let action = action {
            b.addTarget(self, action: action, for: .touchUpInside)
        } else {
            b.isEnabled = false
        }

        let name = UILabel()
        name.text = label
        name.textColor = enabled ? Ui.text : Ui.textDim
        name.font = Ui.font(15, bold: true)

        let val = UILabel()
        val.text = value
        val.textColor = enabled ? accent : Ui.textDim
        val.font = Ui.font(12)

        let arrow = UILabel()
        arrow.text = enabled ? "›" : ""
        arrow.textColor = accent
        arrow.font = Ui.font(15, bold: true)

        let st = UIStackView(arrangedSubviews: [name, val, arrow])
        st.axis = .horizontal
        st.alignment = .center
        st.spacing = 8
        st.isUserInteractionEnabled = false
        st.translatesAutoresizingMaskIntoConstraints = false
        b.addSubview(st)
        NSLayoutConstraint.activate([
            st.leadingAnchor.constraint(equalTo: b.leadingAnchor, constant: 14),
            st.trailingAnchor.constraint(equalTo: b.trailingAnchor, constant: -14),
            st.centerYAnchor.constraint(equalTo: b.centerYAnchor)
        ])
        return b
    }

    @objc private func close() {
        onClose?()
        dismiss(animated: true)
    }

    @objc private func openMixxx() {
        let vc = DvsMixxxViewController(timecode: false)
        vc.modalPresentationStyle = .fullScreen
        present(vc, animated: true)
    }

    @objc private func openVdj() {
        let vc = DvsMixxxViewController(timecode: true)
        vc.modalPresentationStyle = .fullScreen
        present(vc, animated: true)
    }
}

/// Mixxx 控制页；timecode = true 时同一套 UI 供 VirtualDJ 时间码模式用（手机自己合成音频发给电脑）。
final class DvsMixxxViewController: UIViewController, UITextFieldDelegate {

    private let bg = UIColor(rgb: 0xFF14171D)
    private let accent = Ui.volOn
    private let sender = DvsSender()
    private let timecode: Bool

    init(timecode: Bool = false) {
        self.timecode = timecode
        super.init(nibName: nil, bundle: nil)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    private var ipField: UITextField!
    private var portField: UITextField!
    private var engageBtn: UIButton!
    private var statusLabel: UILabel!
    private var calibLabel: UILabel!
    private var sensValueLabel: UILabel!
    private var trimValueLabel: UILabel!
    private var rpmSlider: UISlider?
    private var sensSlider: UISlider?

    /// 30pt 小圆形「−」「+」，靠右放在滑杆下方；tag = ∓1 交给 nudge 处理
    private func makeRoundPair(minus: Selector, plus: Selector) -> UIStackView {
        let row = UIStackView()
        row.axis = .horizontal
        row.spacing = 6
        row.distribution = .fill
        row.alignment = .trailing
        let spacer = UIView()
        spacer.setContentHuggingPriority(.defaultLow, for: .horizontal)
        row.addArrangedSubview(spacer)
        for (title, tag, sel) in [("−", -1, minus), ("+", 1, plus)] {
            let b = UIButton(type: .system)
            b.setTitle(title, for: .normal)
            b.setTitleColor(Ui.text, for: .normal)
            b.titleLabel?.font = Ui.font(14, bold: true)
            b.backgroundColor = UIColor(white: 1, alpha: 0.08)
            b.layer.cornerRadius = 15
            b.layer.borderWidth = 1
            b.layer.borderColor = UIColor(white: 1, alpha: 0.1).cgColor
            b.widthAnchor.constraint(equalToConstant: 30).isActive = true
            b.heightAnchor.constraint(equalToConstant: 30).isActive = true
            b.tag = tag
            b.addTarget(self, action: sel, for: .touchUpInside)
            row.addArrangedSubview(b)
        }
        return row
    }
    private var errLabel: UILabel!
    private var probeLabel: UILabel!
    private var readoutLabel: UILabel!
    private var deckChips: [UIButton] = []
    private var tickTimer: Timer?

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = bg
        if timecode {
            // VirtualDJ 走 9100：手机合成 TCV1 音频包，电脑端 tc_audio_bridge.py 收
            let saved = UserDefaults.standard.integer(forKey: "vdjPort")
            sender.port = saved > 0 ? saved : 9100
            sender.audioMode = true
        }
        buildUi()
        sender.start()
        tickTimer = Timer.scheduledTimer(withTimeInterval: 0.3, repeats: true) { [weak self] _ in
            self?.refresh()
        }
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        tickTimer?.invalidate()
        tickTimer = nil
        sender.stop()
    }

    // MARK: - UI

    private func buildUi() {
        let scroll = UIScrollView()
        scroll.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(scroll)
        NSLayoutConstraint.activate([
            scroll.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor),
            scroll.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            scroll.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            scroll.bottomAnchor.constraint(equalTo: view.bottomAnchor)
        ])

        let head = UIStackView()
        head.axis = .horizontal
        head.alignment = .center
        head.spacing = 8

        let back = UIButton(type: .system)
        back.setTitle("‹ 返回", for: .normal)
        back.setTitleColor(Ui.text, for: .normal)
        back.titleLabel?.font = Ui.font(12)
        back.backgroundColor = UIColor(white: 1, alpha: 0.08)
        back.layer.cornerRadius = 13
        back.contentEdgeInsets = UIEdgeInsets(top: 0, left: 12, bottom: 0, right: 12)
        back.heightAnchor.constraint(equalToConstant: 32).isActive = true
        back.addTarget(self, action: #selector(close), for: .touchUpInside)
        head.addArrangedSubview(back)

        let title = UILabel()
        title.text = timecode ? "DVS · Virtual DJ" : "DVS · Mixxx"
        title.textColor = Ui.text
        title.font = Ui.font(17, bold: true)
        title.textAlignment = .center
        head.addArrangedSubview(title)

        let sp = UIView()
        sp.translatesAutoresizingMaskIntoConstraints = false
        sp.widthAnchor.constraint(equalToConstant: 62).isActive = true
        head.addArrangedSubview(sp)

        // 地址行
        ipField = field(placeholder: "电脑 IP", text: sender.host)
        ipField.keyboardType = .numbersAndPunctuation
        portField = field(placeholder: timecode ? "9100" : "9000", text: "\(sender.port)")
        portField.keyboardType = .numberPad
        portField.translatesAutoresizingMaskIntoConstraints = false
        portField.widthAnchor.constraint(equalToConstant: 68).isActive = true

        let connect = UIButton(type: .system)
        connect.setTitle("连接", for: .normal)
        connect.setTitleColor(Ui.text, for: .normal)
        connect.titleLabel?.font = Ui.font(13, bold: true)
        connect.backgroundColor = UIColor(rgb: 0xFFFFB05C).alpha(0.22)
        connect.layer.cornerRadius = 13
        connect.translatesAutoresizingMaskIntoConstraints = false
        connect.widthAnchor.constraint(equalToConstant: 58).isActive = true
        connect.heightAnchor.constraint(equalToConstant: 38).isActive = true
        connect.addTarget(self, action: #selector(doConnect), for: .touchUpInside)

        let addrRow = UIStackView(arrangedSubviews: [ipField, portField, connect])
        addrRow.axis = .horizontal
        addrRow.spacing = 6

        // 大块接管
        engageBtn = UIButton(type: .system)
        engageBtn.setTitle(timecode ? "正在发送时间码 · 点一下暂停" : "正在控制 · 点一下暂停", for: .normal)
        engageBtn.setTitleColor(Ui.text, for: .normal)
        engageBtn.titleLabel?.font = Ui.font(20, bold: true)
        engageBtn.backgroundColor = UIColor(rgb: 0xFFFFB05C).alpha(0.24)
        engageBtn.layer.cornerRadius = 16
        engageBtn.heightAnchor.constraint(equalToConstant: 84).isActive = true
        engageBtn.addTarget(self, action: #selector(toggleEngage), for: .touchUpInside)

        statusLabel = UILabel()
        statusLabel.textColor = Ui.textDim
        statusLabel.font = UIFont.monospacedDigitSystemFont(ofSize: 12, weight: .regular)
        statusLabel.numberOfLines = 2

        errLabel = UILabel()
        errLabel.textColor = UIColor(rgb: 0xFFFF6B6B)
        errLabel.font = Ui.font(11)
        errLabel.numberOfLines = 2
        errLabel.isHidden = true

        // 网络自检
        let probeBtn = UIButton(type: .system)
        probeBtn.setTitle("网络自检", for: .normal)
        probeBtn.setTitleColor(Ui.text, for: .normal)
        probeBtn.titleLabel?.font = Ui.font(12)
        probeBtn.backgroundColor = UIColor(white: 1, alpha: 0.08)
        probeBtn.layer.cornerRadius = 13
        probeBtn.contentEdgeInsets = UIEdgeInsets(top: 0, left: 12, bottom: 0, right: 12)
        probeBtn.heightAnchor.constraint(equalToConstant: 30).isActive = true
        probeBtn.addTarget(self, action: #selector(doProbe), for: .touchUpInside)

        probeLabel = UILabel()
        probeLabel.textColor = Ui.textDim
        probeLabel.font = UIFont.monospacedDigitSystemFont(ofSize: 11, weight: .regular)
        probeLabel.numberOfLines = 2

        let probeRow = UIStackView(arrangedSubviews: [probeBtn, probeLabel])
        probeRow.axis = .horizontal
        probeRow.alignment = .center
        probeRow.spacing = 10

        // 实时读数
        readoutLabel = UILabel()
        readoutLabel.textColor = Ui.text
        readoutLabel.font = UIFont.monospacedDigitSystemFont(ofSize: 13, weight: .regular)
        readoutLabel.numberOfLines = 4
        readoutLabel.text = "ωz %+8.3f rad/s\nRPM %+8.2f   微调后 %+8.2f\nDeck D1  已发送 0 包"
        let readoutBox = UIView()
        readoutBox.backgroundColor = UIColor(white: 1, alpha: 0.055)
        readoutBox.layer.cornerRadius = 14
        readoutLabel.translatesAutoresizingMaskIntoConstraints = false
        readoutBox.addSubview(readoutLabel)
        NSLayoutConstraint.activate([
            readoutLabel.topAnchor.constraint(equalTo: readoutBox.topAnchor, constant: 12),
            readoutLabel.leadingAnchor.constraint(equalTo: readoutBox.leadingAnchor, constant: 12),
            readoutLabel.trailingAnchor.constraint(equalTo: readoutBox.trailingAnchor, constant: -12),
            readoutLabel.bottomAnchor.constraint(equalTo: readoutBox.bottomAnchor, constant: -12)
        ])

        // 灵敏度：标题行 + 右侧实时数值
        let sensTitle = UILabel()
        sensTitle.text = "灵敏度（手转一圈对应的搓盘幅度）"
        sensTitle.textColor = Ui.textDim
        sensTitle.font = Ui.font(12)

        sensValueLabel = UILabel()
        sensValueLabel.text = String(format: "×%.2f", sender.sensitivity)
        sensValueLabel.textColor = accent
        sensValueLabel.font = Ui.font(12, bold: true)
        sensValueLabel.textAlignment = .right
        sensValueLabel.setContentHuggingPriority(.required, for: .horizontal)

        let sensHead = UIStackView(arrangedSubviews: [sensTitle, sensValueLabel])
        sensHead.axis = .horizontal
        sensHead.alignment = .center
        sensHead.spacing = 8

        let slider = UISlider()
        slider.minimumValue = 0.2
        slider.maximumValue = 3.0
        slider.value = Float(sender.sensitivity)
        slider.minimumTrackTintColor = accent
        slider.addTarget(self, action: #selector(sensChanged(_:)), for: .valueChanged)
        sensSlider = slider

        // 灵敏度 ±0.01 手动微调：滑杆右下方两枚小圆形
        let sensFineRow = makeRoundPair(
            minus: #selector(sensNudge(_:)), plus: #selector(sensNudge(_:)))

        // 转速微调：以 33.33 为基准，直接填标称转速（唱机 45 档就填 45）
        let trimTitle = UILabel()
        trimTitle.text = "转速微调（标称转速，45 档直接填 45）"
        trimTitle.textColor = Ui.textDim
        trimTitle.font = Ui.font(12)

        trimValueLabel = UILabel()
        trimValueLabel.text = String(format: "%.2f RPM (%@)", sender.targetRpm, DvsMixxxViewController.rpmDelta(sender.targetRpm))
        trimValueLabel.textColor = accent
        trimValueLabel.font = Ui.font(12, bold: true)
        trimValueLabel.textAlignment = .right
        trimValueLabel.setContentHuggingPriority(.required, for: .horizontal)

        let trimHead = UIStackView(arrangedSubviews: [trimTitle, trimValueLabel])
        trimHead.axis = .horizontal
        trimHead.alignment = .center
        trimHead.spacing = 8

        let trimSlider = UISlider()
        trimSlider.minimumValue = 10.0
        trimSlider.maximumValue = 50.0
        trimSlider.value = Float(sender.targetRpm)
        trimSlider.minimumTrackTintColor = accent
        trimSlider.addTarget(self, action: #selector(trimChanged(_:)), for: .valueChanged)
        rpmSlider = trimSlider

        // 一行靠右：33.33 45.00 − +（0.01 一步）
        let presetRow = UIStackView()
        presetRow.axis = .horizontal
        presetRow.spacing = 6
        presetRow.distribution = .fill
        presetRow.alignment = .center
        let presetLead = UIView()
        presetLead.setContentHuggingPriority(.defaultLow, for: .horizontal)
        presetLead.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        presetRow.addArrangedSubview(presetLead)
        for (title, tag) in [("33.33", 0), ("45.00", 1)] {
            let b = UIButton(type: .system)
            b.setTitle(title, for: .normal)
            b.setTitleColor(Ui.textDim, for: .normal)
            b.titleLabel?.font = Ui.font(11, bold: true)
            b.backgroundColor = UIColor(white: 1, alpha: 0.08)
            b.layer.cornerRadius = 9
            b.widthAnchor.constraint(equalToConstant: 62).isActive = true
            b.heightAnchor.constraint(equalToConstant: 26).isActive = true
            b.tag = tag
            b.addTarget(self, action: #selector(rpmPreset(_:)), for: .touchUpInside)
            presetRow.addArrangedSubview(b)
        }
        for (title, tag) in [("−", -1), ("+", 1)] {
            let b = UIButton(type: .system)
            b.setTitle(title, for: .normal)
            b.setTitleColor(Ui.text, for: .normal)
            b.titleLabel?.font = Ui.font(14, bold: true)
            b.backgroundColor = UIColor(white: 1, alpha: 0.08)
            b.layer.cornerRadius = 15
            b.layer.borderWidth = 1
            b.layer.borderColor = UIColor(white: 1, alpha: 0.1).cgColor
            b.widthAnchor.constraint(equalToConstant: 30).isActive = true
            b.heightAnchor.constraint(equalToConstant: 30).isActive = true
            b.tag = tag
            b.addTarget(self, action: #selector(rpmNudge(_:)), for: .touchUpInside)
            presetRow.addArrangedSubview(b)
        }

        // Deck
        let deckTitle = UILabel()
        deckTitle.text = "控制哪一台（D1 = A 盘，D2 = B 盘）"
        deckTitle.textColor = Ui.textDim
        deckTitle.font = Ui.font(12)

        let deckRow = UIStackView()
        deckRow.axis = .horizontal
        deckRow.spacing = 6
        deckRow.distribution = .fillEqually
        for i in 1...2 {
            let b = UIButton(type: .system)
            b.setTitle("D\(i)", for: .normal)
            b.setTitleColor(Ui.textDim, for: .normal)
            b.titleLabel?.font = Ui.font(13, bold: true)
            b.backgroundColor = UIColor(white: 1, alpha: 0.06)
            b.layer.cornerRadius = 14
            b.heightAnchor.constraint(equalToConstant: 40).isActive = true
            b.tag = i
            b.addTarget(self, action: #selector(tapDeck(_:)), for: .touchUpInside)
            deckChips.append(b)
            deckRow.addArrangedSubview(b)
        }
        deckTitle.isHidden = timecode
        deckRow.isHidden = timecode
        paintDecks()

        // 校准 / 播放暂停
        let calBtn = smallWide("校准零偏", action: #selector(doCalib))

        // 校准 / 播放 的可见反馈（点了到底有没有生效，一眼能看到）
        calibLabel = UILabel()
        calibLabel.textColor = Ui.textDim
        calibLabel.font = Ui.font(11)
        calibLabel.numberOfLines = 0

        let hint = UILabel()
        hint.text = timecode
            ? "电脑先运行 tc_audio_bridge.py（把收到的音频写进虚拟声卡），再开 VirtualDJ；手机和电脑连同一个 Wi-Fi。"
            : "电脑上先双击『启动桥接_管理员.bat』，再开 Mixxx；手机和电脑连同一个 Wi-Fi。"
        hint.textColor = UIColor(white: 1, alpha: 0.42)
        hint.font = Ui.font(11)
        hint.numberOfLines = 0

        let root = UIStackView(arrangedSubviews: [head, addrRow, engageBtn, statusLabel, errLabel,
                                                  probeRow, readoutBox,
                                                  sensHead, slider, sensFineRow,
                                                  trimHead, trimSlider, presetRow,
                                                  deckTitle, deckRow,
                                                  calBtn, calibLabel, hint])
        root.axis = .vertical
        root.spacing = 12
        root.setCustomSpacing(6, after: statusLabel)
        root.setCustomSpacing(6, after: sensHead)
        root.setCustomSpacing(6, after: slider)
        root.setCustomSpacing(6, after: trimHead)
        root.setCustomSpacing(6, after: trimSlider)
        root.translatesAutoresizingMaskIntoConstraints = false
        scroll.addSubview(root)
        NSLayoutConstraint.activate([
            root.topAnchor.constraint(equalTo: scroll.topAnchor, constant: 14),
            root.leadingAnchor.constraint(equalTo: scroll.leadingAnchor, constant: 16),
            root.trailingAnchor.constraint(equalTo: scroll.trailingAnchor, constant: -16),
            root.bottomAnchor.constraint(equalTo: scroll.bottomAnchor, constant: -20),
            root.widthAnchor.constraint(equalTo: scroll.widthAnchor, constant: -32)
        ])
    }

    private func field(placeholder: String, text: String) -> UITextField {
        let f = UITextField()
        f.placeholder = placeholder
        f.text = text
        f.textColor = Ui.text
        f.font = Ui.font(13)
        f.backgroundColor = UIColor(white: 1, alpha: 0.07)
        f.layer.cornerRadius = 13
        f.autocorrectionType = .no
        f.autocapitalizationType = .none
        f.delegate = self
        f.heightAnchor.constraint(equalToConstant: 38).isActive = true
        // 左侧留白
        let pad = UIView(frame: CGRect(x: 0, y: 0, width: 10, height: 34))
        f.leftView = pad
        f.leftViewMode = .always
        return f
    }

    private func smallWide(_ title: String, action: Selector) -> UIButton {
        let b = UIButton(type: .system)
        b.setTitle(title, for: .normal)
        b.setTitleColor(Ui.text, for: .normal)
        b.titleLabel?.font = Ui.font(13)
        b.backgroundColor = UIColor(white: 1, alpha: 0.08)
        b.layer.cornerRadius = 14
        b.heightAnchor.constraint(equalToConstant: 42).isActive = true
        b.addTarget(self, action: action, for: .touchUpInside)
        return b
    }

    // MARK: - 交互

    @objc private func close() {
        tickTimer?.invalidate()
        tickTimer = nil
        sender.stop()
        dismiss(animated: true)
        // 关掉 Mixxx 页只是回列表，陀螺仪仍归 DVS 列表页管；列表页关闭时统一恢复
    }

    @objc private func doConnect() {
        view.endEditing(true)
        sender.host = ipField.text?.trimmingCharacters(in: .whitespaces) ?? ""
        sender.port = Int(portField.text ?? "") ?? (timecode ? 9100 : 9000)
        if timecode { UserDefaults.standard.set(sender.port, forKey: "vdjPort") }
        sender.reconnect()
        refresh()
    }

    @objc private func toggleEngage() {
        sender.engaged.toggle()
        let on = sender.engaged
        engageBtn.setTitle(timecode
                          ? (on ? "正在发送时间码 · 点一下暂停" : "已暂停 · 点一下接管")
                          : (on ? "正在控制 · 点一下暂停" : "已暂停 · 点一下接管"),
                          for: .normal)
        engageBtn.backgroundColor = UIColor(rgb: 0xFFFFB05C).alpha(on ? 0.24 : 0.10)
    }

    @objc private func doProbe() {
        probeLabel.text = "检测中…"
        probeLabel.textColor = Ui.textDim
        sender.host = ipField.text?.trimmingCharacters(in: .whitespaces) ?? sender.host
        sender.tcpProbe { [weak self] text in
            DispatchQueue.main.async {
                self?.probeLabel.text = text
                let good = text.contains("可达") || text.contains("在线")
                self?.probeLabel.textColor = good ? self?.accent : UIColor(rgb: 0xFFFF6B6B)
            }
        }
    }

    private func setSens(_ v: Double) {
        let t = (min(3.0, max(0.2, v)) * 100).rounded() / 100
        sender.sensitivity = t
        sensSlider?.value = Float(t)
        sensValueLabel.text = String(format: "×%.2f", t)
    }

    @objc private func sensNudge(_ b: UIButton) {
        setSens(sender.sensitivity + Double(b.tag) / 100)
    }

    @objc private func sensChanged(_ s: UISlider) {
        sender.sensitivity = Double(s.value)
        sensValueLabel.text = String(format: "×%.2f", sender.sensitivity)
    }

    /// 相对 33.33 的偏移文本，例如 “+11.67”，33.33 时显示 “+0.00”
    private static func rpmDelta(_ r: Double) -> String {
        var d = (r - 33.33) * 100
        d.round()
        d /= 100
        if d == 0 { d = 0 }
        return String(format: "%+.2f", d)
    }

    /// 吸附 + 精确落值：滑杆一像素≈0.1 RPM，靠按钮落 33.33 / 45.00 和 0.01
    private func snapRpm(_ r: Double) -> Double {
        if abs(r - 33.33) <= 0.15 { return 33.33 }
        if abs(r - 45.0) <= 0.15 { return 45.0 }
        return (r / 0.1).rounded() * 0.1
    }

    private func setRpm(_ r: Double) {
        let t = (min(50.0, max(10.0, r)) * 100).rounded() / 100
        sender.targetRpm = t
        rpmSlider?.value = Float(t)
        trimValueLabel.text = String(format: "%.2f RPM (%@)", t, DvsMixxxViewController.rpmDelta(t))
    }

    @objc private func rpmPreset(_ b: UIButton) {
        setRpm(b.tag == 1 ? 45.00 : 33.33)
    }

    @objc private func rpmNudge(_ b: UIButton) {
        setRpm(sender.targetRpm + Double(b.tag) / 100)
    }

    @objc private func trimChanged(_ s: UISlider) {
        // 每档 0.01 RPM，33.33 / 45.00 都拉得到
        let t = snapRpm(Double(s.value))
        sender.targetRpm = min(50.0, max(10.0, t))
        s.value = Float(sender.targetRpm)   // 咬住吸附后的值
        trimValueLabel.text = String(format: "%.2f RPM (%@)", sender.targetRpm, DvsMixxxViewController.rpmDelta(sender.targetRpm))
    }

    @objc private func tapDeck(_ b: UIButton) {
        sender.deck = b.tag
        paintDecks()
    }

    @objc private func doCalib() {
        sender.calibrate()
        calibLabel.textColor = accent
        calibLabel.text = "校准中… 请把手机平放静止 1.6 秒（别晃）"
    }

    private func paintDecks() {
        for b in deckChips {
            let on = b.tag == sender.deck
            b.backgroundColor = on ? UIColor(rgb: 0xFFFFB05C).alpha(0.22) : UIColor(white: 1, alpha: 0.06)
            b.setTitleColor(on ? accent : Ui.textDim, for: .normal)
        }
    }

    private func refresh() {
        if sender.connected {
            statusLabel.text = "已连接 \(sender.host):\(sender.port)  ·  \(sender.packets) 包\n\(sender.localNetText)"
        } else {
            statusLabel.text = "未连接" + (sender.connectErr.isEmpty ? "" : "  ·  \(sender.connectErr)")
        }
        readoutLabel.text = String(format: "ωz %+8.3f rad/s\n实测 RPM %+8.2f   按 %.2f(%@) 折算 %+8.2f\n%@  已发送 %d 包",
                                   sender.omegaZ, sender.rpm, sender.targetRpm,
                                   DvsMixxxViewController.rpmDelta(sender.targetRpm), sender.rpmTrimmed,
                                   timecode ? String(format: "时间码 48kHz 正交载波 倍率 %+.3f", sender.tcRatio)
                                            : String(format: "Deck D%d", sender.deck),
                                   sender.packets)
        if sender.sendErr.isEmpty {
            errLabel.isHidden = true
        } else {
            errLabel.text = "\(sender.sendErr)（失败 \(sender.sendFails) 次）"
            errLabel.isHidden = false
        }
        let calibText = sender.calibText
        calibLabel.text = calibText
        if calibText.hasPrefix("校准中") {
            calibLabel.textColor = accent
        } else if calibText.hasPrefix("已校准") {
            calibLabel.textColor = UIColor(rgb: 0x7CFFB2)
        } else {
            calibLabel.textColor = Ui.textDim
        }
        if engageBtn.title(for: .normal) == nil {
            engageBtn.setTitle(sender.engaged ? "正在控制 · 点一下暂停" : "已暂停 · 点一下接管",
                               for: .normal)
        }
    }

    // MARK: - UITextFieldDelegate

    func textFieldShouldReturn(_ textField: UITextField) -> Bool {
        textField.resignFirstResponder()
        return true
    }
}
