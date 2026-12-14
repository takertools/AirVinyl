package com.taker.gyrovinyl;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.View;

import java.util.Locale;

/**
 * 横屏「盘动」HUD：正中只有歌名与实时数据，背后一圈可视化在跳。
 * 可视化有 9 种风格，全部用"极细霓虹线"画法：一条细亮芯 + 两圈低透明外发光，
 * 既细又不糊，像 DJ 软件的示波屏。
 */
public class LandscapeHudView extends View {

    public static final int STYLE_COUNT = 9;
    public static final String[] STYLE_NAMES = {
            "霓虹放射", "镜像双环", "流体波浪", "螺旋星云", "星爆",
            "示波轮廓", "双环对转", "霓虹落雨", "低频脉冲"
    };

    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint neonPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint scrimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dataPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint diagPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float px;

    private float[] bands = new float[AudioEngine.BAND_COUNT];
    /** 显示用的平滑值：上冲快、回落慢，看起来才有"跳"的感觉 */
    private final float[] smoothPrev = new float[AudioEngine.BAND_COUNT];
    /** 把 24 段插值成 144 份，细线才够密 */
    private static final int NB = 144;
    private final float[] barVals = new float[NB];
    private final Path wavePath = new Path();

    private int style = 0;

    private String title = "未载入唱片";
    private String line1 = "倍速 +0.00×     ω +0.000     +0.00 RPM";
    private String line2 = "00:00 / 00:00   33⅓ RPM";
    private String line3 = "盘动 · 转手机播放";
    private String diagLine1 = "";
    private String diagLine2 = "";

    private RadialGradient glowShader;
    private RadialGradient scrimShader;
    private float cachedUnit = -1f;

    public LandscapeHudView(Context context) {
        super(context);
        px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1f,
                getResources().getDisplayMetrics());

        neonPaint.setStyle(Paint.Style.STROKE);
        neonPaint.setStrokeCap(Paint.Cap.ROUND);
        neonPaint.setStrokeJoin(Paint.Join.ROUND);
        glowPaint.setStyle(Paint.Style.STROKE);
        glowPaint.setStrokeCap(Paint.Cap.ROUND);
        glowPaint.setStrokeJoin(Paint.Join.ROUND);
        fillPaint.setStyle(Paint.Style.FILL);

        titlePaint.setTextAlign(Paint.Align.CENTER);
        titlePaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        titlePaint.setColor(0xF7F3F4F6);

        dataPaint.setTextAlign(Paint.Align.CENTER);
        dataPaint.setTypeface(Typeface.MONOSPACE);
        dataPaint.setColor(0xF29FB0C2);

        dimPaint.setTextAlign(Paint.Align.CENTER);
        dimPaint.setColor(0xEB8A909B);

        diagPaint.setTextAlign(Paint.Align.CENTER);
        diagPaint.setTypeface(Typeface.MONOSPACE);
        diagPaint.setColor(0xA38A909B);
        diagPaint.setShadowLayer(px * 2.5f, 0f, 0f, 0xF20A0B0E);
    }

    public void setStyle(int s) {
        if (s < 0 || s >= STYLE_COUNT) s = 0;
        if (this.style != s) {
            this.style = s;
            invalidate();
        }
    }

    public int getStyle() {
        return style;
    }

    public void setDebug(String l1, String l2) {
        diagLine1 = l1 == null ? "" : l1;
        diagLine2 = l2 == null ? "" : l2;
    }

    public void setBands(float[] b) {
        if (b != null) {
            bands = b;
        }
    }

    public void setTitle(String t) {
        title = (t == null || t.length() == 0) ? "未载入唱片" : t;
    }

    public void setState(double rate, double omega, double rpm,
                         double posMs, double durMs, boolean base45, boolean normalMode) {
        line1 = String.format(Locale.US, "倍速 %+.2f×   ω %+.3f   %+.2f RPM", rate, omega, rpm);
        line2 = String.format(Locale.US, "%s / %s   %s RPM",
                fmt(posMs), fmt(durMs), base45 ? "45" : "33⅓");
        line3 = normalMode ? "正常播放 1.0×" : "盘动 · 转手机播放";
    }

    private String fmt(double ms) {
        if (ms < 0 || Double.isNaN(ms)) {
            ms = 0;
        }
        int total = (int) (ms / 1000.0);
        return String.format(Locale.US, "%02d:%02d", total / 60, total % 60);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float cx = w / 2f;
        float cy = h / 2f;
        float unit = Math.min(w, h);

        if (Math.abs(cachedUnit - unit) > 0.5f) {
            glowShader = new RadialGradient(cx, cy, unit * 0.62f,
                    new int[]{0x1A4FC3FF, 0x00B14DFF}, new float[]{0f, 1f},
                    Shader.TileMode.CLAMP);
            scrimShader = new RadialGradient(cx, cy, unit * 0.325f,
                    new int[]{0xF20A0B0E, 0xCC0A0B0E, 0x000A0B0E},
                    new float[]{0f, 0.76f, 1f}, Shader.TileMode.CLAMP);
            cachedUnit = unit;
        }

        glowPaint.setShader(glowShader);
        canvas.drawCircle(cx, cy, unit * 0.62f, glowPaint);
        glowPaint.setShader(null);

        float inner = unit * 0.315f;
        float maxLen = unit * 0.135f;
        float sec = (System.nanoTime() % 8000000000L) / 1e9f;

        updateSmoothing();

        switch (style) {
            case 1:
                drawMirror(canvas, cx, cy, inner, maxLen, unit, sec);
                break;
            case 2:
                drawWaveRing(canvas, cx, cy, inner, maxLen, unit, sec);
                break;
            case 3:
                drawSpiral(canvas, cx, cy, inner, maxLen, unit, sec);
                break;
            case 4:
                drawStarburst(canvas, cx, cy, inner, maxLen, unit, sec);
                break;
            case 5:
                drawOutline(canvas, cx, cy, inner, maxLen, unit, sec);
                break;
            case 6:
                drawCounter(canvas, cx, cy, inner, maxLen, unit, sec);
                break;
            case 7:
                drawNeonRain(canvas, cx, cy, inner, maxLen, unit, sec);
                break;
            case 8:
                drawPulse(canvas, cx, cy, inner, maxLen, unit, sec);
                break;
            default:
                drawClassic(canvas, cx, cy, inner, maxLen, unit, sec);
                break;
        }

        // 中央暗底，保证文字压得住可视化
        scrimPaint.setShader(scrimShader);
        canvas.drawCircle(cx, cy, unit * 0.325f, scrimPaint);
        scrimPaint.setShader(null);

        float ty = cy - unit * 0.014f;
        float ts = Math.max(unit * 0.052f, px * 13f);
        titlePaint.setTextSize(ts);
        canvas.drawText(title, cx, ty - ts * 0.62f, titlePaint);

        float fs = Math.max(unit * 0.033f, px * 9f);
        dataPaint.setTextSize(fs);
        canvas.drawText(line1, cx, ty + fs * 1.0f, dataPaint);
        canvas.drawText(line2, cx, ty + fs * 2.35f, dataPaint);

        dimPaint.setTextSize(fs);
        canvas.drawText(line3, cx, ty + fs * 3.7f, dimPaint);

        float dsz = Math.max(px * 7.0f, unit * 0.020f);
        diagPaint.setTextSize(dsz);
        float dbase = h - px * 5f;
        if (diagLine2.length() > 0) {
            canvas.drawText(diagLine2, cx, dbase, diagPaint);
            canvas.drawText(diagLine1, cx, dbase - dsz * 1.35f, diagPaint);
        } else if (diagLine1.length() > 0) {
            canvas.drawText(diagLine1, cx, dbase, diagPaint);
        }
    }

    // ------------------------------------------------------------ 细霓虹线画法

    /** 细亮芯 + 两圈低透明外发光，线宽基本在 0.4~0.7dp */
    private void neonLine(Canvas c, float x0, float y0, float x1, float y1,
                          int color, float coreW) {
        glowPaint.setStrokeWidth(coreW * 5.0f);
        glowPaint.setColor(withAlpha(color, 0x14));
        c.drawLine(x0, y0, x1, y1, glowPaint);
        glowPaint.setStrokeWidth(coreW * 2.2f);
        glowPaint.setColor(withAlpha(color, 0x30));
        c.drawLine(x0, y0, x1, y1, glowPaint);
        neonPaint.setStrokeWidth(coreW);
        neonPaint.setColor(color);
        c.drawLine(x0, y0, x1, y1, neonPaint);
    }

    private void neonCircle(Canvas c, float cx, float cy, float r, int color, float coreW) {
        glowPaint.setStrokeWidth(coreW * 5.0f);
        glowPaint.setColor(withAlpha(color, 0x12));
        c.drawCircle(cx, cy, r, glowPaint);
        glowPaint.setStrokeWidth(coreW * 2.2f);
        glowPaint.setColor(withAlpha(color, 0x2E));
        c.drawCircle(cx, cy, r, glowPaint);
        neonPaint.setStrokeWidth(coreW);
        neonPaint.setColor(color);
        c.drawCircle(cx, cy, r, neonPaint);
    }

    private void neonPath(Canvas c, Path p, int color, float coreW) {
        glowPaint.setStrokeWidth(coreW * 5.0f);
        glowPaint.setColor(withAlpha(color, 0x14));
        c.drawPath(p, glowPaint);
        glowPaint.setStrokeWidth(coreW * 2.4f);
        glowPaint.setColor(withAlpha(color, 0x2C));
        c.drawPath(p, glowPaint);
        neonPaint.setStrokeWidth(coreW);
        neonPaint.setColor(color);
        c.drawPath(p, neonPaint);
    }

    private void neonDot(Canvas c, float x, float y, int color, float coreR, float glowA) {
        fillPaint.setColor(withAlpha(color, (int) (glowA * 255)));
        c.drawCircle(x, y, coreR * 3.4f, fillPaint);
        fillPaint.setColor(color);
        c.drawCircle(x, y, coreR, fillPaint);
    }

    private static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }

    // ------------------------------------------------------------ 数据准备

    private void updateSmoothing() {
        int use = Math.min(bands == null ? 0 : bands.length, smoothPrev.length);
        for (int i = 0; i < use; i++) {
            float raw = bands[i];
            if (raw < 0f) raw = 0f;
            if (raw > 1f) raw = 1f;
            raw = Math.min(1f, raw * 1.15f);
            float prev = smoothPrev[i];
            smoothPrev[i] = raw > prev ? raw : prev * 0.55f + raw * 0.45f;
        }
        if (use <= 0) {
            for (int i = 0; i < NB; i++) barVals[i] = 0f;
            return;
        }
        for (int i = 0; i < NB; i++) {
            float t = i * use / (float) NB;
            int a = (int) Math.floor(t);
            if (a >= use) a = use - 1;
            int b2 = (a + 1) % use;
            float f = t - (float) Math.floor(t);
            barVals[i] = smoothPrev[a] * (1f - f) + smoothPrev[b2] * f;
        }
    }

    private float bass() {
        int use = Math.min(bands == null ? 0 : bands.length, smoothPrev.length);
        if (use <= 0) return 0f;
        int k = Math.max(1, use / 6);
        float s = 0f;
        for (int i = 0; i < k; i++) s += smoothPrev[i];
        return Math.min(1f, s / k);
    }

    /** 霓虹配色：低温段偏青蓝、高温段偏紫粉，两端都在冷色区间，整体够"赛博" */
    private int neonColor(int index, int count, float alpha) {
        float t = (float) index / Math.max(count - 1, 1);
        float hue = 178f + t * 148f;                       // 青 → 蓝 → 紫 → 品红
        if (hue > 360f) hue -= 360f;
        float sat = 0.72f + t * 0.20f;
        int a = (int) (alpha * 255f);
        if (a < 0) a = 0;
        if (a > 255) a = 255;
        return Color.HSVToColor(a, new float[]{hue, Math.min(1f, sat), 1.0f});
    }

    // ------------------------------------------------------------ 9 种风格

    /** 0 霓虹放射：极细谱线 + 三层外扩波纹 + 旋转刻度 */
    private void drawClassic(Canvas c, float cx, float cy, float inner, float maxLen,
                             float unit, float sec) {
        for (int k = 0; k < 3; k++) {
            float phase = (sec * 0.34f + k * 0.3334f) % 1f;
            float rr = inner + phase * maxLen;
            float fade = (1f - phase) * (1f - phase);
            neonCircle(c, cx, cy, rr, neonColor(24, 144, 0.5f * fade), px * 0.5f);
        }

        int n = NB;
        float coreW = Math.max(px * 0.42f, unit / n * 0.55f);
        for (int i = 0; i < n; i++) {
            float v = barVals[i];
            float breathe = 0.5f + 0.5f * (float) Math.sin(sec * (float) (Math.PI * 2) * 0.8f + i * 0.36f);
            float shape = (float) Math.pow(v, 0.70f);
            float len = unit * 0.010f + (0.10f + 0.90f * shape) * maxLen
                    + breathe * v * unit * 0.008f;
            float ang = -90f + i * (360f / n);
            float cos = (float) Math.cos(Math.toRadians(ang));
            float sin = (float) Math.sin(Math.toRadians(ang));
            neonLine(c, cx + cos * inner, cy + sin * inner,
                    cx + cos * (inner + len), cy + sin * (inner + len),
                    neonColor(i, n, 0.35f + v * 0.65f), coreW);
            if (v > 0.22f) {
                neonDot(c, cx + cos * (inner + len), cy + sin * (inner + len),
                        neonColor(i, n, 0.55f + v * 0.45f), px * 0.7f, 0.18f + v * 0.30f);
            }
        }

        float outer = inner + maxLen + unit * 0.014f;
        int ticks = 96;
        float rotDeg = sec * 24f;
        for (int i = 0; i < ticks; i++) {
            float ang = (float) Math.toRadians(rotDeg + i * (360f / ticks));
            float cos = (float) Math.cos(ang);
            float sin = (float) Math.sin(ang);
            float len = unit * (i % 8 == 0 ? 0.020f : 0.010f);
            neonLine(c, cx + cos * outer, cy + sin * outer,
                    cx + cos * (outer + len), cy + sin * (outer + len),
                    i % 8 == 0 ? 0xFF6FE7FF : 0x88A9C8FF,
                    px * (i % 8 == 0 ? 0.6f : 0.35f));
        }
    }

    /** 1 镜像双环：外圈向外、内侧向内，两条细环对撞 */
    private void drawMirror(Canvas c, float cx, float cy, float inner, float maxLen,
                            float unit, float sec) {
        int n = NB;
        float coreW = Math.max(px * 0.40f, unit / n * 0.52f);
        float breathe = 0.5f + 0.5f * (float) Math.sin(sec * (float) (Math.PI * 2) * 0.55f);
        for (int i = 0; i < n; i++) {
            float v = barVals[i];
            float ang = -90f + i * (360f / n);
            float cos = (float) Math.cos(Math.toRadians(ang));
            float sin = (float) Math.sin(Math.toRadians(ang));
            float outLen = maxLen * (0.10f + 0.90f * v);
            float inLen = maxLen * 0.42f * (0.08f + 0.92f * v) + unit * 0.008f * breathe;

            neonLine(c, cx + cos * inner, cy + sin * inner,
                    cx + cos * (inner + outLen), cy + sin * (inner + outLen),
                    neonColor(i, n, 0.34f + v * 0.62f), coreW);
            neonLine(c, cx + cos * inner, cy + sin * inner,
                    cx + cos * (inner - inLen), cy + sin * (inner - inLen),
                    neonColor(i, n, 0.16f + v * 0.34f), coreW * 0.85f);
        }

        for (int k = 0; k < 3; k++) {
            float phase = (sec * 0.55f + k * 0.3334f) % 1f;
            float rr = inner + phase * maxLen * 1.15f;
            neonCircle(c, cx, cy, rr, neonColor(72, 144, 0.34f * (1f - phase)), px * 0.4f);
        }
    }

    /** 2 流体波浪：频谱连成一条流动的闭合霓虹曲线 */
    private void drawWaveRing(Canvas c, float cx, float cy, float inner, float maxLen,
                              float unit, float sec) {
        int n = NB;
        wavePath.reset();
        for (int i = 0; i <= n; i++) {
            int idx = i % n;
            float v = barVals[idx];
            float ang = -90f + idx * (360f / n) + sec * 16f;
            float r = inner + unit * 0.014f + maxLen * (0.08f + 0.92f * v)
                    + unit * 0.006f * (float) Math.sin(sec * 3f + idx * 0.12f);
            float x = cx + (float) Math.cos(Math.toRadians(ang)) * r;
            float y = cy + (float) Math.sin(Math.toRadians(ang)) * r;
            if (i == 0) wavePath.moveTo(x, y);
            else wavePath.lineTo(x, y);
        }
        wavePath.close();
        neonPath(c, wavePath, 0xFF62E8FF, px * 0.55f);

        // 内侧第二圈反相的细波浪，两层交叠像水纹
        wavePath.reset();
        for (int i = 0; i <= n; i++) {
            int idx = i % n;
            float v = barVals[idx];
            float ang = -90f + idx * (360f / n) - sec * 11f;
            float r = inner - unit * 0.010f - maxLen * 0.30f * (0.10f + 0.90f * v);
            float x = cx + (float) Math.cos(Math.toRadians(ang)) * r;
            float y = cy + (float) Math.sin(Math.toRadians(ang)) * r;
            if (i == 0) wavePath.moveTo(x, y);
            else wavePath.lineTo(x, y);
        }
        wavePath.close();
        neonPath(c, wavePath, 0xFFB47BFF, px * 0.45f);

        int ticks = 64;
        float outer = inner + unit * 0.004f;
        for (int i = 0; i < ticks; i++) {
            float ang = (float) Math.toRadians(-sec * 30f + i * (360f / ticks));
            float cos = (float) Math.cos(ang);
            float sin = (float) Math.sin(ang);
            neonLine(c, cx + cos * (outer - unit * 0.008f), cy + sin * (outer - unit * 0.008f),
                    cx + cos * outer, cy + sin * outer, 0x66BFE9FF, px * 0.3f);
        }
    }

    /** 3 螺旋星云：多条细螺旋臂，随频谱粗细呼吸 */
    private void drawSpiral(Canvas c, float cx, float cy, float inner, float maxLen,
                            float unit, float sec) {
        int arms = 4;
        int steps = 130;
        float rot = sec * 24f;
        for (int a = 0; a < arms; a++) {
            wavePath.reset();
            for (int i = 0; i <= steps; i++) {
                float t = i / (float) steps;
                int idx = (int) (t * NB) % NB;
                float v = barVals[idx];
                float ang = -90f + a * (360f / arms) + rot + t * 520f;
                float r = inner - maxLen * 0.55f + (maxLen * 1.55f) * t
                        + unit * 0.020f * v * (1f - t * 0.4f);
                float x = cx + (float) Math.cos(Math.toRadians(ang)) * r;
                float y = cy + (float) Math.sin(Math.toRadians(ang)) * r;
                if (i == 0) wavePath.moveTo(x, y);
                else wavePath.lineTo(x, y);
            }
            neonPath(c, wavePath, neonColor(a, arms, 0.55f + 0.25f * bass()), px * 0.55f);
        }

        // 中心一圈随低频明灭的细光环
        float b = bass();
        neonCircle(c, cx, cy, inner - maxLen * 0.55f,
                neonColor(40, 144, 0.35f + b * 0.45f), px * 0.45f);

        int n = NB;
        for (int i = 0; i < n; i += 2) {
            float v = barVals[i];
            float ang = -90f + i * (360f / n) - rot * 0.7f;
            float cos = (float) Math.cos(Math.toRadians(ang));
            float sin = (float) Math.sin(Math.toRadians(ang));
            float len = unit * 0.010f + maxLen * 0.22f * v;
            neonLine(c, cx + cos * (inner + maxLen * 0.82f), cy + sin * (inner + maxLen * 0.82f),
                    cx + cos * (inner + maxLen * 0.82f + len),
                    cy + sin * (inner + maxLen * 0.82f + len),
                    neonColor(i, n, 0.18f + v * 0.32f), px * 0.32f);
        }
    }

    /** 4 星爆：细长射线 + 顶端亮点，低频顶起星芒 */
    private void drawStarburst(Canvas c, float cx, float cy, float inner, float maxLen,
                               float unit, float sec) {
        int n = 120;
        float rot = sec * 12f;
        for (int i = 0; i < n; i++) {
            float v = barVals[(i * NB / n) % NB];
            float ang = -90f + i * (360f / n) + rot;
            float cos = (float) Math.cos(Math.toRadians(ang));
            float sin = (float) Math.sin(Math.toRadians(ang));
            float len = unit * 0.010f + maxLen * (0.08f + 0.92f * v * v);
            float x1 = cx + cos * (inner + len);
            float y1 = cy + sin * (inner + len);
            neonLine(c, cx + cos * inner, cy + sin * inner, x1, y1,
                    neonColor(i, n, 0.30f + v * 0.42f), px * 0.34f);
            if (v > 0.08f) {
                neonDot(c, x1, y1, neonColor(i, n, 0.55f + v * 0.45f),
                        px * (0.5f + v * 1.3f), 0.10f + v * 0.35f);
            }
        }
        for (int k = 0; k < 2; k++) {
            float phase = (sec * 0.5f + k * 0.5f) % 1f;
            neonCircle(c, cx, cy, inner + phase * maxLen * 1.1f,
                    neonColor(30, 144, 0.30f * (1f - phase)), px * 0.4f);
        }
    }

    /** 5 示波轮廓：两层细轮廓线，外圈是实时包络，内圈是低频频谱 */
    private void drawOutline(Canvas c, float cx, float cy, float inner, float maxLen,
                             float unit, float sec) {
        int n = NB;
        wavePath.reset();
        for (int i = 0; i <= n; i++) {
            int idx = i % n;
            float v = barVals[idx];
            float ang = -90f + idx * (360f / n) + sec * 9f;
            float r = inner + maxLen * (0.06f + 0.94f * v);
            float x = cx + (float) Math.cos(Math.toRadians(ang)) * r;
            float y = cy + (float) Math.sin(Math.toRadians(ang)) * r;
            if (i == 0) wavePath.moveTo(x, y);
            else wavePath.lineTo(x, y);
        }
        wavePath.close();
        neonPath(c, wavePath, 0xFF5EDBFF, px * 0.5f);

        wavePath.reset();
        int m = 72;
        for (int i = 0; i <= m; i++) {
            int idx = (i * NB / m) % NB;
            float v = barVals[idx];
            float ang = 90f + idx * (360f / NB) - sec * 7f;
            float r = inner - unit * 0.010f - maxLen * 0.62f * (0.08f + 0.92f * v);
            float x = cx + (float) Math.cos(Math.toRadians(ang)) * r;
            float y = cy + (float) Math.sin(Math.toRadians(ang)) * r;
            if (i == 0) wavePath.moveTo(x, y);
            else wavePath.lineTo(x, y);
        }
        wavePath.close();
        neonPath(c, wavePath, 0xFFC06BFF, px * 0.42f);

        // 一条随低频轻颤的基线，把两层轮廓"缝"在一起
        neonCircle(c, cx, cy, inner, 0x66E0F4FF, px * 0.3f);
    }

    /** 6 双环对转：外圈谱线与内圈细刻度反向旋转 */
    private void drawCounter(Canvas c, float cx, float cy, float inner, float maxLen,
                             float unit, float sec) {
        int n = NB;
        float rot = -sec * 32f;
        float coreW = Math.max(px * 0.38f, unit / n * 0.5f);
        for (int i = 0; i < n; i++) {
            float v = barVals[i];
            float ang = -90f + i * (360f / n) + rot;
            float cos = (float) Math.cos(Math.toRadians(ang));
            float sin = (float) Math.sin(Math.toRadians(ang));
            float len = maxLen * (0.08f + 0.92f * v);
            neonLine(c, cx + cos * inner, cy + sin * inner,
                    cx + cos * (inner + len), cy + sin * (inner + len),
                    neonColor(i, n, 0.32f + v * 0.60f), coreW);
        }
        int n2 = 96;
        float rot2 = sec * 42f;
        for (int i = 0; i < n2; i++) {
            float ang = (float) Math.toRadians(rot2 + i * (360f / n2));
            float cos = (float) Math.cos(ang);
            float sin = (float) Math.sin(ang);
            float r0 = inner - unit * 0.006f;
            float len = unit * (i % 8 == 0 ? 0.018f : 0.009f);
            neonLine(c, cx + cos * r0, cy + sin * r0,
                    cx + cos * (r0 - len), cy + sin * (r0 - len),
                    i % 8 == 0 ? 0xFF9B7BFF : 0x669FC8FF,
                    px * (i % 8 == 0 ? 0.45f : 0.28f));
        }
        neonCircle(c, cx, cy, inner + maxLen + unit * 0.012f, 0x55D07BFF, px * 0.35f);
    }

    /** 7 霓虹落雨：细长雨线从内圈向外滑落，尾巴随音量变长 */
    private void drawNeonRain(Canvas c, float cx, float cy, float inner, float maxLen,
                              float unit, float sec) {
        int n = NB;
        for (int i = 0; i < n; i++) {
            float v = barVals[i];
            float phase = (sec * 0.55f + i * 0.13f) % 1f;
            float ang = -90f + i * (360f / n);
            float cos = (float) Math.cos(Math.toRadians(ang));
            float sin = (float) Math.sin(Math.toRadians(ang));
            float head = inner + phase * maxLen * 1.2f;
            float tail = Math.max(inner, head - maxLen * (0.12f + 0.62f * v));
            float alpha = Math.min(1f, 0.18f + v * 0.82f) * (1f - phase * 0.65f);
            neonLine(c, cx + cos * tail, cy + sin * tail,
                    cx + cos * head, cy + sin * head,
                    neonColor(i, n, alpha * 0.72f), px * (0.30f + v * 0.35f));
            if (v > 0.10f && phase < 0.55f) {
                neonDot(c, cx + cos * head, cy + sin * head,
                        neonColor(i, n, alpha), px * 0.55f, 0.12f + v * 0.20f);
            }
        }
        float b = bass();
        neonCircle(c, cx, cy, inner - unit * 0.008f,
                neonColor(10, 144, 0.32f + b * 0.42f), px * (0.36f + b * 0.45f));
    }

    /** 8 低频脉冲：两圈向外扩散的细环 + 四向低频射线 */
    private void drawPulse(Canvas c, float cx, float cy, float inner, float maxLen,
                           float unit, float sec) {
        float b = bass();
        float breathe = 0.5f + 0.5f * (float) Math.sin(sec * (float) (Math.PI * 2) * 0.9f);
        int rings = 3;
        for (int k = 0; k < rings; k++) {
            float phase = (sec * 0.38f + k * 0.3334f) % 1f;
            float r = inner + phase * maxLen * (0.72f + 0.55f * b);
            float fade = (1f - phase) * (1f - phase);
            neonCircle(c, cx, cy, r, neonColor(14, 144, (0.24f + b * 0.5f) * fade),
                    px * (0.32f + b * 0.55f));
        }

        int n = 8;
        for (int i = 0; i < n; i++) {
            int band = i * NB / n;
            float v = barVals[band];
            float ang = -90f + i * (360f / n) + breathe * 8f;
            float cos = (float) Math.cos(Math.toRadians(ang));
            float sin = (float) Math.sin(Math.toRadians(ang));
            float r = inner + maxLen * (0.12f + 0.88f * v);
            neonLine(c, cx + cos * inner, cy + sin * inner,
                    cx + cos * r, cy + sin * r,
                    neonColor(band, NB, 0.16f + v * 0.5f), px * (0.34f + v * 0.5f));
            neonDot(c, cx + cos * r, cy + sin * r,
                    neonColor(band, NB, 0.35f + v * 0.5f),
                    px * (0.6f + v * 1.1f), 0.12f + v * 0.45f);
        }
    }
}
