package com.taker.gyrovinyl;

/**
 * 皮肤：只换"外衣"，不动布局。每套皮肤给出背景渐变两端 + 两个强调色，
 * 竖屏背景、圆盘进度环、播放键、音量灯、波形已播段都跟着这两组色走。
 */
public final class Skin {

    public static final int COUNT = 9;

    public static final String[] NAMES = {
            "琥珀夜", "深海蓝", "樱粉", "薄荷", "熔岩",
            "石墨灰", "紫罗兰", "赛博青", "暖阳橙"
    };

    /** {bgTop, bgBot, accentA, accentB} */
    private static final int[][] PALETTES = {
            {0xFF1A1D24, 0xFF090A0D, 0xFFFFB05C, 0xFFFF5A4E},   // 琥珀夜（默认）
            {0xFF0C2033, 0xFF03080F, 0xFF5CC8FF, 0xFF3B6BFF},   // 深海蓝
            {0xFF2A1620, 0xFF0C0508, 0xFFFF9AC1, 0xFFFF5C8A},   // 樱粉
            {0xFF0E2422, 0xFF04100E, 0xFF7CFFC4, 0xFF2ECC9B},   // 薄荷
            {0xFF2A1210, 0xFF0D0403, 0xFFFF7A45, 0xFFFF3B2E},   // 熔岩
            {0xFF2B2E33, 0xFF111316, 0xFFC9D1DB, 0xFF7C8794},   // 石墨灰
            {0xFF1E1630, 0xFF070410, 0xFFC08CFF, 0xFF8C5CFF},   // 紫罗兰
            {0xFF071E22, 0xFF020A0C, 0xFF34E7E4, 0xFF00B8D4},   // 赛博青
            {0xFF2A1B0C, 0xFF0F0703, 0xFFFFC46B, 0xFFFF7E3B}    // 暖阳橙
    };

    public final String name;
    public final int bgTop;
    public final int bgBot;
    public final int accent;
    public final int accent2;

    private Skin(String name, int bgTop, int bgBot, int accent, int accent2) {
        this.name = name;
        this.bgTop = bgTop;
        this.bgBot = bgBot;
        this.accent = accent;
        this.accent2 = accent2;
    }

    public static Skin of(int idx) {
        if (idx < 0 || idx >= COUNT) {
            idx = 0;
        }
        int[] p = PALETTES[idx];
        return new Skin(NAMES[idx], p[0], p[1], p[2], p[3]);
    }

    public static int bgTopOf(int idx) {
        return PALETTES[clamp(idx)][0];
    }

    public static int bgBotOf(int idx) {
        return PALETTES[clamp(idx)][1];
    }

    public static int accentOf(int idx) {
        return PALETTES[clamp(idx)][2];
    }

    public static int accent2Of(int idx) {
        return PALETTES[clamp(idx)][3];
    }

    private static int clamp(int idx) {
        if (idx < 0 || idx >= COUNT) {
            return 0;
        }
        return idx;
    }
}
