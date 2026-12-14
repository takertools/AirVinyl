//
//  Skin.swift
//  AirVinyl
//
//  皮肤：只换"外衣"，不动布局。每套皮肤给出背景渐变两端 + 两个强调色，
//  竖屏背景、圆盘进度环、播放键、音量灯、波形已播段都跟着这两组色走。
//

import UIKit

final class Skin {
    static let COUNT = 9

    static let NAMES = [
        "琥珀夜", "深海蓝", "樱粉", "薄荷", "熔岩",
        "石墨灰", "紫罗兰", "赛博青", "暖阳橙"
    ]

    /// {bgTop, bgBot, accentA, accentB}
    private static let PALETTES: [(UInt32, UInt32, UInt32, UInt32)] = [
        (0xFF1A1D24, 0xFF090A0D, 0xFFFFB05C, 0xFFFF5A4E),   // 琥珀夜（默认）
        (0xFF0C2033, 0xFF03080F, 0xFF5CC8FF, 0xFF3B6BFF),   // 深海蓝
        (0xFF2A1620, 0xFF0C0508, 0xFFFF9AC1, 0xFFFF5C8A),   // 樱粉
        (0xFF0E2422, 0xFF04100E, 0xFF7CFFC4, 0xFF2ECC9B),   // 薄荷
        (0xFF2A1210, 0xFF0D0403, 0xFFFF7A45, 0xFFFF3B2E),   // 熔岩
        (0xFF2B2E33, 0xFF111316, 0xFFC9D1DB, 0xFF7C8794),   // 石墨灰
        (0xFF1E1630, 0xFF070410, 0xFFC08CFF, 0xFF8C5CFF),   // 紫罗兰
        (0xFF071E22, 0xFF020A0C, 0xFF34E7E4, 0xFF00B8D4),   // 赛博青
        (0xFF2A1B0C, 0xFF0F0703, 0xFFFFC46B, 0xFFFF7E3B)    // 暖阳橙
    ]

    let name: String
    let bgTop: UIColor
    let bgBot: UIColor
    let accent: UIColor
    let accent2: UIColor

    private init(name: String, bgTop: UInt32, bgBot: UInt32, accent: UInt32, accent2: UInt32) {
        self.name = name
        self.bgTop = UIColor(rgb: bgTop)
        self.bgBot = UIColor(rgb: bgBot)
        self.accent = UIColor(rgb: accent)
        self.accent2 = UIColor(rgb: accent2)
    }

    private static func clamp(_ idx: Int) -> Int {
        (idx < 0 || idx >= COUNT) ? 0 : idx
    }

    static func of(_ idx: Int) -> Skin {
        let p = PALETTES[clamp(idx)]
        return Skin(name: NAMES[clamp(idx)], bgTop: p.0, bgBot: p.1, accent: p.2, accent2: p.3)
    }
}
