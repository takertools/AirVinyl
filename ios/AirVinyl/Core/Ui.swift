//
//  Ui.swift
//  AirVinyl
//
//  纯 UIKit 的小工具：颜色、dp 换算、渐变、圆角按钮底。安卓版里 px/dp 的用法
//  在这里统一换成 pt，比例基本可以直接沿用（1dp ≈ 1pt 视觉密度接近）。
//

import UIKit

extension UIColor {
    convenience init(rgb: UInt32, alpha: CGFloat = 1.0) {
        let r = CGFloat((rgb >> 16) & 0xFF) / 255.0
        let g = CGFloat((rgb >> 8) & 0xFF) / 255.0
        let b = CGFloat(rgb & 0xFF) / 255.0
        let a = CGFloat((rgb >> 24) & 0xFF) / 255.0
        self.init(red: r, green: g, blue: b, alpha: alpha * (a > 0 ? a : 1.0))
    }

    /// 只改透明度，保留 RGB
    func alpha(_ a: CGFloat) -> UIColor {
        var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0, al: CGFloat = 0
        getRed(&r, green: &g, blue: &b, alpha: &al)
        return UIColor(red: r, green: g, blue: b, alpha: a)
    }
}

enum Ui {
    /// 全局固定色板（不随皮肤变化的部分）
    static let text = UIColor(white: 0.88, alpha: 1.0)
    static let textDim = UIColor(white: 1.0, alpha: 0.42)
    static let bgCard = UIColor(white: 1.0, alpha: 0.055)
    static let stroke = UIColor(white: 1.0, alpha: 0.10)
    static let volOn = UIColor(rgb: 0xFFFFB05C)
    static let volOff = UIColor(white: 1.0, alpha: 0.12)
    static let cueColors: [UIColor] = [
        UIColor(rgb: 0xFF4A90D9), UIColor(rgb: 0xFFE9A23B),
        UIColor(rgb: 0xFF57B86B), UIColor(rgb: 0xFFD9564C)
    ]

    static func font(_ size: CGFloat, bold: Bool = false) -> UIFont {
        bold ? UIFont.systemFont(ofSize: size, weight: .semibold)
             : UIFont.systemFont(ofSize: size, weight: .regular)
    }

    /// 竖直渐变（顶部到 3/4 处结束，底部保持最深色）
    static func bgGradient(_ skin: Skin, in rect: CGRect) -> CGGradient? {
        let colors = [skin.bgTop.cgColor, skin.bgBot.cgColor] as CFArray
        return CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(),
                          colors: colors, locations: [0, 0.78])
    }

    static func drawBg(_ skin: Skin, in rect: CGRect, ctx: CGContext) {
        guard let g = bgGradient(skin, in: rect) else { return }
        ctx.drawLinearGradient(g, start: CGPoint(x: rect.midX, y: rect.minY),
                               end: CGPoint(x: rect.midX, y: rect.maxY), options: [])
    }

    static func roundRect(_ rect: CGRect, radius: CGFloat) -> UIBezierPath {
        UIBezierPath(roundedRect: rect, cornerRadius: radius)
    }
}
