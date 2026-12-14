//
//  WaveView.swift
//  AirVinyl
//
//  竖屏波形进度的 iOS 版：整首歌的振幅包络 + 当前进度 + 手指拖动跳转。
//  上色按音色分层堆叠（低频蓝紫在内、中频品红居中、高频青在外），
//  放大后按"窗口内相对位置"算已播，保证竖条和播放头始终对齐。
//

import UIKit

final class WaveView: UIView {

    var onScrubStart: (() -> Void)?
    var onSeek: ((Double) -> Void)?
    var onScrubEnd: ((Double) -> Void)?

    private let LOW_COLOR = UIColor(rgb: 0xFF4E7BFF)
    private let MID_COLOR = UIColor(rgb: 0xFFFF4E8E)
    private let HIGH_COLOR = UIColor(rgb: 0xFF3FD8FF)

    private var peaks: [Float] = []
    private var peaksLow: [Float] = []
    private var peaksMid: [Float] = []
    private var peaksHigh: [Float] = []

    private(set) var progress: Double = 0
    private var scrubbing = false
    private(set) var zoom: CGFloat = 1

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .clear
        isMultipleTouchEnabled = false
    }

    required init?(coder: NSCoder) { fatalError() }

    func setPeaks(_ p: [Float]) {
        peaks = p
        setNeedsDisplay()
    }

    func setBandPeaks(low: [Float], mid: [Float], high: [Float]) {
        peaksLow = low
        peaksMid = mid
        peaksHigh = high
        setNeedsDisplay()
    }

    func setProgress(_ p: Double) {
        var v = p
        if v < 0 { v = 0 }
        if v > 1 { v = 1 }
        if abs(v - progress) > 0.0005 {
            progress = v
            setNeedsDisplay()
        }
    }

    func setZoom(_ z: CGFloat) {
        var v = z
        if v < 1 { v = 1 }
        if v > 8 { v = 8 }
        if abs(v - zoom) > 0.001 {
            zoom = v
            setNeedsDisplay()
        }
    }

    private var span: CGFloat { 1.0 / zoom }

    private func windowStart() -> CGFloat {
        var start = CGFloat(progress) - span * 0.5
        if start < 0 { start = 0 }
        if start > 1 - span { start = 1 - span }
        return start
    }

    override func draw(_ rect: CGRect) {
        guard let ctx = UIGraphicsGetCurrentContext() else { return }
        let w = bounds.width
        let h = bounds.height
        if w <= 0 || h <= 0 { return }

        let r = min(12, h / 2)
        ctx.setFillColor(UIColor(white: 1, alpha: 0.08).cgColor)
        ctx.addPath(Ui.roundRect(bounds, radius: r).cgPath)
        ctx.fillPath()
        ctx.setStrokeColor(UIColor(white: 1, alpha: 0.10).cgColor)
        ctx.setLineWidth(1)
        ctx.addPath(Ui.roundRect(bounds.insetBy(dx: 0.5, dy: 0.5), radius: r).cgPath)
        ctx.strokePath()

        let padX: CGFloat = 8
        let padY: CGFloat = 7
        let innerW = w - padX * 2
        let innerH = h - padY * 2
        if innerW <= 0 || innerH <= 0 { return }

        guard !peaks.isEmpty || !peaksLow.isEmpty else {
            let hint = "选曲后显示波形，可拖动调进度"
            let attrs: [NSAttributedString.Key: Any] = [
                .font: Ui.font(11),
                .foregroundColor: UIColor(white: 1, alpha: 0.45)
            ]
            let size = (hint as NSString).size(withAttributes: attrs)
            (hint as NSString).draw(at: CGPoint(x: (w - size.width) / 2, y: (h - size.height) / 2),
                                   withAttributes: attrs)
            return
        }

        let pn = peaksLow.isEmpty ? peaks.count : peaksLow.count
        let start = windowStart()

        // 极细波形：线距约 1.35pt，最少 120 根，最多 2400 根
        var nb = Int(innerW / 1.35)
        if nb < 120 { nb = 120 }
        if nb > 2400 { nb = 2400 }
        let perBar = innerW / CGFloat(nb)
        let bw = max(0.55, perBar * 0.62)
        let midY = h / 2

        // 已播/未播的分界按窗口内相对位置算，放大后竖条才对得上播放头
        var rel = CGFloat(progress) - start
        if rel < 0 { rel = 0 }
        if rel > span { rel = span }
        var playedCount = Int((rel / span * CGFloat(nb)).rounded())
        if playedCount < 0 { playedCount = 0 }
        if playedCount > nb { playedCount = nb }

        let colored = !peaksLow.isEmpty && peaksLow.count == pn &&
            peaksMid.count == pn && peaksHigh.count == pn

        for i in 0..<nb {
            let f = start + (CGFloat(i) + 0.5) / CGFloat(nb) * span
            let pos = f * CGFloat(pn)
            var i0 = Int(pos)
            if i0 < 0 { i0 = 0 }
            if i0 > pn - 1 { i0 = pn - 1 }
            let i1 = min(i0 + 1, pn - 1)
            var t = pos - CGFloat(i0)
            if t < 0 { t = 0 }
            if t > 1 { t = 1 }
            let x = padX + (CGFloat(i) + 0.5) * perBar
            let played = i < playedCount

            if colored {
                let l = lerp(peaksLow[i0], peaksLow[i1], Float(t))
                let m = lerp(peaksMid[i0], peaksMid[i1], Float(t))
                let hh = lerp(peaksHigh[i0], peaksHigh[i1], Float(t))
                let total = min(1, (l * 0.55 + m * 0.32 + hh * 0.18) * 1.55)
                let half = max(0.6, CGFloat(total) * innerH / 2)
                let lh = min(half, max(0.5, CGFloat(l) * innerH * 0.30))
                let mh = min(half - lh, max(0.35, CGFloat(m) * innerH * 0.22))

                ctx.setFillColor((played ? HIGH_COLOR : HIGH_COLOR.alpha(0.22)).cgColor)
                ctx.fill(CGRect(x: x - bw / 2, y: midY - half, width: bw, height: half * 2))

                let mMid = lh + mh
                if mMid > 0 {
                    ctx.setFillColor((played ? MID_COLOR : MID_COLOR.alpha(0.22)).cgColor)
                    let mhh = min(half, mMid)
                    ctx.fill(CGRect(x: x - bw / 2, y: midY - mhh, width: bw, height: mhh * 2))
                }
                ctx.setFillColor((played ? LOW_COLOR : LOW_COLOR.alpha(0.22)).cgColor)
                ctx.fill(CGRect(x: x - bw / 2, y: midY - lh, width: bw, height: lh * 2))

                if l > 0.98 {
                    ctx.setFillColor((played ? UIColor(white: 0.93, alpha: 1)
                                              : UIColor(white: 0.93, alpha: 0.13)).cgColor)
                    ctx.fill(CGRect(x: x - bw / 2, y: midY - 0.8, width: bw, height: 1.6))
                }
            } else if !peaks.isEmpty {
                let v = max(0, min(1, lerp(peaks[i0], peaks[i1], Float(t))))
                let bh = max(1.2, CGFloat(v) * innerH)
                ctx.setFillColor((played ? MID_COLOR : MID_COLOR.alpha(0.25)).cgColor)
                ctx.fill(CGRect(x: x - bw / 2, y: midY - bh / 2, width: bw, height: bh))
            }
        }

        // 播放头
        let hx = padX + innerW * (rel / span)
        ctx.setFillColor(UIColor(rgb: 0xFFFFF3E2).cgColor)
        ctx.fill(CGRect(x: hx - 0.7, y: padY - 2, width: 1.4, height: h - padY * 2 + 4))

        // 播放头顶上的定位针
        ctx.beginPath()
        ctx.move(to: CGPoint(x: hx, y: padY - 1.2))
        ctx.addLine(to: CGPoint(x: hx - 2.6, y: padY - 5.2))
        ctx.addLine(to: CGPoint(x: hx + 2.6, y: padY - 5.2))
        ctx.closePath()
        ctx.fillPath()

        // 放大倍率角标
        if zoom > 1.001 {
            let attrs: [NSAttributedString.Key: Any] = [
                .font: Ui.font(8.5),
                .foregroundColor: UIColor(white: 0.55, alpha: 1)
            ]
            let s = String(format: "×%.0f", zoom)
            let size = (s as NSString).size(withAttributes: attrs)
            (s as NSString).draw(at: CGPoint(x: w - 7 - size.width, y: padY), withAttributes: attrs)
        }
    }

    private func lerp(_ a: Float, _ b: Float, _ t: Float) -> Float {
        a * (1 - t) + b * t
    }

    // MARK: - 触摸（放大后只映射到可见窗口）

    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent?) {
        guard let p = touches.first?.location(in: self) else { return }
        scrubbing = true
        let frac = mapFraction(p.x)
        onScrubStart?()
        onSeek?(frac)
        setProgress(frac)
    }

    override func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent?) {
        guard scrubbing, let p = touches.first?.location(in: self) else { return }
        let frac = mapFraction(p.x)
        onSeek?(frac)
        setProgress(frac)
    }

    override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent?) {
        guard scrubbing else { return }
        scrubbing = false
        let frac = mapFraction(touches.first?.location(in: self).x ?? 0)
        onScrubEnd?(frac)
    }

    override func touchesCancelled(_ touches: Set<UITouch>, with event: UIEvent?) {
        guard scrubbing else { return }
        scrubbing = false
        onScrubEnd?(progress)
    }

    private func mapFraction(_ x: CGFloat) -> Double {
        var frac = x / bounds.width
        if frac < 0 { frac = 0 }
        if frac > 1 { frac = 1 }
        var mapped = windowStart() + frac * span
        if mapped < 0 { mapped = 0 }
        if mapped > 1 { mapped = 1 }
        return Double(mapped)
    }
}
