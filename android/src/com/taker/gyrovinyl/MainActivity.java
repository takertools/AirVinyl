package com.taker.gyrovinyl;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.io.InputStream;
import java.util.Locale;

/**
 * AirVinyl（原 GyroVinyl）：手机平铺水平旋转 → 音乐按转速变倍速（33⅓ / 45 RPM = 1.0×）。
 * 两套界面：竖屏「手动」（全套控件）、横屏「盘动」（只留载入歌曲与基准转速）。
 */
public class MainActivity extends Activity implements SensorEventListener {

    private static final int REQ_PICK = 1001;
    private static final int REQ_DISC_ART = 1002;
    private static final int REQ_SCAN = 1003;

    private static final int BG_TOP_DEFAULT = 0xFF1A1D24;
    private static final int BG_BOT_DEFAULT = 0xFF090A0D;
    // 这几个颜色会随皮肤变化，所以不是 final
    private static int BG_TOP = BG_TOP_DEFAULT;
    private static int BG_BOT = BG_BOT_DEFAULT;
    private static int ACCENT_WARM = 0xFFFFB05C;
    private static int ACCENT_COOL = 0xFFFF5A4E;
    private static final int TEXT_MAIN = 0xFFF3F4F6;
    private static final int TEXT_DIM = 0xFF8A909B;
    private static final int INFO_COLOR = 0xFF9FB0C2;

    private static final int MODE_GYRO = 0;
    private static final int MODE_NORMAL = 1;

    /** 安静判定：读数相对短期均值的波动低于此值（rad/s）就认为手机没在转 */
    private static final float QUIET_DEV = 0.050f;
    /** 读数偏离短期均值超过此值（rad/s）立刻判定"在转"。
     *  短期均值的时间常数是 MEAN_TAU_SEC=0.30s，稳态旋转时偏离量≈ω×0.30，
     *  所以 0.040 等价于"转速超过 0.13 rad/s（0.04 倍速）就算在转"。 */
    private static final float MOVE_JUMP = 0.040f;
    /** 静止地板：角速度低于此值一律视为没动（rad/s，约 0.38 转/分） */
    private static final float STILL_OMEGA = 0.040f;
    /** 超前预测的满额角速度（rad/s）：低于这个值时预测按比例减弱，避免急停时预测成反向 */
    private static final float LEAD_FULL_OMEGA = 1.0f;
    /** 倍速对称死区：幅度小于此值一律不动 */
    private static final double DEAD_RATE = 0.050;
    /** 反向（倒放）确认：需要持续 0.4 秒、幅度 ≥ 0.16，且此刻仍不低于峰值的 95%（挡掉急停回弹） */
    private static final long REVERSE_HOLD_NS = 400000000L;
    private static final double REVERSE_MIN_RATE = 0.160;
    private static final float REVERSE_PEAK_KEEP = 0.95f;
    /** 急停刹车保护：正放中斜率低于此值（rad/s²）视为"猛踩刹车"，之后 0.9 秒内不许倒放 */
    private static final float BRAKE_SLOPE = -5.0f;
    private static final long BRAKE_HOLD_NS = 900000000L;
    /** 刹车保护期内，只有幅度 ≥ 这个值的反向才算真倒放 */
    private static final double BRAKE_ALLOW_RATE = 0.300;
    /** 起转 / 停转的倍速阈值（相对 1.0×），中间留滞环 */
    private static final double START_RATE = 0.055;
    private static final double STOP_RATE = 0.012;

    private AudioEngine engine = new AudioEngine();
    /** 正在用系统选曲器挑歌：这段时间 Activity 会 onPause，但不能把音乐停掉 */
    private boolean pickingFile = false;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private FrameLayout container;
    private LinearLayout portraitRoot;
    private FrameLayout landRoot;

    private VinylDiscView discView;
    private WaveView waveView;
    private LandscapeHudView hudView;

    private TextView titleView;
    private TextView artistView;
    private TextView remainView;
    private TextView statusView;
    private TextView infoView;
    private TextView respValueView;

    private IconCircleView btnPlay;
    private IconCircleView btnPickP;
    private IconCircleView btnRewind;
    private Button btnInv;
    private IconCircleView btnCal;
    private IconCircleView btnModeP;    // 盘动（切横屏）
    private VolSquareView btnVolKey;
    private Button btnZoomIn;
    private Button btnZoomOut;
    /** 4 个 hotcue：点一下跳回已存位置，长按把当前位置存进该键 */
    private static final int CUE_COUNT = 4;
    private static final int[] CUE_COLORS = {0xFF4A90D9, 0xFFE9A23B, 0xFF57B86B, 0xFFD9564C};
    private Button[] cuePads;
    private final long[] cueMs = {-1L, -1L, -1L, -1L};
    /** 波形放大倍数，切换方向重建界面后保持 */
    private float waveZoom = 1f;

    private LinearLayout btn45;
    private LinearLayout btn33;
    private TextView lb45, ub45, lb33, ub33, lbModeL;

    private int uiOrientation = Configuration.ORIENTATION_PORTRAIT;
    private int driveMode = MODE_GYRO;
    private boolean gyroRegistered = false;

    /** 音量映射是否反转：V/左键 = 100（false）或 V/左键 = 0（true） */
    private boolean volInvert = false;

    /** 音量键当前是否为"开"（100%），背光跟着它走 */
    private boolean volOn = true;
    /** 横屏可视化风格（0..STYLE_COUNT-1），设置页里可换 */
    private int vizStyle = 0;
    /** 皮肤（0..Skin.COUNT-1） */
    private int skinIdx = 0;
    /** 竖屏圆盘当前用的内置配色（自定义封面时是 VinylDiscView.DISC_CUSTOM） */
    private int discStyle = 0;
    /** 唱片列表里的一项：内置配色（builtin>=0）或用户自己加的封面（builtin=-1） */
    private static final class DiscEntry {
        int builtin;
        String uri;
        Bitmap bmp;

        DiscEntry(int builtin, String uri) {
            this.builtin = builtin;
            this.uri = uri;
        }
    }

    /** 参考列表：默认 9 种 Serato 配色，用户加的封面追加在后面（可长按删除） */
    private final java.util.ArrayList<DiscEntry> discList = new java.util.ArrayList<>();
    private int discSel = 0;
    /** 唱片页里"已经长按亮出减号"的那一格（-1 = 没有）；点减号才真删 */
    private int discDeleteArmed = -1;
    /** 横屏基准键的按压状态：两个同时按住 = 自动播放 */
    private boolean b45Down = false;
    private boolean b33Down = false;
    private boolean dualFired = false;
    private Runnable dualHold;
    /** 设置里的「主音量」0..1：音量键开的时候实际输出 = 主音量 */
    private float masterVol = 1.0f;
    /** 设置里的「灵敏度」：手指搓盘的角度速度乘这个系数 */
    private float scratchGain = 1.0f;
    /** 音量控制模式：连点模式（点一下切 100/0）、断触模式（按住才 100%） */
    private static final int VOL_TAP = 0;
    private static final int VOL_HOLD = 1;
    private int volMode = VOL_TAP;
    /** 设置页浮层（打开时盖在界面上） */
    private View settingsOverlay;
    /** 可视化/皮肤/唱片 选择页的整屏容器 */
    private View pickerOverlay;

    // ---- DVS 模式（手机当实体转盘，给电脑上的 Mixxx 搓盘）
    private View dvsOverlay;
    /** 启动闪屏层：logo 淡入 → 停留 → 淡出后露出主界面 */
    private FrameLayout splashOverlay;
    private DvsSender dvsSender;
    /** AirVinyl 桌面控制页的独立发送器；与 dvsSender 互斥，任一时刻只跑一路 */
    private DvsSender avSender;
    /** 扫码快连：本次唤起解析出的电脑地址（兜底用，已同步写入偏好） */
    private String pairIp = "";
    private int pairPort = 0;
    /** 待扫码结果回填的地址栏引用 */
    private EditText scanIpField;
    private EditText scanPortField;
    private final Handler dvsUi = new Handler(Looper.getMainLooper());
    private Runnable dvsTicker;

    /** 1.0× 对应的基准转速：33⅓ 或 45 RPM */
    private double baseRpm = 33.3333;

    private boolean dragActive = false;
    private float dragLastAngle = 0f;
    private long dragLastTs = 0L;
    private double dragRate = 0.0;

    private SensorManager sensorManager;
    private Sensor gyro;
    private HandlerThread sensorThread;
    private Handler sensorHandler;

    private float filteredWz = 0f;
    private float gyroBias = 0f;
    private long lastSensorTs = 0L;
    private boolean calibrating = false;
    private float calSum = 0f;
    private int calCount = 0;
    private long calStartTs = 0L;
    private float calMin = 0f;
    private float calMax = 0f;
    /** 是否已拿到可信零点：有了就不要再在 onResume 里反复自动校准 */
    private boolean biasValid = false;
    private AudioManager audioManager;
    /** 为校准临时注册了传感器（手动模式下本来不注册） */
    private boolean calTempGyro = false;
    /** 刚点了 手动/盘动 切换，等界面重建完自动校准一次 */
    private boolean calWhenSwitching = false;
    /** 校准连续失败窗口数：到上限就放弃，别让界面卡在"正在校准"里 */
    private int calFailCount = 0;
    private long restSinceTs = 0L;
    private float meanRaw = 0f;
    private float devRaw = 0f;
    private boolean rawSeeded = false;
    private float hzEst = 200f;
    private volatile boolean dbgQuiet = false;
    private volatile boolean dbgRest = false;
    /** 静止检测的时间常数（秒）：按 dt 折算，与传感器采样率无关 */
    private static final float MEAN_TAU_SEC = 0.30f;
    private static final float DEV_TAU_SEC = 0.12f;
    private static final float SLOPE_TAU_SEC = 0.012f;
    /** 零点物理上限（rad/s）：真实陀螺仪零偏远小于此值，超过就是被旋转量污染了 */
    private static final float BIAS_MAX_ABS = 0.8f;
    /** 校准采样窗口允许的最大波动（rad/s）：超过说明手机在动，不能拿它当零点 */
    private static final float CAL_MAX_SPREAD = 0.12f;
    /** 零点本身不可能这么大（rad/s），超过就是"正在旋转被当成零点" */
    private static final float CAL_MAX_ABS = 1.0f;
    /** 新零点与旧零点相差太多也拒绝（正常漂移远小于这个值） */
    private static final float CAL_MAX_JUMP = 1.5f;
    private volatile double displayOmega = 0.0;
    /** 诊断快照（只为了在界面上看到内部状态，定位真机问题时用） */
    private volatile float dbgWz = 0f;
    private volatile double dbgRate = 0.0;
    private volatile boolean dbgBraking = false;
    /** 最近一次"在转却没声"的快照，界面上常驻显示，方便事后截图 */
    private volatile String anomText = "";
    private long lastAnomTs = 0L;
    private volatile double displayRpm = 0.0;

    private volatile float filterTau = 0.020f;
    private static final float LEAD_SEC = 0.060f;
    private float prevWz = 0f;
    private float slopeSmoothed = 0f;
    private boolean spinning = false;
    private int playDir = 0;
    private long revSinceTs = 0L;
    private float revPeak = 0f;
    private long brakeUntilTs = 0L;

    private String trackTitle = "";
    private String trackArtist = "";
    private Bitmap artBitmap;
    private float[] peaksCache;

    // ------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        handlePairIntent(getIntent());

        container = new FrameLayout(this);
        setContentView(container);
        uiOrientation = Configuration.ORIENTATION_PORTRAIT;
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        // 上次选的横屏可视化风格
        try {
            vizStyle = getSharedPreferences("gyrovinyl", MODE_PRIVATE).getInt("vizStyle", 0);
            skinIdx = getSharedPreferences("gyrovinyl", MODE_PRIVATE).getInt("skin", 0);
            discStyle = getSharedPreferences("gyrovinyl", MODE_PRIVATE).getInt("disc", 0);
        } catch (Throwable ignored) {
        }
        if (vizStyle < 0 || vizStyle >= LandscapeHudView.STYLE_COUNT) {
            vizStyle = 0;
        }
        if (skinIdx < 0 || skinIdx >= Skin.COUNT) {
            skinIdx = 0;
        }
        if (discStyle < 0 || discStyle >= VinylDiscView.DISC_COUNT) {
            discStyle = 0;
        }
        initDiscList();
        syncPalette();
        buildUi();
        showSplash();

        engine.setListener(new AudioEngine.Listener() {
            @Override
            public void onPrepared(long durationMs, int sampleRate, int channels) {
                final long d = durationMs;
                final int sr = sampleRate;
                final int ch = channels;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        onAudioReady(d, sr, ch);
                    }
                });
            }

            @Override
            public void onError(final String message) {
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        setStatus("✗ " + message);
                    }
                });
            }
        });

        sensorManager = (SensorManager) getSystemService(SENSOR_SERVICE);        if (sensorManager != null) {
            gyro = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        }

        sensorThread = new HandlerThread("gyro-sensor");
        sensorThread.start();
        sensorHandler = new Handler(sensorThread.getLooper());

        // 蓝牙（或任何音频外接设备）一接上就自动校准一次零点：
        // 走 AudioManager 的设备回调，不需要 BLUETOOTH_CONNECT 这类运行时权限。
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (audioManager != null) {
            audioManager.registerAudioDeviceCallback(new AudioDeviceCallback() {
                @Override
                public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
                    if (hasBluetoothAudio(addedDevices)) {
                        autoCalibrate("蓝牙已连接");
                    }
                }
            }, ui);
        }
    }

    /** 启动闪屏：logo 淡入，停留片刻后与遮罩一起淡出，再移除露出主界面。 */
    private void showSplash() {
        splashOverlay = new FrameLayout(this);
        splashOverlay.setBackgroundColor(BG_TOP_DEFAULT);
        splashOverlay.setClickable(true);

        // 与 BPM 识别 App 同款摆放：水平行 weightSum=10，左右各留 3 份，图标占 4 份（屏宽 40%），高 120dp、居中、fitCenter。
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setWeightSum(10f);
        row.setGravity(Gravity.CENTER);

        View left = new View(this);
        View right = new View(this);
        LinearLayout.LayoutParams spacerLp = new LinearLayout.LayoutParams(0, (int) dp(120), 3f);

        final ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.logo);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        logo.setAdjustViewBounds(true);
        logo.setAlpha(0f);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(0, (int) dp(120), 4f);

        row.addView(left, spacerLp);
        row.addView(logo, logoLp);
        row.addView(right, spacerLp);

        splashOverlay.addView(row, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER));

        container.addView(splashOverlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 推迟到布局完成、视图上屏后再启动动画，避免淡入在首帧前就跑完。
        container.post(new Runnable() {
            @Override
            public void run() {
                logo.animate().alpha(1f).setDuration(500).withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        ui.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                if (splashOverlay == null) return;
                                logo.animate().alpha(0f).setDuration(500).start();
                                splashOverlay.animate().alpha(0f).setDuration(500).withEndAction(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (splashOverlay != null && splashOverlay.getParent() != null) {
                                            ((ViewGroup) splashOverlay.getParent()).removeView(splashOverlay);
                                        }
                                        splashOverlay = null;
                                    }
                                }).start();
                            }
                        }, 1000);
                    }
                }).start();
            }
        });
    }

    private static boolean hasBluetoothAudio(AudioDeviceInfo[] devices) {
        if (devices == null) {
            return false;
        }
        for (AudioDeviceInfo d : devices) {
            if (d == null) {
                continue;
            }
            int t = d.getType();
            if (t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    || t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                return true;
            }
            if (Build.VERSION.SDK_INT >= 31
                    && (t == AudioDeviceInfo.TYPE_BLE_HEADSET
                    || t == AudioDeviceInfo.TYPE_BLE_SPEAKER)) {
                return true;
            }
        }
        return false;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (sensorManager == null || gyro == null) {
            setStatus("✗ 这台手机没有陀螺仪传感器，只能用拖盘手动控制。");
        } else if (driveMode == MODE_NORMAL) {
            applyRate(1.0);
        } else {
            enableGyro();
            // 只在还没有可信零点时才自动校准；有零点就别再在每次回到前台时打断播放
            if (!biasValid) {
                startCalibration();
            }
        }
        ui.post(ticker);
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(ticker);
        disableGyro();
        if (!pickingFile) {
            engine.setRate(0);
        }
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(ticker);
        engine.release();
        if (sensorThread != null) {
            sensorThread.quitSafely();
            sensorThread = null;
            sensorHandler = null;
        }
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        uiOrientation = newConfig.orientation;
        if (uiOrientation == Configuration.ORIENTATION_LANDSCAPE) {
            // 横屏是专属旋转播放的版本：强制回到陀螺仪驱动。
            // 不管之前是什么状态，一进横屏都重新注册一次（已注册时是空操作），
            // 避免"切到横屏陀螺仪没启动"这种半死状态。
            driveMode = MODE_GYRO;
            enableGyro();
        }
        // DVS / AirVinyl 子页是独立 overlay，方向切换时不重建主界面，否则会把子页清掉
        if (dvsOverlay == null) {
            buildUi();
        }
        if (calWhenSwitching) {
            calWhenSwitching = false;
            // 等新界面铺好再校准，避免在重建过程中改状态
            ui.post(new Runnable() {
                @Override
                public void run() {
                    autoCalibrate("切换模式后");
                }
            });
        }
    }

    // ------------------------------------------------------------------ UI

    private float dp(float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    /**
     * 字号一律按 dp 设置（不再用 sp），否则系统「字体大小」设置会把界面整体放大，
     * 真机上就和预览页对不上了。数值直接对应预览页的 px。
     */
    private void setTextDp(TextView v, float dpVal) {
        v.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(dpVal));
        v.setIncludeFontPadding(false);
    }

    private void buildUi() {
        container.removeAllViews();
        settingsOverlay = null;
        if (dvsOverlay != null) {
            if (dvsTicker != null) {
                dvsUi.removeCallbacks(dvsTicker);
                dvsTicker = null;
            }
            if (dvsSender != null && dvsSender.isRunning()) {
                dvsSender.stop();
            }
            dvsOverlay = null;
        }
        if (avSender != null && avSender.isRunning()) {
            avSender.stop();
        }
        avSender = null;
        pickerOverlay = null;
        discView = null;
        waveView = null;
        hudView = null;
        titleView = null;
        artistView = null;
        remainView = null;
        statusView = null;
        infoView = null;
        respValueView = null;
        btnPlay = null;
        btnPickP = null;
        btnRewind = null;
        btnInv = null;
        btnCal = null;
        btnModeP = null;
        btnVolKey = null;
        btnZoomIn = null;
        btnZoomOut = null;
        cuePads = null;
        lb45 = null;
        ub45 = null;
        lb33 = null;
        ub33 = null;
        lbModeL = null;

        if (uiOrientation == Configuration.ORIENTATION_LANDSCAPE) {
            buildLandscape();
            // 横屏盘动跟随主音量（AirFader / 主页可调），与竖屏同一套音量
            engine.setVolume(volOn ? masterVol : 0f);
            // 兜底：横屏必须始终有陀螺仪在跑（重进 App 就是横屏、或重建后漏注册时补上）
            driveMode = MODE_GYRO;
            enableGyro();
        } else {
            buildPortrait();
            // 回竖屏恢复音量键语义
            engine.setVolume(volOn ? masterVol : 0f);
        }
        refreshUi();
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private Button baseButton(String text, int textColor, float textSize) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(textColor);
        setTextDp(b, textSize);
        b.setAllCaps(false);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setPadding(0, 0, 0, 0);
        b.setMinHeight(0);
        b.setMinWidth(0);
        b.setMinimumHeight(0);
        b.setMinimumWidth(0);
        try {
            b.setStateListAnimator(null);
        } catch (Throwable ignored) {
        }
        return b;
    }

    private Button makeCircleButton(String text, float textSize) {
        Button b = baseButton(text, 0xFFE8ECF1, textSize);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColors(new int[]{0xFF3A3F49, 0xFF24272E});
        bg.setOrientation(GradientDrawable.Orientation.TL_BR);
        b.setBackground(bg);
        return b;
    }

    private Button makeMiniPill(String text) {
        Button b = baseButton(text, TEXT_DIM, 9f);
        b.setBackground(miniPillBg(false));
        return b;
    }

    private GradientDrawable miniPillBg(boolean active) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(active ? 0x29FFB05C : 0x0DFFFFFF);
        bg.setCornerRadius(dp(13));
        bg.setStroke((int) dp(1), active ? 0x7FFFB05C : 0x1AFFFFFF);
        return bg;
    }

    private GradientDrawable roundBg(boolean active) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(active ? 0x29FFB05C : 0x0DFFFFFF);
        bg.setStroke((int) dp(1), active ? 0x7FFFB05C : 0x1AFFFFFF);
        return bg;
    }

    // ------------------------------------------------------------ 设置页

    private static final class Slider {
        final TextView value;
        final SeekBar bar;

        Slider(TextView value, SeekBar bar) {
            this.value = value;
            this.bar = bar;
        }
    }

    /** DVS 灵敏度滑杆的刻度：0.20×~3.00×，每档 0.01×，1.00× 一定拉得到 */
    private static final int DVS_SENS_MAX_P = 280;
    private static final float DVS_SENS_MIN = 0.2f;

    private static float dvsSensFromProgress(int p) {
        float s = DVS_SENS_MIN + p * 0.01f;
        if (Math.abs(s - 1.0f) <= 0.02f) {
            s = 1.0f;                      // 靠近 1.00× 时吸附，防止只能拉到 0.98/1.01
        }
        return Math.round(s * 100f) / 100f;
    }

    private static int dvsSensToProgress(float s) {
        s = Math.max(DVS_SENS_MIN, Math.min(3.0f, s));
        return Math.round((s - DVS_SENS_MIN) / 0.01f);
    }

    /** 转速微调滑杆：直接填标称转速 10.00~50.00 RPM，每档 0.01，33.33 / 45 都拉得到 */
    private static final int DVS_RPM_MAX_P = 4000;
    private static final float DVS_RPM_MIN = 10.0f;
    private static final float DVS_RPM_MAX = 50.0f;
    /** 显示偏移用的基准：33.33，填 33.33 时偏差显示 +0.00 */
    private static final float DVS_RPM_BASE = 33.33f;

    /** 相对 33.33 的偏移文本，例如 “+11.67” / “-0.00” 统一成 “+0.00” */
    private static String dvsRpmDelta(float r) {
        float d = Math.round((r - DVS_RPM_BASE) * 100f) / 100f;
        if (d == 0f) d = 0f;
        return String.format(Locale.US, "%+.2f", d);
    }

    /** 拖动吸附：靠近 33.33 / 45.00 就咬住，其余按 0.10 栅格（滑杆本身分辨率不够 0.01） */
    private static float dvsSnapRpm(float r) {
        if (Math.abs(r - DVS_RPM_BASE) <= 0.15f) return DVS_RPM_BASE;
        if (Math.abs(r - 45.0f) <= 0.15f) return 45.0f;
        return Math.round(r / 0.1f) * 0.1f;
    }

    /** 把滑杆、读数、sender、prefs 一次对齐到某个灵敏度（精确到 0.01×） */
    private void applyDvsSens(Slider slider, android.content.SharedPreferences sp, float sens) {
        float max = DVS_SENS_MIN + DVS_SENS_MAX_P * 0.01f;
        float s = Math.round(Math.max(DVS_SENS_MIN, Math.min(max, sens)) * 100f) / 100f;
        dvsSender.setSensitivity(s);
        slider.bar.setProgress(dvsSensToProgress(s));
        slider.value.setText(String.format(Locale.US, "%.2f×", s));
        sp.edit().putFloat("dvsSens", s).apply();
    }

    /** 把滑杆、读数、sender、prefs 一次对齐到某个标称转速（精确到 0.01） */
    private void applyDvsRpm(Slider slider, android.content.SharedPreferences sp, float rpm) {
        float t = Math.round(Math.max(DVS_RPM_MIN, Math.min(DVS_RPM_MAX, rpm)) * 100f) / 100f;
        dvsSender.setTargetRpm(t);
        slider.bar.setProgress(dvsRpmToProgress(t));
        slider.value.setText(String.format(Locale.US, "%.2f RPM (%s)", t, dvsRpmDelta(t)));
        sp.edit().putFloat("dvsRpm", t).apply();
    }

    private static float dvsRpmFromProgress(int p) {
        float r = DVS_RPM_MIN + p * 0.01f;
        return Math.round(r * 100f) / 100f;
    }

    private static int dvsRpmToProgress(float r) {
        r = Math.max(DVS_RPM_MIN, Math.min(DVS_RPM_MAX, r));
        return Math.round((r - DVS_RPM_MIN) / 0.01f);
    }

    /** 设置页里的一行：标题 + 右侧当前值 + 滑杆 +（可选）灰字说明 */
    private Slider addSlider(LinearLayout card, String name, int progress, String valueText,
                             String hint) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams blp = matchWrap();
        blp.topMargin = (int) dp(13);
        card.addView(box, blp);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        box.addView(head, matchWrap());

        TextView n = new TextView(this);
        n.setText(name);
        n.setTextColor(0xFFDCE1E8);
        setTextDp(n, 11.5f);
        head.addView(n, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView v = new TextView(this);
        v.setText(valueText);
        v.setTextColor(ACCENT_WARM);
        v.setTypeface(Typeface.MONOSPACE);
        setTextDp(v, 11.5f);
        v.setGravity(Gravity.END);
        head.addView(v, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        SeekBar bar = new SeekBar(this);
        bar.setMax(100);
        bar.setProgress(progress);
        bar.setProgressTintList(ColorStateList.valueOf(ACCENT_WARM));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(0x33FFFFFF));
        bar.setThumbTintList(ColorStateList.valueOf(0xFFFFF3E2));
        box.addView(bar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        if (hint != null) {
            TextView h = new TextView(this);
            h.setText(hint);
            h.setTextColor(0xFF7E8794);
            setTextDp(h, 9f);
            box.addView(h, matchWrap());
        }
        return new Slider(v, bar);
    }

    private void showSettings() {
        if (settingsOverlay != null) {
            return;
        }
        FrameLayout scrim = new FrameLayout(this);
        scrim.setBackgroundColor(0xD9040507);
        scrim.setClickable(true);
        scrim.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hideSettings();
            }
        });

        final LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(0xF214171D);
        cardBg.setCornerRadius(dp(18));
        cardBg.setStroke((int) dp(1), 0x26FFFFFF);
        card.setBackground(cardBg);
        card.setPadding((int) dp(16), (int) dp(12), (int) dp(16), (int) dp(14));
        card.setClickable(true);   // 点卡片本身不要关掉面板

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(titleRow, matchWrap());

        TextView title = new TextView(this);
        title.setText("设置");
        title.setTextColor(0xFFF1F4F8);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        setTextDp(title, 14f);
        titleRow.addView(title, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button close = makeMiniPill("关闭");
        titleRow.addView(close, new LinearLayout.LayoutParams(
                (int) dp(52), (int) dp(24)));
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hideSettings();
            }
        });

        // ① 响应（原主界面那条滑杆搬进来）
        int respP = Math.round((0.080f - filterTau) / 0.075f * 100f);
        if (respP < 0) respP = 0;
        if (respP > 100) respP = 100;
        Slider sResp = addSlider(card, "响应", respP,
                Math.round(filterTau * 1000f) + "ms", "越小越跟手，越大越稳（防抖）");
        sResp.bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                float tau = 0.080f - (progress / 100f) * 0.075f;
                filterTau = tau;
                sResp.value.setText(Math.round(tau * 1000f) + "ms");
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });

        // ② 灵敏度（手指搓盘）
        int sensP = Math.round((scratchGain - 0.2f) / 1.8f * 100f);
        Slider sSens = addSlider(card, "灵敏度", sensP,
                String.format(Locale.US, "%.2f×", scratchGain), "手指搓盘的跟随倍数：越大越过瘾，越小越细腻");
        sSens.bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                scratchGain = 0.2f + (progress / 100f) * 1.8f;
                sSens.value.setText(String.format(Locale.US, "%.2f×", scratchGain));
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });

        // ③ 主音量
        final Slider sVol = addSlider(card, "主音量", Math.round(masterVol * 100f),
                Math.round(masterVol * 100f) + "%", "音量键开着时的实际输出大小");
        sVol.bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                setMasterVol(progress / 100f);
                sVol.value.setText(progress + "%");
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });

        // ④ 音量控制模式：连点 / 断触
        LinearLayout modeBox = new LinearLayout(this);
        modeBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams mbLp = matchWrap();
        mbLp.topMargin = (int) dp(14);
        card.addView(modeBox, mbLp);

        TextView modeTitle = new TextView(this);
        modeTitle.setText("音量控制模式");
        modeTitle.setTextColor(0xFFDCE1E8);
        setTextDp(modeTitle, 11.5f);
        modeBox.addView(modeTitle, matchWrap());

        final Button chipTap = baseButton("连点模式", TEXT_DIM, 10.5f);
        final Button chipHold = baseButton("断触模式", TEXT_DIM, 10.5f);
        final LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams clp = matchWrap();
        clp.topMargin = (int) dp(6);
        modeBox.addView(chips, clp);
        chips.addView(chipTap, new LinearLayout.LayoutParams(0, (int) dp(34), 1f));
        LinearLayout.LayoutParams chipHoldLp = new LinearLayout.LayoutParams(0, (int) dp(34), 1f);
        chipHoldLp.leftMargin = (int) dp(8);
        chips.addView(chipHold, chipHoldLp);

        TextView modeHint = new TextView(this);
        modeHint.setText("连点：点一下「开」、再点一下「关」；断触：按住「开」、松手「关」");
        modeHint.setTextColor(0x8CFFFFFF);
        setTextDp(modeHint, 9f);
        LinearLayout.LayoutParams mhLp = matchWrap();
        mhLp.topMargin = (int) dp(5);
        modeBox.addView(modeHint, mhLp);

        final Runnable paintMode = new Runnable() {
            @Override
            public void run() {
                chipTap.setBackground(miniPillBg(volMode == VOL_TAP));
                chipTap.setTextColor(volMode == VOL_TAP ? ACCENT_WARM : TEXT_DIM);
                chipHold.setBackground(miniPillBg(volMode == VOL_HOLD));
                chipHold.setTextColor(volMode == VOL_HOLD ? ACCENT_WARM : TEXT_DIM);
            }
        };
        paintMode.run();

        chipTap.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                volMode = VOL_TAP;
                paintMode.run();
                setStatus("音量控制：连点模式（点一下「开」，再点一下「关」）");
            }
        });
        chipHold.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                volMode = VOL_HOLD;
                paintMode.run();
                if (volOn) {
                    applyVolume(false);   // 断触模式下没按住就该是 0%
                }
                setStatus("音量控制：断触模式（按住 = 开，松手 = 关）");
            }
        });

        // ⑤ 三个独立子页：可视化 / 皮肤 / 更换唱片（都带预览，点进去选）
        addNavRow(card, "可视化（横屏动态波形）", LandscapeHudView.STYLE_NAMES[vizStyle],
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        hideSettings();
                        showVizPicker();
                    }
                });
        addNavRow(card, "皮肤", Skin.NAMES[skinIdx],
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        hideSettings();
                        showSkinPicker();
                    }
                });
        addNavRow(card, "更换唱片", discNameAt(discSel),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        hideSettings();
                        showDiscPicker();
                    }
                });

        TextView tip = new TextView(this);
        tip.setText("提示：hotcue 轻点记录当前位置，长按 1.5 秒取消记录。");
        tip.setTextColor(0xFF7E8794);
        setTextDp(tip, 9f);
        LinearLayout.LayoutParams tipLp = matchWrap();
        tipLp.topMargin = (int) dp(12);
        card.addView(tip, tipLp);

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        cardLp.gravity = Gravity.CENTER;
        cardLp.leftMargin = (int) dp(18);
        cardLp.rightMargin = (int) dp(18);
        scrim.addView(card, cardLp);

        container.addView(scrim, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        settingsOverlay = scrim;
    }

    private void hideSettings() {
        if (settingsOverlay == null) {
            return;
        }
        container.removeView(settingsOverlay);
        settingsOverlay = null;
    }

    /** 解析扫码快连唤起链接 airvinyl://connect?ip=&port=&probe=&name=，把地址写入各连接页偏好。 */
    private void handlePairIntent(Intent intent) {
        if (intent == null) return;
        Uri u = intent.getData();
        if (u == null || !"airvinyl".equals(u.getScheme())) return;
        String ip = u.getQueryParameter("ip");
        String portStr = u.getQueryParameter("port");
        if (ip == null) return;
        ip = ip.trim();
        if (ip.length() == 0) return;
        int port = 9000;
        if (portStr != null) {
            try {
                port = Integer.parseInt(portStr.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        if (port <= 0) port = 9000;
        pairIp = ip;
        pairPort = port;
        android.content.SharedPreferences sp = getSharedPreferences(DVS_PREF, MODE_PRIVATE);
        android.content.SharedPreferences.Editor ed = sp.edit();
        // AirVinyl 桌面控制页 + Mixxx DVS 页回填；时间码页只回填 IP，端口保留 9100
        ed.putString("avIp", ip).putInt("avPort", port);
        ed.putString("dvsIp", ip).putInt("dvsPort", port);
        ed.putString("vdjIp", ip);
        ed.apply();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handlePairIntent(intent);
    }

    /** 打开内置扫码页，结果回填到指定地址栏。 */
    private void launchScan(EditText ipField, EditText portField) {
        scanIpField = ipField;
        scanPortField = portField;
        startActivityForResult(new Intent(this, ScanActivity.class), REQ_SCAN);
    }

    /** 解析扫码文本：airvinyl://connect?ip=&port=，或裸 ip / ip:port。返回 [ip, port]，失败 null。 */
    private static String[] parsePairText(String text) {
        if (text == null) return null;
        text = text.trim();
        if (text.length() == 0) return null;
        String ip = null;
        int port = 0;
        try {
            if (text.startsWith("airvinyl://") || text.startsWith("airvinyl:")) {
                Uri u = Uri.parse(text);
                ip = u.getQueryParameter("ip");
                String ps = u.getQueryParameter("port");
                if (ps != null) {
                    try { port = Integer.parseInt(ps.trim()); } catch (NumberFormatException ignored) {}
                }
            } else {
                String t = text.replaceFirst("^https?://", "");
                int slash = t.indexOf('/');
                if (slash >= 0) t = t.substring(0, slash);
                int colon = t.indexOf(':');
                if (colon > 0) {
                    ip = t.substring(0, colon).trim();
                    String rest = t.substring(colon + 1).trim();
                    try { port = Integer.parseInt(rest); } catch (NumberFormatException ignored) {}
                } else {
                    ip = t.trim();
                }
            }
        } catch (Throwable ignored) {
        }
        if (ip == null || ip.length() == 0) return null;
        if (port <= 0) port = 9000;
        return new String[]{ip, String.valueOf(port)};
    }

    // ------------------------------------------------------------ DVS 模式（手机当实体转盘）

    private static final String DVS_PREF = "gyrovinyl";

    /** DVS 模式首页：三个宿主软件入口（目前只有 Mixxx 可用）。 */
    private void showDvs() {
        if (dvsOverlay != null) {
            return;
        }
        FrameLayout scrim = new FrameLayout(this);
        scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{BG_TOP, BG_BOT}));
        scrim.setClickable(true);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding((int) dp(16), (int) dp(14), (int) dp(16), (int) dp(18));
        page.setClickable(true);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        page.addView(head, matchWrap());

        Button back = makeMiniPill("‹ 返回");
        back.setTextColor(TEXT_MAIN);
        head.addView(back, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, (int) dp(26)));
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hideDvs();
            }
        });

        TextView title = new TextView(this);
        title.setText("DVS 模式");
        title.setTextColor(TEXT_MAIN);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        setTextDp(title, 14f);
        title.setGravity(Gravity.CENTER);
        head.addView(title, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(0xF214171D);
        cardBg.setCornerRadius(dp(18));
        cardBg.setStroke((int) dp(1), 0x26FFFFFF);
        card.setBackground(cardBg);
        card.setPadding((int) dp(16), (int) dp(14), (int) dp(16), (int) dp(16));
        card.setClickable(true);
        LinearLayout.LayoutParams clp = matchWrap();
        clp.topMargin = (int) dp(18);
        page.addView(card, clp);

        TextView sub = new TextView(this);
        sub.setText("手机当实体转盘，把转速送到电脑上的 DJ 软件里搓盘。先选宿主软件：");
        sub.setTextColor(TEXT_DIM);
        setTextDp(sub, 10f);
        sub.setLineSpacing(dp(2f), 1f);
        card.addView(sub, matchWrap());

        addDvsHostRow(card, "Mixxx", "直连控制", true, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hideDvs();
                showDvsMixxx(false);
            }
        });
        addDvsHostRow(card, "AirVinyl-CD Tap", "触摸搓碟", true, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hideDvs();
                showAirVinyl();
            }
        });
        addDvsHostRow(card, "AirVinyl-Vinyl Roll", "旋转手机", true, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hideDvs();
                showAirVinylVinyl();
            }
        });
        addDvsHostRow(card, "AirFader", "整屏推子", true, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hideDvs();
                showAirFader();
            }
        });

        TextView tip = new TextView(this);
        tip.setText("Mixxx 直连沿用原陀螺控制；AirVinyl 两个页与 AirFader 通过同一 Wi-Fi 把触摸 / 陀螺 / 推子位置发给桌面版。");
        tip.setTextColor(0xFF7E8794);
        setTextDp(tip, 9f);
        tip.setLineSpacing(dp(2f), 1f);
        LinearLayout.LayoutParams tipLp = matchWrap();
        tipLp.topMargin = (int) dp(12);
        card.addView(tip, tipLp);

        scrim.addView(page, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        container.addView(scrim, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        dvsOverlay = scrim;
    }

    /** DVS 首页里一行宿主软件入口；disabled 的置灰不可点。 */
    private void addDvsHostRow(LinearLayout card, String label, String value,
                               boolean enabled, View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(miniPillBg(enabled));
        row.setPadding((int) dp(12), 0, (int) dp(12), 0);
        row.setClickable(enabled);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) dp(46));
        lp.topMargin = (int) dp(10);
        card.addView(row, lp);
        if (enabled && click != null) {
            row.setOnClickListener(click);
        } else {
            row.setAlpha(0.45f);
        }

        TextView n = new TextView(this);
        n.setText(label);
        n.setTextColor(TEXT_MAIN);
        n.setTypeface(Typeface.DEFAULT_BOLD);
        setTextDp(n, 13f);
        row.addView(n, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView v = new TextView(this);
        v.setText(value);
        v.setTextColor(enabled ? ACCENT_WARM : TEXT_DIM);
        setTextDp(v, 10f);
        row.addView(v, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        if (enabled) {
            TextView arrow = new TextView(this);
            arrow.setText("›");
            arrow.setTextColor(ACCENT_WARM);
            setTextDp(arrow, 13f);
            LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            ap.leftMargin = (int) dp(6);
            row.addView(arrow, ap);
        }
    }

    /** DVS 页里的小输入框，风格和 pill 一致。 */
    private EditText dvsField(String hint, String text, int inputType) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setHintTextColor(TEXT_DIM);
        e.setTextColor(TEXT_MAIN);
        e.setText(text);
        e.setInputType(inputType);
        e.setSingleLine(true);
        setTextDp(e, 11f);
        e.setBackground(miniPillBg(false));
        e.setPadding((int) dp(10), 0, (int) dp(10), 0);
        return e;
    }

    /** Mixxx 控制页：地址 / 连接 / 网络自检 / 接管 / 灵敏度 / Deck / 校准 / 播放暂停。 */
    private void showDvsMixxx(final boolean timecode) {
        if (dvsOverlay != null) {
            return;
        }
        final String pfx = timecode ? "vdj" : "dvs";
        final android.content.SharedPreferences sp = getSharedPreferences(DVS_PREF, MODE_PRIVATE);
        String ip0 = sp.getString(pfx + "Ip", "");
        int port0 = sp.getInt(pfx + "Port", timecode ? 9100 : 9000);
        float sens0 = sp.getFloat(pfx + "Sens", 1.0f);
        float rpm0 = sp.getFloat(pfx + "Rpm", 33.33f);
        int deck0 = sp.getInt(pfx + "Deck", 1);

        // 互斥：进入 Mixxx/陀螺页前，停掉 AirVinyl 桌面控制页发送器
        if (avSender != null && avSender.isRunning()) {
            avSender.stop();
        }
        avSender = null;

        if (dvsSender == null) {
            dvsSender = new DvsSender(this);
        }
        dvsSender.setSensitivity(sens0);
        dvsSender.setTargetRpm(rpm0);
        dvsSender.setDeck(deck0);
        dvsSender.setAudioMode(timecode);

        FrameLayout scrim = new FrameLayout(this);
        scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{BG_TOP, BG_BOT}));
        scrim.setClickable(true);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding((int) dp(16), (int) dp(14), (int) dp(16), (int) dp(18));
        scroll.addView(page, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        page.addView(head, matchWrap());

        Button back = makeMiniPill("‹ 返回");
        back.setTextColor(TEXT_MAIN);
        head.addView(back, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, (int) dp(26)));
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hideDvs();
                showDvs();
            }
        });

        TextView title = new TextView(this);
        title.setText(timecode ? "DVS · Virtual DJ" : "DVS · Mixxx");
        title.setTextColor(TEXT_MAIN);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        setTextDp(title, 14f);
        title.setGravity(Gravity.CENTER);
        head.addView(title, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        // ---- 地址行：IP + 端口 + 连接
        LinearLayout addrRow = new LinearLayout(this);
        addrRow.setOrientation(LinearLayout.HORIZONTAL);
        addrRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams arLp = matchWrap();
        arLp.topMargin = (int) dp(16);
        page.addView(addrRow, arLp);

        final EditText ipField = dvsField("电脑 IP", ip0, InputType.TYPE_CLASS_TEXT);
        addrRow.addView(ipField, new LinearLayout.LayoutParams(0, (int) dp(34), 1f));

        final EditText portField = dvsField(String.valueOf(timecode ? 9100 : 9000),
                String.valueOf(port0), InputType.TYPE_CLASS_NUMBER);
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams((int) dp(66), (int) dp(34));
        pLp.leftMargin = (int) dp(6);
        addrRow.addView(portField, pLp);

        final Button connectBtn = baseButton("连接", ACCENT_WARM, 10.5f);
        connectBtn.setBackground(miniPillBg(true));
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams((int) dp(54), (int) dp(34));
        cLp.leftMargin = (int) dp(6);
        addrRow.addView(connectBtn, cLp);

        final Button scanBtn = baseButton("扫码", TEXT_MAIN, 10.5f);
        scanBtn.setBackground(miniPillBg(false));
        LinearLayout.LayoutParams scanLp = new LinearLayout.LayoutParams((int) dp(48), (int) dp(34));
        scanLp.leftMargin = (int) dp(6);
        addrRow.addView(scanBtn, scanLp);
        scanBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { launchScan(ipField, portField); }
        });

        // ---- 大块：接管 / 暂停
        final Button engage = baseButton(timecode ? "正在发送时间码 · 点一下暂停" : "正在控制 · 点一下暂停",
                ACCENT_WARM, 14f);
        LinearLayout.LayoutParams eLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) dp(64));
        eLp.topMargin = (int) dp(12);
        page.addView(engage, eLp);

        // ---- 状态 / 错误
        final TextView status = new TextView(this);
        status.setTextColor(TEXT_DIM);
        setTextDp(status, 10f);
        status.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams sLp = matchWrap();
        sLp.topMargin = (int) dp(10);
        page.addView(status, sLp);

        final TextView errView = new TextView(this);
        errView.setTextColor(0xFFFF6B6B);
        setTextDp(errView, 9.5f);
        errView.setVisibility(View.GONE);
        page.addView(errView, matchWrap());

        // ---- 网络自检
        LinearLayout probeRow = new LinearLayout(this);
        probeRow.setOrientation(LinearLayout.HORIZONTAL);
        probeRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams prLp = matchWrap();
        prLp.topMargin = (int) dp(6);
        page.addView(probeRow, prLp);

        Button probeBtn = makeMiniPill("网络自检");
        probeBtn.setTextColor(TEXT_MAIN);
        probeRow.addView(probeBtn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, (int) dp(28)));

        final TextView probeText = new TextView(this);
        probeText.setTextColor(TEXT_DIM);
        setTextDp(probeText, 9.5f);
        probeText.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams ptLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        ptLp.leftMargin = (int) dp(10);
        probeRow.addView(probeText, ptLp);

        // ---- 实时读数
        TextView readoutTitle = new TextView(this);
        readoutTitle.setText("实时读数");
        readoutTitle.setTextColor(TEXT_DIM);
        setTextDp(readoutTitle, 10f);
        LinearLayout.LayoutParams rtLp = matchWrap();
        rtLp.topMargin = (int) dp(12);
        page.addView(readoutTitle, rtLp);

        final TextView readout = new TextView(this);
        readout.setTextColor(TEXT_MAIN);
        readout.setTypeface(Typeface.MONOSPACE);
        setTextDp(readout, 10.5f);
        readout.setLineSpacing(dp(2f), 1f);
        readout.setBackground(miniPillBg(false));
        readout.setPadding((int) dp(12), (int) dp(10), (int) dp(12), (int) dp(10));
        LinearLayout.LayoutParams rLp = matchWrap();
        rLp.topMargin = (int) dp(6);
        page.addView(readout, rLp);

        // ---- 灵敏度
        final LinearLayout sensCard = new LinearLayout(this);
        sensCard.setOrientation(LinearLayout.VERTICAL);
        int sensP = dvsSensToProgress(sens0);
        Slider sSens = addSlider(sensCard, "灵敏度（手转一圈对应的搓盘幅度）", sensP,
                String.format(Locale.US, "%.2f×", sens0), null);
        sSens.bar.setMax(DVS_SENS_MAX_P);
        sSens.bar.setProgress(sensP);
        LinearLayout.LayoutParams scLp = matchWrap();
        scLp.topMargin = (int) dp(4);
        page.addView(sensCard, scLp);
        sSens.bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                float s = dvsSensFromProgress(progress);   // 每档 0.01×，1.00× 可吸附
                dvsSender.setSensitivity(s);
                sSens.value.setText(String.format(Locale.US, "%.2f×", s));
                sp.edit().putFloat(pfx + "Sens", s).apply();
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });

        // 灵敏度 ±0.01 手动微调：滑杆右下方一枚小圆形 ±，点一下 0.01×
        LinearLayout sensFineRow = new LinearLayout(this);
        sensFineRow.setOrientation(LinearLayout.HORIZONTAL);
        sensFineRow.setGravity(Gravity.END);
        LinearLayout.LayoutParams sfLp = matchWrap();
        sfLp.topMargin = (int) dp(4);
        sensCard.addView(sensFineRow, sfLp);
        final String[] sensFineText = {"−", "+"};
        final float[] sensFineDelta = {-0.01f, 0.01f};
        for (int i = 0; i < sensFineText.length; i++) {
            final float dv = sensFineDelta[i];
            Button b = baseButton(sensFineText[i], TEXT_MAIN, 13f);
            b.setBackground(roundBg(false));
            b.setPadding(0, 0, 0, 0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams((int) dp(30), (int) dp(30));
            if (i > 0) lp.leftMargin = (int) dp(6);
            sensFineRow.addView(b, lp);
            b.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    applyDvsSens(sSens, sp, dvsSender.getSensitivity() + dv);
                }
            });
        }
        // ---- 转速微调：以 33.33 为基准，直接填标称转速（唱机 45 档就填 45.00）
        final LinearLayout trimCard = new LinearLayout(this);
        trimCard.setOrientation(LinearLayout.VERTICAL);
        int trimP = dvsRpmToProgress(rpm0);
        Slider sTrim = addSlider(trimCard, "转速微调（标称转速，45 档直接填 45）", trimP,
                String.format(Locale.US, "%.2f RPM (%s)", rpm0, dvsRpmDelta(rpm0)), null);
        sTrim.bar.setMax(DVS_RPM_MAX_P);
        sTrim.bar.setProgress(trimP);
        LinearLayout.LayoutParams tcLp = matchWrap();
        tcLp.topMargin = (int) dp(8);
        page.addView(trimCard, tcLp);
        sTrim.bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                float raw = dvsRpmFromProgress(progress);
                float t = fromUser ? dvsSnapRpm(raw) : raw;   // 拖动吸附 33.33 / 45.00，其余按 0.10
                dvsSender.setTargetRpm(t);
                sTrim.value.setText(String.format(Locale.US, "%.2f RPM (%s)", t, dvsRpmDelta(t)));
                sp.edit().putFloat(pfx + "Rpm", t).apply();
                if (fromUser && Math.abs(t - raw) > 0.004f) {
                    sTrim.bar.setProgress(dvsRpmToProgress(t));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });

        // 快捷落点 33.33 / 45.00 + 0.01 圆形微调，合并成一行靠右：33.33 45.00 − +
        LinearLayout presetRow = new LinearLayout(this);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        presetRow.setGravity(Gravity.END);
        LinearLayout.LayoutParams rpmPrLp = matchWrap();
        rpmPrLp.topMargin = (int) dp(8);
        trimCard.addView(presetRow, rpmPrLp);

        final String[] presetText = {"33.33", "45.00"};
        final float[] presetValue = {DVS_RPM_BASE, 45.0f};
        for (int i = 0; i < presetText.length; i++) {
            final float pv = presetValue[i];
            Button b = baseButton(presetText[i], TEXT_DIM, 9.5f);
            b.setBackground(miniPillBg(false));
            b.setPadding(0, 0, 0, 0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams((int) dp(62), (int) dp(26));
            if (i > 0) lp.leftMargin = (int) dp(4);
            presetRow.addView(b, lp);
            b.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    applyDvsRpm(sTrim, sp, pv);
                }
            });
        }

        final String[] fineText = {"−", "+"};
        final float[] fineDelta = {-0.01f, 0.01f};
        for (int i = 0; i < fineText.length; i++) {
            final float dv = fineDelta[i];
            Button b = baseButton(fineText[i], TEXT_MAIN, 13f);
            b.setBackground(roundBg(false));
            b.setPadding(0, 0, 0, 0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams((int) dp(30), (int) dp(30));
            lp.leftMargin = (int) dp(i > 0 ? 6 : 10);
            presetRow.addView(b, lp);
            b.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    applyDvsRpm(sTrim, sp, dvsSender.getTargetRpm() + dv);
                }
            });
        }

        // ---- Deck 选择：D1 = A 盘，D2 = B 盘
        TextView deckLabel = new TextView(this);
        deckLabel.setText("控制哪一台（D1 = A 盘，D2 = B 盘）");
        deckLabel.setTextColor(TEXT_DIM);
        setTextDp(deckLabel, 10f);
        LinearLayout.LayoutParams dlLp = matchWrap();
        dlLp.topMargin = (int) dp(10);
        page.addView(deckLabel, dlLp);
        deckLabel.setVisibility(timecode ? View.GONE : View.VISIBLE);

        LinearLayout deckRow = new LinearLayout(this);
        deckRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams drLp = matchWrap();
        drLp.topMargin = (int) dp(6);
        page.addView(deckRow, drLp);
        deckRow.setVisibility(timecode ? View.GONE : View.VISIBLE);

        final Button[] chips = new Button[2];
        final Runnable paintDecks = new Runnable() {
            @Override
            public void run() {
                int cur = dvsSender.getDeck();
                for (int i = 0; i < 2; i++) {
                    boolean on = (i + 1) == cur;
                    chips[i].setBackground(miniPillBg(on));
                    chips[i].setTextColor(on ? ACCENT_WARM : TEXT_DIM);
                }
            }
        };
        for (int i = 0; i < 2; i++) {
            final int d = i + 1;
            Button b = baseButton("D" + d, TEXT_DIM, 10.5f);
            b.setBackground(miniPillBg(false));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams((int) dp(62), (int) dp(30));
            if (i > 0) {
                lp.leftMargin = (int) dp(4);
            }
            deckRow.addView(b, lp);
            chips[i] = b;
            b.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dvsSender.setDeck(d);
                    sp.edit().putInt(pfx + "Deck", d).apply();
                    paintDecks.run();
                }
            });
        }
        paintDecks.run();

        // ---- 校准 / 播放暂停
        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams acLp = matchWrap();
        acLp.topMargin = (int) dp(12);
        page.addView(actionRow, acLp);

        Button calib = makeMiniPill("校准零偏");
        calib.setTextColor(TEXT_MAIN);
        actionRow.addView(calib, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) dp(38)));

        // 校准状态行：让用户看得见"有没有真的在校准 / 校完零偏是多少"
        final TextView calibNote = new TextView(this);
        calibNote.setTextColor(TEXT_DIM);
        setTextDp(calibNote, 9.5f);
        LinearLayout.LayoutParams cnLp = matchWrap();
        cnLp.topMargin = (int) dp(6);
        page.addView(calibNote, cnLp);

        calib.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dvsSender.calibrate();
                calibNote.setTextColor(ACCENT_WARM);
                calibNote.setText("校准中… 请把手机平放静止 1.6 秒");
                android.widget.Toast.makeText(MainActivity.this,
                        "已开始校准：手机平放静止 1.6 秒", android.widget.Toast.LENGTH_SHORT).show();
            }
        });

        TextView hint = new TextView(this);
        hint.setText(timecode
                ? "电脑先运行 tc_audio_bridge.py（把收到的音频写进虚拟声卡），再开 VirtualDJ；手机与电脑同一 Wi-Fi。"
                : "电脑先双击『启动桥接_管理员.bat』再开 Mixxx；手机与电脑同一 Wi-Fi。");
        hint.setTextColor(0xFF7E8794);
        setTextDp(hint, 9f);
        hint.setLineSpacing(dp(2f), 1f);
        LinearLayout.LayoutParams hl = matchWrap();
        hl.topMargin = (int) dp(14);
        page.addView(hint, hl);

        // ---- 交互
        connectBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String ip = ipField.getText().toString().trim();
                int port;
                try {
                    port = Integer.parseInt(portField.getText().toString().trim());
                } catch (Exception e) {
                    port = timecode ? 9100 : 9000;
                }
                boolean ok = dvsSender.connect(ip, port);
                sp.edit().putString(pfx + "Ip", ip).putInt(pfx + "Port", port).apply();
                if (ok) {
                    setStatus((timecode ? "VirtualDJ：已连接 " : "DVS：已连接 ") + ip + ":" + port);
                } else {
                    setStatus("DVS：" + dvsSender.getLastError());
                }
            }
        });

        engage.setBackground(miniPillBg(true));
        engage.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean eng = !dvsSender.isEngaged();
                dvsSender.setEngaged(eng);
                engage.setText(eng ? "正在控制 · 点一下暂停" : "已暂停 · 点一下接管");
                engage.setBackground(miniPillBg(true));
                engage.setTextColor(eng ? ACCENT_WARM : TEXT_DIM);
            }
        });

        probeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                probeText.setText("检测中…");
                dvsSender.probeAsync(ipField.getText().toString().trim(),
                        new DvsSender.ProbeCallback() {
                            @Override
                            public void done(boolean ok, String text) {
                                probeText.setText(text);
                                probeText.setTextColor(ok ? ACCENT_WARM : 0xFFFF6B6B);
                            }
                        });
            }
        });

        scrim.addView(scroll, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        container.addView(scrim, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        dvsOverlay = scrim;

        // 自动连一次（用好上次保存的地址），并开始发数据
        if (dvsSender.getTargetIp().length() == 0 || !dvsSender.isConnected()) {
            String ipTry = ipField.getText().toString().trim();
            if (ipTry.length() > 0) {
                dvsSender.connect(ipTry, port0);
            }
        }
        dvsSender.start();

        dvsTicker = new Runnable() {
            @Override
            public void run() {
                if (dvsOverlay == null || dvsSender == null) {
                    return;
                }
                String head;
                if (dvsSender.isConnected()) {
                    head = String.format(Locale.US, "已连接 %s:%d  ·  %d 包",
                            dvsSender.getTargetIp(), dvsSender.getTargetPort(),
                            dvsSender.getSent());
                } else {
                    head = "未连接";
                }
                status.setText(head);
                if (timecode) {
                    readout.setText(String.format(Locale.US,
                            "ωz %+7.3f rad/s\n实测 RPM %+8.2f   按 %.2f(%s) 折算 %+8.2f\n时间码 48kHz 正交载波  倍率 %+.4f  已发 %d 包",
                            dvsSender.getOmega(), dvsSender.getRpm(), dvsSender.getTargetRpm(),
                            dvsRpmDelta(dvsSender.getTargetRpm()), dvsSender.getRpmTrimmed(),
                            dvsSender.getTcRatio(), dvsSender.getTcPackets()));
                } else {
                    readout.setText(String.format(Locale.US,
                            "ωz %+7.3f rad/s\n实测 RPM %+8.2f   按 %.2f(%s) 折算 %+8.2f\nDeck D%d  已发送 %d 包",
                            dvsSender.getOmega(), dvsSender.getRpm(), dvsSender.getTargetRpm(),
                            dvsRpmDelta(dvsSender.getTargetRpm()), dvsSender.getRpmTrimmed(),
                            dvsSender.getDeck(), dvsSender.getSent()));
                }
                String calibText = dvsSender.getCalibText();
                if (calibText.startsWith("校准中")) {
                    calibNote.setTextColor(ACCENT_WARM);
                } else if (calibText.startsWith("已校准")) {
                    calibNote.setTextColor(ACCENT_COOL);
                } else {
                    calibNote.setTextColor(TEXT_DIM);
                }
                calibNote.setText(calibText);
                String err = dvsSender.getLastError();
                if (err != null && err.length() > 0) {
                    errView.setText(err);
                    errView.setVisibility(View.VISIBLE);
                } else {
                    errView.setVisibility(View.GONE);
                }
                dvsUi.postDelayed(this, 300);
            }
        };
        dvsUi.post(dvsTicker);
    }

    /** 关掉 DVS 页（首页或 Mixxx 页都会走这里），同时停掉发送线程。 */
    private void hideDvs() {
        if (dvsTicker != null) {
            dvsUi.removeCallbacks(dvsTicker);
            dvsTicker = null;
        }
        if (dvsSender != null && dvsSender.isRunning()) {
            dvsSender.stop();
        }
        if (avSender != null && avSender.isRunning()) {
            avSender.stop();
        }
        avSender = null;
        if (dvsOverlay != null) {
            container.removeView(dvsOverlay);
            dvsOverlay = null;
        }
    }

    /**
     * AirVinyl-CD Tap：触摸搓碟页（独立入口）。触摸盘抓盘/搓动 + 底部多指 crossfader。
     * 复用 DvsSender 的 UDP 通道（报文 {x,y,z,touch,deck,s,xf,op,src}），与 Mixxx 页互不影响。
     */
    private void showAirVinyl() {
        if (dvsOverlay != null) {
            return;
        }
        // 互斥：进入桌面控制页前，停掉旧 Mixxx/陀螺页发送器，避免两路报文同时到达桌面互相覆盖
        if (dvsSender != null && dvsSender.isRunning()) {
            dvsSender.stop();
        }
        final String pfx = "av";
        final android.content.SharedPreferences sp = getSharedPreferences(DVS_PREF, MODE_PRIVATE);
        String ip0 = sp.getString(pfx + "Ip", "");
        int port0 = sp.getInt(pfx + "Port", 9000);

        avSender = new DvsSender(this);
        avSender.setSrcTag("av");
        avSender.setSensitivity(1.0f);
        avSender.setTargetRpm(33.33f);
        avSender.setDeck(1);

        FrameLayout scrim = new FrameLayout(this);
        scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{BG_TOP, BG_BOT}));
        scrim.setClickable(true);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding((int) dp(16), (int) dp(14), (int) dp(16), (int) dp(14));

        // ---- 头部：返回 + 标题
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        page.addView(head, matchWrap());

        Button back = makeMiniPill("‹ 返回");
        back.setTextColor(TEXT_MAIN);
        head.addView(back, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, (int) dp(26)));

        TextView title = new TextView(this);
        title.setText("AirVinyl-CD Tap");
        title.setTextColor(TEXT_MAIN);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        setTextDp(title, 14f);
        title.setGravity(Gravity.CENTER);
        head.addView(title, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        // ---- 地址行：IP + 端口 + 连接 + 自检
        LinearLayout addrRow = new LinearLayout(this);
        addrRow.setOrientation(LinearLayout.HORIZONTAL);
        addrRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams arLp = matchWrap();
        arLp.topMargin = (int) dp(16);
        page.addView(addrRow, arLp);

        final EditText ipField = dvsField("电脑 IP", ip0, android.text.InputType.TYPE_CLASS_TEXT);
        addrRow.addView(ipField, new LinearLayout.LayoutParams(0, (int) dp(34), 1f));

        final EditText portField = dvsField("9000", String.valueOf(port0),
                android.text.InputType.TYPE_CLASS_NUMBER);
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams((int) dp(66), (int) dp(34));
        pLp.leftMargin = (int) dp(6);
        addrRow.addView(portField, pLp);

        final Button connectBtn = baseButton("连接", ACCENT_WARM, 10.5f);
        connectBtn.setBackground(miniPillBg(true));
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams((int) dp(54), (int) dp(34));
        cLp.leftMargin = (int) dp(6);
        addrRow.addView(connectBtn, cLp);

        final Button scanBtn = baseButton("扫码", TEXT_MAIN, 10.5f);
        scanBtn.setBackground(miniPillBg(false));
        LinearLayout.LayoutParams scanLp = new LinearLayout.LayoutParams((int) dp(48), (int) dp(34));
        scanLp.leftMargin = (int) dp(6);
        addrRow.addView(scanBtn, scanLp);
        scanBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { launchScan(ipField, portField); }
        });

        // ---- CD 触摸搓碟卡片（独立卡片，触摸盘撑满剩余高度）
        LinearLayout cdCard = new LinearLayout(this);
        cdCard.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cdCardBg = new GradientDrawable();
        cdCardBg.setColor(0xF214171D);
        cdCardBg.setCornerRadius(dp(18));
        cdCardBg.setStroke((int) dp(1), 0x26FFFFFF);
        cdCard.setBackground(cdCardBg);
        LinearLayout.LayoutParams cdCardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f);
        cdCardLp.topMargin = (int) dp(14);
        page.addView(cdCard, cdCardLp);

        final FrameLayout cdPad = new FrameLayout(this);
        GradientDrawable cdBg = new GradientDrawable();
        cdBg.setColor(0xFF101318);
        cdBg.setCornerRadius(dp(16));
        cdBg.setStroke((int) dp(1), 0x33FFFFFF);
        cdPad.setBackground(cdBg);
        LinearLayout.LayoutParams cdPadLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        cdPadLp.topMargin = (int) dp(12);
        cdPadLp.leftMargin = (int) dp(12);
        cdPadLp.rightMargin = (int) dp(12);
        cdPadLp.bottomMargin = (int) dp(12);
        cdCard.addView(cdPad, cdPadLp);

        final TextView cdHint = new TextView(this);
        cdHint.setText("按住抓住碟片 · 顺时针正放 / 逆时针倒放 · 松手恢复播放");
        cdHint.setTextColor(TEXT_DIM);
        setTextDp(cdHint, 10f);
        cdHint.setGravity(Gravity.CENTER);
        cdHint.setPadding((int) dp(16), 0, (int) dp(16), 0);
        cdPad.addView(cdHint, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        // ---- 状态 / 自检
        final TextView status = new TextView(this);
        status.setTextColor(TEXT_DIM);
        setTextDp(status, 10f);
        status.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams sLp = matchWrap();
        sLp.topMargin = (int) dp(10);
        page.addView(status, sLp);

        LinearLayout probeRow = new LinearLayout(this);
        probeRow.setOrientation(LinearLayout.HORIZONTAL);
        probeRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams prLp = matchWrap();
        prLp.topMargin = (int) dp(6);
        page.addView(probeRow, prLp);
        Button probeBtn = makeMiniPill("网络自检");
        probeBtn.setTextColor(TEXT_MAIN);
        probeRow.addView(probeBtn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, (int) dp(28)));
        final TextView probeText = new TextView(this);
        probeText.setTextColor(TEXT_DIM);
        setTextDp(probeText, 9.5f);
        probeText.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams ptLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ptLp.leftMargin = (int) dp(10);
        probeRow.addView(probeText, ptLp);

        // CD Tap 页：固定触摸注入模式，不采用陀螺仪；松手状态复位。
        avSender.setCdMode(true);
        avSender.setTouchHeld(false);
        avSender.setManualWz(Float.NaN);

        // ---- Crossfader 压条（插到 CD 卡片之后）：全宽，左 20% A 区，右 70% B 区，中间 10% 分界
        LinearLayout xfCard = new LinearLayout(this);
        xfCard.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable xfBg = new GradientDrawable();
        xfBg.setColor(0xF214171D);
        xfBg.setCornerRadius(dp(18));
        xfBg.setStroke((int) dp(1), 0x26FFFFFF);
        xfCard.setBackground(xfBg);
        xfCard.setPadding((int) dp(16), (int) dp(12), (int) dp(16), (int) dp(14));
        LinearLayout.LayoutParams xfLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 0.28f);
        xfLp.topMargin = (int) dp(12);
        page.addView(xfCard, page.indexOfChild(cdCard) + 1, xfLp);

        LinearLayout xfHead = new LinearLayout(this);
        xfHead.setOrientation(LinearLayout.HORIZONTAL);
        xfHead.setGravity(Gravity.CENTER_VERTICAL);
        xfCard.addView(xfHead, matchWrap());

        TextView xfTitle = new TextView(this);
        xfTitle.setText("音量渐变（Crossfader）");
        xfTitle.setTextColor(TEXT_MAIN);
        xfTitle.setTypeface(Typeface.DEFAULT_BOLD);
        setTextDp(xfTitle, 11f);
        xfHead.addView(xfTitle, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        final Button turnBtn = makeMiniPill("TURN");
        xfHead.addView(turnBtn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, (int) dp(28)));

        final LinearLayout xfStrip = new LinearLayout(this);
        xfStrip.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams xfStripLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        xfStripLp.topMargin = (int) dp(10);
        xfCard.addView(xfStrip, xfStripLp);

        final LinearLayout.LayoutParams lpA = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 20f);
        final LinearLayout.LayoutParams lpGap = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 10f);
        final LinearLayout.LayoutParams lpB = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 70f);

        final FrameLayout aZone = new FrameLayout(this);
        GradientDrawable aBg = new GradientDrawable();
        aBg.setColor(0x1AFFB05C);
        aBg.setCornerRadius(dp(12));
        aZone.setBackground(aBg);
        TextView aLab = new TextView(this);
        aLab.setText("A");
        aLab.setTextColor(ACCENT_WARM);
        setTextDp(aLab, 12f);
        aLab.setGravity(Gravity.CENTER);
        aZone.addView(aLab, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        final View gap = new View(this);
        final FrameLayout bZone = new FrameLayout(this);
        GradientDrawable bBg = new GradientDrawable();
        bBg.setColor(0x1AFFB05C);
        bBg.setCornerRadius(dp(12));
        bZone.setBackground(bBg);
        TextView bLab = new TextView(this);
        bLab.setText("B");
        bLab.setTextColor(ACCENT_WARM);
        setTextDp(bLab, 12f);
        bLab.setGravity(Gravity.CENTER);
        bZone.addView(bLab, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // A/B 模块左右换边：权重与高度保持不变，只交换两边顺序
        final boolean[] flipped = {false};
        final Runnable layoutZones = new Runnable() {
            @Override public void run() {
                xfStrip.removeView(aZone);
                xfStrip.removeView(gap);
                xfStrip.removeView(bZone);
                if (!flipped[0]) {
                    xfStrip.addView(aZone, lpA);
                    xfStrip.addView(gap, lpGap);
                    xfStrip.addView(bZone, lpB);
                } else {
                    xfStrip.addView(bZone, lpB);
                    xfStrip.addView(gap, lpGap);
                    xfStrip.addView(aZone, lpA);
                }
            }
        };
        layoutZones.run();

        final TextView xfVal = new TextView(this);
        xfVal.setText("居中");
        xfVal.setTextColor(TEXT_DIM);
        setTextDp(xfVal, 9.5f);
        xfCard.addView(xfVal, matchWrap());

        // 多指压条：pointerId → 区域(0=左槽,1=右槽)
        final java.util.Map<Integer, Integer> xfPtr = new java.util.HashMap<>();
        final Runnable xfRecalc = new Runnable() {
            @Override public void run() {
                boolean pressL = xfPtr.containsValue(0);
                boolean pressR = xfPtr.containsValue(1);
                boolean a = flipped[0] ? pressR : pressL;
                boolean b = flipped[0] ? pressL : pressR;
                float xf;
                String label;
                if (a && !b) { xf = 1f;  label = "仅按 A → A 静音"; }
                else if (a && b) { xf = 0f; label = "A + B → 居中，A 恢复"; }
                else if (!a && b) { xf = -1f; label = "仅按 B → B 静音"; }
                else { xf = 0f; label = "居中"; }
                avSender.setCrossfade(xf);
                xfVal.setText(label);
            }
        };
        xfStrip.setOnTouchListener(new View.OnTouchListener() {
            private int zone(float x, float w) {
                float r = w <= 0 ? 0 : x / w;
                if (!flipped[0]) {
                    if (r < 0.20f) return 0;      // 左 20% A
                    if (r >= 0.30f) return 1;     // 右 70% B
                } else {
                    if (r < 0.70f) return 0;      // 左 70% B
                    if (r >= 0.80f) return 1;     // 右 20% A
                }
                return -1;                        // 中间分界带
            }
            @Override public boolean onTouch(View v, android.view.MotionEvent ev) {
                int act = ev.getActionMasked();
                int w = v.getWidth();
                switch (act) {
                    case android.view.MotionEvent.ACTION_DOWN: {
                        int id = ev.getPointerId(0);
                        int z = zone(ev.getX(0), w);
                        if (z >= 0) xfPtr.put(id, z);
                        xfRecalc.run();
                        return true;
                    }
                    case android.view.MotionEvent.ACTION_POINTER_DOWN: {
                        int i = ev.getActionIndex();
                        int id = ev.getPointerId(i);
                        int z = zone(ev.getX(i), w);
                        if (z >= 0) xfPtr.put(id, z);
                        xfRecalc.run();
                        return true;
                    }
                    case android.view.MotionEvent.ACTION_MOVE: {
                        for (int i = 0; i < ev.getPointerCount(); i++) {
                            int id = ev.getPointerId(i);
                            if (xfPtr.containsKey(id)) {
                                int z = zone(ev.getX(i), w);
                                if (z >= 0) xfPtr.put(id, z);
                            }
                        }
                        xfRecalc.run();
                        return true;
                    }
                    case android.view.MotionEvent.ACTION_POINTER_UP: {
                        xfPtr.remove(ev.getPointerId(ev.getActionIndex()));
                        xfRecalc.run();
                        return true;
                    }
                    case android.view.MotionEvent.ACTION_UP:
                    case android.view.MotionEvent.ACTION_CANCEL:
                        xfPtr.clear();
                        xfRecalc.run();
                        return true;
                }
                return false;
            }
        });

        turnBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                flipped[0] = !flipped[0];
                xfPtr.clear();
                layoutZones.run();
                turnBtn.setBackground(miniPillBg(flipped[0]));
                xfRecalc.run();
            }
        });

        // ---- CD 触摸搓碟：多指按 pointerId 追踪，互不抢占
        final java.util.Map<Integer, Float> cdTheta = new java.util.HashMap<>();
        final java.util.Map<Integer, Long> cdT = new java.util.HashMap<>();
        cdPad.setOnTouchListener(new View.OnTouchListener() {
            private float angleAt(float x, float y) {
                float cx = cdPad.getWidth() / 2f;
                float cy = cdPad.getHeight() / 2f;
                return (float) Math.atan2(y - cy, x - cx);
            }
            private void release(int id) {
                cdTheta.remove(id);
                cdT.remove(id);
                if (cdTheta.isEmpty()) {
                    avSender.setTouchHeld(false);
                    avSender.setManualWz(Float.NaN);
                }
            }
            @Override public boolean onTouch(View v, android.view.MotionEvent ev) {
                int act = ev.getActionMasked();
                long now = System.currentTimeMillis();
                switch (act) {
                    case android.view.MotionEvent.ACTION_DOWN: {
                        int id = ev.getPointerId(0);
                        cdTheta.put(id, angleAt(ev.getX(0), ev.getY(0)));
                        cdT.put(id, now);
                        avSender.setTouchHeld(true);
                        avSender.setManualWz(0f);
                        return true;
                    }
                    case android.view.MotionEvent.ACTION_POINTER_DOWN: {
                        int i = ev.getActionIndex();
                        int id = ev.getPointerId(i);
                        cdTheta.put(id, angleAt(ev.getX(i), ev.getY(i)));
                        cdT.put(id, now);
                        avSender.setTouchHeld(true);
                        return true;
                    }
                    case android.view.MotionEvent.ACTION_MOVE: {
                        float cx = cdPad.getWidth() / 2f;
                        float cy = cdPad.getHeight() / 2f;
                        for (int i = 0; i < ev.getPointerCount(); i++) {
                            int id = ev.getPointerId(i);
                            Float prev = cdTheta.get(id);
                            Long prevT = cdT.get(id);
                            if (prev == null || prevT == null) continue;
                            long dt = now - prevT;
                            if (dt < 8) continue;
                            float x = ev.getX(i), y = ev.getY(i);
                            float rx = x - cx, ry = y - cy;
                            if (rx * rx + ry * ry < 15 * 15) continue; // 太靠近圆心，角度不稳，跳过
                            float theta = angleAt(x, y);
                            float d = theta - prev;
                            while (d > Math.PI) d -= (float) (2 * Math.PI);
                            while (d < -Math.PI) d += (float) (2 * Math.PI);
                            // 屏幕顺时针 d>0 → 正放(wz<0)；逆时针 d<0 → 倒放(wz>0)
                            float omega = d / dt * 1000f; // rad/s
                            avSender.setManualWz(-omega);
                            cdTheta.put(id, theta);
                            cdT.put(id, now);
                        }
                        return true;
                    }
                    case android.view.MotionEvent.ACTION_POINTER_UP: {
                        release(ev.getPointerId(ev.getActionIndex()));
                        return true;
                    }
                    case android.view.MotionEvent.ACTION_UP:
                    case android.view.MotionEvent.ACTION_CANCEL:
                        cdTheta.clear();
                        cdT.clear();
                        avSender.setTouchHeld(false);
                        avSender.setManualWz(Float.NaN);
                        return true;
                }
                return false;
            }
        });

        // ---- 连接 / 自检 / 接管
        connectBtn.setOnClickListener(v -> {
            String ip = ipField.getText().toString().trim();
            int port;
            try { port = Integer.parseInt(portField.getText().toString().trim()); }
            catch (Exception e) { port = 9000; }
            boolean ok = avSender.connect(ip, port);
            sp.edit().putString(pfx + "Ip", ip).putInt(pfx + "Port", port).apply();
            status.setText(ok ? ("已连接 " + ip + ":" + port) : ("连接失败：" + avSender.getLastError()));
        });

        probeBtn.setOnClickListener(v -> {
            probeText.setText("检测中…");
            avSender.probeAsync(ipField.getText().toString().trim(), new DvsSender.ProbeCallback() {
                @Override public void done(boolean ok, String text) {
                    probeText.setText(text);
                    probeText.setTextColor(ok ? ACCENT_WARM : 0xFFFF6B6B);
                }
            });
        });

        scrim.addView(page, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        container.addView(scrim, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        dvsOverlay = scrim;

        // 自动连一次上次地址并开始发送
        String ipTry = ipField.getText().toString().trim();
        if (ipTry.length() > 0) avSender.connect(ipTry, port0);
        avSender.start();

        final Runnable ticker = new Runnable() {
            @Override public void run() {
                if (dvsOverlay == null) return;
                if (avSender.isConnected()) {
                    status.setText(String.format(Locale.US, "已连接 %s:%d  ·  %d 包  ·  xf %+.2f",
                            avSender.getTargetIp(), avSender.getTargetPort(),
                            avSender.getSent(), avSender.getCrossfade()));
                } else {
                    status.setText("未连接");
                }
                dvsUi.postDelayed(this, 300);
            }
        };
        dvsUi.post(ticker);

        // 关闭时停掉本页 sender
        back.setOnClickListener(v -> {
            dvsUi.removeCallbacks(ticker);
            if (avSender != null && avSender.isRunning()) avSender.stop();
            avSender = null;
            if (dvsOverlay != null) {
                container.removeView(dvsOverlay);
                dvsOverlay = null;
            }
            showDvs();
        });
    }

    /**
     * AirVinyl-Vinyl Roll：独立陀螺仪页。平放手机旋转控制桌面转盘转速（Vinyl 通道）。
     */
    private void showAirVinylVinyl() {
        if (dvsOverlay != null) return;
        if (dvsSender != null && dvsSender.isRunning()) dvsSender.stop();

        final String pfx = "av";
        final android.content.SharedPreferences sp = getSharedPreferences(DVS_PREF, MODE_PRIVATE);
        String ip0 = sp.getString(pfx + "Ip", "");
        int port0 = sp.getInt(pfx + "Port", 9000);

        avSender = new DvsSender(this);
        avSender.setSrcTag("av");
        avSender.setSensitivity(1.0f);
        avSender.setTargetRpm(33.33f);
        avSender.setDeck(1);
        avSender.setCdMode(false); // Vinyl 陀螺仪通道

        FrameLayout scrim = new FrameLayout(this);
        scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{BG_TOP, BG_BOT}));
        scrim.setClickable(true);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding((int) dp(16), (int) dp(14), (int) dp(16), (int) dp(14));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        page.addView(head, matchWrap());

        Button back = makeMiniPill("‹ 返回");
        back.setTextColor(TEXT_MAIN);
        head.addView(back, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, (int) dp(26)));

        TextView title = new TextView(this);
        title.setText("AirVinyl-Vinyl Roll");
        title.setTextColor(TEXT_MAIN);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        setTextDp(title, 14f);
        title.setGravity(Gravity.CENTER);
        head.addView(title, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout addrRow = new LinearLayout(this);
        addrRow.setOrientation(LinearLayout.HORIZONTAL);
        addrRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams arLp = matchWrap();
        arLp.topMargin = (int) dp(16);
        page.addView(addrRow, arLp);

        final EditText ipField = dvsField("电脑 IP", ip0, android.text.InputType.TYPE_CLASS_TEXT);
        addrRow.addView(ipField, new LinearLayout.LayoutParams(0, (int) dp(34), 1f));
        final EditText portField = dvsField("9000", String.valueOf(port0),
                android.text.InputType.TYPE_CLASS_NUMBER);
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams((int) dp(66), (int) dp(34));
        pLp.leftMargin = (int) dp(6);
        addrRow.addView(portField, pLp);
        final Button connectBtn = baseButton("连接", ACCENT_WARM, 10.5f);
        connectBtn.setBackground(miniPillBg(true));
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams((int) dp(54), (int) dp(34));
        cLp.leftMargin = (int) dp(6);
        addrRow.addView(connectBtn, cLp);

        final Button scanBtn = baseButton("扫码", TEXT_MAIN, 10.5f);
        scanBtn.setBackground(miniPillBg(false));
        LinearLayout.LayoutParams scanLp = new LinearLayout.LayoutParams((int) dp(48), (int) dp(34));
        scanLp.leftMargin = (int) dp(6);
        addrRow.addView(scanBtn, scanLp);
        scanBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { launchScan(ipField, portField); }
        });

        // 陀螺仪说明卡片
        LinearLayout vinylCard = new LinearLayout(this);
        vinylCard.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable vcBg = new GradientDrawable();
        vcBg.setColor(0xF214171D);
        vcBg.setCornerRadius(dp(18));
        vcBg.setStroke((int) dp(1), 0x26FFFFFF);
        vinylCard.setBackground(vcBg);
        vinylCard.setPadding((int) dp(16), (int) dp(16), (int) dp(16), (int) dp(16));
        LinearLayout.LayoutParams vcLp = matchWrap();
        vcLp.topMargin = (int) dp(14);
        page.addView(vinylCard, vcLp);

        TextView vTitle = new TextView(this);
        vTitle.setText("Vinyl 旋转手机");
        vTitle.setTextColor(ACCENT_WARM);
        vTitle.setTypeface(Typeface.DEFAULT_BOLD);
        setTextDp(vTitle, 11f);
        vinylCard.addView(vTitle, matchWrap());

        TextView vHint = new TextView(this);
        vHint.setText("平放手机，像转黑胶一样旋转手机控制转速（陀螺仪）。转动方向对应搓碟，松手恢复正常播放。");
        vHint.setTextColor(TEXT_DIM);
        setTextDp(vHint, 10f);
        vHint.setLineSpacing(dp(2f), 1f);
        LinearLayout.LayoutParams vhLp = matchWrap();
        vhLp.topMargin = (int) dp(10);
        vinylCard.addView(vHint, vhLp);

        final TextView status = new TextView(this);
        status.setTextColor(TEXT_DIM);
        setTextDp(status, 10f);
        status.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams sLp = matchWrap();
        sLp.topMargin = (int) dp(10);
        page.addView(status, sLp);

        LinearLayout probeRow = new LinearLayout(this);
        probeRow.setOrientation(LinearLayout.HORIZONTAL);
        probeRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams prLp = matchWrap();
        prLp.topMargin = (int) dp(6);
        page.addView(probeRow, prLp);
        Button probeBtn = makeMiniPill("网络自检");
        probeBtn.setTextColor(TEXT_MAIN);
        probeRow.addView(probeBtn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, (int) dp(28)));
        final TextView probeText = new TextView(this);
        probeText.setTextColor(TEXT_DIM);
        setTextDp(probeText, 9.5f);
        probeText.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams ptLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ptLp.leftMargin = (int) dp(10);
        probeRow.addView(probeText, ptLp);

        connectBtn.setOnClickListener(v -> {
            String ip = ipField.getText().toString().trim();
            int port;
            try { port = Integer.parseInt(portField.getText().toString().trim()); }
            catch (Exception e) { port = 9000; }
            boolean ok = avSender.connect(ip, port);
            sp.edit().putString(pfx + "Ip", ip).putInt(pfx + "Port", port).apply();
            status.setText(ok ? ("已连接 " + ip + ":" + port) : ("连接失败：" + avSender.getLastError()));
        });
        probeBtn.setOnClickListener(v -> {
            probeText.setText("检测中…");
            avSender.probeAsync(ipField.getText().toString().trim(), new DvsSender.ProbeCallback() {
                @Override public void done(boolean ok, String text) {
                    probeText.setText(text);
                    probeText.setTextColor(ok ? ACCENT_WARM : 0xFFFF6B6B);
                }
            });
        });

        scrim.addView(page, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        container.addView(scrim, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        dvsOverlay = scrim;

        String ipTry = ipField.getText().toString().trim();
        if (ipTry.length() > 0) avSender.connect(ipTry, port0);
        avSender.start();

        final Runnable ticker = new Runnable() {
            @Override public void run() {
                if (dvsOverlay == null) return;
                if (avSender.isConnected()) {
                    status.setText(String.format(Locale.US, "已连接 %s:%d  ·  %d 包",
                            avSender.getTargetIp(), avSender.getTargetPort(), avSender.getSent()));
                } else {
                    status.setText("未连接");
                }
                dvsUi.postDelayed(this, 300);
            }
        };
        dvsUi.post(ticker);

        back.setOnClickListener(v -> {
            dvsUi.removeCallbacks(ticker);
            if (avSender != null && avSender.isRunning()) avSender.stop();
            avSender = null;
            if (dvsOverlay != null) {
                container.removeView(dvsOverlay);
                dvsOverlay = null;
            }
            showDvs();
        });
    }

    /**
     * AirFader：横屏整屏 crossfader。多指压条，交互同 CD 页压条；仅 A→A 静音，A+B→A 恢复。
     */
    private void showAirFader() {
        if (dvsOverlay != null) return;
        if (dvsSender != null && dvsSender.isRunning()) dvsSender.stop();

        final String pfx = "av";
        final android.content.SharedPreferences sp = getSharedPreferences(DVS_PREF, MODE_PRIVATE);
        String ip0 = sp.getString(pfx + "Ip", "");
        int port0 = sp.getInt(pfx + "Port", 9000);

        avSender = new DvsSender(this);
        avSender.setSrcTag("av");
        avSender.setRole("fader");
        avSender.setSensitivity(1.0f);
        avSender.setTargetRpm(33.33f);
        avSender.setDeck(1);
        avSender.setCdMode(true);
        avSender.setTouchHeld(false);
        avSender.setManualWz(Float.NaN);

        FrameLayout scrim = new FrameLayout(this);
        scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{BG_TOP, BG_BOT}));
        scrim.setClickable(true);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding((int) dp(12), (int) dp(10), (int) dp(12), (int) dp(10));

        // 头部：返回 + 标题 + 紧凑地址行
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        page.addView(head, matchWrap());

        Button back = makeMiniPill("‹ 返回");
        back.setTextColor(TEXT_MAIN);
        head.addView(back, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, (int) dp(26)));

        TextView title = new TextView(this);
        title.setText("AirFader");
        title.setTextColor(TEXT_MAIN);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        setTextDp(title, 13f);
        head.addView(title, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, (int) dp(26)));

        final EditText ipField = dvsField("电脑 IP", ip0, android.text.InputType.TYPE_CLASS_TEXT);
        head.addView(ipField, new LinearLayout.LayoutParams(0, (int) dp(30), 1f));
        final EditText portField = dvsField("9000", String.valueOf(port0),
                android.text.InputType.TYPE_CLASS_NUMBER);
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams((int) dp(58), (int) dp(30));
        pLp.leftMargin = (int) dp(6);
        head.addView(portField, pLp);
        final Button connectBtn = baseButton("连接", ACCENT_WARM, 10f);
        connectBtn.setBackground(miniPillBg(true));
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams((int) dp(50), (int) dp(30));
        cLp.leftMargin = (int) dp(6);
        head.addView(connectBtn, cLp);

        final Button scanBtn = baseButton("扫码", TEXT_MAIN, 10f);
        scanBtn.setBackground(miniPillBg(false));
        LinearLayout.LayoutParams scanLp = new LinearLayout.LayoutParams((int) dp(44), (int) dp(30));
        scanLp.leftMargin = (int) dp(6);
        head.addView(scanBtn, scanLp);
        scanBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { launchScan(ipField, portField); }
        });

        final TextView status = new TextView(this);
        status.setTextColor(TEXT_DIM);
        setTextDp(status, 9f);
        status.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams sLp = matchWrap();
        sLp.topMargin = (int) dp(6);
        page.addView(status, sLp);

        LinearLayout xfHead = new LinearLayout(this);
        xfHead.setOrientation(LinearLayout.HORIZONTAL);
        xfHead.setGravity(Gravity.CENTER_VERTICAL);
        page.addView(xfHead, matchWrap());
        TextView xfTitle = new TextView(this);
        xfTitle.setText("音量渐变（Crossfader）");
        xfTitle.setTextColor(TEXT_DIM);
        setTextDp(xfTitle, 10f);
        xfHead.addView(xfTitle, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        final Button turnBtn = makeMiniPill("TURN");
        xfHead.addView(turnBtn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, (int) dp(28)));

        // 整屏压条：左 20% A 区，中间 10% 分界，右 70% B 区
        final LinearLayout xfStrip = new LinearLayout(this);
        xfStrip.setOrientation(LinearLayout.HORIZONTAL);
        xfStrip.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable stripBg = new GradientDrawable();
        stripBg.setColor(0xFF101318);
        stripBg.setCornerRadius(dp(16));
        stripBg.setStroke((int) dp(1), 0x33FFFFFF);
        xfStrip.setBackground(stripBg);
        LinearLayout.LayoutParams stripLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        stripLp.topMargin = (int) dp(10);
        page.addView(xfStrip, stripLp);

        final LinearLayout.LayoutParams lpA = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 20f);
        final LinearLayout.LayoutParams lpGap = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 10f);
        final LinearLayout.LayoutParams lpB = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 70f);

        final FrameLayout aZone = new FrameLayout(this);
        GradientDrawable aBg = new GradientDrawable();
        aBg.setColor(0x26FFB05C);
        aBg.setCornerRadius(dp(12));
        aZone.setBackground(aBg);
        TextView aLab = new TextView(this);
        aLab.setText("A");
        aLab.setTextColor(ACCENT_WARM);
        setTextDp(aLab, 22f);
        aLab.setGravity(Gravity.CENTER);
        aZone.addView(aLab, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        final View gap = new View(this);
        final FrameLayout bZone = new FrameLayout(this);
        GradientDrawable bBg = new GradientDrawable();
        bBg.setColor(0x26FFB05C);
        bBg.setCornerRadius(dp(12));
        bZone.setBackground(bBg);
        TextView bLab = new TextView(this);
        bLab.setText("B");
        bLab.setTextColor(ACCENT_WARM);
        setTextDp(bLab, 22f);
        bLab.setGravity(Gravity.CENTER);
        bZone.addView(bLab, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // A/B 模块左右换边：权重与高度保持不变，只交换两边顺序
        final boolean[] flipped = {false};
        final Runnable layoutZones = new Runnable() {
            @Override public void run() {
                xfStrip.removeView(aZone);
                xfStrip.removeView(gap);
                xfStrip.removeView(bZone);
                if (!flipped[0]) {
                    xfStrip.addView(aZone, lpA);
                    xfStrip.addView(gap, lpGap);
                    xfStrip.addView(bZone, lpB);
                } else {
                    xfStrip.addView(bZone, lpB);
                    xfStrip.addView(gap, lpGap);
                    xfStrip.addView(aZone, lpA);
                }
            }
        };
        layoutZones.run();

        final TextView xfVal = new TextView(this);
        xfVal.setText("居中");
        xfVal.setTextColor(TEXT_DIM);
        setTextDp(xfVal, 9.5f);
        LinearLayout.LayoutParams xfValLp = matchWrap();
        xfValLp.topMargin = (int) dp(8);
        page.addView(xfVal, xfValLp);

        // 本地音量：联动手机本地"盘动"与主页手搓播放，与发往电脑的 A/B 渐变互不干扰
        final Slider sLocalVol = addSlider(page, "本地音量", Math.round(masterVol * 100f),
                Math.round(masterVol * 100f) + "%", "控制手机本地播放音量（盘动 / 手搓）");
        sLocalVol.bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                setLocalVolume(progress / 100f);
                sLocalVol.value.setText(progress + "%");
            }

            @Override public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });

        final java.util.Map<Integer, Integer> xfPtr = new java.util.HashMap<>();
        final Runnable xfRecalc = new Runnable() {
            @Override public void run() {
                boolean pressL = xfPtr.containsValue(0);
                boolean pressR = xfPtr.containsValue(1);
                boolean a = flipped[0] ? pressR : pressL;
                boolean b = flipped[0] ? pressL : pressR;
                float xf;
                String label;
                if (a && !b) { xf = 1f;  label = "仅按 A → A 静音"; }
                else if (a && b) { xf = 0f; label = "A + B → 居中，A 恢复"; }
                else if (!a && b) { xf = -1f; label = "仅按 B → B 静音"; }
                else { xf = 0f; label = "居中"; }
                avSender.setCrossfade(xf);
                xfVal.setText(label);
            }
        };
        xfStrip.setOnTouchListener(new View.OnTouchListener() {
            private int zone(float x, float w) {
                float r = w <= 0 ? 0 : x / w;
                if (!flipped[0]) {
                    if (r < 0.20f) return 0;      // 左 20% A
                    if (r >= 0.30f) return 1;     // 右 70% B
                } else {
                    if (r < 0.70f) return 0;      // 左 70% B
                    if (r >= 0.80f) return 1;     // 右 20% A
                }
                return -1;                        // 中间分界带
            }
            @Override public boolean onTouch(View v, android.view.MotionEvent ev) {
                int act = ev.getActionMasked();
                int w = v.getWidth();
                switch (act) {
                    case android.view.MotionEvent.ACTION_DOWN: {
                        int id = ev.getPointerId(0);
                        int z = zone(ev.getX(0), w);
                        if (z >= 0) xfPtr.put(id, z);
                        xfRecalc.run();
                        return true;
                    }
                    case android.view.MotionEvent.ACTION_POINTER_DOWN: {
                        int i = ev.getActionIndex();
                        int id = ev.getPointerId(i);
                        int z = zone(ev.getX(i), w);
                        if (z >= 0) xfPtr.put(id, z);
                        xfRecalc.run();
                        return true;
                    }
                    case android.view.MotionEvent.ACTION_MOVE: {
                        for (int i = 0; i < ev.getPointerCount(); i++) {
                            int id = ev.getPointerId(i);
                            if (xfPtr.containsKey(id)) {
                                int z = zone(ev.getX(i), w);
                                if (z >= 0) xfPtr.put(id, z);
                            }
                        }
                        xfRecalc.run();
                        return true;
                    }
                    case android.view.MotionEvent.ACTION_POINTER_UP: {
                        xfPtr.remove(ev.getPointerId(ev.getActionIndex()));
                        xfRecalc.run();
                        return true;
                    }
                    case android.view.MotionEvent.ACTION_UP:
                    case android.view.MotionEvent.ACTION_CANCEL:
                        xfPtr.clear();
                        xfRecalc.run();
                        return true;
                }
                return false;
            }
        });

        turnBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                flipped[0] = !flipped[0];
                xfPtr.clear();
                layoutZones.run();
                turnBtn.setBackground(miniPillBg(flipped[0]));
                xfRecalc.run();
            }
        });

        connectBtn.setOnClickListener(v -> {
            String ip = ipField.getText().toString().trim();
            int port;
            try { port = Integer.parseInt(portField.getText().toString().trim()); }
            catch (Exception e) { port = 9000; }
            boolean ok = avSender.connect(ip, port);
            sp.edit().putString(pfx + "Ip", ip).putInt(pfx + "Port", port).apply();
            status.setText(ok ? ("已连接 " + ip + ":" + port) : ("连接失败：" + avSender.getLastError()));
        });

        // 先铺好子页再请求横屏，避免方向回调时 overlay 尚未挂上去
        scrim.addView(page, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        container.addView(scrim, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        dvsOverlay = scrim;
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);

        String ipTry = ipField.getText().toString().trim();
        if (ipTry.length() > 0) avSender.connect(ipTry, port0);
        avSender.start();

        final Runnable ticker = new Runnable() {
            @Override public void run() {
                if (dvsOverlay == null) return;
                if (avSender.isConnected()) {
                    status.setText(String.format(Locale.US, "已连接 %s:%d  ·  %d 包  ·  xf %+.2f",
                            avSender.getTargetIp(), avSender.getTargetPort(),
                            avSender.getSent(), avSender.getCrossfade()));
                } else {
                    status.setText("未连接");
                }
                dvsUi.postDelayed(this, 300);
            }
        };
        dvsUi.post(ticker);

        back.setOnClickListener(v -> {
            dvsUi.removeCallbacks(ticker);
            if (avSender != null && avSender.isRunning()) avSender.stop();
            avSender = null;
            if (dvsOverlay != null) {
                container.removeView(dvsOverlay);
                dvsOverlay = null;
            }
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
            showDvs();
        });
    }


    // ------------------------------------------------ 皮肤 / 唱片 / 可视化 子页

    private void syncPalette() {
        BG_TOP = Skin.bgTopOf(skinIdx);
        BG_BOT = Skin.bgBotOf(skinIdx);
        ACCENT_WARM = Skin.accentOf(skinIdx);
        ACCENT_COOL = Skin.accent2Of(skinIdx);
    }

    private void applySkin(int idx) {
        skinIdx = idx < 0 || idx >= Skin.COUNT ? 0 : idx;
        syncPalette();
        try {
            getSharedPreferences("gyrovinyl", MODE_PRIVATE)
                    .edit().putInt("skin", skinIdx).apply();
        } catch (Throwable ignored) {
        }
        closePicker();
        buildUi();
        setStatus("皮肤已换成「" + Skin.NAMES[skinIdx] + "」");
    }

    // ------------------------------------------------ 唱片列表（9 配色 + 自定义封面）

    private static final String DISC_LIST_SEP = "\u0001";

    private void initDiscList() {
        discList.clear();
        String raw = null;
        try {
            raw = getSharedPreferences("gyrovinyl", MODE_PRIVATE).getString("discList", null);
            discSel = getSharedPreferences("gyrovinyl", MODE_PRIVATE).getInt("discSel", 0);
        } catch (Throwable ignored) {
        }
        if (raw != null && raw.length() > 0) {
            String[] parts = raw.split(DISC_LIST_SEP);
            for (String part : parts) {
                if (part == null || part.length() < 2) {
                    continue;
                }
                if (part.charAt(0) == 'b') {
                    try {
                        int idx = Integer.parseInt(part.substring(1));
                        if (idx >= 0 && idx < VinylDiscView.DISC_CUSTOM) {
                            discList.add(new DiscEntry(idx, null));
                        }
                    } catch (Throwable ignored) {
                    }
                } else if (part.charAt(0) == 'c') {
                    discList.add(new DiscEntry(-1, part.substring(1)));
                }
            }
        }
        if (discList.isEmpty()) {
            for (int i = 0; i < VinylDiscView.DISC_CUSTOM; i++) {
                discList.add(new DiscEntry(i, null));
            }
            // 兼容 5.1 之前存的单张自定义图
            try {
                String old = getSharedPreferences("gyrovinyl", MODE_PRIVATE)
                        .getString("discArt", null);
                if (old != null && old.length() > 0) {
                    discList.add(new DiscEntry(-1, old));
                }
            } catch (Throwable ignored) {
            }
        }
        if (discSel < 0 || discSel >= discList.size()) {
            discSel = 0;
        }
        decodeCustomDiscsAsync();
    }

    private void saveDiscList() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < discList.size(); i++) {
            DiscEntry e = discList.get(i);
            if (i > 0) {
                sb.append(DISC_LIST_SEP);
            }
            if (e.builtin >= 0) {
                sb.append('b').append(e.builtin);
            } else {
                sb.append('c').append(e.uri == null ? "" : e.uri);
            }
        }
        try {
            getSharedPreferences("gyrovinyl", MODE_PRIVATE).edit()
                    .putString("discList", sb.toString())
                    .putInt("discSel", discSel)
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    private String discNameAt(int i) {
        if (i < 0 || i >= discList.size()) {
            return VinylDiscView.DISC_NAMES[0];
        }
        DiscEntry e = discList.get(i);
        if (e.builtin >= 0) {
            return VinylDiscView.DISC_NAMES[e.builtin];
        }
        int n = 0;
        for (int k = 0; k <= i; k++) {
            if (discList.get(k).builtin < 0) {
                n++;
            }
        }
        return "封面 " + n;
    }

    /** 把当前选中项套到盘面上 */
    private void applyDiscSel() {
        DiscEntry e = discSel >= 0 && discSel < discList.size() ? discList.get(discSel) : null;
        if (e == null) {
            discStyle = 0;
            if (discView != null) {
                discView.setDiscStyle(0);
                discView.setCustomArt(null);
            }
            return;
        }
        if (e.builtin >= 0) {
            discStyle = e.builtin;
        } else {
            discStyle = VinylDiscView.DISC_CUSTOM;
        }
        if (discView != null) {
            discView.setDiscStyle(discStyle);
            discView.setCustomArt(e.builtin < 0 ? e.bmp : null);
        }
    }

    /** 点一格就换成这张唱片 */
    private void selectDisc(int i) {
        if (i < 0 || i >= discList.size()) {
            return;
        }
        discSel = i;
        saveDiscList();
        applyDiscSel();
        closePicker();
        setStatus("唱片已换成「" + discNameAt(i) + "」");
    }

    /** 长按删除：黑胶黑（第 0 个内置色）不给删，其余都能删 */
    private void deleteDisc(final int i) {
        if (i < 0 || i >= discList.size()) {
            return;
        }
        discDeleteArmed = -1;
        DiscEntry e = discList.get(i);
        if (e.builtin == 0) {
            setStatus("「黑胶黑」是基础盘，不能删除");
            return;
        }
        String gone = discNameAt(i);
        discList.remove(i);
        if (discSel > i) {
            discSel--;
        } else if (discSel == i) {
            discSel = 0;
        }
        if (discSel < 0 || discSel >= discList.size()) {
            discSel = 0;
        }
        saveDiscList();
        applyDiscSel();
        showDiscPicker();
        setStatus("已删除「" + gone + "」");
    }

    private void decodeCustomDiscsAsync() {
        final java.util.ArrayList<DiscEntry> targets = new java.util.ArrayList<>();
        for (DiscEntry e : discList) {
            if (e.builtin < 0 && e.bmp == null && e.uri != null && e.uri.length() > 0) {
                targets.add(e);
            }
        }
        if (targets.isEmpty()) {
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                for (DiscEntry e : targets) {
                    try {
                        e.bmp = decodeArt(Uri.parse(e.uri));
                    } catch (Throwable ignored) {
                    }
                }
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (pickerOverlay != null) {
                            showDiscPicker();
                        }
                        DiscEntry cur = discSel >= 0 && discSel < discList.size()
                                ? discList.get(discSel) : null;
                        if (cur != null && cur.builtin < 0) {
                            applyDiscSel();
                        }
                    }
                });
            }
        }, "disc-art").start();
    }

    /** 解码一张图片到最长边 1200 以内 */
    private Bitmap decodeArt(Uri uri) {
        Bitmap bmp = null;
        try {
            BitmapFactory.Options probe = new BitmapFactory.Options();
            probe.inJustDecodeBounds = true;
            InputStream in = getContentResolver().openInputStream(uri);
            BitmapFactory.decodeStream(in, null, probe);
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
            int sample = 1;
            int longest = Math.max(probe.outWidth, probe.outHeight);
            while (longest / sample > 1200) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            InputStream in2 = getContentResolver().openInputStream(uri);
            bmp = BitmapFactory.decodeStream(in2, null, opts);
            if (in2 != null) {
                try {
                    in2.close();
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return bmp;
    }

    /** 把新选的图追加进唱片列表（不自动应用，让用户自己在列表里点） */
    private void addCustomDiscAsync(final Uri uri) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                final Bitmap bmp = decodeArt(uri);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (bmp == null) {
                            setStatus("✗ 这张图读不出来，换一张试试");
                            return;
                        }
                        DiscEntry e = new DiscEntry(-1, uri.toString());
                        e.bmp = bmp;
                        discList.add(e);
                        saveDiscList();
                        showDiscPicker();
                        setStatus("封面已加到列表，点一下就能用（长按可删）");
                    }
                });
            }
        }, "disc-art-add").start();
    }

    private void applyVizStyle(int idx) {
        vizStyle = idx < 0 || idx >= LandscapeHudView.STYLE_COUNT ? 0 : idx;
        try {
            getSharedPreferences("gyrovinyl", MODE_PRIVATE)
                    .edit().putInt("vizStyle", vizStyle).apply();
        } catch (Throwable ignored) {
        }
        if (hudView != null) {
            hudView.setStyle(vizStyle);
        }
        closePicker();
        setStatus("可视化已换成「" + LandscapeHudView.STYLE_NAMES[vizStyle] + "」（横屏可见）");
    }

    private void closePicker() {
        if (pickerOverlay != null) {
            container.removeView(pickerOverlay);
            pickerOverlay = null;
        }
    }

    /** 设置页里一行"名字 + 当前值 + ›"，点进去是独立的选择页 */
    private void addNavRow(LinearLayout card, String label, String value,
                           View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(miniPillBg(false));
        row.setPadding((int) dp(12), 0, (int) dp(12), 0);
        row.setClickable(true);
        LinearLayout.LayoutParams lp = matchWrap();
        lp.topMargin = (int) dp(8);
        card.addView(row, lp);
        row.setOnClickListener(click);

        TextView n = new TextView(this);
        n.setText(label);
        n.setTextColor(0xFFDCE1E8);
        setTextDp(n, 11.5f);
        row.addView(n, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView v = new TextView(this);
        v.setText(value);
        v.setTextColor(ACCENT_WARM);
        setTextDp(v, 11f);
        row.addView(v, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView arrow = new TextView(this);
        arrow.setText("›");
        arrow.setTextColor(ACCENT_WARM);
        setTextDp(arrow, 13f);
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        ap.leftMargin = (int) dp(6);
        row.addView(arrow, ap);
    }

    /** 独立选择页：顶部返回 + 标题，下面 3×3 网格放预览卡 */
    private void showPickerPage(String title, LinearLayout grid) {
        closePicker();
        FrameLayout scrim = new FrameLayout(this);
        scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{BG_TOP, BG_BOT}));
        scrim.setClickable(true);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding((int) dp(16), (int) dp(14), (int) dp(16), (int) dp(18));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        page.addView(head, matchWrap());

        Button back = makeMiniPill("‹ 返回");
        back.setTextColor(TEXT_MAIN);
        head.addView(back, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, (int) dp(26)));
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                closePicker();
            }
        });

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(TEXT_MAIN);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        setTextDp(t, 14f);
        t.setGravity(Gravity.CENTER);
        head.addView(t, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView hint = new TextView(this);
        hint.setText("点任意一格立即生效");
        hint.setTextColor(TEXT_DIM);
        setTextDp(hint, 9f);
        hint.setGravity(Gravity.END);
        head.addView(hint, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        glp.topMargin = (int) dp(12);
        page.addView(grid, glp);

        scrim.addView(page, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        container.addView(scrim, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        pickerOverlay = scrim;
    }

    private LinearLayout makeGrid() {
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        return grid;
    }

    /** 网格里的一格：上面是预览，下面写名字 */
    private LinearLayout makeCard(View preview, String name, boolean active) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(active ? 0x1FFFB05C : 0x0DFFFFFF);
        bg.setCornerRadius(dp(12));
        bg.setStroke((int) dp(1), active ? withA(ACCENT_WARM, 0.55f) : 0x1AFFFFFF);
        card.setBackground(bg);
        card.setPadding((int) dp(4), (int) dp(6), (int) dp(4), (int) dp(5));
        card.addView(preview, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView t = new TextView(this);
        t.setText(name);
        t.setTextColor(active ? ACCENT_WARM : TEXT_DIM);
        setTextDp(t, 9.5f);
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        tp.topMargin = (int) dp(3);
        card.addView(t, tp);
        return card;
    }

    private int withA(int color, float alpha) {
        int a = (int) (alpha * 255f);
        if (a < 0) {
            a = 0;
        }
        if (a > 255) {
            a = 255;
        }
        return (color & 0x00FFFFFF) | (a << 24);
    }

    /** 可视化选择页：9 种风格各一格会动的预览 */
    private void showVizPicker() {
        LinearLayout grid = makeGrid();
        for (int r = 0; r < 3; r++) {
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
            lp.topMargin = (int) dp(r == 0 ? 0 : 8);
            grid.addView(line, lp);
            for (int c = 0; c < 3; c++) {
                final int idx = r * 3 + c;
                VizThumbView preview = new VizThumbView(this);
                preview.setStyle(idx);
                LinearLayout card = makeCard(preview, LandscapeHudView.STYLE_NAMES[idx],
                        idx == vizStyle);
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0,
                        LinearLayout.LayoutParams.MATCH_PARENT, 1f);
                if (c > 0) {
                    clp.leftMargin = (int) dp(8);
                }
                line.addView(card, clp);
                card.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        applyVizStyle(idx);
                    }
                });
            }
        }
        showPickerPage("可视化风格", grid);
    }

    /** 皮肤选择页：9 套配色，预览里直接给出背景渐变 + 两个强调色 */
    private void showSkinPicker() {
        LinearLayout grid = makeGrid();
        for (int r = 0; r < 3; r++) {
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
            lp.topMargin = (int) dp(r == 0 ? 0 : 8);
            grid.addView(line, lp);
            for (int c = 0; c < 3; c++) {
                final int idx = r * 3 + c;
                LinearLayout preview = new LinearLayout(this);
                preview.setOrientation(LinearLayout.VERTICAL);
                GradientDrawable bg = new GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        new int[]{Skin.bgTopOf(idx), Skin.bgBotOf(idx)});
                bg.setCornerRadius(dp(8));
                preview.setBackground(bg);

                View dots = new SkinDotStrip(this, Skin.accentOf(idx), Skin.accent2Of(idx));
                preview.addView(dots, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.MATCH_PARENT));
                LinearLayout card = makeCard(preview, Skin.NAMES[idx], idx == skinIdx);
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0,
                        LinearLayout.LayoutParams.MATCH_PARENT, 1f);
                if (c > 0) {
                    clp.leftMargin = (int) dp(8);
                }
                line.addView(card, clp);
                card.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        applySkin(idx);
                    }
                });
            }
        }
        showPickerPage("皮肤", grid);
    }

    /** 唱片选择页：列表里的每一张盘（9 配色 + 用户加进来的封面）+ 最后一格「添加封面」 */
    private void showDiscPicker() {
        LinearLayout grid = makeGrid();
        int total = discList.size() + 1;        // 最后多一格"添加封面"
        int rows = (total + 2) / 3;
        for (int r = 0; r < rows; r++) {
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
            lp.topMargin = (int) dp(r == 0 ? 0 : 8);
            grid.addView(line, lp);
            for (int c = 0; c < 3; c++) {
                final int idx = r * 3 + c;
                if (idx >= total) {
                    View spacer = new View(this);
                    LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
                    if (c > 0) {
                        slp.leftMargin = (int) dp(8);
                    }
                    line.addView(spacer, slp);
                    continue;
                }
                DiscThumbView preview = new DiscThumbView(this);
                final boolean isAdd = idx == discList.size();
                final int builtinOf = isAdd ? -1 : discList.get(idx).builtin;
                if (isAdd) {
                    preview.setDiscStyle(VinylDiscView.DISC_CUSTOM);
                } else {
                    DiscEntry e = discList.get(idx);
                    if (e.builtin >= 0) {
                        preview.setDiscStyle(e.builtin);
                    } else {
                        preview.setDiscStyle(VinylDiscView.DISC_CUSTOM);
                        preview.setCustomBitmap(e.bmp);
                    }
                }
                // 预览外面套一层 FrameLayout：长按后可以在右上角盖一个红色减号
                FrameLayout holder = new FrameLayout(this);
                holder.addView(preview, new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT));
                final boolean armed = !isAdd && idx == discDeleteArmed;
                if (armed) {
                    TextView minus = new TextView(this);
                    minus.setText("−");
                    minus.setTextColor(0xFFFFFFFF);
                    setTextDp(minus, 13f);
                    minus.setGravity(Gravity.CENTER);
                    GradientDrawable mbg = new GradientDrawable();
                    mbg.setShape(GradientDrawable.OVAL);
                    mbg.setColor(0xFFD9564C);
                    mbg.setStroke((int) dp(1), 0x66FFFFFF);
                    minus.setBackground(mbg);
                    FrameLayout.LayoutParams mlp = new FrameLayout.LayoutParams(
                            (int) dp(22), (int) dp(22), Gravity.TOP | Gravity.END);
                    mlp.topMargin = (int) dp(2);
                    mlp.rightMargin = (int) dp(2);
                    holder.addView(minus, mlp);
                    minus.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            discDeleteArmed = -1;
                            deleteDisc(idx);
                        }
                    });
                }
                LinearLayout card = makeCard(holder,
                        isAdd ? "添加封面" : discNameAt(idx),
                        !isAdd && idx == discSel);
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0,
                        LinearLayout.LayoutParams.MATCH_PARENT, 1f);
                if (c > 0) {
                    clp.leftMargin = (int) dp(8);
                }
                line.addView(card, clp);
                if (isAdd) {
                    card.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            discDeleteArmed = -1;
                            pickDiscArt();
                        }
                    });
                } else {
                    card.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            discDeleteArmed = -1;
                            selectDisc(idx);
                        }
                    });
                    card.setOnLongClickListener(new View.OnLongClickListener() {
                        @Override
                        public boolean onLongClick(View v) {
                            if (builtinOf == 0) {
                                discDeleteArmed = -1;
                                setStatus("✗ 「黑胶黑」是基础盘，不能删除");
                                showDiscPicker();
                                return true;
                            }
                            // 长按只亮减号，不直接删
                            discDeleteArmed = idx;
                            showDiscPicker();
                            setStatus("点这一格右上角的 − 才真正删除");
                            return true;
                        }
                    });
                }
            }
        }
        showPickerPage("更换唱片（长按可删）", grid);
    }

    /** 自定义盘面：从相册/文件里挑一张图当整张唱片 */
    private void pickDiscArt() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*");
        try {
            startActivityForResult(intent, REQ_DISC_ART);
        } catch (Throwable t) {
            Intent fallback = new Intent(Intent.ACTION_GET_CONTENT);
            fallback.setType("image/*");
            fallback.addCategory(Intent.CATEGORY_OPENABLE);
            try {
                startActivityForResult(Intent.createChooser(fallback, "选择图片"), REQ_DISC_ART);
            } catch (Throwable t2) {
                setStatus("✗ 打不开图片选择器：" + t2.getMessage());
            }
        }
    }

    /** 皮肤预览里那排小色点 */
    private static final class SkinDotStrip extends View {
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int c1;
        private final int c2;
        private final float px;

        SkinDotStrip(android.content.Context context, int c1, int c2) {
            super(context);
            this.c1 = c1;
            this.c2 = c2;
            px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1f,
                    context.getResources().getDisplayMetrics());
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            float cy = h / 2f;
            float rx = Math.min(w * 0.30f, px * 12f);
            float gap = px * 2f;
            float total = rx * 2f * 2f + gap;
            float x0 = w / 2f - total / 2f + rx;
            dotPaint.setColor(c1);
            canvas.drawCircle(x0, cy, rx, dotPaint);
            dotPaint.setColor(c2);
            canvas.drawCircle(x0 + rx * 2f + gap, cy, rx, dotPaint);
        }
    }

    // -------------------------------------------------- 竖屏「手动」

    private void buildPortrait() {
        portraitRoot = new LinearLayout(this);
        portraitRoot.setOrientation(LinearLayout.VERTICAL);
        portraitRoot.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{BG_TOP, BG_BOT}));
        // 底部留足安全距离：手势条/屏幕下边缘会盖住最下面那行实时数据
        portraitRoot.setPadding((int) dp(16), (int) dp(14), (int) dp(16), (int) dp(30));

        // 顶部：歌名/歌手 | 剩余时间（歌名本身就是载入入口，不再单独放音符按钮）
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        portraitRoot.addView(header, matchWrap());

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        header.addView(titleBox, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        titleView = new TextView(this);
        titleView.setText(trackTitle.length() > 0 ? trackTitle : "点击载入歌曲");
        titleView.setTextColor(trackTitle.length() > 0 ? TEXT_MAIN : ACCENT_WARM);
        setTextDp(titleView, 15f);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickAudio();
            }
        });
        titleBox.addView(titleView, matchWrap());

        artistView = new TextView(this);
        artistView.setText(trackArtist.length() > 0 ? trackArtist : "");
        artistView.setTextColor(TEXT_DIM);
        setTextDp(artistView, 10.5f);
        artistView.setSingleLine(true);
        artistView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams artistLp = matchWrap();
        artistLp.topMargin = (int) dp(3);
        if (trackArtist.length() == 0) {
            artistView.setVisibility(TextView.GONE);
        }
        titleBox.addView(artistView, artistLp);

        remainView = new TextView(this);
        remainView.setText("--:--");
        remainView.setTextColor(TEXT_MAIN);
        setTextDp(remainView, 11.5f);
        remainView.setTypeface(Typeface.MONOSPACE);
        remainView.setGravity(Gravity.END);
        LinearLayout.LayoutParams remainLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        remainLp.leftMargin = (int) dp(10);
        header.addView(remainView, remainLp);

        // 波形进度条（右侧 −/+ 放大，方便看细节）
        LinearLayout waveRow = new LinearLayout(this);
        waveRow.setOrientation(LinearLayout.HORIZONTAL);
        waveRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams waveRowLp = matchWrap();
        waveRowLp.topMargin = (int) dp(6);
        portraitRoot.addView(waveRow, waveRowLp);

        waveView = new WaveView(this);
        waveRow.addView(waveView, new LinearLayout.LayoutParams(0, (int) dp(48), 1f));
        waveView.setZoom(waveZoom);

        btnZoomOut = makeMiniPill("−");
        btnZoomOut.setTextColor(TEXT_MAIN);
        LinearLayout.LayoutParams zoLp = new LinearLayout.LayoutParams((int) dp(26), (int) dp(26));
        zoLp.leftMargin = (int) dp(6);
        waveRow.addView(btnZoomOut, zoLp);
        btnZoomOut.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setWaveZoom(waveZoom / 2f);
            }
        });

        btnZoomIn = makeMiniPill("+");
        btnZoomIn.setTextColor(ACCENT_WARM);
        LinearLayout.LayoutParams ziLp = new LinearLayout.LayoutParams((int) dp(26), (int) dp(26));
        ziLp.leftMargin = (int) dp(4);
        waveRow.addView(btnZoomIn, ziLp);
        btnZoomIn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setWaveZoom(waveZoom * 2f);
            }
        });

        waveView.setSeekListener(new WaveView.SeekListener() {
            @Override
            public void onScrubStart() {
                setStatus("拖动波形：松手就跳到该位置");
            }

            @Override
            public void onSeek(double fraction) {
                engine.seekToMs(fraction * engine.getDurationMs());
            }

            @Override
            public void onScrubEnd(double fraction) {
                engine.seekToMs(fraction * engine.getDurationMs());
            }
        });
        if (peaksCache != null) {
            waveView.setPeaks(peaksCache);
        }
        waveView.setBandPeaks(engine.getPeaksLow(), engine.getPeaksMid(),
                engine.getPeaksHigh());
        waveView.setProgress(engine.getDurationMs() > 0
                ? engine.getPositionMs() / engine.getDurationMs() : 0.0);

        // 唱盘（尽量贴近上方波形）
        discView = new VinylDiscView(this);
        LinearLayout.LayoutParams discLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        discLp.topMargin = (int) dp(2);
        discLp.bottomMargin = 0;
        portraitRoot.addView(discView, discLp);
        discView.setLabel(trackTitle.length() > 0 ? trackTitle : "未载入唱片");
        discView.setLabelTextVisible(trackTitle.length() > 0);
        discView.setArt(artBitmap);
        applyDiscSel();
        discView.setAccent(ACCENT_WARM, ACCENT_COOL);
        discView.setBaseCaption(baseRpm == 45.0 ? "45 RPM" : "33⅓ RPM");
        discView.setClickable(true);
        discView.setLongClickable(true);
        discView.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                int src = event.getSource();
                if ((src & InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE) {
                    if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                        int bs = event.getButtonState();
                        if ((bs & MotionEvent.BUTTON_SECONDARY) != 0) {
                            applyVolume(volInvert);
                        } else if ((bs & MotionEvent.BUTTON_PRIMARY) != 0) {
                            applyVolume(!volInvert);
                        }
                    }
                    return true;
                }
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        dragStart(event);
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        dragMove(event);
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        dragEnd(event);
                        return true;
                    default:
                        return false;
                }
            }
        });

        // 响应滑杆已搬进「设置」页（见 showSettings）

        // 主控区：左边三键竖排（总高 = 音量键高度）/ 中间 4 个 hotcue / 右边大方块音量键
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        // 关键：横向 LinearLayout 默认按文字基线对齐，会把带文字的 hotcue 键整体往下推、
        // 下边被裁掉，三列也就对不齐了。这里关掉基线对齐，只按 CENTER_VERTICAL 摆。
        row.setBaselineAligned(false);
        row.setClipChildren(false);
        LinearLayout.LayoutParams rowLp = matchWrap();
        rowLp.topMargin = (int) dp(8);
        portraitRoot.addView(row, rowLp);

        // 三组控件按"可见键面"对齐：音量键 View 内缩 FACE_INSET_DP 才是键面，
        // 左侧按钮列与 hotcue 区的高度都取键面高度。
        int volSize = (int) dp(140);
        int faceSize = volSize - (int) (dp(VolSquareView.FACE_INSET_DP) * 2f);   // 124dp
        int ctlGap = (int) dp(5);
        int ctlSize = (faceSize - ctlGap * 2) / 3;                                // 38dp，38*3+5*2=124

        LinearLayout ctlCol = new LinearLayout(this);
        ctlCol.setOrientation(LinearLayout.VERTICAL);
        row.addView(ctlCol, new LinearLayout.LayoutParams(ctlSize, faceSize));

        btnPlay = new IconCircleView(this, true);
        btnPlay.setIcon(driveMode == MODE_NORMAL ? IconCircleView.ICON_PAUSE : IconCircleView.ICON_PLAY);
        btnPlay.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleNormalPlay();
            }
        });
        ctlCol.addView(btnPlay, new LinearLayout.LayoutParams(ctlSize, ctlSize));

        btnRewind = new IconCircleView(this, false);
        btnRewind.setIcon(IconCircleView.ICON_REWIND);
        LinearLayout.LayoutParams rwLp = new LinearLayout.LayoutParams(ctlSize, ctlSize);
        rwLp.topMargin = ctlGap;
        ctlCol.addView(btnRewind, rwLp);
        btnRewind.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                engine.seekToMs(0);
                setStatus("已回到开头");
            }
        });

        btnInv = makeCircleButton(volInvert ? "反" : "正", 15f);
        btnInv.setTextColor(ACCENT_WARM);
        LinearLayout.LayoutParams invLp = new LinearLayout.LayoutParams(ctlSize, ctlSize);
        invLp.topMargin = ctlGap;
        ctlCol.addView(btnInv, invLp);
        btnInv.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                volInvert = !volInvert;
                btnInv.setText(volInvert ? "反" : "正");
                setStatus(volInvert ? "已反转：V / 鼠标左键 = 关" : "已反转回：V / 鼠标左键 = 开");
            }
        });

        // 4 个 hotcue：轻点先记录当前位置，已记录后轻点 = 跳回那段；长按 1.5 秒取消记录
        // 高度严格等于键面高度（124dp）：两行各 59dp + 间隔 6dp，和左右两列同一基线，一格不多
        LinearLayout cueBox = new LinearLayout(this);
        cueBox.setOrientation(LinearLayout.VERTICAL);
        cueBox.setClipChildren(false);
        cueBox.setClipToPadding(false);
        LinearLayout.LayoutParams cueBoxLp = new LinearLayout.LayoutParams(0, faceSize, 1f);
        cueBoxLp.gravity = Gravity.CENTER_VERTICAL;
        cueBoxLp.leftMargin = (int) dp(12);
        cueBoxLp.rightMargin = (int) dp(12);
        row.addView(cueBox, cueBoxLp);
        int cueGap = (int) dp(6);
        int cueRowH = (faceSize - cueGap) / 2;
        cuePads = new Button[CUE_COUNT];
        for (int r = 0; r < 2; r++) {
            LinearLayout cueRow = new LinearLayout(this);
            cueRow.setOrientation(LinearLayout.HORIZONTAL);
            cueRow.setGravity(Gravity.CENTER_VERTICAL);
            cueRow.setBaselineAligned(false);
            cueRow.setClipChildren(false);
            LinearLayout.LayoutParams cueRowLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, cueRowH);
            if (r == 1) {
                cueRowLp.topMargin = cueGap;
            }
            cueBox.addView(cueRow, cueRowLp);
            for (int c = 0; c < 2; c++) {
                final int idx = r * 2 + c;
                Button pad = makeCuePad(idx);
                // 横向 row 里的 weight 只分宽度，高度必须显式撑满，否则键会塌成 0 高
                LinearLayout.LayoutParams padLp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
                if (c == 1) {
                    padLp.leftMargin = cueGap;
                }
                cueRow.addView(pad, padLp);
                cuePads[idx] = pad;
                wireCuePad(pad, idx);
            }
        }

        btnVolKey = new VolSquareView(this);
        btnVolKey.setAccent(ACCENT_WARM);
        btnVolKey.setLit(volOn);
        row.addView(btnVolKey, new LinearLayout.LayoutParams(volSize, volSize));
        // 连点模式：点一下 100%，再点一下 0%；
        // 断触模式：手指按住才 100%，松手立刻 0%。
        btnVolKey.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        v.setPressed(true);
                        if (volMode == VOL_HOLD) {
                            applyVolume(true);
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        v.setPressed(false);
                        if (volMode == VOL_HOLD) {
                            applyVolume(false);
                        } else {
                            applyVolume(!volOn);
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        v.setPressed(false);
                        if (volMode == VOL_HOLD) {
                            applyVolume(false);
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });

        statusView = new TextView(this);
        statusView.setTextColor(TEXT_DIM);
        setTextDp(statusView, 7.7f);
        statusView.setLineSpacing(dp(1f), 1f);
        statusView.setMaxLines(2);
        LinearLayout.LayoutParams statusLp = matchWrap();
        statusLp.topMargin = (int) dp(10);
        portraitRoot.addView(statusView, statusLp);
        setStatus("转手机播放；手指搓盘手动刮擦；播放键 = 正常播放。");

        // 底部：三行数据（70% 字号） + 右下角小按钮群
        LinearLayout foot = new LinearLayout(this);
        foot.setOrientation(LinearLayout.HORIZONTAL);
        foot.setGravity(Gravity.BOTTOM);
        LinearLayout.LayoutParams footLp = matchWrap();
        footLp.topMargin = (int) dp(8);
        portraitRoot.addView(foot, footLp);

        infoView = new TextView(this);
        infoView.setTextColor(INFO_COLOR);
        setTextDp(infoView, 7.4f);
        infoView.setTypeface(Typeface.MONOSPACE);
        infoView.setLineSpacing(dp(1.2f), 1f);
        infoView.setGravity(Gravity.START);
        foot.addView(infoView, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout corner = new LinearLayout(this);
        corner.setOrientation(LinearLayout.HORIZONTAL);
        corner.setGravity(Gravity.BOTTOM);
        foot.addView(corner, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // DVS 模式入口，放在设置齿轮的左边
        Button btnDvs = baseButton("DVS模式", ACCENT_WARM, 8.5f);
        btnDvs.setBackground(miniPillBg(true));
        LinearLayout.LayoutParams dvsLp = new LinearLayout.LayoutParams(
                (int) dp(58), (int) dp(26));
        dvsLp.leftMargin = (int) dp(6);
        corner.addView(btnDvs, dvsLp);
        btnDvs.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showDvs();
            }
        });

        // 设置入口（齿轮图标），在校准的左边
        IconCircleView btnSet = new IconCircleView(this, false);
        btnSet.setIcon(IconCircleView.ICON_SETTINGS);
        LinearLayout.LayoutParams setLp = new LinearLayout.LayoutParams(
                (int) dp(26), (int) dp(26));
        setLp.leftMargin = (int) dp(6);
        corner.addView(btnSet, setLp);
        btnSet.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showSettings();
            }
        });

        // 校准 / 盘动：和设置齿轮同一套圆形按钮
        btnCal = new IconCircleView(this, false);
        btnCal.setIcon(IconCircleView.ICON_CAL);
        LinearLayout.LayoutParams calLp = new LinearLayout.LayoutParams(
                (int) dp(26), (int) dp(26));
        calLp.leftMargin = (int) dp(6);
        corner.addView(btnCal, calLp);
        btnCal.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startCalibration();
            }
        });

        btnModeP = new IconCircleView(this, false);
        btnModeP.setIcon(IconCircleView.ICON_DISC);
        LinearLayout.LayoutParams modeLp = new LinearLayout.LayoutParams(
                (int) dp(26), (int) dp(26));
        modeLp.leftMargin = (int) dp(6);
        corner.addView(btnModeP, modeLp);
        btnModeP.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                calWhenSwitching = true;
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
            }
        });

        container.addView(portraitRoot, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        updatePlayIcon();
    }

    // -------------------------------------------------- 横屏「盘动」

    private void buildLandscape() {
        landRoot = new FrameLayout(this);
        landRoot.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{BG_TOP, BG_BOT}));

        hudView = new LandscapeHudView(this);
        hudView.setStyle(vizStyle);
        hudView.setTitle(trackTitle.length() > 0 ? trackTitle : "未载入唱片");
        landRoot.addView(hudView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        // 左上：45 RPM 基准
        btn45 = makeRpmButton("45");
        FrameLayout.LayoutParams lp45 = new FrameLayout.LayoutParams((int) dp(46), (int) dp(46));
        lp45.gravity = Gravity.TOP | Gravity.START;
        lp45.leftMargin = (int) dp(12);
        lp45.topMargin = (int) dp(12);
        landRoot.addView(btn45, lp45);
        wireRpmButton(btn45, 45.0);

        // 右上：33⅓ RPM 基准
        btn33 = makeRpmButton("33");
        FrameLayout.LayoutParams lp33 = new FrameLayout.LayoutParams((int) dp(46), (int) dp(46));
        lp33.gravity = Gravity.TOP | Gravity.END;
        lp33.rightMargin = (int) dp(12);
        lp33.topMargin = (int) dp(12);
        landRoot.addView(btn33, lp33);
        wireRpmButton(btn33, 33.3333);

        // 同时按住 45 与 33 约 0.6 秒 = 自动以 1.0 倍速播放（方便检查频谱是否在动）
        dualHold = new Runnable() {
            @Override
            public void run() {
                if (b45Down && b33Down) {
                    dualFired = true;
                    toggleNormalPlay();
                }
            }
        };

        // 左下：载入歌曲（横屏唯一的功能键）
        IconCircleView pick = new IconCircleView(this, false);
        pick.setIcon(IconCircleView.ICON_MUSIC);
        pick.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickAudio();
            }
        });
        FrameLayout.LayoutParams pickLp = new FrameLayout.LayoutParams((int) dp(46), (int) dp(46));
        pickLp.gravity = Gravity.BOTTOM | Gravity.START;
        pickLp.leftMargin = (int) dp(12);
        pickLp.bottomMargin = (int) dp(12);
        landRoot.addView(pick, pickLp);

        // 右下：切回竖屏（手动）
        Button modeL = baseButton("手动", 0xFFC9CFD8, 11.5f);
        modeL.setBackground(roundBg(false));
        modeL.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                calWhenSwitching = true;
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
            }
        });
        FrameLayout.LayoutParams modeL2 = new FrameLayout.LayoutParams((int) dp(46), (int) dp(46));
        modeL2.gravity = Gravity.BOTTOM | Gravity.END;
        modeL2.rightMargin = (int) dp(12);
        modeL2.bottomMargin = (int) dp(12);
        landRoot.addView(modeL, modeL2);

        container.addView(landRoot, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        styleRpmButtons();
    }

    /**
     * 横屏两个基准键：轻点 = 切基准；两只手指同时按住 45 与 33 约 0.6 秒 = 自动 1.0 倍速播放。
     */
    private void wireRpmButton(View v, final double rpm) {
        final boolean is45 = rpm == 45.0;
        v.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View view, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        if (is45) {
                            b45Down = true;
                        } else {
                            b33Down = true;
                        }
                        dualFired = false;
                        view.setPressed(true);
                        if (b45Down && b33Down) {
                            ui.removeCallbacks(dualHold);
                            ui.postDelayed(dualHold, 600L);
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        view.setPressed(false);
                        ui.removeCallbacks(dualHold);
                        if (is45) {
                            b45Down = false;
                        } else {
                            b33Down = false;
                        }
                        if (!dualFired) {
                            // 普通轻点：只切基准，不放音乐
                            setBaseRpm(rpm);
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        view.setPressed(false);
                        ui.removeCallbacks(dualHold);
                        if (is45) {
                            b45Down = false;
                        } else {
                            b33Down = false;
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });
    }

    private LinearLayout makeRpmButton(String num) {
        LinearLayout ll = new LinearLayout(this);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setGravity(Gravity.CENTER);
        ll.setBackground(roundBg(false));
        ll.setClickable(true);

        TextView n = new TextView(this);
        n.setText(num);
        setTextDp(n, 16f);
        n.setTypeface(Typeface.DEFAULT_BOLD);
        n.setTextColor(TEXT_MAIN);
        n.setGravity(Gravity.CENTER);
        ll.addView(n);

        TextView u = new TextView(this);
        u.setText("RPM");
        setTextDp(u, 7.5f);
        u.setTextColor(TEXT_DIM);
        u.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        ulp.topMargin = (int) dp(2);
        ll.addView(u, ulp);

        if ("45".equals(num)) {
            lb45 = n;
            ub45 = u;
        } else {
            lb33 = n;
            ub33 = u;
        }
        return ll;
    }

    private void styleRpmButtons() {
        boolean b45 = baseRpm == 45.0;
        if (btn45 != null) {
            btn45.setBackground(roundBg(b45));
            lb45.setTextColor(b45 ? ACCENT_WARM : TEXT_MAIN);
            ub45.setTextColor(b45 ? ACCENT_WARM : TEXT_DIM);
        }
        if (btn33 != null) {
            btn33.setBackground(roundBg(!b45));
            lb33.setTextColor(!b45 ? ACCENT_WARM : TEXT_MAIN);
            ub33.setTextColor(!b45 ? ACCENT_WARM : TEXT_DIM);
        }
    }

    private void setBaseRpm(double rpm) {
        baseRpm = rpm;
        styleRpmButtons();
        if (discView != null) {
            discView.setBaseCaption(rpm == 45.0 ? "45 RPM" : "33⅓ RPM");
        }
        setStatus((rpm == 45.0 ? "基准 45" : "基准 33⅓") + " RPM = 1.0×");
    }

    // ------------------------------------------------------------- 交互

    private void applyVolume(boolean high) {
        volOn = high;
        engine.setVolume(high ? masterVol : 0f);
        if (btnVolKey != null) {
            btnVolKey.setLit(high);
        }
        setStatus(high ? (masterVol >= 0.995f ? "音量 开" : "音量 开（主音量 "
                + Math.round(masterVol * 100) + "%）") : "音量 关");
    }

    /** 主音量：音量键处于"开"时实际输出就是它 */
    private void setMasterVol(float v) {
        if (v < 0f) v = 0f;
        if (v > 1f) v = 1f;
        masterVol = v;
        if (volOn) {
            engine.setVolume(masterVol);
        }
    }

    /**
     * AirFader 等遥控页直接调本地主音量：拖动即视为"开"并立即生效，
     * 回到主页手搓 / 横屏盘动后仍保持这个音量。
     */
    private void setLocalVolume(float v) {
        if (v < 0f) v = 0f;
        if (v > 1f) v = 1f;
        masterVol = v;
        volOn = true;
        engine.setVolume(v);
        if (btnVolKey != null) {
            btnVolKey.setLit(true);
        }
    }

    /**
     * hotcue：轻点一下 = 把当前位置记录进这个键（覆盖旧记录）；
     * 长按 2 秒 = 取消这个键的记录。
     */
    private void wireCuePad(final Button pad, final int idx) {
        pad.setOnTouchListener(new View.OnTouchListener() {
            private Runnable hold;
            private boolean longFired;

            {
                hold = new Runnable() {
                    @Override
                    public void run() {
                        longFired = true;
                        boolean had = cueMs[idx] >= 0;
                        cueMs[idx] = -1L;
                        refreshCuePad(idx);
                        setStatus(had ? "已取消 hotcue " + (idx + 1)
                                : "hotcue " + (idx + 1) + " 本来就没有记录");
                    }
                };
            }

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        longFired = false;
                        v.setPressed(true);
                        v.postDelayed(hold, 1500L);
                        return true;
                    case MotionEvent.ACTION_UP:
                        v.setPressed(false);
                        v.removeCallbacks(hold);
                        if (!longFired) {
                            if (cueMs[idx] >= 0) {
                                // 已经存过点：这次轻点直接跳回那一段
                                engine.seekToMs(cueMs[idx]);
                                setStatus("已跳回 hotcue " + (idx + 1) + " · "
                                        + formatCue(cueMs[idx]));
                            } else {
                                cueMs[idx] = (long) Math.max(0.0, engine.getPositionMs());
                                refreshCuePad(idx);
                                setStatus("已记录 hotcue " + (idx + 1) + " · "
                                        + formatCue(cueMs[idx]));
                            }
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        v.setPressed(false);
                        v.removeCallbacks(hold);
                        return true;
                    default:
                        return false;
                }
            }
        });
    }

    private Button makeCuePad(int idx) {
        Button b = new Button(this);
        b.setText(String.valueOf(idx + 1));
        b.setAllCaps(false);
        // 键上要写两行（序号 + 精确到毫秒的时间），字号收小才放得下
        setTextDp(b, 9.5f);
        b.setLineSpacing(dp(1.5f), 1f);
        b.setPadding(0, 0, 0, 0);
        b.setMinWidth(0);
        b.setMinHeight(0);
        b.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        b.setBackground(makeCueBg(idx, false));
        b.setTextColor(TEXT_DIM);
        return b;
    }

    private GradientDrawable makeCueBg(int idx, boolean armed) {
        int base = CUE_COLORS[idx];
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setCornerRadius(dp(10));
        if (armed) {
            d.setColor(Color.argb(0x55, Color.red(base), Color.green(base), Color.blue(base)));
            d.setStroke((int) dp(1.4f), base);
        } else {
            d.setColor(0x1FFFFFFF);
            d.setStroke((int) dp(1.2f),
                    Color.argb(0x99, Color.red(base), Color.green(base), Color.blue(base)));
        }
        return d;
    }

    private void refreshCuePad(int idx) {
        if (cuePads == null || idx < 0 || idx >= cuePads.length || cuePads[idx] == null) {
            return;
        }
        boolean armed = cueMs[idx] >= 0;
        cuePads[idx].setBackground(makeCueBg(idx, armed));
        cuePads[idx].setTextColor(armed ? 0xFFFFFFFF : TEXT_DIM);
        // 已记录的键把时间直接写在键上，方便一眼确认记录到了哪一段（精确到 0.01 秒）
        cuePads[idx].setText(armed
                ? (idx + 1) + "\n" + formatCue(cueMs[idx])
                : String.valueOf(idx + 1));
    }

    /** hotcue 用的时间显示：分:秒.毫秒，比 mm:ss 更精细 */
    private String formatCue(double ms) {
        if (ms < 0 || Double.isNaN(ms)) {
            ms = 0;
        }
        int totalMs = (int) Math.round(ms);
        int m = totalMs / 60000;
        int s = (totalMs / 1000) % 60;
        int milli = totalMs % 1000;
        return String.format(Locale.US, "%02d:%02d.%03d", m, s, milli);
    }

    private void clearCues() {
        for (int i = 0; i < CUE_COUNT; i++) {
            cueMs[i] = -1L;
            refreshCuePad(i);
        }
    }

    /** 波形放大：1×（整首）→ 2×、4×、8×，窗口跟着播放头走 */
    private void setWaveZoom(float z) {
        if (z < 1f) z = 1f;
        if (z > 8f) z = 8f;
        waveZoom = z;
        if (waveView != null) {
            waveView.setZoom(z);
        }
        setStatus(z <= 1.001f ? "波形：整首预览" : "波形放大 ×" + String.format(Locale.US, "%.0f", z));
    }

    private double baseOmega() {
        return baseRpm * 2.0 * Math.PI / 60.0;
    }

    private void applyRate(double r) {
        engine.setRate(r);
        if (discView != null) {
            discView.setRate(r);
        }
        displayOmega = r * baseOmega();
        displayRpm = r * baseRpm;
    }

    private void dragStart(MotionEvent e) {
        dragLastTs = System.nanoTime();
        dragRate = 0.0;
        dragLastAngle = angleAt(e.getX(), e.getY());
        dragActive = true;
        spinning = false;
        lastSensorTs = 0L;
    }

    private float angleAt(float x, float y) {
        float cx = discView != null ? discView.getCenterX() : 0f;
        float cy = discView != null ? discView.getCenterY() : 0f;
        return (float) Math.atan2(y - cy, x - cx);
    }

    private void dragMove(MotionEvent e) {
        long now = System.nanoTime();
        float dt = (now - dragLastTs) / 1.0e9f;
        if (dt < 0.0015f) {
            return;
        }
        float ang = angleAt(e.getX(), e.getY());
        float rr = discView != null ? discView.getRadius() : 0f;
        float cx0 = discView != null ? discView.getCenterX() : 0f;
        float cy0 = discView != null ? discView.getCenterY() : 0f;
        float dx0 = e.getX() - cx0;
        float dy0 = e.getY() - cy0;
        if (rr > 0f && (dx0 * dx0 + dy0 * dy0) < (rr * 0.22f) * (rr * 0.22f)) {
            dragLastAngle = ang;
            dragLastTs = now;
            return;
        }
        float dAng = ang - dragLastAngle;
        while (dAng > (float) Math.PI) {
            dAng -= (float) (Math.PI * 2);
        }
        while (dAng < (float) -Math.PI) {
            dAng += (float) (Math.PI * 2);
        }
        dragLastAngle = ang;
        dragLastTs = now;

        double rate = (dAng / dt) / baseOmega() * scratchGain;
        if (rate > 4.0) {
            rate = 4.0;
        } else if (rate < -4.0) {
            rate = -4.0;
        }
        dragRate = dragRate * 0.45 + rate * 0.55;
        applyRate(dragRate);
    }

    private void dragEnd(MotionEvent e) {
        dragActive = false;
        dragRate = 0.0;
        spinning = false;
        lastSensorTs = 0L;
        if (driveMode == MODE_NORMAL) {
            applyRate(1.0);
        }
    }

    private void toggleNormalPlay() {
        if (engine.getDurationMs() <= 0) {
            setStatus("先点音符按钮载入一首音乐，再按播放");
            return;
        }
        if (driveMode == MODE_NORMAL) {
            driveMode = MODE_GYRO;
            applyRate(0.0);
            enableGyro();
            setStatus("已暂停 · 陀螺仪接管：转动手机继续播放");
        } else {
            driveMode = MODE_NORMAL;
            disableGyro();
            applyRate(1.0);
            setStatus("正常播放 1.0× · 陀螺仪已关闭（再按 = 暂停）");
        }
        updatePlayIcon();
    }

    private void updatePlayIcon() {
        if (btnPlay == null) {
            return;
        }
        btnPlay.setIcon(driveMode == MODE_NORMAL
                ? IconCircleView.ICON_PAUSE : IconCircleView.ICON_PLAY);
    }

    private void enableGyro() {
        if (sensorManager == null || gyro == null || gyroRegistered) {
            return;
        }
        lastSensorTs = 0L;
        filteredWz = 0f;
        prevWz = 0f;
        slopeSmoothed = 0f;
        spinning = false;
        restSinceTs = 0L;
        rawSeeded = false;
        playDir = 0;
        revSinceTs = 0L;
        revPeak = 0f;
        brakeUntilTs = 0L;
        if (sensorHandler != null) {
            sensorManager.registerListener(this, gyro,
                    SensorManager.SENSOR_DELAY_FASTEST, sensorHandler);
        } else {
            sensorManager.registerListener(this, gyro, SensorManager.SENSOR_DELAY_FASTEST);
        }
        gyroRegistered = true;
    }

    private void disableGyro() {
        if (sensorManager == null || !gyroRegistered) {
            return;
        }
        sensorManager.unregisterListener(this);
        gyroRegistered = false;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            int code = event.getKeyCode();
            if (code == KeyEvent.KEYCODE_V) {
                applyVolume(!volInvert);
                return true;
            }
            if (code == KeyEvent.KEYCODE_B) {
                applyVolume(volInvert);
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private void setStatus(String s) {
        if (statusView != null) {
            statusView.setText(s);
        }
    }

    // ------------------------------------------------------------- 选曲

    private void pickAudio() {
        // 打开选曲器时不要停音乐：onPause 里会保留当前倍速
        pickingFile = true;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            startActivityForResult(intent, REQ_PICK);
        } catch (Throwable t) {
            Intent fallback = new Intent(Intent.ACTION_GET_CONTENT);
            fallback.setType("audio/*");
            fallback.addCategory(Intent.CATEGORY_OPENABLE);
            try {
                startActivityForResult(Intent.createChooser(fallback, "选择音乐文件"), REQ_PICK);
            } catch (Throwable t2) {
                setStatus("✗ 打不开文件选择器：" + t2.getMessage());
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK) {
            pickingFile = false;
        }
        if (resultCode != RESULT_OK || data == null) {
            return;
        }
        if (requestCode == REQ_SCAN) {
            String text = data.getStringExtra(ScanActivity.EXTRA_TEXT);
            String[] p = parsePairText(text);
            if (p != null) {
                if (scanIpField != null) scanIpField.setText(p[0]);
                if (scanPortField != null) scanPortField.setText(p[1]);
            }
            return;
        }
        if (requestCode == REQ_DISC_ART) {
            Uri artUri = data.getData();
            if (artUri == null) {
                return;
            }
            try {
                getContentResolver().takePersistableUriPermission(
                        artUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Throwable ignored) {
            }
            addCustomDiscAsync(artUri);
            return;
        }
        if (requestCode != REQ_PICK) {
            return;
        }
        Uri uri = data.getData();
        if (uri == null) {
            return;
        }
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Throwable ignored) {
        }

        String name = queryName(uri);
        trackTitle = shortName(name);
        loadMeta(uri, trackTitle);
        setStatus("正在解码「" + name + "」，稍等…");
        peaksCache = null;
        clearCues();
        if (waveView != null) {
            waveView.setPeaks(null);
            waveView.setProgress(0.0);
        }
        prepareNewTrack(uri);
    }

    /**
     * 换歌时不停音乐：先用一台新的引擎在后台解码新歌，旧歌继续在播；
     * 新歌一就绪再一次性换过去（旧引擎这时才释放），中间没有长时间静音。
     */
    private void prepareNewTrack(final Uri uri) {
        final AudioEngine next = new AudioEngine();
        final float keepVol = volOn ? masterVol : 0f;
        // 交接时不要停：记住"现在怎么放的"，新歌一就绪立刻按同样的倍速接着走
        final double resumeRate = driveMode == MODE_NORMAL ? 1.0 : engine.getRate();
        next.setVolume(keepVol);
        next.setListener(new AudioEngine.Listener() {
            @Override
            public void onPrepared(final long durationMs, final int sampleRate, final int channels) {
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        final AudioEngine old = engine;
                        engine = next;
                        engine.setVolume(volOn ? masterVol : 0f);
                        // 关键：不能留 0 倍速（新引擎在 0 倍速下不出来声），直接给交接前的倍速
                        engine.setRate(resumeRate);
                        onAudioReady(durationMs, sampleRate, channels);
                        if (driveMode == MODE_NORMAL) {
                            applyRate(1.0);
                        }
                        if (old != null && old != next) {
                            new Thread(new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                        old.release();
                                    } catch (Throwable ignored) {
                                    }
                                }
                            }, "engine-release").start();
                        }
                    }
                });
            }

            @Override
            public void onError(final String message) {
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        // 新歌解不出来：旧歌继续放，不打断
                        setStatus("✗ " + message);
                        new Thread(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    next.release();
                                } catch (Throwable ignored) {
                                }
                            }
                        }, "engine-release").start();
                    }
                });
            }
        });
        next.prepare(this, uri);
    }

    private void loadMeta(Uri uri, String fallback) {
        String title = null;
        String artist = null;
        Bitmap art = null;
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(this, uri);
            title = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
            artist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
            if (artist == null) {
                artist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST);
            }
            byte[] bytes = mmr.getEmbeddedPicture();
            if (bytes != null && bytes.length > 0) {
                BitmapFactory.Options probe = new BitmapFactory.Options();
                probe.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(bytes, 0, bytes.length, probe);
                int sample = 1;
                int longest = Math.max(probe.outWidth, probe.outHeight);
                while (longest / sample > 720) {
                    sample *= 2;
                }
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inSampleSize = sample;
                art = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
            }
        } catch (Throwable ignored) {
        } finally {
            try {
                mmr.release();
            } catch (Throwable ignored) {
            }
        }

        trackTitle = (title != null && title.length() > 0) ? title : fallback;
        trackArtist = (artist != null && artist.length() > 0) ? artist : "未知歌手";
        artBitmap = art;

        if (titleView != null) {
            boolean hasTrack = trackTitle != null && trackTitle.length() > 0;
            titleView.setText(hasTrack ? trackTitle : "点击载入歌曲");
            titleView.setTextColor(hasTrack ? TEXT_MAIN : ACCENT_WARM);
        }
        if (artistView != null) {
            boolean hasArtist = trackArtist != null && trackArtist.length() > 0;
            artistView.setText(hasArtist ? trackArtist : "");
            artistView.setVisibility(hasArtist ? TextView.VISIBLE : TextView.GONE);
        }
        if (discView != null) {
            discView.setLabel(trackTitle);
            discView.setLabelTextVisible(trackTitle != null && trackTitle.length() > 0);
            discView.setArt(art);
        }
        if (hudView != null) {
            hudView.setTitle(trackTitle);
        }
    }

    private String queryName(Uri uri) {
        String name = null;
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, null, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    name = c.getString(idx);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignored) {
                }
            }
        }
        if (name == null) {
            name = uri.getLastPathSegment();
        }
        if (name == null) {
            name = "未知音频";
        }
        return name;
    }

    private String shortName(String full) {
        String n = full;
        int dot = n.lastIndexOf('.');
        if (dot > 0) {
            n = n.substring(0, dot);
        }
        if (n.length() > 16) {
            n = n.substring(0, 16) + "…";
        }
        return n;
    }

    private void onAudioReady(long durationMs, int sampleRate, int channels) {
        peaksCache = engine.getPeaks();
        if (waveView != null) {
            waveView.setPeaks(peaksCache);
            waveView.setBandPeaks(engine.getPeaksLow(), engine.getPeaksMid(),
                    engine.getPeaksHigh());
        }
        // 每次载入歌曲后自动校准一次零点
        autoCalibrate("载入歌曲后");
        setStatus(String.format(Locale.US, "已就绪 · %.1f kHz · %d 声道 · 时长 %s｜转手机即可发声",
                sampleRate / 1000.0, channels, formatTime(durationMs)));
    }

    // ------------------------------------------------------------ 传感器

    private void startCalibration() {
        calibrating = true;
        calSum = 0f;
        calCount = 0;
        calFailCount = 0;
        calStartTs = 0L;
        calMin = 0f;
        calMax = 0f;
        restSinceTs = 0L;
        rawSeeded = false;
        setStatus("正在校准零点：请把手机平放在桌面上，静止不要动…");
    }

    /**
     * 自动校准：换歌后 / 蓝牙接上后 / 手动与盘动互相切换后，各自动校准一次。
     * 手动模式下本来是关掉陀螺仪的，这里临时注册一下，采完再关。
     */
    private void autoCalibrate(String reason) {
        if (gyro == null || sensorManager == null) {
            return;
        }
        if (!gyroRegistered) {
            enableGyro();
            calTempGyro = (driveMode == MODE_NORMAL);
        }
        startCalibration();
        setStatus("自动校准零点（" + reason + "）：请让手机短暂静止…");
    }

    private void finishTempCalibration() {
        if (calTempGyro) {
            calTempGyro = false;
            if (driveMode == MODE_NORMAL) {
                disableGyro();
            }
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event.sensor.getType() != Sensor.TYPE_GYROSCOPE) {
            return;
        }
        if ((driveMode == MODE_NORMAL || dragActive) && !calibrating) {
            return;
        }

        long ts = event.timestamp;
        float dt;
        if (lastSensorTs == 0L) {
            dt = 0.02f;
        } else {
            dt = (ts - lastSensorTs) / 1.0e9f;
            if (dt <= 0f || dt > 0.5f) {
                dt = 0.02f;
            }
        }
        lastSensorTs = ts;

        float raw = event.values[2];

        if (calibrating) {
            if (calStartTs == 0L) {
                calStartTs = ts;
                calMin = raw;
                calMax = raw;
            }
            if (raw < calMin) calMin = raw;
            if (raw > calMax) calMax = raw;
            calSum += raw;
            calCount++;
            if (calCount >= 20 && ts - calStartTs >= 400000000L) {
                float candidate = calSum / calCount;
                float spread = calMax - calMin;
                // 只有"读数一直很稳"才认这次校准：否则说明手机还在转/抖，
                // 把旋转速度当零点是最致命的错误（之后 wz 会一直≈0，音乐就彻底没声了）。
                boolean ok = spread < CAL_MAX_SPREAD
                        && Math.abs(candidate) < CAL_MAX_ABS
                        && Math.abs(candidate - gyroBias) < CAL_MAX_JUMP;
                if (ok) {
                    calibrating = false;
                    gyroBias = candidate;
                    biasValid = true;
                    filteredWz = 0f;
                    prevWz = 0f;
                    slopeSmoothed = 0f;
                    restSinceTs = 0L;
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            finishTempCalibration();
                            setStatus("零点已校准，可以开始转唱片了");
                        }
                    });
                } else {
                    // 采样窗口不干净：手机多半还拿在手里 / 在转。
                    // 有旧零点就只试 1 个窗口，不行立刻放行（否则切到横屏后一直卡在校准里，
                    // 表现就是"陀螺仪不启动"）；没有旧零点最多试 3 个窗口再兜底。
                    calFailCount++;
                    if (calFailCount >= (biasValid ? 1 : 3)) {
                        calibrating = false;
                        if (!biasValid) {
                            float approx = calCount > 0 ? calSum / calCount : 0f;
                            if (approx > BIAS_MAX_ABS) {
                                approx = BIAS_MAX_ABS;
                            } else if (approx < -BIAS_MAX_ABS) {
                                approx = -BIAS_MAX_ABS;
                            }
                            gyroBias = approx;
                        }
                        filteredWz = 0f;
                        prevWz = 0f;
                        slopeSmoothed = 0f;
                        restSinceTs = 0L;
                        calSum = 0f;
                        calCount = 0;
                        calStartTs = 0L;
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                finishTempCalibration();
                                setStatus("没等到静止（手机在动），已直接开陀螺仪；转起来就能放");
                            }
                        });
                    } else {
                        calSum = 0f;
                        calCount = 0;
                        calStartTs = 0L;
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                setStatus("手机还在动，请平放静止，正在重新校准…");
                            }
                        });
                    }
                }
            }
            if (driveMode != MODE_NORMAL) {
                // 校准时陀螺仪模式保持静音；手动模式不动播放速度，别打断正在放的歌
                engine.setRate(0);
                if (discView != null) {
                    discView.setRate(0.0);
                }
            }
            return;
        }

        float a = dt / (dt + filterTau);
        filteredWz += a * (raw - filteredWz);

        // 静止检测：不看"零点偏了多少"，只看读数是不是几乎不动。
        // 关键：所有系数都按 dt 折算成**时间常数**，不能用手写的"每帧系数"。
        // 老写法（2.3~2.7）用固定系数，采样率越高的手机（FASTEST 可能是 200Hz 也可能是 800Hz）
        // 稳态旋转下的 |raw - meanRaw| 反而越小，转着转着就被判成"静止"，
        // 接着 restLock 把 wz 硬归零 —— 表现就是转着转着没声音了。
        if (!rawSeeded) {
            meanRaw = raw;
            devRaw = 0f;
            rawSeeded = true;
        }
        float kMean = 1f - (float) Math.exp(-dt / MEAN_TAU_SEC);
        float kDev = 1f - (float) Math.exp(-dt / DEV_TAU_SEC);
        meanRaw += (raw - meanRaw) * kMean;
        devRaw += (Math.abs(raw - meanRaw) - devRaw) * kDev;
        hzEst += ((1f / dt) - hzEst) * 0.02f;
        // 稳态旋转时 |raw - meanRaw| ≈ ω * MEAN_TAU_SEC，所以这一条等价于"转速 < 0.13 rad/s"，
        // 与采样率无关。
        boolean quiet = devRaw < QUIET_DEV && Math.abs(raw - meanRaw) < MOVE_JUMP;
        if (quiet) {
            if (restSinceTs == 0L) {
                restSinceTs = ts;
            }
        } else {
            restSinceTs = 0L;
        }
        // 零点口径对齐 iOS：只在校准那一刻估定，运行全程冻结，不再做在线慢收敛。
        // 旧版会在"判定静止"时把零点往当前均值拖；慢搓/手抖/安卓噪声偏大时容易误把
        // 转速收进零点，输出角速度整体抬一个常数，时间一长表现为转盘位置慢慢往一边走位。
        // 下面的 meanRaw/devRaw/restLock 只保留给诊断显示，不再参与零点修正；
        // 零点物理上限 ±0.8 rad/s 仍做兜底 clamp，不可能被推成旋转量级。
        boolean restLock = restSinceTs != 0L && (ts - restSinceTs) >= 600000000L;
        if (gyroBias > BIAS_MAX_ABS) {
            gyroBias = BIAS_MAX_ABS;
        } else if (gyroBias < -BIAS_MAX_ABS) {
            gyroBias = -BIAS_MAX_ABS;
        }
        dbgQuiet = quiet;
        dbgRest = restLock;

        // 旋转方向固定：顺时针（从上往下看）= 正放，逆时针 = 倒放。没有方向反转开关。
        // 陀螺仪 z 轴正方向是逆时针，所以这里取负号把它掰成"顺时针为正"。
        float wz = -(filteredWz - gyroBias);

        float slope = dt > 0f ? (wz - prevWz) / dt : 0f;
        prevWz = wz;
        slopeSmoothed += (slope - slopeSmoothed) * (1f - (float) Math.exp(-dt / SLOPE_TAU_SEC));
        float lead = slopeSmoothed * LEAD_SEC;
        if (lead > 0.6f) lead = 0.6f;
        if (lead < -0.6f) lead = -0.6f;
        // 超前预测只在真转起来时生效：|wz| 越小、预测越弱。
        // 否则急停瞬间斜率是很大的负值，会把预测值直接推成反向，音乐就往后撤。
        float leadScale = Math.min(1.0f, Math.abs(wz) / LEAD_FULL_OMEGA);
        lead *= leadScale;
        float predicted = wz + lead;
        if (wz >= 0f) {
            if (predicted < 0f) predicted = 0f;
        } else {
            if (predicted > 0f) predicted = 0f;
        }

        displayOmega = Math.abs(wz) < STILL_OMEGA ? 0.0 : wz;
        displayRpm = Math.abs(wz) < STILL_OMEGA ? 0.0 : wz * 60.0 / (2.0 * Math.PI);

        double rate = predicted / baseOmega();
        if (rate > 4.0) {
            rate = 4.0;
        } else if (rate < -4.0) {
            rate = -4.0;
        }

        double ar = Math.abs(rate);
        if (ar > 4.0) {
            ar = 4.0;
        }

        // 急停刹车保护：正放过程中突然大幅减速（斜率很负 = 手猛地按住），
        // 接下来 0.9 秒内不许倒放。刹车不该变成倒车——这 0.9 秒就是用来吃掉
        // 手机/手的回弹尾巴的；真正的倒放（幅度 ≥ 0.30 倍速）不受这一条限制。
        if (wz > 0f && slopeSmoothed <= BRAKE_SLOPE) {
            brakeUntilTs = ts + BRAKE_HOLD_NS;
        }
        boolean braking = brakeUntilTs != 0L && ts < brakeUntilTs;
        if (braking && rate < 0.0 && ar < BRAKE_ALLOW_RATE) {
            rate = 0.0;
            spinning = false;
            playDir = 0;
            revSinceTs = 0L;
            revPeak = 0f;
        }

        if (Math.abs(wz) < STILL_OMEGA) {
            // 静止地板：0.04 rad/s（约 0.38 转/分）以下一律当成没动，彻底不回放
            rate = 0.0;
            spinning = false;
            playDir = 0;
            revSinceTs = 0L;
            revPeak = 0f;
        } else {
            int want = ar < DEAD_RATE ? 0 : (rate > 0 ? 1 : -1);
            if (want == 0) {
                // 幅度太小（< 0.05 倍速）一律不动，不管原来在放还是停着
                rate = 0.0;
                spinning = false;
                playDir = 0;
                revSinceTs = 0L;
                revPeak = 0f;
            } else if (playDir != 0 && want != playDir) {
                // 想反向倒放：急停时手会回弹、陀螺仪也有负向过冲，
                // 所以反向必须"持续 0.4 秒 + 幅度够大 + 此刻仍在峰值附近"才承认。
                // 回弹是衰减的尾巴，幅度早已离开峰值，会被这一条挡掉。
                if (revSinceTs == 0L) {
                    revSinceTs = ts;
                    revPeak = (float) ar;
                }
                if (ar > revPeak) {
                    revPeak = (float) ar;
                }
                boolean sustained = ar >= REVERSE_MIN_RATE
                        && (ts - revSinceTs) >= REVERSE_HOLD_NS
                        && ar >= revPeak * REVERSE_PEAK_KEEP;
                if (!sustained) {
                    rate = 0.0;
                    spinning = false;
                } else {
                    playDir = want;
                    revSinceTs = 0L;
                    revPeak = 0f;
                    spinning = true;
                }
            } else {
                revSinceTs = 0L;
                revPeak = 0f;
                if (!spinning) {
                    if (ar < START_RATE) {
                        rate = 0.0;
                    } else {
                        spinning = true;
                        playDir = want;
                    }
                } else {
                    playDir = want;
                    if (ar < STOP_RATE) {
                        rate = 0.0;
                        spinning = false;
                        playDir = 0;
                    }
                }
            }
        }

        // 异常快照：明明在读到大角速度（|wz| 大），可下发的倍速却是 0 —— 这就是"转着没声音"的时刻。
        // 只在界面上留最近一次，事后截图也能看到当时的状态。
        if (Math.abs(wz) > 0.30f && rate == 0.0 && (ts - lastAnomTs) > 3000000000L) {
            lastAnomTs = ts;
            anomText = String.format(Locale.US,
                    "wz%+.2f b%+.3f d%.3f q%d L%d c%d B%d s%d p%d pos%.2fs a%+.2f",
                    wz, gyroBias, devRaw, quiet ? 1 : 0, restLock ? 1 : 0, calibrating ? 1 : 0,
                    braking ? 1 : 0, spinning ? 1 : 0, playDir,
                    engine.getPositionMs() / 1000.0, engine.getRate());
        }

        engine.setRate(rate);
        dbgWz = wz;
        dbgRate = rate;
        dbgBraking = braking;
        if (discView != null) {
            discView.setRate(rate);
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    // -------------------------------------------------------------- ticker

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            refreshUi();
            ui.postDelayed(this, 50);
        }
    };

    private void refreshUi() {
        // 横屏看门狗：只要界面在横屏、模式是陀螺仪，传感器就必须在跑。
        // 任何原因（重建、应用切后台回来、模式切换漏注册）掉线，这里 50ms 内补上。
        if (uiOrientation == Configuration.ORIENTATION_LANDSCAPE
                && driveMode == MODE_GYRO && !gyroRegistered) {
            enableGyro();
        }
        double dur = engine.getDurationMs();
        double pos = engine.getPositionMs();

        if (discView != null) {
            discView.setProgress(dur > 0 ? pos / dur : 0.0);
        }
        if (waveView != null) {
            waveView.setProgress(dur > 0 ? pos / dur : 0.0);
        }
        if (hudView != null) {
            hudView.setBands(engine.getBands());
            hudView.setState(engine.getRate(), displayOmega, displayRpm, pos, dur,
                    baseRpm == 45.0, driveMode == MODE_NORMAL);
            hudView.invalidate();
        }
        if (remainView != null) {
            double remain = dur - pos;
            if (remain < 0) remain = 0;
            remainView.setText(dur > 0 ? "-" + formatTime(remain) : "--:--");
        }
        // 音量键的背光跟着"音量键开关"走（键盘 V/B、鼠标左右键也会点亮/熄灭它）
        if (btnVolKey != null) {
            btnVolKey.setLit(volOn);
        }
        // 诊断/异常只在横屏（盘动页）显示，居中最底部；竖屏保持干净的 3 行数据
        String diag = String.format(Locale.US,
                "诊断 wz%+.3f b%+.4f d%.3f r%+.3f s%d p%+d B%d q%d L%d c%d | a%+.3f rb%d we%d hz%.0f",
                dbgWz, gyroBias, devRaw, dbgRate, spinning ? 1 : 0, playDir,
                dbgBraking ? 1 : 0, dbgQuiet ? 1 : 0, dbgRest ? 1 : 0, calibrating ? 1 : 0,
                engine.getRate(), engine.getRebuilds(), engine.getWriteErrors(), hzEst);
        String anom = anomText == null ? "" : anomText;
        if (hudView != null) {
            hudView.setDebug(diag, anom.length() > 0 ? "异常 " + anom : "");
        }

        if (infoView != null) {
            String mode;
            if (driveMode == MODE_NORMAL) {
                mode = "正常播放 1.0×";
            } else if (dragActive) {
                mode = "手动拖盘";
            } else {
                mode = "陀螺仪模式";
            }
            infoView.setText(String.format(Locale.US,
                    "ω %+.3f rad/s      %+.2f RPM\n倍速 %+.2f×      %s / %s\n模式 %s",
                    displayOmega, displayRpm, engine.getRate(),
                    formatTime(pos), formatTime(dur), mode));
        }
    }

    private String formatTime(double ms) {
        if (ms < 0 || Double.isNaN(ms)) {
            ms = 0;
        }
        int total = (int) (ms / 1000.0);
        return String.format(Locale.US, "%02d:%02d", total / 60, total % 60);
    }
}
