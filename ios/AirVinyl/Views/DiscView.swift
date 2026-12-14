//
//  DiscView.swift
//  AirVinyl
//
//  唱机盘面：Serato 控制黑胶那一套——纯色盘面 + 细纹 + 强反光 + 中央黑标签，
//  盘面本身按倍速真转（倒放就是反转）。第 10 种「自定义」用本机图片当盘面。
//

import UIKit

final class DiscView: UIView {

    static let DISC_CUSTOM = 9
    static let DISC_COUNT = 10
    static let DISC_NAMES = ["黑胶黑", "纯白", "柠檬黄", "樱粉", "正红", "紫罗兰", "薄荷绿", "荧光绿", "宝蓝", "自定义"]

    /// 外圈亮 / 主色 / 暗角
    static let DISC_TINTS: [(UInt32, UInt32, UInt32)] = [
        (0xFF3A3F46, 0xFF16181C, 0xFF0A0B0D),
        (0xFFFFFDF6, 0xFFEDEAE0, 0xFFC9C4B6),
        (0xFFFFE95C, 0xFFF7D81E, 0xFFB59A05),
        (0xFFFF7DB6, 0xFFF34B8C, 0xFFB22A61),
        (0xFFFF4D4D, 0xFFE01B24, 0xFF9C0A12),
        (0xFF9A8BF0, 0xFF6B5AD1, 0xFF3D2F91),
        (0xFFD6F6E6, 0xFFB9ECD8, 0xFF6DB39A),
        (0xFF3FE07A, 0xFF14A64B, 0xFF086B2E),
        (0xFF4E9BFF, 0xFF1668D8, 0xFF0A3E86)
    ]

    var discStyle: Int = 0 { didSet { refreshBody() } }
    private var accentA = UIColor(rgb: 0xFFFFB05C)
    private var accentB = UIColor(rgb: 0xFFFF5A4E)

    var customArt: UIImage? { didSet { refreshBody() } }
    var artImage: UIImage? { didSet { refreshBody() } }

    var rate: Double = 0
    /// 基准转速（33⅓ 或 45），rate = 1.0 时盘面按它转
    var baseRPM: Double = 33.3333
    var progress: Double = 0
    var bands = [Float](repeating: 0, count: 24)
    var spectrumEnabled = false
    var label: String = "未载入唱片"
    var baseCaption: String = "33⅓ RPM"
    var labelTextVisible = true

    private var discAngle: CGFloat = 0
    private var lastTimestamp: CFTimeInterval = 0
    private var displayLink: CADisplayLink?
    /// 盘体静态部分画一次缓存成图片，每帧只做旋转贴图 —— 之前每帧整盘重画（渐变+泼墨+30 圈细纹+反光）会掉帧
    private var bodyCache: UIImage?
    private var cacheKey = ""
    private var lastRingProgress: CGFloat = -1
    /// 进度环用 shape 图层，不再每帧重画 160 段发光弧
    private let ringGlow = CAShapeLayer()
    private let ringMain = CAShapeLayer()

    private(set) var lastCenter: CGPoint = .zero
    private(set) var lastRadius: CGFloat = 0

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .clear
        isOpaque = false

        for ring in [ringGlow, ringMain] {
            ring.fillColor = nil
            ring.lineCap = .butt
            ring.strokeEnd = 0
            layer.addSublayer(ring)
        }
        ringGlow.lineWidth = 6
        ringGlow.opacity = 0.5
        ringGlow.shadowOffset = .zero
        ringGlow.shadowRadius = 8
        ringGlow.shadowOpacity = 0.55
        ringMain.lineWidth = 2.2

        let link = CADisplayLink(target: self, selector: #selector(tick))
        link.add(to: .main, forMode: .common)
        displayLink = link
    }

    required init?(coder: NSCoder) { fatalError() }

    deinit { displayLink?.invalidate() }

    @objc private func tick() {
        let now = CACurrentMediaTime()
        var dt = lastTimestamp == 0 ? 0 : CGFloat(now - lastTimestamp)
        if dt > 0.08 { dt = 0.08 }
        lastTimestamp = now
        if rate != 0 {
            // 33.3333 RPM = 200 度/秒；45 RPM = 270 度/秒
            discAngle += CGFloat(rate) * CGFloat(baseRPM * 6.0) * dt
            while discAngle >= 360 { discAngle -= 360 }
            while discAngle <= -360 { discAngle += 360 }
            setNeedsDisplay()
        }
        updateRing()
    }

    func setRate(_ r: Double) { rate = r }
    func setProgress(_ p: Double) { progress = max(0, min(1, p)); updateRing() }
    func setBands(_ b: [Float]) {
        guard b.count > 0 else { return }
        bands = b
        if spectrumEnabled { refreshBody() }
    }
    func setLabelTextVisible(_ v: Bool) { labelTextVisible = v; refreshBody() }

    func setAccent(_ a: UIColor, _ b: UIColor) {
        accentA = a
        accentB = b
        ringMain.strokeColor = a.cgColor
        ringGlow.strokeColor = a.cgColor
        ringGlow.shadowColor = a.cgColor
        refreshBody()
    }

    func setLabel(_ s: String) { label = s.isEmpty ? "未载入唱片" : s; refreshBody() }

    func setBaseCaption(_ s: String) { baseCaption = s.isEmpty ? "33⅓ RPM" : s; refreshBody() }

    private var tint: (UInt32, UInt32, UInt32) {
        DiscView.DISC_TINTS[min(discStyle, DiscView.DISC_TINTS.count - 1)]
    }

    private var isLightDisc: Bool {
        let base = tint.1
        let r = (base >> 16) & 0xFF
        let g = (base >> 8) & 0xFF
        let b = base & 0xFF
        return (Int(r) * 299 + Int(g) * 587 + Int(b) * 114) / 1000 > 150
    }

    override func draw(_ rect: CGRect) {
        guard let ctx = UIGraphicsGetCurrentContext() else { return }
        let w = bounds.width, h = bounds.height
        guard w > 0, h > 0 else { return }
        let cx = w / 2
        let size = min(w, h)
        let cy = size / 2 + 18
        let R = size * 0.5 * 0.97
        guard R > 12 else { return }
        lastCenter = CGPoint(x: cx, y: cy)
        lastRadius = R

        let body = bodyImage()
        ctx.saveGState()
        ctx.translateBy(x: cx, y: cy)
        ctx.rotate(by: discAngle * .pi / 180)
        ctx.translateBy(x: -cx, y: -cy)
        body.draw(in: CGRect(x: 0, y: 0, width: w, height: h))
        ctx.restoreGState()
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        rebuildGeometry()
    }

    /// 尺寸 / 盘面变化时重建图层的几何与缓存
    private func rebuildGeometry() {
        let w = bounds.width, h = bounds.height
        guard w > 0, h > 0 else { return }
        let size = min(w, h)
        let cx = w / 2
        let cy = size / 2 + 18
        let R = size * 0.5 * 0.97
        guard R > 12 else { return }
        lastCenter = CGPoint(x: cx, y: cy)
        lastRadius = R

        CATransaction.begin()
        CATransaction.setDisableActions(true)
        let rr = R * 0.960
        let path = UIBezierPath(arcCenter: CGPoint(x: cx, y: cy), radius: rr,
                                startAngle: -.pi / 2, endAngle: 1.5 * .pi, clockwise: true).cgPath
        for ring in [ringGlow, ringMain] {
            ring.frame = bounds
            ring.path = path
        }
        CATransaction.commit()
        updateRing()
    }

    private func refreshBody() {
        setNeedsDisplay()
    }

    private func updateRing() {
        let p = CGFloat(max(0, min(1, progress)))
        guard p != lastRingProgress || ringMain.strokeEnd != p else { return }
        lastRingProgress = p
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        ringMain.strokeEnd = p
        ringGlow.strokeEnd = p
        ringMain.isHidden = p < 0.001
        ringGlow.isHidden = p < 0.001
        CATransaction.commit()
    }

    private func bodyImage() -> UIImage {
        let key = "\(Int(bounds.width.rounded()))x\(Int(bounds.height.rounded()))|\(discStyle)|\(accentA.description)|\(accentB.description)|\(customArt != nil)|\(artImage != nil)|\(labelTextVisible)|\(label)|\(baseCaption)"
        if let c = bodyCache, key == cacheKey { return c }
        let fmt = UIGraphicsImageRendererFormat.default()
        fmt.opaque = false
        fmt.scale = UIScreen.main.scale
        let renderer = UIGraphicsImageRenderer(size: bounds.size, format: fmt)
        let img = renderer.image { rctx in
            if let c = UIGraphicsGetCurrentContext() { drawBody(c) }
        }
        bodyCache = img
        cacheKey = key
        return img
    }

    private func drawBody(_ ctx: CGContext) {
        let w = bounds.width, h = bounds.height
        guard w > 0, h > 0 else { return }
        let cx = w / 2
        let size = min(w, h)
        let cy = size / 2 + 18
        let unit = min(w, h) * 0.5
        let R = unit * 0.97
        guard R > 12 else { return }

        // 盘后的光晕（跟皮肤走）
        if let glow = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(),
                                 colors: [accentA.alpha(0.13).cgColor, accentA.alpha(0).cgColor] as CFArray,
                                 locations: [0, 1]) {
            ctx.drawRadialGradient(glow, startCenter: CGPoint(x: cx, y: cy), startRadius: 0,
                                   endCenter: CGPoint(x: cx, y: cy), endRadius: R * 1.5, options: [])
        }

        // 细金属边
        ctx.setLineWidth(2.4)
        ctx.setStrokeColor(UIColor(rgb: 0xFF8A909B).cgColor)
        ctx.addEllipse(in: CGRect(x: cx - R * 1.012, y: cy - R * 1.012,
                                  width: R * 2.024, height: R * 2.024))
        ctx.strokePath()
        ctx.setLineWidth(1)
        ctx.setStrokeColor(UIColor(white: 1, alpha: 0.33).cgColor)
        ctx.addEllipse(in: CGRect(x: cx - R * 1.022, y: cy - R * 1.022,
                                  width: R * 2.044, height: R * 2.044))
        ctx.strokePath()

        // 唱片本体
        if discStyle == DiscView.DISC_CUSTOM, let art = customArt {
            drawCustomDisc(ctx, cx: cx, cy: cy, R: R, image: art)
        } else {
            let colors = [UIColor(rgb: tint.0).cgColor, UIColor(rgb: tint.1).cgColor,
                          UIColor(rgb: tint.2).cgColor] as CFArray
            if let g = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(), colors: colors,
                                  locations: [0, 0.58, 1]) {
                ctx.saveGState()
                ctx.addEllipse(in: CGRect(x: cx - R, y: cy - R, width: R * 2, height: R * 2))
                ctx.clip()
                ctx.drawRadialGradient(g,
                                       startCenter: CGPoint(x: cx - R * 0.26, y: cy - R * 0.30), startRadius: 0,
                                       endCenter: CGPoint(x: cx - R * 0.26, y: cy - R * 0.30), endRadius: R * 1.45,
                                       options: [.drawsAfterEndLocation])
                ctx.restoreGState()
            }
        }

        let artR = (artImage != nil ? R * 0.215 : R * 0.195)

        // 跟着转的泼墨纹：纯色盘面靠它才看得出在转
        drawSplatter(ctx, cx: cx, cy: cy, R: R, artR: artR)

        // 细纹路
        let grooveColor = isLightDisc ? UIColor(white: 0, alpha: 0.08) : UIColor(white: 1, alpha: 0.07)
        ctx.setStrokeColor(grooveColor.cgColor)
        ctx.setLineWidth(0.6)
        var rr = artR + R * 0.035
        while rr < R * 0.845 {
            ctx.addEllipse(in: CGRect(x: cx - rr, y: cy - rr, width: rr * 2, height: rr * 2))
            rr += R * 0.014
        }
        ctx.strokePath()
        ctx.setStrokeColor((isLightDisc ? UIColor(white: 0, alpha: 0.13) : UIColor(white: 1, alpha: 0.15)).cgColor)
        ctx.addEllipse(in: CGRect(x: cx - R * 0.985, y: cy - R * 0.985,
                                  width: R * 1.97, height: R * 1.97))
        ctx.strokePath()

        // 反光
        drawGloss(ctx, cx: cx, cy: cy, R: R)

        // 放射频谱（竖屏默认关）
        if spectrumEnabled { drawSpectrum(ctx, cx: cx, cy: cy, R: R) }

        // 中心：封面 or 黑标签
        if let art = artImage {
            drawArt(ctx, cx: cx, cy: cy, artR: artR, image: art)
        } else {
            drawLabel(ctx, cx: cx, cy: cy, artR: artR)
        }

        // 轴孔（深色圆点，不是白点）
        let knobR = max(artR * 0.070, 2.6)
        ctx.setFillColor(UIColor(rgb: 0xFF05060A).cgColor)
        ctx.fillEllipse(in: CGRect(x: cx - knobR, y: cy - knobR, width: knobR * 2, height: knobR * 2))
        ctx.setStrokeColor(UIColor(white: 1, alpha: 0.2).cgColor)
        ctx.setLineWidth(1.1)
        ctx.strokeEllipse(in: CGRect(x: cx - knobR, y: cy - knobR, width: knobR * 2, height: knobR * 2))
    }

    // MARK: - 泼墨

    private func drawSplatter(_ ctx: CGContext, cx: CGFloat, cy: CGFloat, R: CGFloat, artR: CGFloat) {
        ctx.saveGState()
        ctx.translateBy(x: cx, y: cy)
        ctx.rotate(by: discAngle * .pi / 180)
        ctx.translateBy(x: -cx, y: -cy)

        var color = isLightDisc ? UIColor(white: 0, alpha: 0.08) : UIColor(white: 1, alpha: 0.07)
        if discStyle == 0 { color = UIColor(white: 1, alpha: 0.06) }
        ctx.setStrokeColor(color.cgColor)

        let streaks = 18
        for i in 0..<streaks {
            let ang = (CGFloat(i) * 360 / CGFloat(streaks)) + (i % 2 == 0 ? 4 : -3)
            let rad = ang * .pi / 180
            let cosA = cos(rad), sinA = sin(rad)
            let r0 = artR + R * 0.06
            let r1 = R * (0.72 + 0.18 * CGFloat((i * 7) % 5) / 5)
            let lw = 1.2 + CGFloat(i % 3) * 1.1
            ctx.setLineWidth(lw)
            ctx.move(to: CGPoint(x: cx + cosA * r0, y: cy + sinA * r0))
            ctx.addLine(to: CGPoint(x: cx + cosA * r1, y: cy + sinA * r1))
            ctx.strokePath()

            let r2 = min(R * 0.96, r1 + R * (0.05 + 0.04 * CGFloat(i % 4)))
            ctx.setLineWidth(0.7)
            ctx.move(to: CGPoint(x: cx + cosA * r1, y: cy + sinA * r1))
            ctx.addLine(to: CGPoint(x: cx + cosA * r2, y: cy + sinA * r2))
            ctx.strokePath()
        }
        ctx.restoreGState()
    }

    // MARK: - 自定义盘面

    private func drawCustomDisc(_ ctx: CGContext, cx: CGFloat, cy: CGFloat, R: CGFloat, image: UIImage) {
        ctx.saveGState()
        ctx.translateBy(x: cx, y: cy)
        ctx.rotate(by: discAngle * .pi / 180)
        ctx.translateBy(x: -cx, y: -cy)

        // 圆形裁切 + 等比填充，图片跟着盘面一起转
        ctx.addEllipse(in: CGRect(x: cx - R, y: cy - R, width: R * 2, height: R * 2))
        ctx.clip()
        let side = min(image.size.width, image.size.height)
        let scale = (R * 2) / side
        let dw = image.size.width * scale
        let dh = image.size.height * scale
        image.draw(in: CGRect(x: cx - dw / 2, y: cy - dh / 2, width: dw, height: dh))
        ctx.restoreGState()

        ctx.setFillColor(UIColor(white: 0, alpha: 0.13).cgColor)
        ctx.fillEllipse(in: CGRect(x: cx - R, y: cy - R, width: R * 2, height: R * 2))
    }

    // MARK: - 反光

    private func drawGloss(_ ctx: CGContext, cx: CGFloat, cy: CGFloat, R: CGFloat) {
        ctx.saveGState()
        ctx.addEllipse(in: CGRect(x: cx - R * 0.998, y: cy - R * 0.998,
                                  width: R * 1.996, height: R * 1.996))
        ctx.clip()

        // 大范围柔光
        let sheenColors = [UIColor(white: 1, alpha: 0.22).cgColor,
                           UIColor(white: 1, alpha: 0.047).cgColor,
                           UIColor(white: 1, alpha: 0).cgColor] as CFArray
        if let g = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(), colors: sheenColors,
                              locations: [0, 0.45, 1]) {
            ctx.drawRadialGradient(g,
                                   startCenter: CGPoint(x: cx - R * 0.30, y: cy - R * 0.38), startRadius: 0,
                                   endCenter: CGPoint(x: cx - R * 0.30, y: cy - R * 0.38), endRadius: R * 1.05,
                                   options: [.drawsAfterEndLocation])
        }

        // 两道斜向镜面亮带
        let glossColors = [UIColor(white: 1, alpha: 0).cgColor,
                           UIColor(white: 1, alpha: 0.15).cgColor,
                           UIColor(white: 1, alpha: 0).cgColor,
                           UIColor(white: 1, alpha: 0.11).cgColor,
                           UIColor(white: 1, alpha: 0).cgColor] as CFArray
        if let g = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(), colors: glossColors,
                              locations: [0.06, 0.20, 0.40, 0.62, 0.78]) {
            ctx.drawLinearGradient(g, start: CGPoint(x: cx - R, y: cy - R),
                                   end: CGPoint(x: cx + R, y: cy + R), options: [])
        }

        // 盘边高光弧
        let oval = CGRect(x: cx - R * 0.94, y: cy - R * 0.94, width: R * 1.88, height: R * 1.88)
        ctx.setLineWidth(1.6)
        ctx.setStrokeColor((isLightDisc ? UIColor(white: 0, alpha: 0.2) : UIColor(white: 1, alpha: 0.19)).cgColor)
        ctx.addArc(center: CGPoint(x: oval.midX, y: oval.midY), radius: oval.width / 2,
                   startAngle: 196 * .pi / 180, endAngle: 270 * .pi / 180, clockwise: false)
        ctx.strokePath()
        ctx.setLineWidth(0.8)
        ctx.setStrokeColor((isLightDisc ? UIColor(white: 0, alpha: 0.13) : UIColor(white: 1, alpha: 0.13)).cgColor)
        ctx.addArc(center: CGPoint(x: oval.midX, y: oval.midY), radius: oval.width / 2,
                   startAngle: 18 * .pi / 180, endAngle: 80 * .pi / 180, clockwise: false)
        ctx.strokePath()

        ctx.restoreGState()
    }

    // MARK: - 频谱 / 封面 / 标签

    private func drawSpectrum(_ ctx: CGContext, cx: CGFloat, cy: CGFloat, R: CGFloat) {
        let n = bands.count
        guard n > 0 else { return }
        let base = R * 0.848
        let maxLen = R * 0.095
        for i in 0..<n {
            let v = max(0, min(1, CGFloat(bands[i])))
            let ang = (-90 + CGFloat(i) * (360 / CGFloat(n))) * .pi / 180
            let len = max(1.2, maxLen * v)
            let x0 = cx + cos(ang) * base, y0 = cy + sin(ang) * base
            let x1 = cx + cos(ang) * (base + len), y1 = cy + sin(ang) * (base + len)
            ctx.setLineWidth(1.1)
            ctx.setStrokeColor(spectrumColor(i, n, 0.40 + v * 0.5).cgColor)
            ctx.move(to: CGPoint(x: x0, y: y0))
            ctx.addLine(to: CGPoint(x: x1, y: y1))
            ctx.strokePath()
        }
    }

    private func spectrumColor(_ index: Int, _ count: Int, _ alpha: CGFloat) -> UIColor {
        let h = CGFloat(index) / CGFloat(max(count - 1, 1))
        let hue = (45 + h * 130).truncatingRemainder(dividingBy: 360) / 360
        return UIColor(hue: hue, saturation: 0.65, brightness: 1.0, alpha: alpha)
    }

    private func drawArt(_ ctx: CGContext, cx: CGFloat, cy: CGFloat, artR: CGFloat, image: UIImage) {
        ctx.saveGState()
        ctx.translateBy(x: cx, y: cy)
        ctx.rotate(by: discAngle * .pi / 180)
        ctx.translateBy(x: -cx, y: -cy)
        ctx.addEllipse(in: CGRect(x: cx - artR, y: cy - artR, width: artR * 2, height: artR * 2))
        ctx.clip()
        let side = min(image.size.width, image.size.height)
        let scale = (artR * 2) / side
        let dw = image.size.width * scale, dh = image.size.height * scale
        image.draw(in: CGRect(x: cx - dw / 2, y: cy - dh / 2, width: dw, height: dh))
        ctx.restoreGState()

        ctx.setStrokeColor(UIColor(white: 0, alpha: 0.27).cgColor)
        ctx.setLineWidth(1.2)
        ctx.addEllipse(in: CGRect(x: cx - artR, y: cy - artR, width: artR * 2, height: artR * 2))
        ctx.strokePath()
    }

    private func drawLabel(_ ctx: CGContext, cx: CGFloat, cy: CGFloat, artR: CGFloat) {
        let colors = [UIColor(rgb: 0xFF22252B).cgColor, UIColor(rgb: 0xFF111316).cgColor,
                      UIColor(rgb: 0xFF05060A).cgColor] as CFArray
        if let g = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(), colors: colors,
                              locations: [0, 0.55, 1]) {
            ctx.saveGState()
            ctx.addEllipse(in: CGRect(x: cx - artR, y: cy - artR, width: artR * 2, height: artR * 2))
            ctx.clip()
            ctx.drawLinearGradient(g, start: CGPoint(x: cx - artR * 0.7, y: cy - artR * 0.9),
                                   end: CGPoint(x: cx + artR * 0.7, y: cy + artR * 0.9), options: [])
            ctx.restoreGState()
        }

        ctx.setStrokeColor(UIColor(white: 1, alpha: 0.2).cgColor)
        ctx.setLineWidth(0.6)
        ctx.addEllipse(in: CGRect(x: cx - artR, y: cy - artR, width: artR * 2, height: artR * 2))
        ctx.strokePath()

        guard labelTextVisible else { return }

        let brandFont = Ui.font(max(6.6, artR * 0.24), bold: true)
        let brand = "airvinyl"
        let bs = (brand as NSString).size(withAttributes: [.font: brandFont])
        (brand as NSString).draw(at: CGPoint(x: cx - bs.width / 2, y: cy + artR * 0.62 - bs.height / 2),
                                 withAttributes: [.font: brandFont, .foregroundColor: UIColor(rgb: 0xFFFFF7E8)])

        let titleFont = Ui.font(max(6.2, artR * 0.22), bold: true)
        var shown = label
        let maxW = artR * 1.6
        while (shown as NSString).size(withAttributes: [.font: titleFont]).width > maxW && shown.count > 1 {
            shown.removeLast()
        }
        if shown.count < label.count {
            if shown.count > 1 { shown.removeLast() }
            shown += "…"
        }
        let ts = (shown as NSString).size(withAttributes: [.font: titleFont])
        (shown as NSString).draw(at: CGPoint(x: cx - ts.width / 2, y: cy - artR * 0.06 - ts.height / 2),
                                 withAttributes: [.font: titleFont, .foregroundColor: UIColor(rgb: 0xFFF5F7FA)])

        let capFont = Ui.font(max(5.4, artR * 0.17))
        let cap = "SIDE A · " + baseCaption
        let cs = (cap as NSString).size(withAttributes: [.font: capFont])
        (cap as NSString).draw(at: CGPoint(x: cx - cs.width / 2, y: cy + artR * 1.02 - cs.height / 2),
                               withAttributes: [.font: capFont, .foregroundColor: UIColor(white: 1, alpha: 0.6)])
    }

    // MARK: - 进度环

    private func drawRing(_ ctx: CGContext, cx: CGFloat, cy: CGFloat, R: CGFloat) {
        let rr = R * 0.960
        let oval = CGRect(x: cx - rr, y: cy - rr, width: rr * 2, height: rr * 2)
        let center = CGPoint(x: cx, y: cy)

        ctx.setLineWidth(5)
        ctx.setStrokeColor(UIColor(white: 0, alpha: 0.30).cgColor)
        ctx.addEllipse(in: oval)
        ctx.strokePath()

        ctx.setLineWidth(1.6)
        ctx.setStrokeColor(UIColor(white: 1, alpha: 0.20).cgColor)
        ctx.addEllipse(in: oval)
        ctx.strokePath()

        let sweep = CGFloat(progress) * 360
        guard sweep > 0.4 else { return }

        let a0 = -CGFloat.pi / 2
        let a1 = a0 + CGFloat(sweep) * .pi / 180

        // 发光垫底（细线，靠阴影发光）
        ctx.setShadow(offset: .zero, blur: 10, color: accentA.alpha(0.55).cgColor)
        conicRing(ctx, center: center, radius: rr, width: 7, from: a0, to: a1)

        // 主进度环
        ctx.setShadow(offset: .zero, blur: 0, color: nil)
        conicRing(ctx, center: center, radius: rr, width: 2.2, from: a0, to: a1)
    }

    // MARK: - 圆锥渐变进度环（iOS 无 CGContext.drawConicGradient，手工分段绘制）

    private func blend(_ c1: UIColor, _ c2: UIColor, _ t: CGFloat) -> UIColor {
        var r1: CGFloat = 0, g1: CGFloat = 0, b1: CGFloat = 0, a1: CGFloat = 0
        var r2: CGFloat = 0, g2: CGFloat = 0, b2: CGFloat = 0, a2: CGFloat = 0
        c1.getRed(&r1, green: &g1, blue: &b1, alpha: &a1)
        c2.getRed(&r2, green: &g2, blue: &b2, alpha: &a2)
        let t = max(0, min(1, t))
        return UIColor(red: r1 + (r2 - r1) * t, green: g1 + (g2 - g1) * t,
                       blue: b1 + (b2 - b1) * t, alpha: a1 + (a2 - a1) * t)
    }

    private func conicRing(_ ctx: CGContext, center: CGPoint, radius: CGFloat,
                           width: CGFloat, from: CGFloat, to: CGFloat) {
        let steps = 160
        ctx.setLineCap(.butt)
        for i in 0..<steps {
            let f0 = CGFloat(i) / CGFloat(steps)
            let f1 = CGFloat(i + 1) / CGFloat(steps)
            let color: UIColor
            if f0 < 0.55 {
                color = blend(accentA, accentB, f0 / 0.55)
            } else {
                color = blend(accentB, accentA, (f0 - 0.55) / 0.45)
            }
            ctx.setStrokeColor(color.cgColor)
            ctx.setLineWidth(width)
            ctx.addArc(center: center, radius: radius,
                       startAngle: from + (to - from) * f0,
                       endAngle: from + (to - from) * f1 + 0.004,
                       clockwise: false)
            ctx.strokePath()
        }
    }

    func setDiscStyle(_ v: Int) {
        discStyle = v
    }

}
