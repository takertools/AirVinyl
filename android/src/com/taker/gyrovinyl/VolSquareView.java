package com.taker.gyrovinyl;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.View;

/**
 * 方形音量键：亮 = 音量 100%（背后有暖色背光），暗 = 音量 0%。
 * 只负责画，按下后的语义由 MainActivity 决定。
 */
public class VolSquareView extends View {

    /** 键面相对整个 View 的内缩（dp）：左右两组控件按"可见键面"对齐，而不是按透明的 View 边界 */
    public static final float FACE_INSET_DP = 8f;

    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final float px;

    private boolean lit = true;
    private RadialGradient glowShader;
    private float cachedSize = -1f;
    /** 皮肤强调色：亮灯时的背光/描边跟着换 */
    private int accent = 0xFFFFB05C;

    public void setAccent(int c) {
        accent = c;
        cachedSize = -1f;
        invalidate();
    }

    private int withAlpha(int color, float alpha) {
        int a = (int) (alpha * 255f);
        if (a < 0) {
            a = 0;
        }
        if (a > 255) {
            a = 255;
        }
        return (color & 0x00FFFFFF) | (a << 24);
    }

    public VolSquareView(Context context) {
        super(context);
        px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1f,
                getResources().getDisplayMetrics());
        borderPaint.setStyle(Paint.Style.STROKE);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        setClickable(true);
    }

    public void setLit(boolean l) {
        if (lit != l) {
            lit = l;
            invalidate();
        }
    }

    public boolean isLit() {
        return lit;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float size = Math.min(w, h);
        float cx = w / 2f;
        float cy = h / 2f;

        // 背光：亮时在方块背后铺一层暖色光晕
        if (lit) {
            if (Math.abs(cachedSize - size) > 0.5f || glowShader == null) {
                glowShader = new RadialGradient(cx, cy, size * 0.50f,
                        new int[]{withAlpha(accent, 0.60f), withAlpha(accent, 0.33f),
                                withAlpha(accent, 0f)},
                        new float[]{0f, 0.62f, 1f}, Shader.TileMode.CLAMP);
                cachedSize = size;
            }
            glowPaint.setShader(glowShader);
            canvas.drawRect(0f, 0f, w, h, glowPaint);
            glowPaint.setShader(null);
        }

        float inset = px * FACE_INSET_DP;
        float r = (size - inset * 2f) * 0.18f;
        rect.set(cx - size / 2f + inset, cy - size / 2f + inset,
                cx + size / 2f - inset, cy + size / 2f - inset);

        // 键面
        fillPaint.setColor(lit ? 0xFF22150A : 0xFF12151B);
        canvas.drawRoundRect(rect, r, r, fillPaint);
        if (lit) {
            fillPaint.setColor(withAlpha(accent, 0.20f));
            canvas.drawRoundRect(rect, r, r, fillPaint);
        }

        // 描边：亮时强调色亮边，暗时几乎消失
        borderPaint.setStrokeWidth(px * 1.2f);
        borderPaint.setColor(lit ? withAlpha(accent, 0.92f) : 0x2EFFFFFF);
        canvas.drawRoundRect(rect, r, r, borderPaint);

        // 亮灯时中心再压一层同色光，作为"已开"的视觉提示
        if (lit) {
            glowPaint.setShader(null);
            glowPaint.setColor(withAlpha(accent, 0.30f));
            canvas.drawRoundRect(rect, r, r, glowPaint);
        }

        // 键面文字：TAP（居中）
        float face = size - inset * 2f;
        textPaint.setTextSize(face * 0.22f);
        textPaint.setLetterSpacing(0.10f);
        textPaint.setColor(lit ? 0xFFFFF3E2 : 0x66FFFFFF);
        textPaint.setShadowLayer(px * 1.2f, 0f, 0f, lit ? 0x66FF9E45 : 0x00000000);
        float ty = cy + (textPaint.descent() + textPaint.ascent()) / -2f;
        canvas.drawText("TAP", cx, ty, textPaint);
        textPaint.clearShadowLayer();
    }
}
