//
//  VolSquareView.swift
//  AirVinyl
//
//  方形音量键：亮 = 音量开，暗 = 音量关。只负责画，按下语义由主界面决定。
//

import UIKit

final class VolSquareView: UIView {

    /// 键面相对 View 的内缩：左右两组控件按"可见键面"对齐，而不是按透明边界
    static let FACE_INSET: CGFloat = 0

    var lit: Bool = true { didSet { setNeedsDisplay() } }
    var accent: UIColor = UIColor(rgb: 0xFFFFB05C) { didSet { setNeedsDisplay() } }

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .clear
        isOpaque = false
        isUserInteractionEnabled = true
    }

    required init?(coder: NSCoder) { fatalError() }

    override func draw(_ rect: CGRect) {
        guard let ctx = UIGraphicsGetCurrentContext() else { return }
        let w = bounds.width, h = bounds.height
        guard w > 0, h > 0 else { return }
        let size = min(w, h)
        let cx = w / 2, cy = h / 2

        // 背光：开的时候在方块后面铺一层暖光
        if lit, let g = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(),
                                   colors: [accent.alpha(0.60).cgColor,
                                            accent.alpha(0.33).cgColor,
                                            accent.alpha(0).cgColor] as CFArray,
                                   locations: [0, 0.62, 1]) {
            ctx.drawRadialGradient(g, startCenter: CGPoint(x: cx, y: cy), startRadius: 0,
                                   endCenter: CGPoint(x: cx, y: cy), endRadius: size * 0.50, options: [])
        }

        let inset = VolSquareView.FACE_INSET
        let face = CGRect(x: cx - size / 2 + inset, y: cy - size / 2 + inset,
                          width: size - inset * 2, height: size - inset * 2)
        let r = face.width * 0.18

        // 键面
        ctx.setFillColor((lit ? UIColor(rgb: 0xFF22150A) : UIColor(rgb: 0xFF12151B)).cgColor)
        ctx.addPath(Ui.roundRect(face, radius: r).cgPath)
        ctx.fillPath()
        if lit {
            ctx.setFillColor(accent.alpha(0.20).cgColor)
            ctx.addPath(Ui.roundRect(face, radius: r).cgPath)
            ctx.fillPath()
            ctx.setFillColor(accent.alpha(0.30).cgColor)
            ctx.addPath(Ui.roundRect(face, radius: r).cgPath)
            ctx.fillPath()
        }

        // 描边
        ctx.setLineWidth(1.2)
        ctx.setStrokeColor((lit ? accent.alpha(0.92) : UIColor(white: 1, alpha: 0.18)).cgColor)
        ctx.addPath(Ui.roundRect(face.insetBy(dx: 0.6, dy: 0.6), radius: r).cgPath)
        ctx.strokePath()

        // 键面文字 TAP
        let font = UIFont.systemFont(ofSize: face.width * 0.22, weight: .bold)
        let attrs: [NSAttributedString.Key: Any] = [
            .font: font,
            .foregroundColor: lit ? UIColor(rgb: 0xFFFFF3E2) : UIColor(white: 1, alpha: 0.4),
            .kern: face.width * 0.022
        ]
        let s = "TAP" as NSString
        let ts = s.size(withAttributes: attrs)
        s.draw(at: CGPoint(x: cx - ts.width / 2, y: cy - ts.height / 2), withAttributes: attrs)
    }
}
