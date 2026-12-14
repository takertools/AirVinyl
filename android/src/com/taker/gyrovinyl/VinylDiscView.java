package com.taker.gyrovinyl;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.View;

/**
 * 唱机盘面：演变成 Serato 控制黑胶的样式——
 * 纯色盘面 + 细纹路 + 强反光 + 中央黑色标签，盘面本身随倍速真转。
 * 第 10 种「自定义」用用户自己上传的图片当盘面。
 */
public class VinylDiscView extends View {

    private static final int ACCENT_A = 0xFFFFB05C;
    private static final int ACCENT_B = 0xFFFF5A4E;

    // ---------------------------------------------------------------- 唱片配色
    public static final int DISC_CUSTOM = 9;
    public static final int DISC_COUNT = 10;
    public static final String[] DISC_NAMES = {
            "黑胶黑", "纯白", "柠檬黄", "樱粉", "正红", "紫罗兰", "薄荷绿", "荧光绿", "宝蓝", "自定义"
    };
    /** {外圈亮, 主色, 暗角}，用来拼盘面的径向渐变（自定义那行只是占位） */
    public static final int[][] DISC_TINTS = {
            {0xFF3A3F46, 0xFF16181C, 0xFF0A0B0D},
            {0xFFFFFDF6, 0xFFEDEAE0, 0xFFC9C4B6},
            {0xFFFFE95C, 0xFFF7D81E, 0xFFB59A05},
            {0xFFFF7DB6, 0xFFF34B8C, 0xFFB22A61},
            {0xFFFF4D4D, 0xFFE01B24, 0xFF9C0A12},
            {0xFF9A8BF0, 0xFF6B5AD1, 0xFF3D2F91},
            {0xFFD6F6E6, 0xFFB9ECD8, 0xFF6DB39A},
            {0xFF3FE07A, 0xFF14A64B, 0xFF086B2E},
            {0xFF4E9BFF, 0xFF1668D8, 0xFF0A3E86}
    };

    private int discStyle = 0;
    private int accentA = ACCENT_A;
    private int accentB = ACCENT_B;

    /** 换盘：只改盘面配色，纹路/进度环/转动手感都不变 */
    public void setDiscStyle(int idx) {
        if (idx < 0 || idx >= DISC_COUNT) {
            idx = 0;
        }
        discStyle = idx;
        cachedR = -1f;
        invalidate();
    }

    public int getDiscStyle() {
        return discStyle;
    }

    /** 自定义盘面：用户本机图片 */
    public Bitmap customArt;

    public void setCustomArt(Bitmap b) {
        customArt = b;
        customShader = null;
        customShaderFor = null;
        customShaderR = -1f;
        invalidate();
    }

    public void setAccent(int a, int b) {
        accentA = a;
        accentB = b;
        cachedR = -1f;
        invalidate();
    }

    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint vinylPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint groovePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint splatterPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint artPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint brandPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint captionPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringTrackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint knobPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringBackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sparkPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Path discPath = new Path();
    private final RectF ringOval = new RectF();

    private float cachedR = -1f;
    private float cachedCx = -1f;
    private float cachedCy = -1f;
    private RadialGradient vinylShader;
    private RadialGradient sheenShader;
    private RadialGradient glowShader;
    private LinearGradient glossShader;
    private SweepGradient ringShader;
    private LinearGradient labelShader;
    private float labelShaderR = -1f;

    private volatile double rate = 0.0;
    private double progress = 0.0;
    private float[] bands = new float[AudioEngine.BAND_COUNT];
    private boolean spectrumEnabled = false;
    private String label = "未载入唱片";
    private String baseCaption = "33⅓ RPM";
    /** 没载入歌曲时把盘心所有文字都去掉，只留一张干净的标签 */
    private boolean labelTextVisible = true;

    public void setLabelTextVisible(boolean v) {
        if (labelTextVisible != v) {
            labelTextVisible = v;
            invalidate();
        }
    }

    public void setBaseCaption(String s) {
        baseCaption = (s == null || s.length() == 0) ? "33⅓ RPM" : s;
    }

    private float discAngle = 0f;
    private long lastNs = 0L;

    private float lastCx = 0f;
    private float lastCy = 0f;
    private float lastR = 0f;

    private Bitmap artBitmap;
    private BitmapShader artShader;
    private Bitmap artShaderFor;
    private float artShaderR = -1f;

    private BitmapShader customShader;
    private Bitmap customShaderFor;
    private float customShaderR = -1f;

    private final float px;

    public VinylDiscView(Context context) {
        this(context, null);
    }

    public VinylDiscView(Context context, AttributeSet attrs) {
        super(context, attrs);
        px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1f,
                getResources().getDisplayMetrics());

        groovePaint.setStyle(Paint.Style.STROKE);
        groovePaint.setStrokeWidth(px * 0.6f);

        sheenPaint.setStyle(Paint.Style.FILL);
        splatterPaint.setStyle(Paint.Style.STROKE);
        splatterPaint.setStrokeCap(Paint.Cap.ROUND);

        rimPaint.setStyle(Paint.Style.STROKE);

        ringTrackPaint.setStyle(Paint.Style.STROKE);
        ringTrackPaint.setStrokeWidth(px * 1.6f);
        ringTrackPaint.setColor(0x33FFFFFF);
        ringTrackPaint.setStrokeCap(Paint.Cap.ROUND);

        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(px * 2.2f);
        ringPaint.setStrokeCap(Paint.Cap.ROUND);

        ringGlowPaint.setStyle(Paint.Style.STROKE);
        ringGlowPaint.setStrokeWidth(px * 7f);
        ringGlowPaint.setStrokeCap(Paint.Cap.ROUND);

        sparkPaint.setStyle(Paint.Style.STROKE);
        sparkPaint.setStrokeCap(Paint.Cap.ROUND);
        sparkPaint.setStrokeWidth(px * 1.4f);

        titlePaint.setTextAlign(Paint.Align.CENTER);
        titlePaint.setFakeBoldText(true);
        titlePaint.setColor(0xFFF5F7FA);

        brandPaint.setTextAlign(Paint.Align.CENTER);
        brandPaint.setTypeface(android.graphics.Typeface.create(
                android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD));
        brandPaint.setColor(0xFFFFF7E8);

        captionPaint.setTextAlign(Paint.Align.CENTER);
        captionPaint.setColor(0x99FFFFFF);
        captionPaint.setLetterSpacing(0.14f);

        knobPaint.setStyle(Paint.Style.FILL);

        axisPaint.setStyle(Paint.Style.STROKE);
        axisPaint.setStrokeWidth(px * 1.1f);
        axisPaint.setColor(0x33FFFFFF);
    }

    public void setRate(double r) {
        rate = r;
    }

    public float getCenterX() {
        return lastCx;
    }

    public float getCenterY() {
        return lastCy;
    }

    public float getRadius() {
        return lastR;
    }

    public void setProgress(double p) {
        if (p < 0) p = 0;
        if (p > 1) p = 1;
        progress = p;
    }

    public void setBands(float[] b) {
        if (b != null) {
            bands = b;
        }
    }

    public void setSpectrumEnabled(boolean on) {
        if (spectrumEnabled != on) {
            spectrumEnabled = on;
            invalidate();
        }
    }

    public void setLabel(String text) {
        label = text == null || text.length() == 0 ? "未载入唱片" : text;
    }

    public void setArt(Bitmap b) {
        artBitmap = b;
        artShader = null;
        artShaderFor = null;
        artShaderR = -1f;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);

        long now = System.nanoTime();
        float dt = lastNs == 0L ? 0f : (now - lastNs) / 1.0e9f;
        if (dt > 0.08f) dt = 0.08f;
        lastNs = now;

        // 33.3333 RPM = 200 度/秒：盘面跟着倍速真转（倒放就是反转）
        discAngle += (float) (rate * 200.0 * dt);
        while (discAngle >= 360f) discAngle -= 360f;
        while (discAngle <= -360f) discAngle += 360f;

        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float cx = w / 2f;
        float size = Math.min(w, h);
        float cy = size / 2f + px * 18f;
        float unit = Math.min(w, h) * 0.5f;
        float R = unit * 0.97f;
        if (R <= px * 12f) {
            return;
        }
        lastCx = cx;
        lastCy = cy;
        lastR = R;

        if (Math.abs(cachedR - R) > 0.5f || Math.abs(cachedCx - cx) > 0.5f
                || Math.abs(cachedCy - cy) > 0.5f) {
            buildShaders(cx, cy, R);
            cachedR = R;
            cachedCx = cx;
            cachedCy = cy;
            artShader = null;
            customShader = null;
        }

        // 盘面背后的光晕（跟着皮肤走）
        glowPaint.setShader(glowShader);
        canvas.drawCircle(cx, cy, R * 1.5f, glowPaint);
        glowPaint.setShader(null);

        // 细金属边（只留一条线，别抢盘面）
        rimPaint.setStrokeWidth(px * 2.4f);
        rimPaint.setColor(0xFF8A909B);
        canvas.drawCircle(cx, cy, R * 1.012f, rimPaint);
        rimPaint.setStrokeWidth(px);
        rimPaint.setColor(0x55FFFFFF);
        canvas.drawCircle(cx, cy, R * 1.022f, rimPaint);

        // 唱片本体
        if (discStyle == DISC_CUSTOM && customArt != null) {
            drawCustomDisc(canvas, cx, cy, R);
        } else {
            vinylPaint.setShader(vinylShader);
            canvas.drawCircle(cx, cy, R, vinylPaint);
            vinylPaint.setShader(null);
        }

        // 真实唱盘比例：标签直径约 0.39 盘径（半径 0.195R）
        float artR = artBitmap != null ? R * 0.215f : R * 0.195f;

        // 旋转的"泼墨"纹：纯色盘面靠这一层才看得出在转
        drawSplatter(canvas, cx, cy, R, artR);

        // 细纹路
        groovePaint.setColor(isLightDisc() ? 0x14000000 : 0x12FFFFFF);
        for (float rr = artR + R * 0.035f; rr < R * 0.845f; rr += R * 0.014f) {
            canvas.drawCircle(cx, cy, rr, groovePaint);
        }
        groovePaint.setColor(isLightDisc() ? 0x22000000 : 0x26FFFFFF);
        canvas.drawCircle(cx, cy, R * 0.985f, groovePaint);

        // 镜面反光：两道斜向高光带 + 一圈边缘高光（固定光源，不跟着转）
        drawGloss(canvas, cx, cy, R);

        // 放射状频谱（横屏才开，竖屏关）
        drawSpectrum(canvas, cx, cy, R);

        // 中心：有封面就用封面，没有就画 Serato 式黑标签
        if (artBitmap != null) {
            drawArt(canvas, cx, cy, artR);
        } else {
            drawLabel(canvas, cx, cy, artR);
        }

        // 中心轴孔（深色，不是白点）
        knobPaint.setColor(0xFF05060A);
        canvas.drawCircle(cx, cy, Math.max(artR * 0.070f, px * 2.6f), knobPaint);
        canvas.drawCircle(cx, cy, Math.max(artR * 0.073f, px * 2.7f), axisPaint);

        // 环绕圆盘一圈的播放进度（只留弧线，不再画那个白点）
        drawRing(canvas, cx, cy, R);

        postInvalidateOnAnimation();
    }

    private final Paint axisPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private boolean isLightDisc() {
        int base = DISC_TINTS[Math.min(discStyle, DISC_TINTS.length - 1)][1];
        int r = (base >> 16) & 0xFF;
        int g = (base >> 8) & 0xFF;
        int b = base & 0xFF;
        return (r * 299 + g * 587 + b * 114) / 1000 > 150;
    }

    private void buildShaders(float cx, float cy, float R) {
        int[] tint = DISC_TINTS[Math.min(discStyle, DISC_TINTS.length - 1)];
        vinylShader = new RadialGradient(cx - R * 0.26f, cy - R * 0.30f, R * 1.45f,
                new int[]{tint[0], tint[1], tint[2]},
                new float[]{0f, 0.58f, 1f}, Shader.TileMode.CLAMP);

        sheenShader = new RadialGradient(cx - R * 0.30f, cy - R * 0.38f, R * 1.05f,
                new int[]{0x38FFFFFF, 0x0CFFFFFF, 0x00FFFFFF},
                new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP);

        glowShader = new RadialGradient(cx, cy, R * 1.5f,
                new int[]{withAlpha(accentA, 0x22), withAlpha(accentA, 0x00)},
                new float[]{0f, 1f}, Shader.TileMode.CLAMP);

        glossShader = new LinearGradient(cx - R, cy - R, cx + R, cy + R,
                new int[]{0x00FFFFFF, 0x26FFFFFF, 0x00FFFFFF, 0x1CFFFFFF, 0x00FFFFFF},
                new float[]{0.06f, 0.20f, 0.40f, 0.62f, 0.78f}, Shader.TileMode.CLAMP);

        ringShader = new SweepGradient(cx, cy,
                new int[]{accentA, accentB, accentA},
                new float[]{0f, 0.55f, 1f});
        Matrix m = new Matrix();
        m.setRotate(-90f, cx, cy);
        ringShader.setLocalMatrix(m);

        labelShader = null;
        labelShaderR = -1f;
        artShader = null;
        customShader = null;
    }

    /** 盘面上的反光：斜向亮带 + 顶部弧形高光，做"纯色也要有光泽"的效果 */
    private void drawGloss(Canvas canvas, float cx, float cy, float R) {
        canvas.save();
        discPath.reset();
        discPath.addCircle(cx, cy, R * 0.998f, Path.Direction.CW);
        canvas.clipPath(discPath);

        // 大范围柔光
        sheenPaint.setShader(sheenShader);
        canvas.drawCircle(cx, cy, R * 1.25f, sheenPaint);
        sheenPaint.setShader(null);

        // 两道斜向镜面亮带
        sheenPaint.setShader(glossShader);
        canvas.drawCircle(cx, cy, R * 1.25f, sheenPaint);
        sheenPaint.setShader(null);

        // 顶部边缘那一条细亮弧（塑料盘边的高光）
        RectF arc = ringOval;
        arc.set(cx - R * 0.94f, cy - R * 0.94f, cx + R * 0.94f, cy + R * 0.94f);
        sheenPaint.setStyle(Paint.Style.STROKE);
        sheenPaint.setStrokeWidth(px * 1.6f);
        sheenPaint.setColor(isLightDisc() ? 0x33000000 : 0x30FFFFFF);
        canvas.drawArc(arc, 196f, 74f, false, sheenPaint);
        sheenPaint.setStrokeWidth(px * 0.8f);
        sheenPaint.setColor(isLightDisc() ? 0x22000000 : 0x22FFFFFF);
        canvas.drawArc(arc, 18f, 62f, false, sheenPaint);
        sheenPaint.setStyle(Paint.Style.FILL);
        canvas.restore();
    }

    /** 随盘面旋转的泼墨纹：纯色盘面靠它看得到转动 */
    private void drawSplatter(Canvas canvas, float cx, float cy, float R, float artR) {
        canvas.save();
        canvas.rotate(discAngle, cx, cy);
        int color = isLightDisc() ? 0x14000000 : 0x12FFFFFF;
        if (discStyle == 0) {
            color = 0x10FFFFFF;
        }
        splatterPaint.setColor(color);
        int streaks = 18;
        for (int i = 0; i < streaks; i++) {
            float ang = (i * 360f / streaks) + (i % 2 == 0 ? 4f : -3f);
            double rad = Math.toRadians(ang);
            float cos = (float) Math.cos(rad);
            float sin = (float) Math.sin(rad);
            float r0 = artR + R * 0.06f;
            float r1 = R * (0.72f + 0.18f * ((i * 7) % 5) / 5f);
            splatterPaint.setStrokeWidth(px * (1.2f + (i % 3) * 1.1f));
            canvas.drawLine(cx + cos * r0, cy + sin * r0,
                    cx + cos * r1, cy + sin * r1, splatterPaint);
            // 笔触末端甩出去的小尾巴
            float r2 = Math.min(R * 0.96f, r1 + R * (0.05f + 0.04f * (i % 4)));
            splatterPaint.setStrokeWidth(px * 0.7f);
            canvas.drawLine(cx + cos * r1, cy + sin * r1,
                    cx + cos * r2, cy + sin * r2, splatterPaint);
        }
        canvas.restore();
    }

    private void drawCustomDisc(Canvas canvas, float cx, float cy, float R) {
        if (customShader == null || customShaderFor != customArt
                || Math.abs(customShaderR - R) > 0.5f) {
            float scale = (R * 2f)
                    / Math.min(customArt.getWidth(), customArt.getHeight());
            BitmapShader sh = new BitmapShader(customArt,
                    Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            Matrix m = new Matrix();
            m.setScale(scale, scale);
            m.postTranslate(cx - customArt.getWidth() * scale / 2f,
                    cy - customArt.getHeight() * scale / 2f);
            sh.setLocalMatrix(m);
            customShader = sh;
            customShaderFor = customArt;
            customShaderR = R;
        }
        // 图片本身就是盘面：跟着一起转
        vinylPaint.setShader(customShader);
        vinylPaint.setAlpha(255);
        canvas.save();
        canvas.rotate(discAngle, cx, cy);
        canvas.drawCircle(cx, cy, R, vinylPaint);
        canvas.restore();
        vinylPaint.setShader(null);
        // 压暗一点，让纹路和反光压得住
        groovePaint.setStyle(Paint.Style.FILL);
        groovePaint.setColor(0x22000000);
        canvas.drawCircle(cx, cy, R, groovePaint);
        groovePaint.setStyle(Paint.Style.STROKE);
    }

    private void drawSpectrum(Canvas canvas, float cx, float cy, float R) {
        if (!spectrumEnabled) {
            return;
        }
        float[] b = bands;
        int n = b == null ? 0 : b.length;
        if (n == 0) {
            return;
        }
        float base = R * 0.848f;
        float maxLen = R * 0.095f;
        for (int i = 0; i < n; i++) {
            float v = b[i];
            if (v < 0f) v = 0f;
            if (v > 1f) v = 1f;
            float ang = -90f + i * (360f / n);
            double rad = Math.toRadians(ang);
            float len = maxLen * v;
            if (len < px * 1.2f) {
                len = px * 1.2f;
            }
            float x0 = cx + (float) Math.cos(rad) * base;
            float y0 = cy + (float) Math.sin(rad) * base;
            float x1 = cx + (float) Math.cos(rad) * (base + len);
            float y1 = cy + (float) Math.sin(rad) * (base + len);
            sparkPaint.setStrokeWidth(px * 1.1f);
            sparkPaint.setColor(spectrumColor(i, n, 0.40f + v * 0.5f));
            canvas.drawLine(x0, y0, x1, y1, sparkPaint);
        }
    }

    private int spectrumColor(int index, int count, float alpha) {
        float h = (float) index / Math.max(count - 1, 1);
        float hue = 45f + h * 130f;
        int a = (int) (alpha * 255f);
        if (a < 0) a = 0;
        if (a > 255) a = 255;
        return android.graphics.Color.HSVToColor(a, new float[]{hue % 360f, 0.65f, 1.0f});
    }

    private void drawArt(Canvas canvas, float cx, float cy, float artR) {
        if (artShader == null || artShaderFor != artBitmap
                || Math.abs(artShaderR - artR) > 0.5f) {
            float scale = (artR * 2f)
                    / Math.min(artBitmap.getWidth(), artBitmap.getHeight());
            BitmapShader sh = new BitmapShader(artBitmap,
                    Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            Matrix m = new Matrix();
            m.setScale(scale, scale);
            m.postTranslate(cx - artBitmap.getWidth() * scale / 2f,
                    cy - artBitmap.getHeight() * scale / 2f);
            sh.setLocalMatrix(m);
            artShader = sh;
            artShaderFor = artBitmap;
            artShaderR = artR;
        }
        // 封面也跟着盘面转，才像一张真唱片
        canvas.save();
        canvas.rotate(discAngle, cx, cy);
        artPaint.setShader(artShader);
        canvas.drawCircle(cx, cy, artR, artPaint);
        artPaint.setShader(null);
        canvas.restore();

        groovePaint.setColor(0x44000000);
        groovePaint.setStrokeWidth(px * 1.2f);
        canvas.drawCircle(cx, cy, artR, groovePaint);
        groovePaint.setStrokeWidth(px * 0.6f);
    }

    /** Serato 那种黑标签：白字品牌 + 歌名 + 转速；文字保持正立，方便看 */
    private void drawLabel(Canvas canvas, float cx, float cy, float artR) {
        if (labelShader == null || Math.abs(labelShaderR - artR) > 0.5f) {
            labelShader = new LinearGradient(cx - artR * 0.7f, cy - artR * 0.9f,
                    cx + artR * 0.7f, cy + artR * 0.9f,
                    new int[]{0xFF22252B, 0xFF111316, 0xFF05060A},
                    new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP);
            labelShaderR = artR;
        }
        labelPaint.setShader(labelShader);
        canvas.drawCircle(cx, cy, artR, labelPaint);
        labelPaint.setShader(null);

        // 标签边缘一圈细亮线，像贴纸的边
        groovePaint.setColor(0x33FFFFFF);
        canvas.drawCircle(cx, cy, artR, groovePaint);

        if (!labelTextVisible) {
            return;
        }

        brandPaint.setTextSize(Math.max(px * 6.6f, artR * 0.24f));
        canvas.drawText("airvinyl", cx, cy + artR * 0.62f, brandPaint);

        titlePaint.setTextSize(Math.max(px * 6.2f, artR * 0.22f));
        String shown = label;
        float maxW = artR * 1.6f;
        while (titlePaint.measureText(shown) > maxW && shown.length() > 1) {
            shown = shown.substring(0, shown.length() - 1);
        }
        if (shown.length() < label.length() && shown.length() > 1) {
            shown = shown.substring(0, shown.length() - 1) + "…";
        }
        canvas.drawText(shown, cx, cy - artR * 0.06f, titlePaint);

        captionPaint.setTextSize(Math.max(px * 5.4f, artR * 0.17f));
        canvas.drawText("SIDE A · " + baseCaption, cx, cy + artR * 1.02f, captionPaint);
    }

    private void drawRing(Canvas canvas, float cx, float cy, float R) {
        float rr = R * 0.960f;
        ringOval.set(cx - rr, cy - rr, cx + rr, cy + rr);

        ringBackPaint.setStyle(Paint.Style.STROKE);
        ringBackPaint.setStrokeWidth(Math.max(px * 4f, px * 5f));
        ringBackPaint.setColor(0x4D000000);
        canvas.drawArc(ringOval, 0f, 360f, false, ringBackPaint);

        canvas.drawArc(ringOval, 0f, 360f, false, ringTrackPaint);

        float sweep = (float) (progress * 360.0);
        if (sweep > 0.4f) {
            ringGlowPaint.setShader(ringShader);
            ringGlowPaint.setAlpha(60);
            canvas.drawArc(ringOval, -90f, sweep, false, ringGlowPaint);
            ringGlowPaint.setAlpha(255);
            ringGlowPaint.setShader(null);

            ringPaint.setShader(ringShader);
            canvas.drawArc(ringOval, -90f, sweep, false, ringPaint);
            ringPaint.setShader(null);
        }
        // 不再画那个跟着进度跑的白色小圆点了（用户要求去掉）
    }

    private static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }
}
