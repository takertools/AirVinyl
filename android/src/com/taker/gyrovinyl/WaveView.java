package com.taker.gyrovinyl;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;

/**
 * 波形进度条：整首歌的振幅包络 + 当前进度 + 手指拖动跳转。
 * 上色方式参考 Serato：按音色分层堆叠——低频（蓝紫）在内、中频（品红）居中、
 * 高频（青）在外，同一时刻哪层高就是哪种音色在响，不是按时间分段刷色。
 */
public class WaveView extends View {

    public interface SeekListener {
        void onScrubStart();

        void onSeek(double fraction);

        void onScrubEnd(double fraction);
    }

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint playedPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint headPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint hintPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final android.graphics.Path playheadTri = new android.graphics.Path();

    /** 音色配色：低频 / 中频 / 高频（Serato 那套冷暖对比） */
    private static final int LOW_COLOR = 0xFF4E7BFF;   // 低频：蓝紫
    private static final int MID_COLOR = 0xFFFF4E8E;   // 中频：品红
    private static final int HIGH_COLOR = 0xFF3FD8FF;  // 高频：青
    private final float px;

    private float[] peaks;
    private float[] peaksLow;
    private float[] peaksMid;
    private float[] peaksHigh;
    private double progress = 0.0;
    private SeekListener listener;
    private boolean scrubbing = false;
    /** 放大倍数：1 = 整首，最大 8 倍（窗口跟随播放头，用来观察细节） */
    private float zoom = 1f;

    public WaveView(Context context) {
        super(context);
        px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1f,
                getResources().getDisplayMetrics());

        bgPaint.setColor(0x14FFFFFF);
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(px);
        borderPaint.setColor(0x1AFFFFFF);

        barPaint.setColor(0x3DFFFFFF);
        playedPaint.setColor(0xFFFFB05C);
        headPaint.setColor(0xE6FFF3E2);

        hintPaint.setColor(0xFF8A909B);
        hintPaint.setTextAlign(Paint.Align.CENTER);
        hintPaint.setTextSize(px * 11f);
    }

    public void setPeaks(float[] p) {
        peaks = p;
        invalidate();
    }

    /** 三条音色包络一起给：波形才能按音色上色 */
    public void setBandPeaks(float[] low, float[] mid, float[] high) {
        peaksLow = low;
        peaksMid = mid;
        peaksHigh = high;
        invalidate();
    }

    public void setProgress(double p) {
        if (p < 0) p = 0;
        if (p > 1) p = 1;
        if (Math.abs(p - progress) > 0.0005) {
            progress = p;
            invalidate();
        }
    }

    public void setSeekListener(SeekListener l) {
        listener = l;
    }

    public void setZoom(float z) {
        if (z < 1f) z = 1f;
        if (z > 8f) z = 8f;
        if (Math.abs(z - zoom) > 0.001f) {
            zoom = z;
            invalidate();
        }
    }

    public float getZoom() {
        return zoom;
    }

    private float windowStart() {
        float span = 1f / zoom;
        float start = (float) progress - span * 0.5f;
        if (start < 0f) start = 0f;
        if (start > 1f - span) start = 1f - span;
        return start;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float r = Math.min(px * 12f, h / 2f);
        rect.set(0f, 0f, w, h);
        canvas.drawRoundRect(rect, r, r, bgPaint);
        canvas.drawRoundRect(rect, r, r, borderPaint);

        float padX = px * 8f;
        float padY = px * 7f;
        float innerW = w - padX * 2f;
        float innerH = h - padY * 2f;
        if (innerW <= 0f || innerH <= 0f) {
            return;
        }

        float[] p = peaks;
        if (p == null || p.length == 0) {
            canvas.drawText("选曲后显示波形，可拖动调进度", w / 2f, h / 2f + px * 4f, hintPaint);
            return;
        }

        int pn = p.length;
        if (progress > 1.0) progress = 1.0;
        float span = 1f / zoom;
        float start = windowStart();

        // 参照 DJ 软件那种极细的波形：先按屏幕宽度定"线距"（约 1.35dp 一根），
        // 再把包络按线性插值采样成这么多根，线细、缝窄，放大后能精确点到某一瞬。
        int nb = (int) (innerW / (px * 1.35f));
        if (nb < 120) nb = 120;
        if (nb > 2400) nb = 2400;
        float perBar = innerW / (float) nb;
        float bw = Math.max(px * 0.55f, perBar * 0.62f);
        float midY = h / 2f;
        // 已播/未播的分界必须按"窗口内的相对位置"算：放大后窗口只覆盖 span 那一段，
        // 用整首 progress × nb 会把整屏都判成已播，竖条就和播放头对不上了。
        float rel = (float) progress - start;
        if (rel < 0f) rel = 0f;
        if (rel > span) rel = span;
        int playedCount = (int) Math.round(rel / span * nb);
        if (playedCount < 0) playedCount = 0;
        if (playedCount > nb) playedCount = nb;
        boolean colored = peaksLow != null && peaksMid != null && peaksHigh != null
                && peaksLow.length == pn && peaksMid.length == pn && peaksHigh.length == pn;

        for (int i = 0; i < nb; i++) {
            float f = start + (i + 0.5f) / nb * span;     // 这根线对应的整首位置
            float pos = f * pn;
            int i0 = (int) pos;
            if (i0 < 0) i0 = 0;
            if (i0 > pn - 1) i0 = pn - 1;
            int i1 = Math.min(i0 + 1, pn - 1);
            float t = pos - i0;
            if (t < 0f) t = 0f;
            if (t > 1f) t = 1f;
            float x = padX + (i + 0.5f) * perBar;
            boolean played = i < playedCount;

            if (colored) {
                // Serato 式上色：按音色从外到内堆叠——最外一圈是高频（青），
                // 中间是中频（品红），最里是低频（蓝紫）；哪个音色响，哪层就厚。
                float l = lerp(peaksLow[i0], peaksLow[i1], t);
                float m = lerp(peaksMid[i0], peaksMid[i1], t);
                float hh = lerp(peaksHigh[i0], peaksHigh[i1], t);
                float total = Math.min(1f, (l * 0.55f + m * 0.32f + hh * 0.18f) * 1.55f);
                float half = Math.max(px * 0.6f, total * innerH / 2f);
                float lh = Math.min(half, Math.max(px * 0.5f, l * innerH * 0.30f));
                float mh = Math.min(half - lh, Math.max(px * 0.35f, m * innerH * 0.22f));
                if (mh < 0f) mh = 0f;

                barPaint.setColor(played ? HIGH_COLOR : withAlpha(HIGH_COLOR, 0x38));
                canvas.drawRect(x - bw / 2f, midY - half, x + bw / 2f, midY + half, barPaint);

                float mMid = lh + mh;
                if (mMid > 0f) {
                    barPaint.setColor(played ? MID_COLOR : withAlpha(MID_COLOR, 0x38));
                    canvas.drawRect(x - bw / 2f, midY - Math.min(half, mMid),
                            x + bw / 2f, midY + Math.min(half, mMid), barPaint);
                }
                barPaint.setColor(played ? LOW_COLOR : withAlpha(LOW_COLOR, 0x38));
                canvas.drawRect(x - bw / 2f, midY - lh, x + bw / 2f, midY + lh, barPaint);

                if (l > 0.98f) {
                    // 低频顶格的瞬间加一条亮芯，鼓点更有质感
                    barPaint.setColor(played ? 0xFFEDF3FF : 0x22EDF3FF);
                    canvas.drawRect(x - bw / 2f, midY - px * 0.8f,
                            x + bw / 2f, midY + px * 0.8f, barPaint);
                }
            } else {
                float v = lerp(p[i0], p[i1], t);
                if (v < 0f) v = 0f;
                if (v > 1f) v = 1f;
                float bh = Math.max(px * 1.2f, v * innerH);
                barPaint.setColor(played ? MID_COLOR : withAlpha(MID_COLOR, 0x40));
                canvas.drawRect(x - bw / 2f, midY - bh / 2f, x + bw / 2f, midY + bh / 2f, barPaint);
            }
        }

        // 播放头（放大后窗口跟随播放头，所以它在窗口内向右走）
        float hx = padX + innerW * (((float) progress - start) / span);
        headPaint.setColor(0xFFFFF3E2);
        canvas.drawRect(hx - px * 0.7f, padY - px * 2f, hx + px * 0.7f, h - padY + px * 2f, headPaint);
        // 播放头顶上的小三角，像 DJ 软件的定位针
        playheadTri.reset();
        playheadTri.moveTo(hx, padY - px * 1.2f);
        playheadTri.lineTo(hx - px * 2.6f, padY - px * 5.2f);
        playheadTri.lineTo(hx + px * 2.6f, padY - px * 5.2f);
        playheadTri.close();
        canvas.drawPath(playheadTri, headPaint);

        // 放大倍率角标
        if (zoom > 1.001f) {
            hintPaint.setTextSize(px * 8.5f);
            hintPaint.setTextAlign(Paint.Align.RIGHT);
            canvas.drawText(String.format(java.util.Locale.US, "×%.0f", zoom),
                    w - px * 7f, padY + px * 8f, hintPaint);
            hintPaint.setTextSize(px * 11f);
            hintPaint.setTextAlign(Paint.Align.CENTER);
        }
    }

    private static float lerp(float a, float b, float t) {
        return a * (1f - t) + b * t;
    }

    private static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int w = getWidth();
        if (w <= 0) {
            return false;
        }
        float frac = e.getX() / (float) w;
        if (frac < 0f) frac = 0f;
        if (frac > 1f) frac = 1f;
        // 放大后只映射到当前可见窗口
        float span = 1f / zoom;
        frac = windowStart() + frac * span;
        if (frac < 0f) frac = 0f;
        if (frac > 1f) frac = 1f;

        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                scrubbing = true;
                if (listener != null) {
                    listener.onScrubStart();
                    listener.onSeek(frac);
                }
                setProgress(frac);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (scrubbing) {
                    if (listener != null) {
                        listener.onSeek(frac);
                    }
                    setProgress(frac);
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (scrubbing) {
                    scrubbing = false;
                    if (listener != null) {
                        listener.onScrubEnd(frac);
                    }
                    performClick();
                }
                return true;
            default:
                return super.onTouchEvent(e);
        }
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }
}
