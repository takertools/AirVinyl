//
//  IconCircleView.swift
//  AirVinyl
//
//  圆形图标按钮：播放 / 暂停 / 回到开头 / 音符 / 设置 / 校准（十字）/ 盘动（「盘」字）。
//  外形沿用安卓版：暖色是播放键，冷灰是其余功能键；图标用系统符号或直接画。
//

import UIKit

final class IconCircleView: UIControl {

    enum Icon {
        case play, pause, rewind, music, settings, calibrate, disc, normal
    }

    var icon: Icon = .play { didSet { setNeedsDisplay() } }
    /// 只有 .normal 用得到：显示「正」或「反」
    var caption: String = "正" { didSet { setNeedsDisplay() } }
    private let warm: Bool

    init(warm: Bool) {
        self.warm = warm
        super.init(frame: .zero)
        backgroundColor = .clear
        isOpaque = false
        isUserInteractionEnabled = true
    }

    required init?(coder: NSCoder) { fatalError() }

    override func draw(_ rect: CGRect) {
        guard let ctx = UIGraphicsGetCurrentContext() else { return }
        let w = bounds.width, h = bounds.height
        guard w > 0, h > 0 else { return }
        let cx = w / 2, cy = h / 2
        let r = min(w, h) / 2
        let s = r * 0.42

        // 圆底：暖色 / 冷灰两套斜向渐变
        let colors: [CGColor] = warm
            ? [UIColor(rgb: 0xFFFFCB8B).cgColor, UIColor(rgb: 0xFFEE9550).cgColor]
            : [UIColor(rgb: 0xFF3A3F49).cgColor, UIColor(rgb: 0xFF24272E).cgColor]
        if let g = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(),
                              colors: colors as CFArray, locations: [0, 1]) {
            ctx.saveGState()
            ctx.addEllipse(in: CGRect(x: cx - r, y: cy - r, width: r * 2, height: r * 2))
            ctx.clip()
            ctx.drawLinearGradient(g, start: CGPoint(x: cx - r, y: cy - r),
                                   end: CGPoint(x: cx + r, y: cy + r), options: [])
            ctx.restoreGState()
        }

        let tint = warm ? UIColor(rgb: 0xFF201304) : UIColor(rgb: 0xFFE8ECF1)

        switch icon {
        case .play:
            ctx.setFillColor(tint.cgColor)
            ctx.beginPath()
            ctx.move(to: CGPoint(x: cx - s * 0.62, y: cy - s * 0.95))
            ctx.addLine(to: CGPoint(x: cx + s * 0.92, y: cy))
            ctx.addLine(to: CGPoint(x: cx - s * 0.62, y: cy + s * 0.95))
            ctx.closePath()
            ctx.fillPath()

        case .pause:
            ctx.setFillColor(tint.cgColor)
            let bw = s * 0.34, bh = s * 1.7
            ctx.fill(CGRect(x: cx - s * 0.72, y: cy - bh / 2, width: bw, height: bh))
            ctx.fill(CGRect(x: cx + s * 0.14, y: cy - bh / 2, width: bw, height: bh))

        case .rewind:
            drawSymbol("arrow.counterclockwise", tint: tint, size: r * 1.02, center: CGPoint(x: cx, y: cy))

        case .music:
            drawSymbol("music.note", tint: tint, size: r * 1.25, center: CGPoint(x: cx, y: cy))

        case .settings:
            drawSymbol("gearshape.fill", tint: tint, size: r * 1.25, center: CGPoint(x: cx, y: cy))

        case .calibrate:
            // 一横一竖，等长等粗，交点居中
            ctx.setFillColor(tint.cgColor)
            let arm = s * 1.62, th = s * 0.40
            ctx.fill(CGRect(x: cx - arm / 2, y: cy - th / 2, width: arm, height: th))
            ctx.fill(CGRect(x: cx - th / 2, y: cy - arm / 2, width: th, height: arm))

        case .disc:
            let font = UIFont.systemFont(ofSize: r * 0.92, weight: .bold)
            let attrs: [NSAttributedString.Key: Any] = [.font: font, .foregroundColor: tint]
            let str = "盘" as NSString
            let size = str.size(withAttributes: attrs)
            str.draw(at: CGPoint(x: cx - size.width / 2, y: cy - size.height / 2), withAttributes: attrs)

        case .normal:
            let font = UIFont.systemFont(ofSize: r * 0.86, weight: .bold)
            let attrs: [NSAttributedString.Key: Any] = [.font: font, .foregroundColor: tint]
            let str = caption as NSString
            let size = str.size(withAttributes: attrs)
            str.draw(at: CGPoint(x: cx - size.width / 2, y: cy - size.height / 2), withAttributes: attrs)
        }
    }

    private func drawSymbol(_ name: String, tint: UIColor, size: CGFloat, center: CGPoint) {
        let cfg = UIImage.SymbolConfiguration(pointSize: size, weight: .semibold)
        guard let img = UIImage(systemName: name, withConfiguration: cfg)?.withTintColor(tint, renderingMode: .alwaysOriginal) else { return }
        let sz = img.size
        img.draw(in: CGRect(x: center.x - sz.width / 2, y: center.y - sz.height / 2,
                            width: sz.width, height: sz.height))
    }
}
