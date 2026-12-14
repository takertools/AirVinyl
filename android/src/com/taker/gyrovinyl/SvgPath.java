package com.taker.gyrovinyl;

import android.graphics.Path;

/**
 * 极简 SVG path 解析器：把一个 path 的 d 数据转成 android.graphics.Path。
 * 支持 M/m、L/l、H/h、V/v、C/c、S/s、Q/q、T/t、Z/z（绝对坐标与相对坐标）。
 * 只用于把官方 Material Icons 的 24×24 图标画到 Canvas 上，不做其他通用能力。
 */
public final class SvgPath {

    private SvgPath() {
    }

    public static Path parse(String d) {
        Path path = new Path();
        Scanner sc = new Scanner(d);
        float cx = 0f, cy = 0f;      // 当前点
        float sx = 0f, sy = 0f;      // 子路径起点
        float pcx = 0f, pcy = 0f;    // 上一个控制点（用于 S / T 的镜像）
        char prev = 0;
        boolean lastCubic = false;
        boolean lastQuad = false;

        while (true) {
            sc.skipWs();
            if (!sc.has()) {
                break;
            }
            char cmd;
            if (sc.cmdAhead()) {
                cmd = sc.nextCmd();
            } else if (prev != 0) {
                cmd = prev;
            } else {
                break;
            }
            char u = Character.toUpperCase(cmd);
            boolean rel = Character.isLowerCase(cmd);

            if (u == 'Z') {
                path.close();
                cx = sx;
                cy = sy;
                prev = 0;
                lastCubic = false;
                lastQuad = false;
                continue;
            }

            int arity = arity(u);
            if (arity < 0 || !sc.numAhead()) {
                break;
            }

            float[] a = new float[arity];
            for (int i = 0; i < arity; i++) {
                a[i] = sc.nextNum();
            }

            switch (u) {
                case 'M': {
                    float x = rel ? cx + a[0] : a[0];
                    float y = rel ? cy + a[1] : a[1];
                    path.moveTo(x, y);
                    cx = x;
                    cy = y;
                    sx = x;
                    sy = y;
                    prev = rel ? 'l' : 'L';
                    lastCubic = false;
                    lastQuad = false;
                    break;
                }
                case 'L': {
                    float x = rel ? cx + a[0] : a[0];
                    float y = rel ? cy + a[1] : a[1];
                    path.lineTo(x, y);
                    cx = x;
                    cy = y;
                    lastCubic = false;
                    lastQuad = false;
                    break;
                }
                case 'H': {
                    float x = rel ? cx + a[0] : a[0];
                    path.lineTo(x, cy);
                    cx = x;
                    lastCubic = false;
                    lastQuad = false;
                    break;
                }
                case 'V': {
                    float y = rel ? cy + a[0] : a[0];
                    path.lineTo(cx, y);
                    cy = y;
                    lastCubic = false;
                    lastQuad = false;
                    break;
                }
                case 'C': {
                    float x1 = rel ? cx + a[0] : a[0];
                    float y1 = rel ? cy + a[1] : a[1];
                    float x2 = rel ? cx + a[2] : a[2];
                    float y2 = rel ? cy + a[3] : a[3];
                    float x = rel ? cx + a[4] : a[4];
                    float y = rel ? cy + a[5] : a[5];
                    path.cubicTo(x1, y1, x2, y2, x, y);
                    pcx = x2;
                    pcy = y2;
                    cx = x;
                    cy = y;
                    lastCubic = true;
                    lastQuad = false;
                    break;
                }
                case 'S': {
                    float x1 = lastCubic ? 2f * cx - pcx : cx;
                    float y1 = lastCubic ? 2f * cy - pcy : cy;
                    float x2 = rel ? cx + a[0] : a[0];
                    float y2 = rel ? cy + a[1] : a[1];
                    float x = rel ? cx + a[2] : a[2];
                    float y = rel ? cy + a[3] : a[3];
                    path.cubicTo(x1, y1, x2, y2, x, y);
                    pcx = x2;
                    pcy = y2;
                    cx = x;
                    cy = y;
                    lastCubic = true;
                    lastQuad = false;
                    break;
                }
                case 'Q': {
                    float x1 = rel ? cx + a[0] : a[0];
                    float y1 = rel ? cy + a[1] : a[1];
                    float x = rel ? cx + a[2] : a[2];
                    float y = rel ? cy + a[3] : a[3];
                    path.quadTo(x1, y1, x, y);
                    pcx = x1;
                    pcy = y1;
                    cx = x;
                    cy = y;
                    lastQuad = true;
                    lastCubic = false;
                    break;
                }
                case 'T': {
                    float x1 = lastQuad ? 2f * cx - pcx : cx;
                    float y1 = lastQuad ? 2f * cy - pcy : cy;
                    float x = rel ? cx + a[0] : a[0];
                    float y = rel ? cy + a[1] : a[1];
                    path.quadTo(x1, y1, x, y);
                    pcx = x1;
                    pcy = y1;
                    cx = x;
                    cy = y;
                    lastQuad = true;
                    lastCubic = false;
                    break;
                }
                default:
                    break;
            }
            // 隐式重复：M 之后的数字对按 L 处理，其余命令重复自身
            prev = (u == 'M') ? (rel ? 'l' : 'L') : cmd;
        }
        return path;
    }

    private static int arity(char u) {
        switch (u) {
            case 'M':
            case 'L':
            case 'T':
                return 2;
            case 'H':
            case 'V':
                return 1;
            case 'C':
                return 6;
            case 'S':
            case 'Q':
                return 4;
            case 'Z':
                return 0;
            default:
                return -1;
        }
    }

    private static final class Scanner {
        private final String s;
        private int i = 0;

        Scanner(String s) {
            this.s = s;
        }

        boolean has() {
            return i < s.length();
        }

        void skipWs() {
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == ' ' || c == ',' || c == '\t' || c == '\n' || c == '\r') {
                    i++;
                } else {
                    break;
                }
            }
        }

        boolean cmdAhead() {
            skipWs();
            return i < s.length() && Character.isLetter(s.charAt(i));
        }

        char nextCmd() {
            skipWs();
            return s.charAt(i++);
        }

        boolean numAhead() {
            skipWs();
            if (i >= s.length()) {
                return false;
            }
            char c = s.charAt(i);
            return c == '-' || c == '+' || c == '.' || Character.isDigit(c);
        }

        float nextNum() {
            skipWs();
            int st = i;
            if (i < s.length() && (s.charAt(i) == '-' || s.charAt(i) == '+')) {
                i++;
            }
            while (i < s.length() && Character.isDigit(s.charAt(i))) {
                i++;
            }
            if (i < s.length() && s.charAt(i) == '.') {
                i++;
                while (i < s.length() && Character.isDigit(s.charAt(i))) {
                    i++;
                }
            }
            if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                i++;
                if (i < s.length() && (s.charAt(i) == '-' || s.charAt(i) == '+')) {
                    i++;
                }
                while (i < s.length() && Character.isDigit(s.charAt(i))) {
                    i++;
                }
            }
            if (i <= st) {
                return 0f;
            }
            try {
                return Float.parseFloat(s.substring(st, i));
            } catch (Throwable t) {
                return 0f;
            }
        }
    }
}
