package com.taker.gyrovinyl;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/**
 * DVS 发送模块 —— 把手机陀螺仪转速通过 UDP 发给电脑上的 gyro_bridge.py。
 *
 * 与 AirVinyl 自身的「转手机播放」互不影响：本模块自己注册一份传感器，
 * 只在 DVS 页面打开时运行，退出页面就停。
 *
 * 报文格式与 gyro_bridge.py 一致：
 *   {"x":..,"y":..,"z":..,"touch":0|1,"deck":1..4,"s":灵敏度}
 *   {"play":1,"deck":N}  —— 播放/暂停脉冲
 */
public class DvsSender implements SensorEventListener {

    public static final int PROBE_PORT = 8078;   // 新版桥接自带的状态页端口（旧版没有也不影响）

    // ---- 时间码音频（VirtualDJ 走这条路）：手机直接合成 1000Hz 正交载波并发给电脑
    private static final int TC_SR = 48000;          // 音频采样率
    private static final int TC_BLOCK = 240;         // 每包 5ms = 240 帧
    private static final double TC_F0 = 1000.0;      // 载波频率
    private static final double TC_OMEGA33 = 2 * Math.PI * 33.3333 / 60.0;  // 33.333RPM 的角速度
    private static final float TC_AMP = 0.41f;
    private static final int TC_HEADER = 12;         // 4s + I + H + H
    private volatile boolean audioMode;              // true = 发时间码音频，false = 发 ω
    private long tcSeq;
    private double tcPhi;
    private volatile long tcPackets;
    private volatile double tcRatioNow;              // 当前倍率（界面显示用）

    public interface ProbeCallback {
        void done(boolean ok, String text);
    }

    private final Context ctx;
    private final SensorManager sensorManager;
    private final Sensor gyro;
    private final Handler ui = new Handler(Looper.getMainLooper());

    // 传感器读数
    private volatile float wx, wy, wz;
    private volatile long lastSampleMs;

    // 零偏
    private final float[] bias = new float[3];
    private volatile boolean calibrating;
    private boolean calibSimple;
    private long calibEndMs;
    private int calibN;
    private final float[] calibSum = new float[3];

    // 发送状态
    private volatile boolean running;
    private volatile DatagramSocket socket;
    private volatile InetAddress target;
    private volatile int targetPort = 9000;
    private volatile boolean connected;
    private volatile boolean engaged = true;      // 常驻接管：手机放转盘上不用按屏幕
    private volatile float sensitivity = 1.0f;
    /** crossfader 位置：-1 全 A、0 居中、+1 全 B（AirVinyl 桌面控制页横推渐变器） */
    private volatile float crossfade = 0f;
    /** 手动搓碟角速度覆盖（CD 触摸盘）；NaN=用陀螺仪读数，非 NaN=用此值替代 z */
    private volatile float manualWz = Float.NaN;
    /** true=CD 触摸模式：只发触摸注入角速度，不采用陀螺仪；false=Vinyl 陀螺仪模式 */
    private volatile boolean cdMode = false;
    /** CD 触摸盘手指是否按住（抓住碟片）；仅 cdMode 下覆盖 touch 字段 */
    private volatile boolean touchHeld = false;
    /** 发送器来源标识："dvs"=旧 Mixxx/陀螺页，"av"=AirVinyl 桌面控制页；便于桌面日志区分两路 */
    private volatile String srcTag = "dvs";
    /** 控制角色："deck"=搓碟机(CD Tap/Vinyl，负责角速度)，"fader"=推子机(AirFader，只负责 crossfade) */
    private volatile String role = "deck";
    /** 转速微调基准：黑胶标称 33.333 RPM —— 桥接就是用这个值把 ω 折算成倍率 */
    private static final float RPM_BASE = 33.3333f;
    /** 转速微调：直接填标称转速（33.33 / 45），内部按 targetRpm/RPM_BASE 缩放 ω */
    private volatile float targetRpm = RPM_BASE;
    private volatile int deck = 1;
    private long sentPackets;
    private long sendFails;
    private volatile int playPending;     // 待发送的播放/暂停脉冲次数（交给后台线程发）
    private volatile String lastError = "";

    public DvsSender(Context ctx) {
        this.ctx = ctx;
        this.sensorManager = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
        Sensor s = null;
        if (sensorManager != null) {
            s = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED);
            if (s == null) {
                s = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
            }
        }
        this.gyro = s;
    }

    public boolean available() {
        return sensorManager != null && gyro != null;
    }

    // ------------------------------------------------------------ 生命周期

    public void start() {
        if (running) {
            return;
        }
        running = true;
        if (available()) {
            sensorManager.registerListener(this, gyro, SensorManager.SENSOR_DELAY_FASTEST);
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                senderLoop();
            }
        }, "dvs-udp").start();
    }

    public void stop() {
        running = false;
        if (available()) {
            sensorManager.unregisterListener(this);
        }
        DatagramSocket s = socket;
        socket = null;
        if (s != null) {
            s.close();
        }
    }

    public boolean isRunning() {
        return running;
    }

    // ------------------------------------------------------------ 传感器

    @Override
    public void onSensorChanged(SensorEvent event) {
        float x = event.values[0];
        float y = event.values[1];
        float z = event.values[2];
        long now = System.currentTimeMillis();
        if (calibrating) {
            calibSum[0] += x;
            calibSum[1] += y;
            calibSum[2] += z;
            calibN++;
            if (now >= calibEndMs && calibN >= 10) {
                bias[0] = calibSum[0] / calibN;
                bias[1] = calibSum[1] / calibN;
                bias[2] = calibSum[2] / calibN;
                calibrating = false;
                lastError = "";
            }
            return;
        }
        if (calibSimple) {
            // 只校准主轴的极简校准（AirVinyl 里点「校准零偏」时用）
            bias[2] = (bias[2] * calibN + z) / (calibN + 1);
            calibN++;
            if (now >= calibEndMs && calibN >= 10) {
                calibSimple = false;
            }
            return;
        }
        wx = x - bias[0];
        wy = y - bias[1];
        wz = z - bias[2];
        lastSampleMs = now;
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    /** 三轴零偏校准 1.5 秒（与独立 App 版一致）。 */
    public void calibrate() {
        calibrating = true;
        calibN = 0;
        calibSum[0] = calibSum[1] = calibSum[2] = 0f;
        calibEndMs = System.currentTimeMillis() + 1500L;
    }

    public boolean isCalibrating() {
        return calibrating;
    }

    // ------------------------------------------------------------ 参数

    public void setEngaged(boolean v) {
        engaged = v;
    }

    public boolean isEngaged() {
        return engaged;
    }

    public void setDeck(int d) {
        deck = Math.max(1, Math.min(4, d));
    }

    public int getDeck() {
        return deck;
    }

    public void setSensitivity(float s) {
        s = Math.max(0.2f, Math.min(3.0f, s));
        sensitivity = Math.round(s * 100f) / 100f;   // 只接受 0.01 的整数倍
    }

    public float getSensitivity() {
        return sensitivity;
    }

    /** 设置 crossfader 位置（-1 全 A .. 0 居中 .. +1 全 B），随每包 UDP 发出。 */
    public void setCrossfade(float xf) {
        crossfade = Math.max(-1f, Math.min(1f, xf));
    }

    public float getCrossfade() {
        return crossfade;
    }

    /** CD 触摸搓碟盘的手动角速度覆盖；传 Float.NaN 恢复使用陀螺仪读数。 */
    public void setManualWz(float w) {
        manualWz = w;
    }

    /** 切换 CD 触摸模式 / Vinyl 陀螺仪模式；CD 模式下不采用陀螺仪读数。 */
    public void setCdMode(boolean cd) {
        cdMode = cd;
    }

    /** CD 触摸盘按住状态：true=抓住碟片（制动/搓动），false=松手（恢复播放）。 */
    public void setTouchHeld(boolean held) {
        touchHeld = held;
    }

    /** 设置来源标识（dvs / av），随报文上报便于桌面区分。 */
    public void setSrcTag(String tag) {
        srcTag = tag == null ? "dvs" : tag;
    }

    /** 设置控制角色："deck"=搓碟机，"fader"=推子机；桌面端按角色分流两通道，互不覆盖。 */
    public void setRole(String r) {
        role = (r == null || r.isEmpty()) ? "deck" : r;
    }

    /** 切到时间码音频模式（VirtualDJ）：包体变成 TCV1 音频块，不再是 {"x","y","z"} */
    public void setAudioMode(boolean v) {
        audioMode = v;
        tcSeq = 0;
        tcPhi = 0.0;
    }

    public boolean isAudioMode() {
        return audioMode;
    }

    /** 音频模式的剩余缓冲/倍率读数，给界面确认信号真的在跑 */
    public double getTcRatio() {
        return tcRatioNow;
    }

    public long getTcPackets() {
        return tcPackets;
    }

    /** 标称转速（10.00~50.00）：以 33.333 为基准，唱机 45 档就填 45 */
    public void setTargetRpm(float rpm) {
        rpm = Math.max(10.0f, Math.min(50.0f, rpm));
        targetRpm = Math.round(rpm * 100f) / 100f;
    }

    public float getTargetRpm() {
        return targetRpm;
    }

    /** 折算后的转速：实测转速 × (标称 / 33.333)，发给电脑的就是按这个算的 */
    public float getRpmTrimmed() {
        return (float) (wz * targetRpm / RPM_BASE / (2 * Math.PI) * 60.0);
    }

    public float getOmega() {
        return wz;
    }

    public float getRpm() {
        return (float) (wz / (2 * Math.PI) * 60.0);
    }

    public long getSent() {
        return sentPackets;
    }

    public long getFails() {
        return sendFails;
    }

    public String getLastError() {
        return lastError;
    }

    public boolean isConnected() {
        return connected && socket != null;
    }

    public int getTargetPort() {
        return targetPort;
    }

    public String getTargetIp() {
        InetAddress t = target;
        return t == null ? "" : t.getHostAddress();
    }

    // ------------------------------------------------------------ 网络

    /** 建立 UDP 发送通道。成功返回 true。 */
    public boolean connect(String ip, int port) {
        lastError = "";
        if (ip == null) {
            ip = "";
        }
        ip = ip.trim();
        if (ip.length() == 0) {
            lastError = "请先填电脑 IP";
            connected = false;
            return false;
        }
        try {
            InetAddress addr = InetAddress.getByName(ip);
            DatagramSocket old = socket;
            socket = new DatagramSocket();
            if (old != null) {
                old.close();
            }
            target = addr;
            targetPort = port > 0 ? port : 9000;
            connected = true;
            return true;
        } catch (IOException e) {
            connected = false;
            socket = null;
            target = null;
            lastError = "地址无效：" + e.getMessage();
            return false;
        }
    }

    /** 网络自检：对电脑 8078 做一次 TCP 连接，验证手机到电脑的局域网可达性。 */
    public void probeAsync(final String ip, final ProbeCallback cb) {
        final String host = ip == null ? "" : ip.trim();
        if (host.length() == 0) {
            cb.done(false, "IP 为空");
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok;
                String text;
                Socket s = new Socket();
                try {
                    s.connect(new InetSocketAddress(host, PROBE_PORT), 1500);
                    ok = true;
                    text = "电脑可达 · 桥接状态页在线";
                } catch (java.net.SocketTimeoutException te) {
                    ok = false;
                    text = "连不上电脑（超时）：确认同一 Wi-Fi、IP 填对";
                } catch (java.net.ConnectException ce) {
                    // ECONNREFUSED：电脑在，只是 8078 没监听，网络本身是通的，不影响 UDP 搓盘
                    ok = true;
                    text = "电脑可达（状态页未开，不影响搓盘）";
                } catch (IOException e) {
                    ok = false;
                    String m = e.getMessage();
                    text = "连不上电脑 " + (m == null ? e.toString() : m);
                } finally {
                    try {
                        s.close();
                    } catch (IOException ignored) {
                    }
                }
                final boolean fok = ok;
                final String ftext = text;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        cb.done(fok, ftext);
                    }
                });
            }
        }, "dvs-probe").start();
    }

    private void senderLoop() {
        while (running) {
            if (audioMode) {
                audioSenderLoop();
            } else {
                jsonSenderLoop();
            }
        }
    }

    /** 时间码音频发送：每 5ms 生成 240 帧 1000Hz 正交载波，按胶盘转速推进相位 */
    private void audioSenderLoop() {
        long t0 = System.nanoTime();
        long idx = 0;
        while (running && audioMode) {
            long due = t0 + idx * 5_000_000L;
            long nowNs = System.nanoTime();
            if (nowNs < due) {
                sleep(1);
                continue;
            }
            // 落后超过 30ms（比如刚连上/切模式）直接对齐到现在，避免一次补发几十包
            if (nowNs - due > 30_000_000L) {
                idx = (nowNs - t0) / 5_000_000L;
                continue;
            }
            DatagramSocket s = socket;
            InetAddress t = target;
            if (s == null || t == null) {
                sleep(20);
                idx++;
                continue;
            }
            long age = System.currentTimeMillis() - lastSampleMs;
            double omega = (age > 500 || !engaged) ? 0.0 : wz;
            double ratio = omega * sensitivity * (targetRpm / RPM_BASE) / TC_OMEGA33;
            tcRatioNow = ratio;
            byte[] pkt = buildTcPacket(ratio);
            try {
                s.send(new DatagramPacket(pkt, pkt.length, t, targetPort));
                sentPackets++;
                tcPackets++;
            } catch (IOException e) {
                sendFails++;
                String m = e.getMessage();
                lastError = "发送失败 " + sendFails + " 次 · " + (m == null ? e.toString() : m);
            }
            idx++;
        }
    }

    /** 组一个 TCV1 包：magic + seq + frames + sr + int16 交错立体声（L 正弦 / R 余弦） */
    private byte[] buildTcPacket(double ratio) {
        byte[] out = new byte[TC_HEADER + TC_BLOCK * 4];   // 2ch × int16
        ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        bb.put((byte) 'T').put((byte) 'C').put((byte) 'V').put((byte) '1');
        bb.putInt((int) tcSeq);
        bb.putShort((short) TC_BLOCK);
        bb.putShort((short) TC_SR);
        double step = 2 * Math.PI * TC_F0 * ratio / TC_SR;
        double ph = tcPhi;
        for (int i = 0; i < TC_BLOCK; i++) {
            bb.putShort((short) Math.round(TC_AMP * Math.sin(ph) * 32767));
            bb.putShort((short) Math.round(TC_AMP * Math.cos(ph) * 32767));
            ph += step;
        }
        tcPhi = ph % (2 * Math.PI);
        tcSeq++;
        return out;
    }

    private void jsonSenderLoop() {
        long lastSend = 0;
        while (running && !audioMode) {
            long now = System.currentTimeMillis();
            if (now - lastSend < 10) {
                sleep(2);
                continue;
            }
            lastSend = now;

            DatagramSocket s = socket;
            InetAddress t = target;
            if (s == null || t == null) {
                sleep(50);
                continue;
            }
            flushPlayPulse(s, t);
            long age = now - lastSampleMs;
            float y;
            float baseWz;
            float z;
            if (cdMode) {
                // CD 触摸模式：不采用陀螺仪，只发触摸注入的角速度；touch 跟随手指按住状态
                y = 0f;
                baseWz = Float.isNaN(manualWz) ? 0f : manualWz;
                z = (float) (baseWz * targetRpm / RPM_BASE);
            } else {
                // Vinyl 陀螺仪模式：手动注入优先，否则用陀螺仪读数（按标称转速折算）
                y = age > 500 ? 0f : wy;
                baseWz = Float.isNaN(manualWz) ? wz : manualWz;
                z = age > 500 ? 0f : (float) (baseWz * targetRpm / RPM_BASE);
            }
            int touch = cdMode ? (touchHeld ? 1 : 0) : (engaged ? 1 : 0);
            String json = String.format(Locale.US,
                    "{\"x\":%.5f,\"y\":%.5f,\"z\":%.5f,\"touch\":%d,\"deck\":%d,\"s\":%.3f,\"xf\":%.3f,\"op\":\"%s\",\"src\":\"%s\",\"role\":\"%s\"}",
                    wx, y, z, touch, deck, sensitivity, crossfade, cdMode ? "cd" : "vinyl", srcTag, role);
            try {
                byte[] buf = json.getBytes("UTF-8");
                s.send(new DatagramPacket(buf, buf.length, t, targetPort));
                sentPackets++;
            } catch (IOException e) {
                sendFails++;
                String m = e.getMessage();
                lastError = "发送失败 " + sendFails + " 次 · " + (m == null ? e.toString() : m);
            }
            sleep(2);
        }
    }

    /**
     * 播放 / 暂停脉冲：只在这里记一个待发标记，真正发 UDP 的是 senderLoop 的后台线程。
     * 主线程直接 socket.send 会抛 NetworkOnMainThreadException，安卓端就是从这里闪退的。
     */
    public void playPulse() {
        playPending++;
    }

    private void flushPlayPulse(DatagramSocket s, InetAddress t) {
        int n = playPending;
        if (n <= 0) {
            return;
        }
        playPending = 0;
        String json = String.format(Locale.US, "{\"play\":1,\"deck\":%d}", deck);
        try {
            byte[] buf = json.getBytes("UTF-8");
            s.send(new DatagramPacket(buf, buf.length, t, targetPort));
            sentPackets++;
        } catch (IOException e) {
            sendFails++;
            String m = e.getMessage();
            lastError = "发送失败 " + sendFails + " 次 · " + (m == null ? e.toString() : m);
        }
    }

    /** 校准状态文案：给界面显示用，让用户看到校准有没有真的生效。 */
    public String getCalibText() {
        if (calibrating) {
            return "校准中… 请把手机平放静止";
        }
        if (calibN <= 0 && bias[0] == 0f && bias[1] == 0f && bias[2] == 0f) {
            return "未校准（点『校准零偏』后把手机平放静止 1.6 秒）";
        }
        return String.format(Locale.US, "已校准 · 零偏 x%+.4f y%+.4f z%+.4f rad/s",
                bias[0], bias[1], bias[2]);
    }

    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
