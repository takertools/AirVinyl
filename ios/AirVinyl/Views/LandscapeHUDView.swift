//
//  LandscapeHUDView.swift
//  AirVinyl
//
//  横屏「盘动」HUD：正中只有歌名与实时数据，背后一圈可视化在跳。
//  9 种风格都用"极细霓虹线"画法：一条细亮芯 + 两圈低透明外发光。
//

import UIKit

final class LandscapeHUDView: UIView {

    static let STYLE_COUNT = 9
    static let STYLE_NAMES = ["霓虹放射", "镜像双环", "流体波浪", "螺旋星云", "星爆",
                              "示波轮廓", "双环对转", "霓虹落雨", "低频脉冲"]

    private static let NB = 144

    private var bands = [Float](repeating: 0, count: 24)
    private var smoothPrev = [Float](repeating: 0, count: 24)
    private var barVals = [Float](repeating: 0, count: NB)

    var style: Int = 0 { didSet { setNeedsDisplay() } }

    /// 设置页预览图只画可视化，不画文字（缩到小方块里文字会糊成一片）
    var previewOnly = false

    var title: String = "未载入唱片"
    private var line1 = "倍速 +0.00×     ω +0.000     +0.00 RPM"
    private var line2 = "00:00 / 00:00   33⅓ RPM"
    private var line3 = "盘动 · 转手机播放"
    private var diagLine1 = ""
    private var diagLine2 = ""

    private var displayLink: CADisplayLink?
    private var lastTime: CFTimeInterval = 0

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .clear
        isOpaque = false
        let link = CADisplayLink(target: self, selector: #selector(tick))
        link.add(to: .main, forMode: .common)
        displayLink = link
    }

    required init?(coder: NSCoder) { fatalError() }
    deinit { displayLink?.invalidate() }

    @objc private func tick() {
        guard !isHidden, alpha > 0 else { return }
        setNeedsDisplay()
    }

    func setBands(_ b: [Float]) { if b.count > 0 { bands = b } }

    func setDebug(_ l1: String, _ l2: String) {
        diagLine1 = l1
        diagLine2 = l2
    }

    func setState(rate: Double, omega: Double, rpm: Double,
                  posMs: Double, durMs: Double, base45: Bool, normalMode: Bool) {
        line1 = String(format: "倍速 %+.2f×   ω %+.3f   %+.2f RPM", rate, omega, rpm)
        line2 = String(format: "%@ / %@   %@ RPM", fmt(posMs), fmt(durMs), base45 ? "45" : "33⅓")
        line3 = normalMode ? "正常播放 1.0×" : "盘动 · 转手机播放"
    }

    private func fmt(_ ms: Double) -> String {
        let total = Int(max(0, ms) / 1000)
        return String(format: "%02d:%02d", total / 60, total % 60)
    }

    override func draw(_ rect: CGRect) {
        guard let ctx = UIGraphicsGetCurrentContext() else { return }
        let w = bounds.width, h = bounds.height
        guard w > 0, h > 0 else { return }
        let cx = w / 2, cy = h / 2, unit = min(w, h)
        let sec = CGFloat(CACurrentMediaTime().truncatingRemainder(dividingBy: 8.0))

        // 背后那一圈冷色辉光
        if let g = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(),
                              colors: [UIColor(rgb: 0xFF4FC3FF).alpha(0.10).cgColor,
                                       UIColor(rgb: 0xFFB14DFF).alpha(0).cgColor] as CFArray,
                              locations: [0, 1]) {
            ctx.drawRadialGradient(g, startCenter: CGPoint(x: cx, y: cy), startRadius: 0,
                                   endCenter: CGPoint(x: cx, y: cy), endRadius: unit * 0.62, options: [])
        }

        let inner = unit * 0.315
        let maxLen = unit * 0.135

        updateSmoothing()

        switch style {
        case 1: drawMirror(ctx, cx, cy, inner, maxLen, unit, sec)
        case 2: drawWaveRing(ctx, cx, cy, inner, maxLen, unit, sec)
        case 3: drawSpiral(ctx, cx, cy, inner, maxLen, unit, sec)
        case 4: drawStarburst(ctx, cx, cy, inner, maxLen, unit, sec)
        case 5: drawOutline(ctx, cx, cy, inner, maxLen, unit, sec)
        case 6: drawCounter(ctx, cx, cy, inner, maxLen, unit, sec)
        case 7: drawNeonRain(ctx, cx, cy, inner, maxLen, unit, sec)
        case 8: drawPulse(ctx, cx, cy, inner, maxLen, unit, sec)
        default: drawClassic(ctx, cx, cy, inner, maxLen, unit, sec)
        }

        // 中央暗底，保证文字压得住可视化
        if let g = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(),
                              colors: [UIColor(rgb: 0xFF0A0B0E).alpha(0.95).cgColor,
                                       UIColor(rgb: 0xFF0A0B0E).alpha(0.80).cgColor,
                                       UIColor(rgb: 0xFF0A0B0E).alpha(0).cgColor] as CFArray,
                              locations: [0, 0.76, 1]) {
            ctx.drawRadialGradient(g, startCenter: CGPoint(x: cx, y: cy), startRadius: 0,
                                   endCenter: CGPoint(x: cx, y: cy), endRadius: unit * 0.40, options: [])
        }

        guard !previewOnly else { return }

        // 文字
        let ts = max(unit * 0.032, 10)
        let fs = max(unit * 0.022, 7.5)
        let ty = cy - unit * 0.030

        drawText(title, at: CGPoint(x: cx, y: ty - ts * 0.62 - ts * 0.6),
                 font: UIFont.systemFont(ofSize: ts, weight: .bold),
                 color: UIColor(white: 0.96, alpha: 0.97), align: .center, width: w)

        let dataFont = UIFont.monospacedSystemFont(ofSize: fs, weight: .regular)
        drawText(line1, at: CGPoint(x: cx, y: ty + fs * 0.95 + fs * 0.4),
                 font: dataFont, color: UIColor(rgb: 0xFF9FB0C2), align: .center, width: w)
        drawText(line2, at: CGPoint(x: cx, y: ty + fs * 2.05 + fs * 0.4),
                 font: dataFont, color: UIColor(rgb: 0xFF9FB0C2), align: .center, width: w)
        drawText(line3, at: CGPoint(x: cx, y: ty + fs * 3.15 + fs * 0.4),
                 font: UIFont.systemFont(ofSize: fs), color: UIColor(rgb: 0xFF8A909B),
                 align: .center, width: w)

        // 诊断两行贴底
        let dsz = max(7, unit * 0.020)
        let dBase = h - 14
        let diagFont = UIFont.monospacedSystemFont(ofSize: dsz, weight: .regular)
        let diagColor = UIColor(rgb: 0xFF8A909B).alpha(0.64)
        if !diagLine2.isEmpty {
            drawText(diagLine2, at: CGPoint(x: cx, y: dBase - dsz), font: diagFont,
                     color: diagColor, align: .center, width: w)
            drawText(diagLine1, at: CGPoint(x: cx, y: dBase - dsz - dsz * 1.35), font: diagFont,
                     color: diagColor, align: .center, width: w)
        } else if !diagLine1.isEmpty {
            drawText(diagLine1, at: CGPoint(x: cx, y: dBase - dsz), font: diagFont,
                     color: diagColor, align: .center, width: w)
        }
    }

    private func drawText(_ s: String, at p: CGPoint, font: UIFont, color: UIColor,
                          align: NSTextAlignment, width: CGFloat) {
        let style = NSMutableParagraphStyle()
        style.alignment = align
        let attrs: [NSAttributedString.Key: Any] = [.font: font, .foregroundColor: color,
                                                    .paragraphStyle: style]
        (s as NSString).draw(in: CGRect(x: 0, y: p.y, width: width, height: font.lineHeight * 1.6),
                             withAttributes: attrs)
    }

    // MARK: - 霓虹画法

    private func neonLine(_ ctx: CGContext, _ x0: CGFloat, _ y0: CGFloat, _ x1: CGFloat, _ y1: CGFloat,
                          _ color: UIColor, _ coreW: CGFloat) {
        ctx.setLineCap(.round)
        let layers: [(CGFloat, CGFloat)] = [(coreW * 5, 0.08), (coreW * 2.2, 0.19)]
        for (w, a) in layers {
            ctx.setLineWidth(w)
            ctx.setStrokeColor(color.alpha(a).cgColor)
            ctx.move(to: CGPoint(x: x0, y: y0))
            ctx.addLine(to: CGPoint(x: x1, y: y1))
            ctx.strokePath()
        }
        ctx.setLineWidth(coreW)
        ctx.setStrokeColor(color.cgColor)
        ctx.move(to: CGPoint(x: x0, y: y0))
        ctx.addLine(to: CGPoint(x: x1, y: y1))
        ctx.strokePath()
    }

    private func neonCircle(_ ctx: CGContext, _ cx: CGFloat, _ cy: CGFloat, _ r: CGFloat,
                            _ color: UIColor, _ coreW: CGFloat) {
        let rect = CGRect(x: cx - r, y: cy - r, width: r * 2, height: r * 2)
        for (w, a) in [(coreW * 5, CGFloat(0.07)), (coreW * 2.2, 0.18)] {
            ctx.setLineWidth(w)
            ctx.setStrokeColor(color.alpha(a).cgColor)
            ctx.strokeEllipse(in: rect)
        }
        ctx.setLineWidth(coreW)
        ctx.setStrokeColor(color.cgColor)
        ctx.strokeEllipse(in: rect)
    }

    private func neonPath(_ ctx: CGContext, _ path: CGPath, _ color: UIColor, _ coreW: CGFloat) {
        for (w, a) in [(coreW * 5, CGFloat(0.08)), (coreW * 2.4, 0.17)] {
            ctx.setLineWidth(w)
            ctx.setStrokeColor(color.alpha(a).cgColor)
            ctx.addPath(path)
            ctx.strokePath()
        }
        ctx.setLineWidth(coreW)
        ctx.setStrokeColor(color.cgColor)
        ctx.addPath(path)
        ctx.strokePath()
    }

    private func neonDot(_ ctx: CGContext, _ x: CGFloat, _ y: CGFloat, _ color: UIColor,
                         _ coreR: CGFloat, _ glowA: CGFloat) {
        ctx.setFillColor(color.alpha(glowA).cgColor)
        let gr = coreR * 3.4
        ctx.fillEllipse(in: CGRect(x: x - gr, y: y - gr, width: gr * 2, height: gr * 2))
        ctx.setFillColor(color.cgColor)
        ctx.fillEllipse(in: CGRect(x: x - coreR, y: y - coreR, width: coreR * 2, height: coreR * 2))
    }

    // MARK: - 数据准备

    private func updateSmoothing() {
        let use = min(bands.count, smoothPrev.count)
        if use == 0 { return }
        for i in 0..<use {
            var raw = max(0, min(1, bands[i])) * 1.15
            if raw > 1 { raw = 1 }
            let prev = smoothPrev[i]
            smoothPrev[i] = raw > prev ? raw : prev * 0.55 + raw * 0.45
        }
        for i in 0..<LandscapeHUDView.NB {
            let t = Float(i) * Float(use) / Float(LandscapeHUDView.NB)
            var a = Int(t)
            if a >= use { a = use - 1 }
            let b = (a + 1) % use
            let f = t - Float(a)
            barVals[i] = smoothPrev[a] * (1 - f) + smoothPrev[b] * f
        }
    }

    private func bass() -> Float {
        let use = min(bands.count, smoothPrev.count)
        guard use > 0 else { return 0 }
        let k = max(1, use / 6)
        var s: Float = 0
        for i in 0..<k { s += smoothPrev[i] }
        return min(1, s / Float(k))
    }

    /// 青 → 蓝 → 紫 → 品红
    private func neonColor(_ index: Int, _ count: Int, _ alpha: CGFloat) -> UIColor {
        let t = CGFloat(index) / CGFloat(max(count - 1, 1))
        var hue = (178 + t * 148).truncatingRemainder(dividingBy: 360) / 360
        if hue < 0 { hue += 1 }
        let sat = min(1, 0.72 + t * 0.20)
        return UIColor(hue: hue, saturation: sat, brightness: 1.0, alpha: max(0, min(1, alpha)))
    }

    // MARK: - 9 种风格

    private func drawClassic(_ ctx: CGContext, _ cx: CGFloat, _ cy: CGFloat, _ inner: CGFloat,
                             _ maxLen: CGFloat, _ unit: CGFloat, _ sec: CGFloat) {
        for k in 0..<3 {
            let phase = (sec * 0.34 + CGFloat(k) * 0.3334).truncatingRemainder(dividingBy: 1)
            let rr = inner + phase * maxLen
            let fade = (1 - phase) * (1 - phase)
            neonCircle(ctx, cx, cy, rr, neonColor(24, 144, 0.5 * fade), 0.5)
        }

        let n = LandscapeHUDView.NB
        let coreW = max(0.42, unit / CGFloat(n) * 0.55)
        for i in 0..<n {
            let v = CGFloat(barVals[i])
            let breathe = 0.5 + 0.5 * sin(sec * 2 * .pi * 0.8 + CGFloat(i) * 0.36)
            let shape = pow(v, 0.70)
            let len = unit * 0.010 + (0.10 + 0.90 * shape) * maxLen + breathe * v * unit * 0.008
            let ang = (-90 + CGFloat(i) * (360 / CGFloat(n))) * .pi / 180
            let cosA = cos(ang), sinA = sin(ang)
            neonLine(ctx, cx + cosA * inner, cy + sinA * inner,
                     cx + cosA * (inner + len), cy + sinA * (inner + len),
                     neonColor(i, n, 0.35 + v * 0.65), coreW)
            if v > 0.22 {
                neonDot(ctx, cx + cosA * (inner + len), cy + sinA * (inner + len),
                        neonColor(i, n, 0.55 + v * 0.45), 0.7, 0.18 + v * 0.30)
            }
        }

        let outer = inner + maxLen + unit * 0.014
        let ticks = 96
        let rot = sec * 24
        for i in 0..<ticks {
            let ang = (rot + CGFloat(i) * (360 / CGFloat(ticks))) * .pi / 180
            let cosA = cos(ang), sinA = sin(ang)
            let len = unit * (i % 8 == 0 ? 0.020 : 0.010)
            neonLine(ctx, cx + cosA * outer, cy + sinA * outer,
                     cx + cosA * (outer + len), cy + sinA * (outer + len),
                     i % 8 == 0 ? UIColor(rgb: 0xFF6FE7FF) : UIColor(rgb: 0xFFA9C8FF).alpha(0.53),
                     i % 8 == 0 ? 0.6 : 0.35)
        }
    }

    private func drawMirror(_ ctx: CGContext, _ cx: CGFloat, _ cy: CGFloat, _ inner: CGFloat,
                            _ maxLen: CGFloat, _ unit: CGFloat, _ sec: CGFloat) {
        let n = LandscapeHUDView.NB
        let coreW = max(0.40, unit / CGFloat(n) * 0.52)
        let breathe = 0.5 + 0.5 * sin(sec * 2 * .pi * 0.55)
        for i in 0..<n {
            let v = CGFloat(barVals[i])
            let ang = (-90 + CGFloat(i) * (360 / CGFloat(n))) * .pi / 180
            let cosA = cos(ang), sinA = sin(ang)
            let outLen = maxLen * (0.10 + 0.90 * v)
            let inLen = maxLen * 0.42 * (0.08 + 0.92 * v) + unit * 0.008 * breathe
            neonLine(ctx, cx + cosA * inner, cy + sinA * inner,
                     cx + cosA * (inner + outLen), cy + sinA * (inner + outLen),
                     neonColor(i, n, 0.34 + v * 0.62), coreW)
            neonLine(ctx, cx + cosA * inner, cy + sinA * inner,
                     cx + cosA * (inner - inLen), cy + sinA * (inner - inLen),
                     neonColor(i, n, 0.16 + v * 0.34), coreW * 0.85)
        }
        for k in 0..<3 {
            let phase = (sec * 0.55 + CGFloat(k) * 0.3334).truncatingRemainder(dividingBy: 1)
            let rr = inner + phase * maxLen * 1.15
            neonCircle(ctx, cx, cy, rr, neonColor(72, 144, 0.34 * (1 - phase)), 0.4)
        }
    }

    private func drawWaveRing(_ ctx: CGContext, _ cx: CGFloat, _ cy: CGFloat, _ inner: CGFloat,
                              _ maxLen: CGFloat, _ unit: CGFloat, _ sec: CGFloat) {
        let n = LandscapeHUDView.NB
        var path = CGMutablePath()
        for i in 0...n {
            let idx = i % n
            let v = CGFloat(barVals[idx])
            let ang = (-90 + CGFloat(idx) * (360 / CGFloat(n)) + sec * 16) * .pi / 180
            let r = inner + unit * 0.014 + maxLen * (0.08 + 0.92 * v)
                + unit * 0.006 * sin(sec * 3 + CGFloat(idx) * 0.12)
            let x = cx + cos(ang) * r, y = cy + sin(ang) * r
            if i == 0 { path.move(to: CGPoint(x: x, y: y)) } else { path.addLine(to: CGPoint(x: x, y: y)) }
        }
        path.closeSubpath()
        neonPath(ctx, path, UIColor(rgb: 0xFF62E8FF), 0.55)

        path = CGMutablePath()
        for i in 0...n {
            let idx = i % n
            let v = CGFloat(barVals[idx])
            let ang = (-90 + CGFloat(idx) * (360 / CGFloat(n)) - sec * 11) * .pi / 180
            let r = inner - unit * 0.010 - maxLen * 0.30 * (0.10 + 0.90 * v)
            let x = cx + cos(ang) * r, y = cy + sin(ang) * r
            if i == 0 { path.move(to: CGPoint(x: x, y: y)) } else { path.addLine(to: CGPoint(x: x, y: y)) }
        }
        path.closeSubpath()
        neonPath(ctx, path, UIColor(rgb: 0xFFB47BFF), 0.45)

        let ticks = 64
        let outer = inner + unit * 0.004
        for i in 0..<ticks {
            let ang = (-sec * 30 + CGFloat(i) * (360 / CGFloat(ticks))) * .pi / 180
            let cosA = cos(ang), sinA = sin(ang)
            neonLine(ctx, cx + cosA * (outer - unit * 0.008), cy + sinA * (outer - unit * 0.008),
                     cx + cosA * outer, cy + sinA * outer, UIColor(rgb: 0xFFBFE9FF).alpha(0.4), 0.3)
        }
    }

    private func drawSpiral(_ ctx: CGContext, _ cx: CGFloat, _ cy: CGFloat, _ inner: CGFloat,
                            _ maxLen: CGFloat, _ unit: CGFloat, _ sec: CGFloat) {
        let arms = 4, steps = 130
        let rot = sec * 24
        for a in 0..<arms {
            let path = CGMutablePath()
            for i in 0...steps {
                let t = CGFloat(i) / CGFloat(steps)
                let idx = Int(t * CGFloat(LandscapeHUDView.NB)) % LandscapeHUDView.NB
                let v = CGFloat(barVals[idx])
                let ang = (-90 + CGFloat(a) * (360 / CGFloat(arms)) + rot + t * 520) * .pi / 180
                let r = inner - maxLen * 0.55 + (maxLen * 1.55) * t + unit * 0.020 * v * (1 - t * 0.4)
                let x = cx + cos(ang) * r, y = cy + sin(ang) * r
                if i == 0 { path.move(to: CGPoint(x: x, y: y)) } else { path.addLine(to: CGPoint(x: x, y: y)) }
            }
            neonPath(ctx, path, neonColor(a, arms, 0.55 + CGFloat(bass()) * 0.25), 0.55)
        }

        let b = CGFloat(bass())
        neonCircle(ctx, cx, cy, inner - maxLen * 0.55, neonColor(40, 144, 0.35 + b * 0.45), 0.45)

        let n = LandscapeHUDView.NB
        for i in stride(from: 0, to: n, by: 2) {
            let v = CGFloat(barVals[i])
            let ang = (-90 + CGFloat(i) * (360 / CGFloat(n)) - rot * 0.7) * .pi / 180
            let cosA = cos(ang), sinA = sin(ang)
            let len = unit * 0.010 + maxLen * 0.22 * v
            let r0 = inner + maxLen * 0.82
            neonLine(ctx, cx + cosA * r0, cy + sinA * r0,
                     cx + cosA * (r0 + len), cy + sinA * (r0 + len),
                     neonColor(i, n, 0.18 + v * 0.32), 0.32)
        }
    }

    private func drawStarburst(_ ctx: CGContext, _ cx: CGFloat, _ cy: CGFloat, _ inner: CGFloat,
                               _ maxLen: CGFloat, _ unit: CGFloat, _ sec: CGFloat) {
        let n = 120
        let rot = sec * 12
        for i in 0..<n {
            let v = CGFloat(barVals[(i * LandscapeHUDView.NB / n) % LandscapeHUDView.NB])
            let ang = (-90 + CGFloat(i) * (360 / CGFloat(n)) + rot) * .pi / 180
            let cosA = cos(ang), sinA = sin(ang)
            let len = unit * 0.010 + maxLen * (0.08 + 0.92 * v * v)
            let x1 = cx + cosA * (inner + len), y1 = cy + sinA * (inner + len)
            neonLine(ctx, cx + cosA * inner, cy + sinA * inner, x1, y1,
                     neonColor(i, n, 0.30 + v * 0.42), 0.34)
            if v > 0.08 {
                neonDot(ctx, x1, y1, neonColor(i, n, 0.55 + v * 0.45), 0.5 + v * 1.3, 0.10 + v * 0.35)
            }
        }
        for k in 0..<2 {
            let phase = (sec * 0.5 + CGFloat(k) * 0.5).truncatingRemainder(dividingBy: 1)
            neonCircle(ctx, cx, cy, inner + phase * maxLen * 1.1,
                       neonColor(30, 144, 0.30 * (1 - phase)), 0.4)
        }
    }

    private func drawOutline(_ ctx: CGContext, _ cx: CGFloat, _ cy: CGFloat, _ inner: CGFloat,
                             _ maxLen: CGFloat, _ unit: CGFloat, _ sec: CGFloat) {
        let n = LandscapeHUDView.NB
        var path = CGMutablePath()
        for i in 0...n {
            let idx = i % n
            let v = CGFloat(barVals[idx])
            let ang = (-90 + CGFloat(idx) * (360 / CGFloat(n)) + sec * 9) * .pi / 180
            let r = inner + maxLen * (0.06 + 0.94 * v)
            let x = cx + cos(ang) * r, y = cy + sin(ang) * r
            if i == 0 { path.move(to: CGPoint(x: x, y: y)) } else { path.addLine(to: CGPoint(x: x, y: y)) }
        }
        path.closeSubpath()
        neonPath(ctx, path, UIColor(rgb: 0xFF5EDBFF), 0.5)

        path = CGMutablePath()
        let m = 72
        for i in 0...m {
            let idx = (i * LandscapeHUDView.NB / m) % LandscapeHUDView.NB
            let v = CGFloat(barVals[idx])
            let ang = (90 + CGFloat(idx) * (360 / CGFloat(LandscapeHUDView.NB)) - sec * 7) * .pi / 180
            let r = inner - unit * 0.010 - maxLen * 0.62 * (0.08 + 0.92 * v)
            let x = cx + cos(ang) * r, y = cy + sin(ang) * r
            if i == 0 { path.move(to: CGPoint(x: x, y: y)) } else { path.addLine(to: CGPoint(x: x, y: y)) }
        }
        path.closeSubpath()
        neonPath(ctx, path, UIColor(rgb: 0xFFC06BFF), 0.42)

        neonCircle(ctx, cx, cy, inner, UIColor(rgb: 0xFFE0F4FF).alpha(0.4), 0.3)
    }

    private func drawCounter(_ ctx: CGContext, _ cx: CGFloat, _ cy: CGFloat, _ inner: CGFloat,
                             _ maxLen: CGFloat, _ unit: CGFloat, _ sec: CGFloat) {
        let n = LandscapeHUDView.NB
        let rot = -sec * 32
        let coreW = max(0.38, unit / CGFloat(n) * 0.5)
        for i in 0..<n {
            let v = CGFloat(barVals[i])
            let ang = (-90 + CGFloat(i) * (360 / CGFloat(n)) + rot) * .pi / 180
            let cosA = cos(ang), sinA = sin(ang)
            let len = maxLen * (0.08 + 0.92 * v)
            neonLine(ctx, cx + cosA * inner, cy + sinA * inner,
                     cx + cosA * (inner + len), cy + sinA * (inner + len),
                     neonColor(i, n, 0.32 + v * 0.60), coreW)
        }
        let n2 = 96
        let rot2 = sec * 42
        for i in 0..<n2 {
            let ang = (rot2 + CGFloat(i) * (360 / CGFloat(n2))) * .pi / 180
            let cosA = cos(ang), sinA = sin(ang)
            let r0 = inner - unit * 0.006
            let len = unit * (i % 8 == 0 ? 0.018 : 0.009)
            neonLine(ctx, cx + cosA * r0, cy + sinA * r0,
                     cx + cosA * (r0 - len), cy + sinA * (r0 - len),
                     i % 8 == 0 ? UIColor(rgb: 0xFF9B7BFF) : UIColor(rgb: 0xFF9FC8FF).alpha(0.4),
                     i % 8 == 0 ? 0.45 : 0.28)
        }
        neonCircle(ctx, cx, cy, inner + maxLen + unit * 0.012,
                   UIColor(rgb: 0xFFD07BFF).alpha(0.33), 0.35)
    }

    private func drawNeonRain(_ ctx: CGContext, _ cx: CGFloat, _ cy: CGFloat, _ inner: CGFloat,
                              _ maxLen: CGFloat, _ unit: CGFloat, _ sec: CGFloat) {
        let n = LandscapeHUDView.NB
        for i in 0..<n {
            let v = CGFloat(barVals[i])
            let phase = (sec * 0.55 + CGFloat(i) * 0.13).truncatingRemainder(dividingBy: 1)
            let ang = (-90 + CGFloat(i) * (360 / CGFloat(n))) * .pi / 180
            let cosA = cos(ang), sinA = sin(ang)
            let head = inner + phase * maxLen * 1.2
            let tail = max(inner, head - maxLen * (0.12 + 0.62 * v))
            let alpha = min(1, 0.18 + v * 0.82) * (1 - phase * 0.65)
            neonLine(ctx, cx + cosA * tail, cy + sinA * tail,
                     cx + cosA * head, cy + sinA * head,
                     neonColor(i, n, alpha * 0.72), 0.30 + v * 0.35)
            if v > 0.10 && phase < 0.55 {
                neonDot(ctx, cx + cosA * head, cy + sinA * head,
                        neonColor(i, n, alpha), 0.55, 0.12 + v * 0.20)
            }
        }
        let b = CGFloat(bass())
        neonCircle(ctx, cx, cy, inner - unit * 0.008,
                   neonColor(10, 144, 0.32 + b * 0.42), 0.36 + b * 0.45)
    }

    private func drawPulse(_ ctx: CGContext, _ cx: CGFloat, _ cy: CGFloat, _ inner: CGFloat,
                           _ maxLen: CGFloat, _ unit: CGFloat, _ sec: CGFloat) {
        let b = CGFloat(bass())
        let breathe = 0.5 + 0.5 * sin(sec * 2 * .pi * 0.9)
        for k in 0..<3 {
            let phase = (sec * 0.38 + CGFloat(k) * 0.3334).truncatingRemainder(dividingBy: 1)
            let r = inner + phase * maxLen * (0.72 + 0.55 * b)
            let fade = (1 - phase) * (1 - phase)
            neonCircle(ctx, cx, cy, r, neonColor(14, 144, (0.24 + b * 0.5) * fade), 0.32 + b * 0.55)
        }
        let n = 8
        for i in 0..<n {
            let band = i * LandscapeHUDView.NB / n
            let v = CGFloat(barVals[band])
            let ang = (-90 + CGFloat(i) * (360 / CGFloat(n)) + breathe * 8) * .pi / 180
            let cosA = cos(ang), sinA = sin(ang)
            let r = inner + maxLen * (0.12 + 0.88 * v)
            neonLine(ctx, cx + cosA * inner, cy + sinA * inner,
                     cx + cosA * r, cy + sinA * r,
                     neonColor(band, LandscapeHUDView.NB, 0.16 + v * 0.5), 0.34 + v * 0.5)
            neonDot(ctx, cx + cosA * r, cy + sinA * r,
                    neonColor(band, LandscapeHUDView.NB, 0.35 + v * 0.5),
                    0.6 + v * 1.1, 0.12 + v * 0.45)
        }
    }
}
