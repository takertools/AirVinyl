package com.taker.gyrovinyl;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.TypedValue;
import android.view.View;

/**
 * 设置页「更换唱片」里的缩略盘：按真实比例画出盘面 + 反光 + 中心小标签，
 * 让用户点之前就能看出这张盘长什么样。自定义那格显示用户自己选的图。
 */
public class DiscThumbView extends View {

    private final Paint body = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gloss = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint groove = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint hint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arcR = new RectF();
    private final float px;
    private int style = 0;
    private Bitmap customArt;

    public DiscThumbView(Context context) {
        super(context);
        px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1f,
                getResources().getDisplayMetrics());
        groove.setStyle(Paint.Style.STROKE);
        groove.setStrokeWidth(px * 0.5f);
        label.setColor(0xFF111417);
        hint.setColor(0xCCFFFFFF);
        hint.setTextAlign(Paint.Align.CENTER);
        hint.setFakeBoldText(true);
    }

    public void setDiscStyle(int s) {
        if (s < 0 || s >= VinylDiscView.DISC_COUNT) {
            s = 0;
        }
        style = s;
        invalidate();
    }

    public void setCustomBitmap(Bitmap b) {
        customArt = b;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float cx = w / 2f;
        float cy = h / 2f;
        float R = Math.min(w, h) * 0.5f - px * 1.5f;

        boolean useArt = style == VinylDiscView.DISC_CUSTOM && customArt != null;
        if (useArt) {
            float scale = (R * 2f) / Math.min(customArt.getWidth(), customArt.getHeight());
            BitmapShader sh = new BitmapShader(customArt,
                    Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            Matrix m = new Matrix();
            m.setScale(scale, scale);
            m.postTranslate(cx - customArt.getWidth() * scale / 2f,
                    cy - customArt.getHeight() * scale / 2f);
            sh.setLocalMatrix(m);
            body.setShader(sh);
        } else {
            int[] t = VinylDiscView.DISC_TINTS[Math.min(style, VinylDiscView.DISC_TINTS.length - 1)];
            body.setShader(new RadialGradient(cx - R * 0.3f, cy - R * 0.34f, R * 1.45f,
                    new int[]{t[0], t[1], t[2]}, new float[]{0f, 0.6f, 1f},
                    Shader.TileMode.CLAMP));
        }
        canvas.drawCircle(cx, cy, R, body);
        body.setShader(null);

        // 镜面反光：一条斜向亮带 + 一圈亮弧
        gloss.setShader(new LinearGradient(cx - R, cy - R, cx + R, cy + R,
                new int[]{0x00FFFFFF, 0x24FFFFFF, 0x00FFFFFF},
                new float[]{0.18f, 0.42f, 0.66f}, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, R, gloss);
        gloss.setShader(null);
        gloss.setStyle(Paint.Style.STROKE);
        gloss.setStrokeWidth(R * 0.10f);
        gloss.setColor(0x16FFFFFF);
        arcR.set(cx - R * 0.78f, cy - R * 0.78f, cx + R * 0.78f, cy + R * 0.78f);
        canvas.drawArc(arcR, 200f, 66f, false, gloss);
        gloss.setStyle(Paint.Style.FILL);

        float labR = R * 0.195f;
        groove.setColor(useArt ? 0x22000000 : 0x1FFFFFFF);
        for (float rr = labR + R * 0.06f; rr < R * 0.95f; rr += R * 0.05f) {
            canvas.drawCircle(cx, cy, rr, groove);
        }
        canvas.drawCircle(cx, cy, labR, label);
        dot.setColor(0xFF05060A);
        canvas.drawCircle(cx, cy, Math.max(labR * 0.14f, px * 1.0f), dot);

        if (style == VinylDiscView.DISC_CUSTOM && customArt == null) {
            hint.setTextSize(Math.max(px * 10f, R * 0.20f));
            canvas.drawText("+", cx, cy - R * 0.30f, hint);
            hint.setTextSize(Math.max(px * 5.4f, R * 0.10f));
            canvas.drawText("选图", cx, cy + R * 0.45f, hint);
        }
    }
}
