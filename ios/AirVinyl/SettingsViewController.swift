//
//  SettingsViewController.swift
//  AirVinyl
//
//  设置页：响应 / 灵敏度 / 主音量三条滑杆 + 音量模式 chips + 可视化 / 皮肤 / 更换唱片三个入口。
//  三个入口各自进独立选择页，都带实时预览。
//

import UIKit

final class SettingsViewController: UIViewController {

    var skinIdx = 0
    var vizStyle = 0
    var onClose: (() -> Void)?
    var onSkin: ((Int) -> Void)?
    var onViz: ((Int) -> Void)?
    var onDisc: ((Int, UIImage?) -> Void)?
    var onVolumeMode: ((Bool) -> Void)?
    var onTuning: ((Double, Double, Double) -> Void)?

    var responseVal: Double = 0.0
    var sensVal: Double = 0.55
    var volumeVal: Double = 1.0
    var holdMode = false
    /// 当前盘面与已添加的自定义封面
    var discForPicker = 0
    var discCovers: [UIImage] = []
    var onCoversChanged: (([UIImage]) -> Void)?

    private let scroll = UIScrollView()
    private let stack = UIStackView()

    override func viewDidLoad() {
        super.viewDidLoad()
        title = "设置"
        view.backgroundColor = UIColor(rgb: 0xFF16181D)
        overrideUserInterfaceStyle = .dark
        // 上滑时导航栏不能变成系统灰：改成不透明深色
        let ap = UINavigationBarAppearance()
        ap.configureWithOpaqueBackground()
        ap.backgroundColor = UIColor(rgb: 0xFF16181D)
        ap.shadowColor = .clear
        ap.titleTextAttributes = [.foregroundColor: UIColor.white]
        navigationController?.navigationBar.standardAppearance = ap
        navigationController?.navigationBar.scrollEdgeAppearance = ap
        navigationController?.navigationBar.compactAppearance = ap
        navigationController?.navigationBar.isTranslucent = false
        navigationController?.navigationBar.titleTextAttributes =
            [.foregroundColor: UIColor(white: 0.94, alpha: 1)]
        navigationController?.navigationBar.tintColor = Ui.volOn
        navigationItem.rightBarButtonItem = UIBarButtonItem(title: "完成", style: .done,
                                                           target: self, action: #selector(done))

        scroll.frame = view.bounds
        scroll.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(scroll)

        stack.axis = .vertical
        stack.spacing = 16
        stack.alignment = .fill
        scroll.addSubview(stack)
        stack.translatesAutoresizingMaskIntoConstraints = false
        NSLayoutConstraint.activate([
            stack.leadingAnchor.constraint(equalTo: scroll.frameLayoutGuide.leadingAnchor, constant: 16),
            stack.trailingAnchor.constraint(equalTo: scroll.frameLayoutGuide.trailingAnchor, constant: -16),
            stack.topAnchor.constraint(equalTo: scroll.contentLayoutGuide.topAnchor, constant: 18),
            stack.bottomAnchor.constraint(equalTo: scroll.contentLayoutGuide.bottomAnchor, constant: -30)
        ])

        buildRows()
    }

    private func buildRows() {
        stack.addArrangedSubview(sectionTitle("手感"))
        stack.addArrangedSubview(sliderRow("响应", value: responseVal, action: #selector(onResponse(_:)),
                                           hint: "越小越跟手"))
        stack.addArrangedSubview(sliderRow("灵敏度", value: sensVal, action: #selector(onSens(_:)),
                                           hint: "手指搓盘的放大倍数"))
        stack.addArrangedSubview(sliderRow("主音量", value: volumeVal, action: #selector(onVolume(_:)),
                                           hint: "软件输出音量"))

        stack.addArrangedSubview(sectionTitle("音量控制模式"))
        stack.addArrangedSubview(chipRow())
        let hint = UILabel()
        hint.text = "连点模式：点一下开、再点一下关。断触模式：按住开到 100%，松手回到 0%。"
        hint.numberOfLines = 0
        hint.font = UIFont.systemFont(ofSize: 11)
        hint.textColor = Ui.textDim
        stack.addArrangedSubview(hint)

        stack.addArrangedSubview(sectionTitle("外观"))
        stack.addArrangedSubview(navRow("可视化", subtitle: "9 种横屏动态波形") {
            let vc = VizPickerViewController()
            vc.current = self.vizStyle
            vc.onPick = { idx in self.onViz?(idx); self.vizStyle = idx }
            self.navigationController?.pushViewController(vc, animated: true)
        })
        stack.addArrangedSubview(navRow("皮肤", subtitle: Skin.NAMES[self.skinIdx]) {
            let vc = SkinPickerViewController()
            vc.current = self.skinIdx
            vc.onPick = { idx in self.onSkin?(idx); self.skinIdx = idx }
            self.navigationController?.pushViewController(vc, animated: true)
        })
        stack.addArrangedSubview(navRow("更换唱片", subtitle: "9 色盘面 + 自定义封面") {
            let vc = DiscPickerViewController()
            vc.current = self.discForPicker
            vc.customCovers = self.discCovers
            vc.onCoversChanged = { covers in
                self.discCovers = covers
                self.onCoversChanged?(covers)
            }
            vc.onPick = { idx, image in self.onDisc?(idx, image) }
            self.navigationController?.pushViewController(vc, animated: true)
        })

        let tip = UILabel()
        tip.text = "载入歌曲、连上蓝牙耳机、以及盘动与手动来回切换时，都会自动再校准一次零点。"
        tip.numberOfLines = 0
        tip.font = UIFont.systemFont(ofSize: 11)
        tip.textColor = Ui.textDim
        stack.addArrangedSubview(tip)
    }

    private func sectionTitle(_ s: String) -> UILabel {
        let l = UILabel()
        l.text = s
        l.font = UIFont.systemFont(ofSize: 12, weight: .semibold)
        l.textColor = UIColor(white: 1, alpha: 0.5)
        return l
    }

    private func sliderRow(_ name: String, value: Double, action: Selector, hint: String) -> UIView {
        let box = UIView()
        box.backgroundColor = Ui.bgCard
        box.layer.cornerRadius = 12
        let title = UILabel()
        title.text = name
        title.font = UIFont.systemFont(ofSize: 13, weight: .medium)
        title.textColor = Ui.text
        let sub = UILabel()
        sub.text = hint
        sub.font = UIFont.systemFont(ofSize: 10)
        sub.textColor = Ui.textDim
        let s = UISlider()
        s.minimumValue = 0
        s.maximumValue = 1
        s.value = Float(value)
        s.minimumTrackTintColor = Ui.volOn
        s.addTarget(self, action: action, for: .valueChanged)
        box.addSubview(title)
        box.addSubview(sub)
        box.addSubview(s)
        [title, sub, s].forEach { $0.translatesAutoresizingMaskIntoConstraints = false }
        NSLayoutConstraint.activate([
            title.leadingAnchor.constraint(equalTo: box.leadingAnchor, constant: 14),
            title.trailingAnchor.constraint(equalTo: box.trailingAnchor, constant: -14),
            title.topAnchor.constraint(equalTo: box.topAnchor, constant: 10),
            sub.leadingAnchor.constraint(equalTo: box.leadingAnchor, constant: 14),
            sub.trailingAnchor.constraint(equalTo: box.trailingAnchor, constant: -14),
            sub.topAnchor.constraint(equalTo: title.bottomAnchor, constant: 1),
            s.leadingAnchor.constraint(equalTo: box.leadingAnchor, constant: 10),
            s.trailingAnchor.constraint(equalTo: box.trailingAnchor, constant: -10),
            s.topAnchor.constraint(equalTo: sub.bottomAnchor, constant: 2),
            s.heightAnchor.constraint(equalToConstant: 28),
            s.bottomAnchor.constraint(equalTo: box.bottomAnchor, constant: -10)
        ])
        return box
    }

    private func chipRow() -> UIView {
        let row = UIStackView()
        row.axis = .horizontal
        row.spacing = 8
        row.distribution = .fillEqually
        let a = chip("连点模式", selected: !holdMode, tag: 0)
        let b = chip("断触模式", selected: holdMode, tag: 1)
        row.addArrangedSubview(a)
        row.addArrangedSubview(b)
        row.heightAnchor.constraint(equalToConstant: 40).isActive = true
        return row
    }

    private func chip(_ title: String, selected: Bool, tag: Int) -> UIButton {
        let b = UIButton(type: .custom)
        b.setTitle(title, for: .normal)
        b.titleLabel?.font = UIFont.systemFont(ofSize: 13, weight: .medium)
        b.setTitleColor(selected ? .white : Ui.text, for: .normal)
        b.backgroundColor = selected ? Ui.volOn.alpha(0.28) : Ui.bgCard
        b.layer.cornerRadius = 10
        b.layer.borderWidth = 1
        b.layer.borderColor = (selected ? Ui.volOn : Ui.stroke).cgColor
        b.tag = tag
        b.addTarget(self, action: #selector(onChip(_:)), for: .touchUpInside)
        return b
    }

    private func navRow(_ title: String, subtitle: String, tap: @escaping () -> Void) -> UIView {
        let btn = UIButton(type: .custom)
        btn.backgroundColor = Ui.bgCard
        btn.layer.cornerRadius = 12
        btn.heightAnchor.constraint(equalToConstant: 52).isActive = true
        let t = UILabel()
        t.text = title
        t.font = UIFont.systemFont(ofSize: 13, weight: .medium)
        t.textColor = Ui.text
        t.isUserInteractionEnabled = false
        let s = UILabel()
        s.text = subtitle
        s.font = UIFont.systemFont(ofSize: 11)
        s.textColor = Ui.textDim
        s.isUserInteractionEnabled = false
        let arrow = UILabel()
        arrow.text = "›"
        arrow.font = UIFont.systemFont(ofSize: 18)
        arrow.textColor = Ui.textDim
        arrow.isUserInteractionEnabled = false
        btn.addSubview(t)
        btn.addSubview(s)
        btn.addSubview(arrow)
        [t, s, arrow].forEach { $0.translatesAutoresizingMaskIntoConstraints = false }
        NSLayoutConstraint.activate([
            t.leadingAnchor.constraint(equalTo: btn.leadingAnchor, constant: 14),
            t.trailingAnchor.constraint(equalTo: arrow.leadingAnchor, constant: -6),
            t.topAnchor.constraint(equalTo: btn.topAnchor, constant: 8),
            s.leadingAnchor.constraint(equalTo: btn.leadingAnchor, constant: 14),
            s.trailingAnchor.constraint(equalTo: arrow.leadingAnchor, constant: -6),
            s.topAnchor.constraint(equalTo: t.bottomAnchor, constant: 1),
            arrow.trailingAnchor.constraint(equalTo: btn.trailingAnchor, constant: -14),
            arrow.centerYAnchor.constraint(equalTo: btn.centerYAnchor),
            arrow.widthAnchor.constraint(equalToConstant: 16)
        ])
        btn.addAction(UIAction { _ in tap() }, for: .touchUpInside)
        return btn
    }

    @objc private func onResponse(_ s: UISlider) {
        responseVal = Double(s.value)
        onTuning?(responseVal, sensVal, volumeVal)
    }

    @objc private func onSens(_ s: UISlider) {
        sensVal = Double(s.value)
        onTuning?(responseVal, sensVal, volumeVal)
    }

    @objc private func onVolume(_ s: UISlider) {
        volumeVal = Double(s.value)
        onTuning?(responseVal, sensVal, volumeVal)
    }

    @objc private func onChip(_ b: UIButton) {
        holdMode = b.tag == 1
        onVolumeMode?(holdMode)
        // 重建 chips 的选中态
        if let row = b.superview as? UIStackView {
            for case let c as UIButton in row.arrangedSubviews {
                let sel = c.tag == b.tag
                c.backgroundColor = sel ? Ui.volOn.alpha(0.28) : Ui.bgCard
                c.layer.borderColor = (sel ? Ui.volOn : Ui.stroke).cgColor
                c.setTitleColor(sel ? .white : Ui.text, for: .normal)
            }
        }
    }

    @objc private func done() {
        onClose?()
        dismiss(animated: true)
    }
}

// MARK: - 可视化选择（9 种实时预览）

final class VizPickerViewController: UIViewController {
    var current = 0
    var onPick: ((Int) -> Void)?

    override func viewDidLoad() {
        super.viewDidLoad()
        title = "可视化"
        view.backgroundColor = UIColor(rgb: 0xFF16181D)
        navigationController?.navigationBar.tintColor = Ui.volOn

        let scroll = UIScrollView()
        scroll.frame = view.bounds
        scroll.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(scroll)

        let grid = UIStackView()
        grid.axis = .vertical
        grid.spacing = 12
        scroll.addSubview(grid)
        grid.translatesAutoresizingMaskIntoConstraints = false
        NSLayoutConstraint.activate([
            grid.leadingAnchor.constraint(equalTo: scroll.frameLayoutGuide.leadingAnchor, constant: 16),
            grid.trailingAnchor.constraint(equalTo: scroll.frameLayoutGuide.trailingAnchor, constant: -16),
            grid.topAnchor.constraint(equalTo: scroll.contentLayoutGuide.topAnchor, constant: 16),
            grid.bottomAnchor.constraint(equalTo: scroll.contentLayoutGuide.bottomAnchor, constant: -24)
        ])

        for r in 0..<3 {
            let row = UIStackView()
            row.axis = .horizontal
            row.spacing = 12
            row.distribution = .fillEqually
            for c in 0..<3 {
                let idx = r * 3 + c
                let tile = VizTile(style: idx)
                tile.layer.cornerRadius = 12
                tile.layer.borderWidth = 1
                tile.layer.borderColor = (idx == current ? Ui.volOn : Ui.stroke).cgColor
                tile.heightAnchor.constraint(equalToConstant: 108).isActive = true
                tile.onTap = { [weak self] in
                    guard let self else { return }
                    self.current = idx
                    self.onPick?(idx)
                    self.reloadBorders()
                }
                // 预览图与名字同格：竖排「图 + 名」，之前把标签当整行塞进去，顺序全乱了
                let col = UIStackView(arrangedSubviews: [tile, label("\(idx + 1). \(LandscapeHUDView.STYLE_NAMES[idx])")])
                col.axis = .vertical
                col.spacing = 5
                col.alignment = .fill
                row.addArrangedSubview(col)
            }
            grid.addArrangedSubview(row)
        }
        reloadBorders()
    }

    private func label(_ s: String) -> UILabel {
        let l = UILabel()
        l.text = s
        l.font = UIFont.systemFont(ofSize: 10)
        l.textColor = Ui.textDim
        l.textAlignment = .center
        return l
    }

    private func reloadBorders() {
        func walk(_ v: UIView) {
            for sub in v.subviews {
                if let t = sub as? VizTile {
                    t.layer.borderColor = (t.style == current ? Ui.volOn : Ui.stroke).cgColor
                }
                walk(sub)
            }
        }
        walk(view)
    }
}

/// 预览小图：直接放一个真正的横屏 HUD 进去跑假频谱
/// （之前用 drawHierarchy 离屏截图，视图不在窗口里，画出来全黑）
final class VizTile: UIView {
    let style: Int
    var onTap: (() -> Void)?
    private var bands = [Float](repeating: 0, count: 24)
    private var link: CADisplayLink?
    private var t: CGFloat = 0
    private let hud = LandscapeHUDView()

    init(style: Int) {
        self.style = style
        super.init(frame: .zero)
        backgroundColor = UIColor(rgb: 0xFF0C0E13)
        isUserInteractionEnabled = true
        hud.previewOnly = true
        hud.isUserInteractionEnabled = false
        hud.style = style
        addSubview(hud)
        let l = CADisplayLink(target: self, selector: #selector(step))
        l.add(to: .main, forMode: .common)
        link = l
        addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(tap)))
    }

    required init?(coder: NSCoder) { fatalError() }
    deinit { link?.invalidate() }

    override func layoutSubviews() {
        super.layoutSubviews()
        hud.frame = bounds
    }

    @objc private func tap() { onTap?() }

    @objc private func step() {
        t += 0.05
        for i in 0..<24 {
            let v = 0.30 + 0.70 * abs(sin(t * 1.7 + Double(i) * 0.35))
            bands[i] = Float(v)
        }
        hud.setBands(bands)
    }
}

// MARK: - 皮肤选择

final class SkinPickerViewController: UIViewController {
    var current = 0
    var onPick: ((Int) -> Void)?

    override func viewDidLoad() {
        super.viewDidLoad()
        title = "皮肤"
        view.backgroundColor = UIColor(rgb: 0xFF16181D)
        navigationController?.navigationBar.tintColor = Ui.volOn

        let grid = UIStackView()
        grid.axis = .vertical
        grid.spacing = 12
        view.addSubview(grid)
        grid.translatesAutoresizingMaskIntoConstraints = false
        NSLayoutConstraint.activate([
            grid.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 16),
            grid.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -16),
            grid.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 16)
        ])

        for r in 0..<3 {
            let row = UIStackView()
            row.axis = .horizontal
            row.spacing = 12
            row.distribution = .fillEqually
            for c in 0..<3 {
                let idx = r * 3 + c
                let tile = SkinTile(index: idx)
                tile.heightAnchor.constraint(equalToConstant: 96).isActive = true
                tile.onTap = { [weak self] in
                    self?.current = idx
                    self?.onPick?(idx)
                    self?.reload()
                }
                row.addArrangedSubview(tile)
            }
            grid.addArrangedSubview(row)
        }
        reload()
    }

    private func reload() {
        func walk(_ v: UIView) {
            for sub in v.subviews {
                if let t = sub as? SkinTile {
                    t.selected = t.index == current
                    t.setNeedsDisplay()
                }
                walk(sub)
            }
        }
        walk(view)
    }
}

final class SkinTile: UIView {
    let index: Int
    var selected = false {
        didSet {
            layer.borderWidth = selected ? 2 : 0
            layer.borderColor = Ui.volOn.cgColor
            setNeedsDisplay()
        }
    }
    var onTap: (() -> Void)?

    init(index: Int) {
        self.index = index
        super.init(frame: .zero)
        isUserInteractionEnabled = true
        layer.cornerRadius = 12
        clipsToBounds = true
        addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(tap)))
    }

    required init?(coder: NSCoder) { fatalError() }
    @objc private func tap() { onTap?() }

    override func draw(_ rect: CGRect) {
        guard let ctx = UIGraphicsGetCurrentContext() else { return }
        let skin = Skin.of(index)
        if let g = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(),
                              colors: [skin.bgTop.cgColor, skin.bgBot.cgColor] as CFArray,
                              locations: [0, 1]) {
            ctx.drawLinearGradient(g, start: CGPoint(x: 0, y: 0),
                                   end: CGPoint(x: bounds.maxX, y: bounds.maxY), options: [])
        }
        // 两个强调色小圆点
        ctx.setFillColor(skin.accent.cgColor)
        ctx.fillEllipse(in: CGRect(x: 12, y: bounds.height - 34, width: 14, height: 14))
        ctx.setFillColor(skin.accent2.cgColor)
        ctx.fillEllipse(in: CGRect(x: 32, y: bounds.height - 34, width: 14, height: 14))

        let name = Skin.NAMES[index] as NSString
        name.draw(at: CGPoint(x: 12, y: 12), withAttributes: [
            .font: UIFont.systemFont(ofSize: 12, weight: .semibold),
            .foregroundColor: UIColor(white: 0.95, alpha: 0.94)
        ])

    }
}

// MARK: - 唱片选择

final class DiscPickerViewController: UIViewController, UIImagePickerControllerDelegate, UINavigationControllerDelegate {
    /// 当前选中的盘面（0..8 内置，9 = 自定义）
    var current = 0
    /// 已添加的自定义封面
    var customCovers: [UIImage] = []
    /// 当前选中的自定义封面下标（内置盘面时为 nil），用于区分多张自定义封面
    private var currentCover: Int?
    var onPick: ((Int, UIImage?) -> Void)?
    var onCoversChanged: (([UIImage]) -> Void)?

    private let grid = UIStackView()

    override func viewDidLoad() {
        super.viewDidLoad()
        title = "更换唱片"
        view.backgroundColor = UIColor(rgb: 0xFF16181D)
        navigationController?.navigationBar.tintColor = Ui.volOn

        let scroll = UIScrollView()
        scroll.frame = view.bounds
        scroll.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(scroll)
        grid.axis = .vertical
        grid.spacing = 12
        scroll.addSubview(grid)
        grid.translatesAutoresizingMaskIntoConstraints = false
        NSLayoutConstraint.activate([
            grid.leadingAnchor.constraint(equalTo: scroll.frameLayoutGuide.leadingAnchor, constant: 16),
            grid.trailingAnchor.constraint(equalTo: scroll.frameLayoutGuide.trailingAnchor, constant: -16),
            grid.topAnchor.constraint(equalTo: scroll.contentLayoutGuide.topAnchor, constant: 16),
            grid.bottomAnchor.constraint(equalTo: scroll.contentLayoutGuide.bottomAnchor, constant: -24)
        ])
        rebuild()
    }

    private func rebuild() {
        grid.arrangedSubviews.forEach { $0.removeFromSuperview() }

        // 内置 9 色 + 自定义封面 + 一个「添加封面」
        var items: [(style: Int, image: UIImage?, customIndex: Int)] = []
        for i in 0..<9 {
            items.append((i, nil, -1))
        }
        for (i, img) in customCovers.enumerated() {
            items.append((DiscView.DISC_CUSTOM, img, i))
        }

        let perRow = 3
        let rows = (items.count + 1 + perRow - 1) / perRow
        var k = 0
        for _ in 0..<rows {
            let row = UIStackView()
            row.axis = .horizontal
            row.spacing = 10
            row.distribution = .fillEqually
            for _ in 0..<perRow {
                if k < items.count {
                    let it = items[k]
                    let tile = DiscTile(style: it.style, image: it.image)
                    tile.heightAnchor.constraint(equalToConstant: 96).isActive = true
                    let style = it.style
                    let customIndex = it.customIndex
                    if customIndex >= 0 {
                        tile.selected = (current == DiscView.DISC_CUSTOM && currentCover == customIndex)
                    } else {
                        tile.selected = (style == current)
                    }
                    tile.onTap = { [weak self] in
                        guard let self else { return }
                        self.current = style
                        self.currentCover = (customIndex >= 0 ? customIndex : nil)
                        self.onPick?(style, it.image)
                        self.rebuild()
                    }
                    if customIndex >= 0 {
                        tile.onDelete = { [weak self] in
                            guard let self else { return }
                            self.deleteCustom(customIndex)
                        }
                    }
                    row.addArrangedSubview(tile)
                } else if k == items.count {
                    let add = UIButton(type: .custom)
                    add.setTitle("+ 添加封面", for: .normal)
                    add.setTitleColor(Ui.text, for: .normal)
                    add.titleLabel?.font = UIFont.systemFont(ofSize: 11)
                    add.backgroundColor = Ui.bgCard
                    add.layer.cornerRadius = 10
                    add.heightAnchor.constraint(equalToConstant: 96).isActive = true
                    add.addTarget(self, action: #selector(addCover), for: .touchUpInside)
                    row.addArrangedSubview(add)
                } else {
                    let pad = UIView()
                    pad.heightAnchor.constraint(equalToConstant: 96).isActive = true
                    row.addArrangedSubview(pad)
                }
                k += 1
            }
            grid.addArrangedSubview(row)
        }
    }

    @objc private func addCover() {
        let picker = UIImagePickerController()
        picker.sourceType = .photoLibrary
        picker.delegate = self
        present(picker, animated: true)
    }

    func imagePickerController(_ picker: UIImagePickerController,
                               didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]) {
        picker.dismiss(animated: true)
        guard let img = info[.originalImage] as? UIImage else { return }
        customCovers.append(img)
        onCoversChanged?(customCovers)
        current = DiscView.DISC_CUSTOM
        currentCover = customCovers.count - 1
        onPick?(DiscView.DISC_CUSTOM, img)
        rebuild()
    }

    private func deleteCustom(_ idx: Int) {
        guard idx >= 0, idx < customCovers.count else { return }
        customCovers.remove(at: idx)
        onCoversChanged?(customCovers)
        if let c = currentCover {
            if c == idx { currentCover = nil }
            else if c > idx { currentCover = c - 1 }
        }
        if customCovers.isEmpty, current == DiscView.DISC_CUSTOM {
            current = 0
            onPick?(0, nil)
        }
        rebuild()
    }
}

final class DiscTile: UIView {
    let style: Int
    let image: UIImage?
    var onTap: (() -> Void)?
    /// 只有自定义封面才有：长按出「减号」，点减号才删除
    var onDelete: (() -> Void)?
    var selected = false {
        didSet {
            layer.borderWidth = selected ? 2 : 0
            layer.borderColor = Ui.volOn.cgColor
        }
    }

    private let minus = UIButton(type: .custom)

    init(style: Int, image: UIImage?) {
        self.style = style
        self.image = image
        super.init(frame: .zero)
        isUserInteractionEnabled = true
        layer.cornerRadius = 10
        clipsToBounds = true
        addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(tap)))
        if onDelete != nil { }
        let lp = UILongPressGestureRecognizer(target: self, action: #selector(longPress(_:)))
        lp.minimumPressDuration = 0.9
        addGestureRecognizer(lp)

        minus.frame = CGRect(x: 0, y: 0, width: 22, height: 22)
        minus.setTitle("−", for: .normal)
        minus.setTitleColor(.white, for: .normal)
        minus.titleLabel?.font = UIFont.systemFont(ofSize: 15, weight: .bold)
        minus.backgroundColor = UIColor(rgb: 0xFFFF3B30)
        minus.layer.cornerRadius = 11
        minus.isHidden = true
        minus.addTarget(self, action: #selector(deleteTap), for: .touchUpInside)
        addSubview(minus)
    }

    required init?(coder: NSCoder) { fatalError() }

    override func layoutSubviews() {
        super.layoutSubviews()
        minus.frame = CGRect(x: bounds.width - 26, y: 4, width: 22, height: 22)
    }

    @objc private func tap() { onTap?() }

    @objc private func longPress(_ g: UILongPressGestureRecognizer) {
        guard g.state == .began, onDelete != nil else { return }
        minus.isHidden = false
    }

    @objc private func deleteTap() {
        minus.isHidden = true
        onDelete?()
    }

    override func draw(_ rect: CGRect) {
        guard let ctx = UIGraphicsGetCurrentContext() else { return }

        // 圆框只包住盘面，名字写在框下面
        let labelH: CGFloat = 14
        let boxW = bounds.width
        let boxH = max(20, bounds.height - labelH - 2)
        let box = CGRect(x: 0, y: 0, width: boxW, height: boxH)
        let path = UIBezierPath(roundedRect: box, cornerRadius: 10)
        ctx.setFillColor(UIColor(rgb: 0xFF0C0E13).cgColor)
        ctx.addPath(path.cgPath)
        ctx.fillPath()

        let r = min(boxW, boxH) * 0.42
        let c = CGPoint(x: box.midX, y: box.midY)
        if let image {
            ctx.saveGState()
            ctx.addEllipse(in: CGRect(x: c.x - r, y: c.y - r, width: r * 2, height: r * 2))
            ctx.clip()
            let side = min(image.size.width, image.size.height)
            let scale = (r * 2) / side
            let dw = image.size.width * scale, dh = image.size.height * scale
            image.draw(in: CGRect(x: c.x - dw / 2, y: c.y - dh / 2, width: dw, height: dh))
            ctx.restoreGState()
        } else {
            let tint = DiscView.DISC_TINTS[min(style, DiscView.DISC_TINTS.count - 1)]
            if let g = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(),
                                  colors: [UIColor(rgb: tint.0).cgColor,
                                           UIColor(rgb: tint.1).cgColor,
                                           UIColor(rgb: tint.2).cgColor] as CFArray,
                                  locations: [0, 0.58, 1]) {
                ctx.saveGState()
                ctx.addEllipse(in: CGRect(x: c.x - r, y: c.y - r, width: r * 2, height: r * 2))
                ctx.clip()
                ctx.drawRadialGradient(g, startCenter: CGPoint(x: c.x - r * 0.3, y: c.y - r * 0.3), startRadius: 0,
                                       endCenter: CGPoint(x: c.x - r * 0.3, y: c.y - r * 0.3),
                                       endRadius: r * 1.4, options: [.drawsAfterEndLocation])
                ctx.restoreGState()
            }
            let lr = r * 0.385
            ctx.setFillColor(UIColor(rgb: 0xFF0A0B0D).cgColor)
            ctx.fillEllipse(in: CGRect(x: c.x - lr, y: c.y - lr, width: lr * 2, height: lr * 2))
        }

        let nm = DiscView.DISC_NAMES[min(style, DiscView.DISC_NAMES.count - 1)] as NSString
        let attrs: [NSAttributedString.Key: Any] = [
            .font: UIFont.systemFont(ofSize: 10, weight: .medium),
            .foregroundColor: UIColor(white: 0.82, alpha: 0.9)
        ]
        let sz = nm.size(withAttributes: attrs)
        nm.draw(at: CGPoint(x: bounds.midX - sz.width / 2, y: box.maxY + 3), withAttributes: attrs)
    }
}
