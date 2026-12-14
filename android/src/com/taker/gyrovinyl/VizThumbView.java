package com.taker.gyrovinyl;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.TypedValue;
import android.view.View;

/**
 * 极小的可视化预览：给设置页「可视化」列表里 9 种风格各画一个会动的缩略图。
 * 画法和横屏 HUD 一致：极细霓虹线 + 外发光，尺寸约 90×60dp。
 */
public class VizThumbView extends View {

    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final float px;

    private int style = 0;
    private long t0 = System.nanoTime();
    private final float[] bars = new float[96];

    public VizThumbView(Context context) {
        super(context);
        px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1f,
                getResources().getDisplayMetrics());
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeCap(Paint.Cap.ROUND);
        glow.setStyle(Paint.Style.STROKE);
        glow.setStrokeCap(Paint.Cap.ROUND);
        dot.setStyle(Paint.Style.FILL);
    }

    public void setStyle(int s) {
        style = s;
        invalidate();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        t0 = System.nanoTime();
        postInvalidateOnAnimation();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float sec = (System.nanoTime() - t0) / 1.0e9f;
        float cx = w / 2f;
        float cy = h / 2f;
        float unit = Math.min(w, h) * 0.5f;
        float inner = unit * 0.46f;
        float maxLen = unit * 0.42f;

        for (int i = 0; i < bars.length; i++) {
            float a = (float) Math.sin(sec * 1.7f + i * 0.22f) * 0.5f + 0.5f;
            float b = (float) Math.sin(sec * 3.1f + i * 0.55f) * 0.5f + 0.5f;
            bars[i] = 0.15f + 0.85f * (a * 0.6f + b * 0.4f);
        }

        switch (style) {
            case 1:
                drawMirror(canvas, cx, cy, inner, maxLen, sec);
                break;
            case 2:
                drawWaveRing(canvas, cx, cy, inner, maxLen, sec);
                break;
            case 3:
                drawSpiral(canvas, cx, cy, inner, maxLen, sec);
                break;
            case 4:
                drawStar(canvas, cx, cy, inner, maxLen, sec);
                break;
            case 5:
                drawOutline(canvas, cx, cy, inner, maxLen, sec);
                break;
            case 6:
                drawTwin(canvas, cx, cy, inner, maxLen, sec);
                break;
            case 7:
                drawRain(canvas, cx, cy, inner, maxLen, sec);
                break;
            case 8:
                drawPulse(canvas, cx, cy, inner, maxLen, sec);
                break;
            default:
                drawClassic(canvas, cx, cy, inner, maxLen, sec);
                break;
        }
        postInvalidateOnAnimation();
    }

    private void drawClassic(Canvas c, float cx, float cy, float inner, float maxLen, float sec) {
        for (int k = 0; k < 3; k++) {
            float ph = (sec * 0.32f + k * 0.3334f) % 1f;
            ring(c, cx, cy, inner + ph * maxLen, neon(24, 96, 0.5f * (1f - ph) * (1f - ph)), px * 0.35f);
        }
        int n = 48;
        for (int i = 0; i < n; i++) {
            float v = bars[i * 2 % bars.length];
            float ang = -90f + i * (360f / n);
            float r = inner + maxLen * (0.10f + 0.90f * v);
            ray(c, cx, cy, inner, r, ang, neon(i, n, 0.35f + v * 0.6f), px * 0.32f);
        }
        for (int i = 0; i < 36; i++) {
            float ang = sec * 26f + i * 10f;
            ray(c, cx, cy, inner + maxLen * 1.04f, inner + maxLen * 1.16f, ang,
                    0x886FE7FF, px * 0.26f);
        }
    }

    private void drawMirror(Canvas c, float cx, float cy, float inner, float maxLen, float sec) {
        int n = 48;
        for (int i = 0; i < n; i++) {
            float v = bars[i * 2 % bars.length];
            float ang = -90f + i * (360f / n);
            ray(c, cx, cy, inner, inner + maxLen * (0.12f + 0.88f * v), ang,
                    neon(i, n, 0.35f + v * 0.55f), px * 0.32f);
            ray(c, cx, cy, inner, inner - maxLen * 0.42f * (0.10f + 0.90f * v), ang,
                    neon(i, n, 0.14f + v * 0.28f), px * 0.26f);
        }
    }

    private void drawWaveRing(Canvas c, float cx, float cy, float inner, float maxLen, float sec) {
        int n = 48;
        path.reset();
        for (int i = 0; i <= n; i++) {
            int idx = i % n;
            float v = bars[idx * 2 % bars.length];
            float ang = -90f + idx * (360f / n) + sec * 14f;
            float r = inner + maxLen * (0.10f + 0.90f * v);
            float x = cx + (float) Math.cos(Math.toRadians(ang)) * r;
            float y = cy + (float) Math.sin(Math.toRadians(ang)) * r;
            if (i == 0) {
                path.moveTo(x, y);
            } else {
                path.lineTo(x, y);
            }
        }
        path.close();
        neonPath(c, path, 0xFF62E8FF, px * 0.35f);
    }

    private void drawSpiral(Canvas c, float cx, float cy, float inner, float maxLen, float sec) {
        int arms = 3;
        for (int a = 0; a < arms; a++) {
            path.reset();
            int steps = 46;
            for (int i = 0; i <= steps; i++) {
                float t = i / (float) steps;
                float v = bars[((int) (t * 96)) % 96];
                float ang = -90f + a * 120f + sec * 24f + t * 420f;
                float r = inner - maxLen * 0.5f + maxLen * 1.45f * t + maxLen * 0.2f * v * (1f - t * 0.4f);
                float x = cx + (float) Math.cos(Math.toRadians(ang)) * r;
                float y = cy + (float) Math.sin(Math.toRadians(ang)) * r;
                if (i == 0) {
                    path.moveTo(x, y);
                } else {
                    path.lineTo(x, y);
                }
            }
            neonPath(c, path, neon(a, arms, 0.72f), px * 0.32f);
        }
    }

    private void drawStar(Canvas c, float cx, float cy, float inner, float maxLen, float sec) {
        int n = 36;
        for (int i = 0; i < n; i++) {
            float v = bars[i * 2 % bars.length];
            float ang = -90f + i * (360f / n) + sec * 12f;
            float r1 = inner + maxLen * (0.12f + 0.88f * v * v);
            ray(c, cx, cy, inner, r1, ang, neon(i, n, 0.32f + v * 0.5f), px * 0.26f);
            if (v > 0.35f) {
                dot(c, cx + (float) Math.cos(Math.toRadians(ang)) * r1,
                        cy + (float) Math.sin(Math.toRadians(ang)) * r1,
                        neon(i, n, 0.6f + v * 0.4f), px * 0.4f);
            }
        }
    }

    private void drawOutline(Canvas c, float cx, float cy, float inner, float maxLen, float sec) {
        int n = 64;
        for (int layer = 0; layer < 2; layer++) {
            path.reset();
            for (int i = 0; i <= n; i++) {
                int idx = i % n;
                float v = bars[idx * 2 % bars.length];
                float ang = -90f + idx * (360f / n) + (layer == 0 ? sec * 9f : -sec * 7f);
                float r = layer == 0
                        ? inner + maxLen * (0.10f + 0.90f * v)
                        : inner - maxLen * 0.55f * (0.10f + 0.90f * v);
                float x = cx + (float) Math.cos(Math.toRadians(ang)) * r;
                float y = cy + (float) Math.sin(Math.toRadians(ang)) * r;
                if (i == 0) {
                    path.moveTo(x, y);
                } else {
                    path.lineTo(x, y);
                }
            }
            path.close();
            neonPath(c, path, layer == 0 ? 0xFF5EDBFF : 0xFFC06BFF, px * (layer == 0 ? 0.35f : 0.28f));
        }
    }

    private void drawTwin(Canvas c, float cx, float cy, float inner, float maxLen, float sec) {
        int n = 48;
        for (int i = 0; i < n; i++) {
            float v = bars[i * 2 % bars.length];
            float ang = -90f + i * (360f / n) - sec * 32f;
            ray(c, cx, cy, inner, inner + maxLen * (0.10f + 0.90f * v), ang,
                    neon(i, n, 0.35f + v * 0.55f), px * 0.30f);
        }
        for (int i = 0; i < 36; i++) {
            float ang = sec * 42f + i * 10f;
            ray(c, cx, cy, inner * 0.86f, inner * 0.96f, ang, 0x889B7BFF, px * 0.24f);
        }
    }

    private void drawRain(Canvas c, float cx, float cy, float inner, float maxLen, float sec) {
        int n = 48;
        for (int i = 0; i < n; i++) {
            float v = bars[i * 2 % bars.length];
            float ph = (sec * 0.8f + i * 0.0834f) % 1f;
            float ang = -90f + i * (360f / n);
            float r0 = inner + ph * maxLen * 0.85f;
            float len = maxLen * (0.10f + 0.42f * v) * (1f - ph);
            ray(c, cx, cy, r0, r0 + len, ang,
                    neon(i, n, (1f - ph) * (0.30f + v * 0.65f)), px * 0.28f);
        }
    }

    private void drawPulse(Canvas c, float cx, float cy, float inner, float maxLen, float sec) {
        float b = (float) ((Math.sin(sec * 5.0f) + 1f) * 0.5f);
        for (int k = 0; k < 3; k++) {
            float ph = (sec * 0.38f + k * 0.3334f) % 1f;
            ring(c, cx, cy, inner + ph * maxLen * 0.8f,
                    neon(14, 96, 0.45f * (1f - ph)), px * (0.30f + b * 0.3f));
        }
        int n = 24;
        for (int i = 0; i < n; i++) {
            float v = bars[i * 4 % bars.length];
            float ang = -90f + i * (360f / n) + b * 6f;
            float r = inner + maxLen * v * 0.7f;
            ray(c, cx, cy, inner, r, ang, neon(i, n, 0.20f + v * 0.5f), px * 0.28f);
            dot(c, cx + (float) Math.cos(Math.toRadians(ang)) * r,
                    cy + (float) Math.sin(Math.toRadians(ang)) * r,
                    neon(i, n, 0.4f + v * 0.5f), px * (0.35f + b * 0.4f));
        }
    }

    // ------------------------------------------------------------------ 笔法

    private void ray(Canvas c, float cx, float cy, float r0, float r1, float deg,
                     int color, float coreW) {
        double rad = Math.toRadians(deg);
        float cos = (float) Math.cos(rad);
        float sin = (float) Math.sin(rad);
        float x0 = cx + cos * r0;
        float y0 = cy + sin * r0;
        float x1 = cx + cos * r1;
        float y1 = cy + sin * r1;
        glow.setStrokeWidth(coreW * 4.0f);
        glow.setColor(withA(color, 0x22));
        c.drawLine(x0, y0, x1, y1, glow);
        line.setStrokeWidth(coreW);
        line.setColor(color);
        c.drawLine(x0, y0, x1, y1, line);
    }

    private void ring(Canvas c, float cx, float cy, float r, int color, float coreW) {
        glow.setStrokeWidth(coreW * 4.0f);
        glow.setColor(withA(color, 0x22));
        c.drawCircle(cx, cy, r, glow);
        line.setStrokeWidth(coreW);
        line.setColor(color);
        c.drawCircle(cx, cy, r, line);
    }

    private void neonPath(Canvas c, Path p, int color, float coreW) {
        glow.setStrokeWidth(coreW * 4.5f);
        glow.setColor(withA(color, 0x24));
        c.drawPath(p, glow);
        line.setStrokeWidth(coreW);
        line.setColor(color);
        c.drawPath(p, line);
    }

    private void dot(Canvas c, float x, float y, int color, float r) {
        dot.setColor(color);
        c.drawCircle(x, y, r, dot);
    }

    private static int withA(int color, int alpha) {
        return (color & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }

    /** 和横屏 HUD 同一套霓虹配色 */
    private int neon(int index, int count, float alpha) {
        float t = (float) index / Math.max(count - 1, 1);
        float hue = 178f + t * 148f;
        if (hue > 360f) {
            hue -= 360f;
        }
        int a = (int) (alpha * 255f);
        if (a < 0) {
            a = 0;
        }
        if (a > 255) {
            a = 255;
        }
        return Color.HSVToColor(a, new float[]{hue, 0.78f, 1.0f});
    }
}
