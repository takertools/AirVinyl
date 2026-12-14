package com.taker.gyrovinyl;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.util.TypedValue;
import android.view.View;

/**
 * 圆形图标按钮：播放 / 暂停 / 回到开头 / 音符（选曲）。
 * 图标全部用 Canvas 画，不引资源文件；音符与"回到开头"直接使用 Material Icons 的官方路径数据。
 */
public class IconCircleView extends View {

    public static final int ICON_PLAY = 0;
    public static final int ICON_PAUSE = 1;
    public static final int ICON_REWIND = 2;
    public static final int ICON_MUSIC = 3;
    public static final int ICON_SETTINGS = 4;
    /** 校准：画一个"十"字（两条等长竖横线） */
    public static final int ICON_CAL = 5;
    /** 盘动：圆里写一个「盘」字 */
    public static final int ICON_DISC = 6;

    /** Material Icons · settings（Apache-2.0） */
    private static final String D_SETTINGS =
            "M19.14,12.94c.04,-.3.06,-.61.06,-.94 0,-.24-.02,-.47-.05,-.71l2.03,-1.58"
                    + "c.18,-.14.23,-.41.12,-.61l-1.92,-3.32c-.12,-.22-.37,-.29-.59,-.22l-2.39,.96"
                    + "c-.5,-.38-1.03,-.7-1.62,-.94l-.36,-2.54c-.04,-.24-.24,-.41-.48,-.41h-3.84"
                    + "c-.24,0-.43,.17-.47,.41l-.36,2.54c-.59,.24-1.13,.57-1.62,.94l-2.39-.96"
                    + "c-.22-.08-.47,0-.59,.22L2.74,8.87c-.12,.21-.08,.47,.12,.61l2.03,1.58"
                    + "c-.03,.24-.05,.47-.05,.71 0,.33.02,.64.05,.94l-2.03,1.58c-.18,.14-.23,.41-.12,.61"
                    + "l1.92,3.32c.12,.22.37,.29.59,.22l2.39-.96c.5,.38,1.03,.7,1.62,.94l.36,2.54"
                    + "c.04,.24.24,.41.48,.41h3.84c.24,0,.43-.17,.47-.41l.36-2.54"
                    + "c.59-.24,1.13-.56,1.62-.94l2.39,.96c.22,.08,.47,0,.59-.22l1.92-3.32"
                    + "c.12-.22,.06-.47-.12-.61l-2.01-1.58z"
                    + "M12,15.6c-1.98,0-3.6-1.62-3.6-3.6s1.62-3.6,3.6-3.6,3.6,1.62,3.6,3.6"
                    + "-1.62,3.6-3.6,3.6z";

    /** Material Icons · music_note（Apache-2.0） */
    private static final String D_MUSIC =
            "M12 3v10.55c-.59-.34-1.27-.55-2-.55-2.21 0-4 1.79-4 4s1.79 4 4 4 4-1.79 4-4V7h4V3h-6z";
    /** Material Icons · replay（Apache-2.0） */
    private static final String D_REPLAY =
            "M12 5V1L7 6l5 5V7c3.31 0 6 2.69 6 6s-2.69 6-6 6-6-2.69-6-6H4c0 4.42 3.58 8 8 8"
                    + "s8-3.58 8-8-3.58-8-8-8z";

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final float px;
    private final boolean warm;
    private int icon = ICON_PLAY;

    private Path musicPath;
    private Path replayPath;
    private Path settingsPath;
    private int cachedW = -1;
    private int cachedH = -1;

    public IconCircleView(Context context, boolean warm) {
        super(context);
        this.warm = warm;
        px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1f,
                getResources().getDisplayMetrics());

        iconPaint.setStyle(Paint.Style.FILL);
        iconPaint.setColor(warm ? 0xFF201304 : 0xFFE8ECF1);
        textPaint.setColor(warm ? 0xFF201304 : 0xFFE8ECF1);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setFakeBoldText(true);
        setClickable(true);
    }

    public void setIcon(int i) {
        if (icon != i) {
            icon = i;
            invalidate();
        }
    }

    public int getIcon() {
        return icon;
    }

    @Override
    public void setPressed(boolean pressed) {
        super.setPressed(pressed);
        setAlpha(pressed ? 0.82f : 1f);
    }

    private void buildPaths() {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        if (w == cachedW && h == cachedH && musicPath != null && replayPath != null
                && settingsPath != null) {
            return;
        }
        cachedW = w;
        cachedH = h;
        float r = Math.min(w, h) / 2f;
        musicPath = place(SvgPath.parse(D_MUSIC), w, h, r * 1.06f / 24f);
        replayPath = place(SvgPath.parse(D_REPLAY), w, h, r * 1.12f / 24f);
        settingsPath = place(SvgPath.parse(D_SETTINGS), w, h, r * 1.10f / 24f);
        // 齿轮中心的圆要和外形挖出"洞"，用奇偶填充规则最稳
        settingsPath.setFillType(Path.FillType.EVEN_ODD);
    }

    private Path place(Path p, int w, int h, float scale) {
        Matrix m = new Matrix();
        m.setScale(scale, scale);
        m.postTranslate(w / 2f - 12f * scale, h / 2f - 12f * scale);
        p.transform(m);
        return p;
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
        float r = Math.min(w, h) / 2f;
        float s = r * 0.42f;

        if (warm) {
            bgPaint.setShader(new LinearGradient(cx - r, cy - r, cx + r, cy + r,
                    new int[]{0xFFFFCB8B, 0xFFEE9550}, new float[]{0f, 1f},
                    Shader.TileMode.CLAMP));
        } else {
            bgPaint.setShader(new LinearGradient(cx - r, cy - r, cx + r, cy + r,
                    new int[]{0xFF3A3F49, 0xFF24272E}, new float[]{0f, 1f},
                    Shader.TileMode.CLAMP));
        }
        canvas.drawCircle(cx, cy, r, bgPaint);
        bgPaint.setShader(null);

        buildPaths();

        switch (icon) {
            case ICON_PLAY: {
                path.reset();
                path.moveTo(cx - s * 0.62f, cy - s * 0.95f);
                path.lineTo(cx + s * 0.92f, cy);
                path.lineTo(cx - s * 0.62f, cy + s * 0.95f);
                path.close();
                canvas.drawPath(path, iconPaint);
                break;
            }
            case ICON_PAUSE: {
                float bw = s * 0.34f;
                float bh = s * 1.7f;
                canvas.drawRect(cx - s * 0.72f, cy - bh / 2f,
                        cx - s * 0.72f + bw, cy + bh / 2f, iconPaint);
                canvas.drawRect(cx + s * 0.14f, cy - bh / 2f,
                        cx + s * 0.14f + bw, cy + bh / 2f, iconPaint);
                break;
            }
            case ICON_REWIND: {
                if (replayPath != null) {
                    canvas.drawPath(replayPath, iconPaint);
                }
                break;
            }
            case ICON_SETTINGS: {
                if (settingsPath != null) {
                    canvas.drawPath(settingsPath, iconPaint);
                }
                break;
            }
            case ICON_CAL: {
                // 十字：一横一竖，等长等粗，交点居中
                float arm = s * 1.62f;
                float th = s * 0.40f;
                canvas.drawRect(cx - arm / 2f, cy - th / 2f, cx + arm / 2f, cy + th / 2f, iconPaint);
                canvas.drawRect(cx - th / 2f, cy - arm / 2f, cx + th / 2f, cy + arm / 2f, iconPaint);
                break;
            }
            case ICON_DISC: {
                textPaint.setTextSize(r * 0.92f);
                float base = cy - (textPaint.descent() + textPaint.ascent()) / 2f;
                canvas.drawText("盘", cx, base, textPaint);
                break;
            }
            case ICON_MUSIC:
            default: {
                if (musicPath != null) {
                    canvas.drawPath(musicPath, iconPaint);
                }
                break;
            }
        }
        iconPaint.setStyle(Paint.Style.FILL);
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }
}
