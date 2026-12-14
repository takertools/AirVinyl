package com.taker.gyrovinyl;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Build;
import android.os.Process;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.ShortBuffer;
import java.nio.channels.FileChannel;

/**
 * 黑胶陀螺仪音频引擎。
 *
 * 设计要点：Android 原生的 MediaPlayer / ExoPlayer 都不能把播放速度设成负数，
 * 所以这里自己解码成 PCM，再做"读指针"重采样：
 *   输出第 i 帧时，读指针 pos 前进 rate 帧。
 *   rate > 0 正常前进，rate < 0 后退（真正的倒放），rate == 0 静止（黑胶停转）。
 * 因为是变速不变调的反向（其实是变速也变调），听感就是真实黑胶加速/减速的效果。
 */
public class AudioEngine {

    public interface Listener {
        void onPrepared(long durationMs, int sampleRate, int channels);
        void onError(String message);
    }

    /** 黑胶标准转速：33.3333 转/分 */
    public static final double TARGET_RPM = 33.3333;
    /** 33.3333 RPM 对应的角速度（rad/s），约 3.4907 */
    public static final double TARGET_OMEGA = TARGET_RPM * 2.0 * Math.PI / 60.0;

    private static final double MAX_RATE = 4.0;
    private static final double DEAD_ZONE = 0.015;
    /** 解码后的 PCM 缓存上限，避免超长音频把手机存储写满（约 45 分钟立体声） */
    private static final long MAX_PCM_BYTES = 260L * 1024L * 1024L;
    /** 每次写入 AudioTrack 的帧数：256 帧 ≈ 5.8ms@44.1k，倍速变化粒度更细 */
    private static final int OUT_CHUNK_FRAMES = 256;
    /** 频谱 FFT 窗口点数（滚动窗口） */
    private static final int FFT_SIZE = 1024;
    public static final int BAND_COUNT = 24;

    /** 波形进度条的柱子数量（解码时顺手算好振幅包络） */
    public static final int PEAK_BINS = 1200;
    private volatile float[] peaks;

    private volatile double targetRate = 0.0;
    private volatile double audioRate = 0.0;
    /** 诊断用：输出轨重建次数 / 写入失败次数 */
    private volatile int rebuildCount = 0;
    private volatile int writeErrCount = 0;
    private volatile float volume = 1.0f;
    private volatile boolean running = false;
    private volatile boolean prepared = false;
    /** 实际音频输出缓冲折算出来的延迟（毫秒），用于诊断设备差异 */
    /** 音频输出缓冲折算出来的延迟（毫秒），用于诊断设备差异 */
    public volatile int bufferLatencyMs = 0;
    /** 先解出这么多秒就立刻开播，剩下的边播边解 */
    private static final long FAST_START_MS = 5000L;

    private volatile double positionFrames = 0.0;
    /** seek 请求：播放线程每块开头检查一次，>=0 表示要跳到这个帧位置 */
    private volatile double pendingSeek = -1.0;
    private volatile long framesTotal = 0;
    private volatile int sampleRate = 44100;
    private volatile int channels = 2;
    private final float[] bands = new float[BAND_COUNT];
    /** 频段能量归一化的基准（缓慢跟随最大值） */
    private float bandNorm = 0.12f;
    private float[] bandScratch = new float[BAND_COUNT];

    private AudioTrack track;
    private Thread playThread;
    private File pcmFile;
    private Listener listener;
    private Thread decodeThread;
    private Context appCtx;

    // ---------------------------------------------------- 边播边解（渐进加载）
    /** 已经解码落盘的帧数（播放线程只能读到这个位置） */
    private volatile long framesReady = 0;
    /** 整首解码完成 */
    private volatile boolean decodeDone = false;
    /** 读 PCM 用（与解码线程的写入通道分离，读到的就是已落盘的部分） */
    private RandomAccessFile readRaf;
    private int readBytesPerFrame = 4;
    private int readChWin = 2;
    private short[] readWin;
    private byte[] readBuf;
    private long readWinStart = -1;
    private int readWinFrames = 0;
    /** 顺序读窗口：每次读 8192 帧，够播 0.18 秒，避免逐帧 seek */
    private static final int IO_WIN_FRAMES = 8192;
    /** 波形包络：边解码边填，播放中就能看到波形慢慢长出来 */
    private final float[] peaksArr = new float[PEAK_BINS];
    /** 同一条波形的三条音色包络（低 / 中 / 高），波形按音色上色用 */
    private final float[] peaksLow = new float[PEAK_BINS];
    private final float[] peaksMid = new float[PEAK_BINS];
    private final float[] peaksHigh = new float[PEAK_BINS];
    /** 单极点低/中通滤波器状态，逐样本推进，保证音色分层连续 */
    private float lpLow = 0f;
    private float lpMid = 0f;
    private float alphaLow = 0.042f;
    private float alphaMid = 0.25f;

    /** 频谱线程与音频线程之间的无锁交接：音频线程只搬运，FFT 在独立线程算 */
    private static final int FFT_POOL = 4;
    private final java.util.concurrent.ArrayBlockingQueue<float[]> fftFree =
            new java.util.concurrent.ArrayBlockingQueue<>(FFT_POOL);
    private final java.util.concurrent.ArrayBlockingQueue<float[]> fftWork =
            new java.util.concurrent.ArrayBlockingQueue<>(FFT_POOL);
    private volatile boolean spectrumRunning = false;
    private Thread spectrumThread;

    public AudioEngine() {
        for (int i = 0; i < FFT_POOL; i++) {
            fftFree.offer(new float[FFT_SIZE]);
        }
        startSpectrumWorker();
    }

    private void startSpectrumWorker() {
        if (spectrumThread != null && spectrumThread.isAlive()) {
            return;
        }
        spectrumRunning = true;
        spectrumThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Throwable ignored) {
                }
                float[] re = new float[FFT_SIZE];
                float[] im = new float[FFT_SIZE];
                while (spectrumRunning) {
                    float[] win;
                    try {
                        win = fftWork.take();
                    } catch (InterruptedException e) {
                        break;
                    }
                    try {
                        computeBands(win, re, im, sampleRate, bands);
                    } catch (Throwable ignored) {
                    }
                    if (!fftFree.offer(win)) {
                        // 极端情况下放不回去就丢掉，不影响播放
                    }
                }
            }
        }, "spectrum");
        spectrumThread.start();
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    /** 输出音量 0~1，走 AudioTrack 的实时音量，不改采样数据 */
    public void setVolume(float v) {
        if (v < 0f) v = 0f;
        if (v > 1f) v = 1f;
        volume = v;
        AudioTrack t = track;
        if (t != null) {
            try {
                t.setVolume(v);
            } catch (Throwable ignored) {
            }
        }
    }

    public float getVolume() {
        return volume;
    }

    public boolean isPrepared() {
        return prepared;
    }

    public void setRate(double rate) {
        targetRate = rate;
    }

    public double getRate() {
        return audioRate;
    }

    public int getRebuilds() {
        return rebuildCount;
    }

    public int getWriteErrors() {
        return writeErrCount;
    }

    public float[] getBands() {
        return bands;
    }

    /** 整首歌的振幅包络（0..1，PEAK_BINS 根），供波形进度条绘制 */
    public float[] getPeaks() {
        return peaks;
    }

    /** 三条音色包络（低 / 中 / 高），波形按音色分层上色 */
    public float[] getPeaksLow() {
        return peaksLow;
    }

    public float[] getPeaksMid() {
        return peaksMid;
    }

    public float[] getPeaksHigh() {
        return peaksHigh;
    }

    public int getSampleRate() {
        return sampleRate;
    }

    public int getChannels() {
        return channels;
    }

    public long getFramesTotal() {
        return framesTotal;
    }

    public double getDurationMs() {
        int sr = sampleRate;
        return sr > 0 ? (framesTotal * 1000.0) / sr : 0.0;
    }

    public double getPositionMs() {
        int sr = sampleRate;
        return sr > 0 ? (positionFrames * 1000.0) / sr : 0.0;
    }

    public void seekToMs(double ms) {
        long total = framesTotal;
        int sr = sampleRate;
        if (total <= 1 || sr <= 0) {
            return;
        }
        double f = ms * sr / 1000.0;
        if (f < 0) {
            f = 0;
        }
        // 还在边播边解的时候，只能跳到已经解码出来的范围内，否则要等很久
        long limit = decodeDone ? total : framesReady;
        if (limit < 2) {
            return;
        }
        if (f >= limit - 2) {
            // 停在倒数第二帧：再往后会被播放循环的"接尾回头"逻辑甩回 0
            f = limit - 2;
        }
        positionFrames = f;
        // 播放线程自己持有一份 pos 副本，必须把跳转请求交给它，否则下一块又会被拉回旧位置
        pendingSeek = f;
    }

    /** 解码 + 启动播放，整个过程在独立线程完成 */
    public void prepare(Context ctx, final Uri uri) {
        release();
        // release() 会停掉频谱线程；换歌后必须重新拉起来，否则频谱永远不动
        startSpectrumWorker();
        appCtx = ctx.getApplicationContext();
        prepared = false;
        running = true;
        decodeThread = new Thread(new Runnable() {
            @Override
            public void run() {
                doPrepare(uri);
            }
        }, "gyrovinyl-decode");
        decodeThread.start();
    }

    private void doPrepare(Uri uri) {
        MediaExtractor extractor = null;
        MediaCodec codec = null;
        FileOutputStream fos = null;
        File out = null;
        try {
            extractor = new MediaExtractor();
            extractor.setDataSource(appCtx, uri, null);

            int trackIndex = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    trackIndex = i;
                    format = f;
                    break;
                }
            }
            if (trackIndex < 0 || format == null) {
                fail("这个文件里没有音轨，请选择 mp3 / m4a / wav 音乐文件");
                return;
            }
            extractor.selectTrack(trackIndex);

            String mime = format.getString(MediaFormat.KEY_MIME);
            int srcSampleRate = 44100;
            if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                srcSampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            }
            int srcChannels = 2;
            if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                srcChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            }

            try {
                format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
            } catch (Throwable ignored) {
            }

            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();

            out = new File(appCtx.getCacheDir(),
                    "gyrovinyl_" + System.currentTimeMillis() + ".pcm");
            pcmFile = out;
            fos = new FileOutputStream(out);
            PcmWriter writer = new PcmWriter(fos);

            boolean inputDone = false;
            boolean outputDone = false;
            boolean tooLong = false;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            byte[] tmp = new byte[8192];
            int outSampleRate = srcSampleRate;
            int outChannels = srcChannels;
            int bytesPerFrame = Math.max(1, outChannels * 2);
            long framesWritten = 0;

            // 用容器里的时长先把总帧数估出来，界面才能立刻显示总长与进度条
            long durationUs = 0;
            try {
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    durationUs = format.getLong(MediaFormat.KEY_DURATION);
                }
            } catch (Throwable ignored) {
            }
            long framesEstimate = durationUs > 0
                    ? (durationUs * outSampleRate / 1000000L) : 0L;
            long fastFrames = FAST_START_MS * outSampleRate / 1000L;

            while (!outputDone && running) {
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                        if (inBuf != null) {
                            inBuf.clear();
                            int size = extractor.readSampleData(inBuf, 0);
                            if (size < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                codec.queueInputBuffer(inIdx, 0, size,
                                        extractor.getSampleTime(), 0);
                                extractor.advance();
                            }
                        }
                    }
                }

                int outIdx = codec.dequeueOutputBuffer(info, 10000);
                if (outIdx >= 0) {
                    if (info.size > 0) {
                        ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                        if (outBuf != null) {
                            outBuf.position(info.offset);
                            outBuf.limit(info.offset + info.size);
                            while (outBuf.remaining() > 0) {
                                int n = Math.min(outBuf.remaining(), tmp.length);
                                outBuf.get(tmp, 0, n);
                                writer.write(tmp, 0, n);
                                // 边解边算波形包络：播放中波形会从左往右长出来
                                int frames = n / bytesPerFrame;
                                if (frames > 0) {
                                    accumulatePeaks(framesWritten, frames, tmp,
                                            bytesPerFrame, outChannels,
                                            framesEstimate > 0 ? framesEstimate
                                                    : framesWritten + frames);
                                    framesWritten += frames;
                                    framesReady = framesWritten;
                                }
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true;
                    }
                    if (writer.bytesWritten > MAX_PCM_BYTES) {
                        tooLong = true;
                        outputDone = true;
                    }
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = codec.getOutputFormat();
                    if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        outSampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    }
                    if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        outChannels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    }
                    bytesPerFrame = Math.max(1, outChannels * 2);
                    int enc = AudioFormat.ENCODING_PCM_16BIT;
                    if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        enc = of.getInteger(MediaFormat.KEY_PCM_ENCODING);
                    }
                    writer.setFloatMode(enc == AudioFormat.ENCODING_PCM_FLOAT);
                }

                // 够 5 秒就先开播，不等整首解完
                if (!prepared && running && framesWritten >= fastFrames) {
                    publishPlayback(framesEstimate, framesWritten,
                            outSampleRate, outChannels, out);
                }
            }

            writer.finish();
            fos.flush();
            fos.close();
            fos = null;

            int written = writer.bytesWritten;
            if (tooLong) {
                if (out != null) out.delete();
                fail("这首音乐太长（约 45 分钟以上），请换一首短一些的");
                return;
            }

            if (written <= 0) {
                fail("解码失败：没有取到音频数据（可能是加密音乐格式）");
                return;
            }

            int bytesPerFrame2 = Math.max(1, outChannels * 2);
            long frames = written / bytesPerFrame2;
            if (frames < 8) {
                fail("音频太短，无法播放");
                return;
            }

            framesReady = frames;
            framesTotal = frames;
            decodeDone = true;
            // 波形用整首重新算一遍，对齐更准（文件已在本地，很快）
            recomputePeaks(frames, outChannels);
            // 音色三条包络是按预估时长填的，这里按真实时长拉伸对齐
            rescaleBands(framesEstimate, frames);

            if (!prepared) {
                // 短曲目：不到 5 秒就解完了，直接发布
                publishPlayback(frames, frames, outSampleRate, outChannels, out);
            }
        } catch (Throwable t) {
            if (prepared) {
                // 已经开播了：剩下的没解完不算致命，播到哪算哪
                decodeDone = true;
                framesTotal = Math.max(framesReady, 8);
            } else {
                fail("解码失败：" + t.getClass().getSimpleName()
                        + (t.getMessage() == null ? "" : (" - " + t.getMessage())));
            }
        } finally {
            try {
                if (fos != null) fos.close();
            } catch (Throwable ignored) {
            }
            try {
                if (codec != null) {
                    codec.stop();
                    codec.release();
                }
            } catch (Throwable ignored) {
            }
            try {
                if (extractor != null) extractor.release();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 解码到足够开播的量：建读通道、拉起播放线程、回调界面 */
    private void publishPlayback(long framesEstimate, long framesNow,
                                 int sr, int ch, File file) {
        try {
            readRaf = new RandomAccessFile(file, "r");
        } catch (Throwable t) {
            fail("无法读取临时 PCM：" + t.getMessage());
            return;
        }
        readBytesPerFrame = Math.max(1, ch * 2);
        readChWin = ch;
        readWinStart = -1;
        readWinFrames = 0;
        readWin = null;
        readBuf = null;

        sampleRate = sr;
        channels = ch;
        // 音色分层的滤波器系数跟着采样率走（44.1k 时低频 300Hz / 中频 2000Hz）
        alphaLow = (float) (1.0 - Math.exp(-2.0 * Math.PI * 300.0 / Math.max(1000, sr)));
        alphaMid = (float) (1.0 - Math.exp(-2.0 * Math.PI * 2000.0 / Math.max(1000, sr)));
        lpLow = 0f;
        lpMid = 0f;
        framesTotal = Math.max(framesNow, framesEstimate);
        positionFrames = 0;
        audioRate = 0;
        targetRate = 0;
        pendingSeek = -1.0;
        peaks = peaksArr;

        prepared = true;
        running = true;
        playThread = new Thread(new PlaybackRunnable(), "gyrovinyl-play");
        playThread.start();

        if (listener != null) {
            listener.onPrepared((long) getDurationMs(), sr, ch);
        }
    }

    /** 边解码边累计波形包络：把这一小段样本的峰值写进对应的格子里 */
    private void accumulatePeaks(long frameStart, int frames, byte[] data,
                                 int bytesPerFrame, int ch, long totalEst) {
        if (totalEst < PEAK_BINS || ch <= 0 || frames <= 0) {
            return;
        }
        ShortBuffer sb = ByteBuffer.wrap(data, 0, frames * bytesPerFrame)
                .order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();

        // 音色三条包络：逐样本过一遍低通，低频 = 300Hz 以下，高频 = 2000Hz 以上，
        // 中频夹在中间。逐样本推进所以滤波器是连续的，颜色不会在块边界跳。
        int lim = sb.limit();
        for (int i = 0; i < frames; i++) {
            float x = (i * ch < lim) ? sb.get(i * ch) / 32768f : 0f;
            lpLow += alphaLow * (x - lpLow);
            lpMid += alphaMid * (x - lpMid);
            float eLow = Math.abs(lpLow);
            float eMid = Math.abs(lpMid - lpLow);
            float eHigh = Math.abs(x - lpMid);
            long bin = (frameStart + i) * PEAK_BINS / totalEst;
            if (bin < 0) bin = 0;
            if (bin >= PEAK_BINS) bin = PEAK_BINS - 1;
            int bi = (int) bin;
            float sLow = Math.min(1f, eLow * 2.6f);
            float sMid = Math.min(1f, eMid * 2.2f);
            float sHigh = Math.min(1f, eHigh * 2.0f);
            if (sLow > peaksLow[bi]) peaksLow[bi] = sLow;
            if (sMid > peaksMid[bi]) peaksMid[bi] = sMid;
            if (sHigh > peaksHigh[bi]) peaksHigh[bi] = sHigh;
        }

        long spanPerBin = Math.max(1L, totalEst / PEAK_BINS);
        int step = (int) Math.max(1L, spanPerBin / 48L);
        for (int i = 0; i < frames; i += step) {
            long bin = (frameStart + i) * PEAK_BINS / totalEst;
            if (bin < 0) bin = 0;
            if (bin >= PEAK_BINS) bin = PEAK_BINS - 1;
            float mx = 0f;
            for (int c = 0; c < ch; c++) {
                int idx = i * ch + c;
                if (idx >= sb.limit()) {
                    break;
                }
                float v = Math.abs(sb.get(idx)) / 32768f;
                if (v > mx) mx = v;
            }
            float scaled = Math.min(1f, mx * 1.3f);
            if (scaled > peaksArr[(int) bin]) {
                peaksArr[(int) bin] = scaled;
            }
        }
    }

    /** 整首解码完成后按真实总帧数重算一遍波形包络，写到同一个数组里（界面持有引用，自动刷新） */
    private void recomputePeaks(long frames, int ch) {
        if (pcmFile == null || frames < 8 || ch <= 0) {
            return;
        }
        long stride = Math.max(1L, frames / PEAK_BINS);
        int frameBytes = Math.max(1, ch * 2);
        byte[] buf = new byte[frameBytes];
        RandomAccessFile rf = null;
        try {
            rf = new RandomAccessFile(pcmFile, "r");
            for (int b = 0; b < PEAK_BINS; b++) {
                long start = (long) b * stride;
                long end = Math.min(frames, start + stride);
                int step = (int) Math.max(1L, (end - start) / 64L);
                float mx = 0f;
                for (long f = start; f < end; f += step) {
                    rf.seek((f * ch) * 2L);
                    int got = 0;
                    while (got < frameBytes) {
                        int n = rf.read(buf, got, frameBytes - got);
                        if (n <= 0) break;
                        got += n;
                    }
                    if (got < frameBytes) {
                        break;
                    }
                    for (int c = 0; c < ch; c++) {
                        short s = (short) ((buf[c * 2] & 0xFF) | ((buf[c * 2 + 1] & 0xFF) << 8));
                        float v = Math.abs(s) / 32768f;
                        if (v > mx) mx = v;
                    }
                }
                peaksArr[b] = Math.min(1f, mx * 1.3f);
            }
        } catch (Throwable ignored) {
        } finally {
            try {
                if (rf != null) rf.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 音色包络按"预估时长→真实时长"拉伸一次，和重算后的振幅包络对齐 */
    private void rescaleBands(long est, long actual) {
        if (est <= 0 || actual <= 0) {
            return;
        }
        float ratio = (float) est / (float) actual;
        if (Math.abs(ratio - 1f) < 0.02f) {
            return;
        }
        float[] tmp = new float[PEAK_BINS];
        for (int pass = 0; pass < 3; pass++) {
            float[] dst = pass == 0 ? peaksLow : (pass == 1 ? peaksMid : peaksHigh);
            System.arraycopy(dst, 0, tmp, 0, PEAK_BINS);
            for (int b = 0; b < PEAK_BINS; b++) {
                float t = b * ratio;
                if (t < 0f) t = 0f;
                if (t > PEAK_BINS - 1.001f) t = PEAK_BINS - 1.001f;
                int i0 = (int) t;
                float f = t - i0;
                dst[b] = tmp[i0] * (1f - f) + tmp[i0 + 1] * f;
            }
        }
    }

    private void fail(String msg) {
        prepared = false;
        running = false;
        if (listener != null) {
            listener.onError(msg);
        }
    }

    /** 优先用低延迟模式建 AudioTrack，失败再退到普通模式 */
    private AudioTrack buildTrack(int sr, int chanCfg, int bufBytes) {
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        AudioFormat fmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sr)
                .setChannelMask(chanCfg)
                .build();

        try {
            AudioTrack.Builder b = new AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM);
            if (Build.VERSION.SDK_INT >= 26) {
                b.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
            }
            return b.build();
        } catch (Throwable ignored) {
        }

        try {
            return new AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 读欠载计数（API 24 起才有），读不到就当 0 */
    private static int underrunOf(AudioTrack t) {
        if (t == null || Build.VERSION.SDK_INT < 24) {
            return 0;
        }
        try {
            return t.getUnderrunCount();
        } catch (Throwable th) {
            return 0;
        }
    }

    /** 从临时 PCM 文件按帧号取一个样本：窗口一次读 8192 帧，正常播放时几乎都是命中缓存 */
    private void fillWindow(long frame) {
        RandomAccessFile raf = readRaf;
        if (raf == null) {
            return;
        }
        long start = frame & ~(long) (IO_WIN_FRAMES - 1);
        long avail = framesReady;
        if (start > avail - 1) {
            start = Math.max(0, avail - IO_WIN_FRAMES);
        }
        int frames = (int) Math.min(IO_WIN_FRAMES, Math.max(0, avail - start));
        if (frames <= 0) {
            readWinStart = start;
            readWinFrames = 0;
            return;
        }
        int bytesPerFrame = readBytesPerFrame;
        int need = frames * bytesPerFrame;
        if (readBuf == null || readBuf.length < need) {
            readBuf = new byte[Math.max(need, IO_WIN_FRAMES * 4)];
        }
        int got = 0;
        try {
            raf.seek(start * bytesPerFrame);
            while (got < need) {
                int n = raf.read(readBuf, got, need - got);
                if (n <= 0) {
                    break;
                }
                got += n;
            }
        } catch (Throwable t) {
            got = got - (got % bytesPerFrame);
        }
        int fr = got / bytesPerFrame;
        int ch = readChWin;
        if (readWin == null || readWin.length < fr * ch) {
            readWin = new short[fr * ch];
        }
        if (fr > 0) {
            ByteBuffer bb = ByteBuffer.wrap(readBuf, 0, fr * bytesPerFrame)
                    .order(ByteOrder.LITTLE_ENDIAN);
            bb.asShortBuffer().get(readWin, 0, fr * ch);
        }
        readWinStart = start;
        readWinFrames = fr;
    }

    private short pcmSample(int frame, int c) {
        long off = frame - readWinStart;
        if (off < 0 || off >= readWinFrames) {
            fillWindow(frame);
            off = frame - readWinStart;
            if (off < 0 || off >= readWinFrames) {
                return 0;
            }
        }
        int idx = (int) off * readChWin + c;
        if (idx < 0 || idx >= readWinFrames * readChWin) {
            return 0;
        }
        return readWin[idx];
    }

    /** 播放线程：不断输出 PCM，播放速度由 targetRate 决定 */
    private class PlaybackRunnable implements Runnable {
        @Override
        public void run() {
            // 音频写线程必须拿到实时优先级，否则会被 UI/GC 抢占，就只能靠加大缓冲兜底
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
            } catch (Throwable ignored) {
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
                } catch (Throwable ignored2) {
                }
            }

            int srcCh = channels;
            // 5.1 等多声道音频直接取前两声道输出，避免通道错乱
            int ch = srcCh == 1 ? 1 : 2;
            int sr = sampleRate;
            int chunk = OUT_CHUNK_FRAMES;
            short[] out = new short[chunk * ch];
            float[] chunkMono = new float[chunk];
            float[] fftWin = new float[FFT_SIZE];
            float[] re = new float[FFT_SIZE];
            float[] im = new float[FFT_SIZE];

            int chanCfg = ch == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;

            int chunkBytes = chunk * ch * 2;
            int minBuf = AudioTrack.getMinBufferSize(sr, chanCfg, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) {
                minBuf = chunkBytes * 4;
            }
            // 缓冲尽量贴住设备下限：3 个 chunk（256 帧）约 17ms，再低会欠载爆音
            int bufChunks = Math.max(3, (minBuf + chunkBytes - 1) / chunkBytes);
            int bufBytes = bufChunks * chunkBytes;
            bufferLatencyMs = (int) Math.round(bufBytes * 1000.0 / (sr * ch * 2));

            track = buildTrack(sr, chanCfg, bufBytes);
            if (track == null) {
                fail("音频输出初始化失败");
                return;
            }
            try {
                track.setVolume(volume);
            } catch (Throwable ignored) {
            }

            // 先把缓冲垫满再开播：空缓冲起播必然欠载一次，第一下就是"啪"的一声
            short[] silence = new short[out.length];
            for (int i = 0; i < bufChunks - 1; i++) {
                try {
                    if (track.write(silence, 0, silence.length) <= 0) {
                        break;
                    }
                } catch (Throwable t) {
                    break;
                }
            }

            try {
                track.play();
            } catch (Throwable t) {
                fail("音频输出启动失败：" + t.getMessage());
                return;
            }

            long total = framesTotal;
            double pos = positionFrames;
            double rampFrom = 0.0;
            int chunkCounter = 0;
            int lastUnderrun = 0;
            int underrunSeen = 0;
            int bufChunksCur = bufChunks;
            int zeroWrites = 0;

            while (running) {
                // 总帧数在解码过程中会从"估算值"改成"真实值"，每块都重新取一次
                total = framesTotal;
                // 每块开头接管一次外部跳转（波形条拖动 / 回到开头）
                double jump = pendingSeek;
                if (jump >= 0.0) {
                    pendingSeek = -1.0;
                    pos = jump;
                    positionFrames = pos;
                    rampFrom = audioRate;
                }

                double r = targetRate;
                if (r > MAX_RATE) r = MAX_RATE;
                if (r < -MAX_RATE) r = -MAX_RATE;
                if (Math.abs(r) < DEAD_ZONE) r = 0.0;

                double smoothed = audioRate + (r - audioRate) * 0.85;
                if (Math.abs(smoothed) < 0.004 && r == 0.0) {
                    smoothed = 0.0;
                }
                audioRate = smoothed;

                // 块内把倍速从上一块的值线性过渡到本块的值。倍速在块边界阶跃，听起来就是"沙沙"的破音。
                double r0 = rampFrom;
                double rStep = (smoothed - r0) / chunk;
                double rr = r0;

                // 已经解码出来的帧数；解码没完之前只能播到这，播到了就出静音等一会儿
                long avail = framesReady;
                if (avail > total) avail = total;
                if (avail < 3) {
                    java.util.Arrays.fill(out, (short) 0);
                    positionFrames = pos;
                    rampFrom = smoothed;
                    avail = 0;
                }

                if (smoothed == 0.0 && Math.abs(r0) < 1e-6) {
                    java.util.Arrays.fill(out, (short) 0);
                    positionFrames = pos;
                } else if (!decodeDone && pos > avail - 2) {
                    // 还没解到这里：先出静音，等解码线程追上（不做跳回，避免听到莫名的回弹）
                    java.util.Arrays.fill(out, (short) 0);
                    positionFrames = pos;
                } else {
                    try {
                        for (int i = 0; i < chunk; i++) {
                            if (pos >= avail - 1) pos -= (avail - 1);
                            if (pos < 0) pos += (avail - 1);
                            if (pos >= avail - 1) pos = avail - 2;
                            if (pos < 0) pos = 0;

                            int base = (int) pos;
                            int nxt = base + 1;
                            if (nxt >= avail) nxt = base;
                            float frac = (float) (pos - base);
                            int o = i * ch;
                            for (int c = 0; c < ch; c++) {
                                short s0 = pcmSample(base, c);
                                short s1 = pcmSample(nxt, c);
                                out[o + c] = (short) (s0 + (s1 - s0) * frac);
                            }
                            pos += rr;
                            rr += rStep;
                        }
                    } catch (Throwable t) {
                        // 采样循环里任何意外都不许把播放线程带走：输出静音、位置夹回合法范围，下一块继续
                        java.util.Arrays.fill(out, (short) 0);
                        if (Double.isNaN(pos) || pos < 0) pos = 0;
                        if (pos > avail - 2) pos = avail - 2;
                    }
                    positionFrames = pos;
                }
                rampFrom = smoothed;

                // 分段写满整个 chunk：写了一半就丢尾巴会造成很明显的"破音"。
                // 写入出错（AudioTrack 变死、返回负值、连续返回 0）时不再退出线程，改为下一块重建输出。
                int off = 0;
                boolean trackBad = false;
                if (track == null) {
                    trackBad = true;
                } else {
                    try {
                        while (off < out.length && running) {
                            int w = track.write(out, off, out.length - off);
                            if (w < 0) {
                                trackBad = true;
                                break;
                            }
                            if (w == 0) {
                                zeroWrites++;
                                if (zeroWrites > 8) {
                                    trackBad = true;
                                    break;
                                }
                                continue;
                            }
                            zeroWrites = 0;
                            off += w;
                        }
                    } catch (Throwable t) {
                        trackBad = true;
                    }
                }
                if (trackBad && running) {
                    writeErrCount++;
                    // 重建 AudioTrack：位置、倍速都保留，只是换一条新的输出轨
                    AudioTrack fresh = buildTrack(sr, chanCfg, bufChunksCur * chunkBytes);
                    if (fresh == null) {
                        try {
                            Thread.sleep(20);
                        } catch (InterruptedException ignored) {
                        }
                    } else {
                        AudioTrack old = track;
                        track = fresh;
                        try {
                            fresh.setVolume(volume);
                        } catch (Throwable ignored) {
                        }
                        for (int i = 0; i < bufChunksCur - 1; i++) {
                            try {
                                if (fresh.write(silence, 0, silence.length) <= 0) {
                                    break;
                                }
                            } catch (Throwable t) {
                                break;
                            }
                        }
                        try {
                            fresh.play();
                            rebuildCount++;
                            if (old != null) {
                                try {
                                    old.stop();
                                    old.release();
                                } catch (Throwable ignored) {
                                }
                            }
                        } catch (Throwable t) {
                            // 新的也没能开播：留着它下次再试，别把线程带走
                        }
                    }
                    zeroWrites = 0;
                }

                chunkCounter++;

                // 滚动 1024 点窗口（每块都推，成本极低），FFT 本身交给独立线程
                System.arraycopy(fftWin, chunk, fftWin, 0, FFT_SIZE - chunk);
                for (int i = 0; i < chunk; i++) {
                    chunkMono[i] = out[i * ch] / 32768.0f;
                }
                System.arraycopy(chunkMono, 0, fftWin, FFT_SIZE - chunk, chunk);

                // 频谱窗口低频交给独立线程算，音频线程不再自己跑 FFT
                if ((chunkCounter & 3) == 0) {
                    float[] slot = fftFree.poll();
                    if (slot != null) {
                        System.arraycopy(fftWin, 0, slot, 0, FFT_SIZE);
                        if (!fftWork.offer(slot)) {
                            fftFree.offer(slot);
                        }
                    }
                }

                // 每约 0.37s 查一次欠载：小缓冲真的撑不住时自动加深，用一点延迟换干净的声音
                if ((chunkCounter & 63) == 0) {
                    int uc = underrunOf(track);
                    if (uc > lastUnderrun) {
                        underrunSeen += uc - lastUnderrun;
                    }
                    lastUnderrun = uc;

                    if (underrunSeen >= 3 && bufChunksCur < 12) {
                        underrunSeen = 0;
                        int nb = Math.min(12, bufChunksCur + 3);
                        AudioTrack nt = buildTrack(sr, chanCfg, nb * chunkBytes);
                        if (nt != null) {
                            try {
                                nt.setVolume(volume);
                            } catch (Throwable ignored) {
                            }
                            for (int i = 0; i < nb - 1; i++) {
                                try {
                                    if (nt.write(silence, 0, silence.length) <= 0) {
                                        break;
                                    }
                                } catch (Throwable t) {
                                    break;
                                }
                            }
                            boolean started = false;
                            try {
                                nt.play();
                                started = true;
                            } catch (Throwable ignored) {
                                started = false;
                            }
                            if (started) {
                                AudioTrack old = track;
                                track = nt;
                                bufChunksCur = nb;
                                bufferLatencyMs = (int) Math.round(
                                        nb * chunkBytes * 1000.0 / (sr * ch * 2));
                                lastUnderrun = 0;
                                zeroWrites = 0;
                                if (old != null) {
                                    try {
                                        old.stop();
                                        old.release();
                                    } catch (Throwable ignored) {
                                    }
                                }
                            } else {
                                // 新轨没起来：释放掉，保留旧轨继续播，不许把播放线程带走
                                try {
                                    nt.release();
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                    }
                }
            }

            try {
                if (track != null) {
                    track.stop();
                    track.release();
                }
            } catch (Throwable ignored) {
            }
            track = null;
        }
    }

    /**
     * 1024 点 FFT -> 24 个对数频段能量。
     * 各段能量先按 dB 映射，再做一次"自动增益"归一化：安静的歌也能拉开从 0 到 1 的差异，
     * 否则真机上频谱条几乎永远是满格（看着就像"不动"）。
     */
    private void computeBands(float[] mono, float[] re, float[] im,
                              int sampleRate, float[] bands) {
        int n = mono.length;
        for (int i = 0; i < n; i++) {
            double w = 0.5 - 0.5 * Math.cos(2.0 * Math.PI * i / (n - 1));
            re[i] = (float) (mono[i] * w);
            im[i] = 0f;
        }
        fft(re, im);
        int half = n / 2;

        double fLow = 60.0;
        double fHigh = Math.min(12000.0, Math.max(fLow + 100.0, sampleRate / 2.0 - 200.0));

        int bn = bands.length;
        if (bandScratch.length != bn) {
            bandScratch = new float[bn];
        }
        float maxV = 0f;
        for (int b = 0; b < bn; b++) {
            double f0 = fLow * Math.pow(fHigh / fLow, (double) b / bn);
            double f1 = fLow * Math.pow(fHigh / fLow, (double) (b + 1) / bn);
            int i0 = (int) (f0 * n / sampleRate);
            int i1 = (int) (f1 * n / sampleRate);
            if (i1 <= i0) i1 = i0 + 1;
            if (i0 < 1) i0 = 1;
            if (i1 > half) i1 = half;

            float peak = 0f;
            for (int i = i0; i < i1; i++) {
                float mag = (float) Math.sqrt(re[i] * re[i] + im[i] * im[i]) / n;
                if (mag > peak) peak = mag;
            }
            // 满幅正弦的峰约 0.5（-6dB），噪音底约 -60dB：映射到 0..1
            float db = (float) (20.0 * Math.log10(peak + 1e-9));
            float v = (db + 52f) / 46f;
            if (v < 0f) v = 0f;
            if (v > 1f) v = 1f;
            bandScratch[b] = v;
            if (v > maxV) maxV = v;
        }

        // 归一化基准：缓慢跟随最近听到的最大值，避免个别歌永远顶满或永远贴底
        bandNorm = Math.max(bandNorm * 0.88f, maxV);
        if (bandNorm < 0.12f) bandNorm = 0.12f;

        for (int b = 0; b < bn; b++) {
            float v = bandScratch[b] / bandNorm;
            if (v > 1f) v = 1f;
            float old = bands[b];
            bands[b] = v > old ? v : old * 0.82f;
        }
    }

    private static void fft(float[] re, float[] im) {
        int n = re.length;
        int j = 0;
        for (int i = 0; i < n - 1; i++) {
            int bit = n >> 1;
            while ((j & bit) != 0) {
                j ^= bit;
                bit >>= 1;
            }
            j ^= bit;
            if (i < j) {
                float tr = re[i];
                re[i] = re[j];
                re[j] = tr;
                float ti = im[i];
                im[i] = im[j];
                im[j] = ti;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = -2.0 * Math.PI / len;
            float wlRe = (float) Math.cos(ang);
            float wlIm = (float) Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                float wRe = 1f;
                float wIm = 0f;
                int halfLen = len >> 1;
                for (int k = 0; k < halfLen; k++) {
                    int a = i + k;
                    int b = a + halfLen;
                    float vRe = re[b] * wRe - im[b] * wIm;
                    float vIm = re[b] * wIm + im[b] * wRe;
                    re[b] = re[a] - vRe;
                    im[b] = im[a] - vIm;
                    re[a] = re[a] + vRe;
                    im[a] = im[a] + vIm;
                    float tRe = wRe * wlRe - wIm * wlIm;
                    float tIm = wRe * wlIm + wIm * wlRe;
                    wRe = tRe;
                    wIm = tIm;
                }
            }
        }
    }

    public void release() {
        running = false;

        spectrumRunning = false;
        Thread st = spectrumThread;
        spectrumThread = null;
        if (st != null) {
            st.interrupt();
        }

        Thread pt = playThread;
        playThread = null;
        if (pt != null) {
            try {
                pt.join(600);
            } catch (Throwable ignored) {
            }
        }
        Thread dt = decodeThread;
        decodeThread = null;
        if (dt != null) {
            try {
                dt.join(600);
            } catch (Throwable ignored) {
            }
        }

        try {
            if (track != null) {
                track.stop();
                track.release();
            }
        } catch (Throwable ignored) {
        }
        track = null;

        try {
            if (readRaf != null) readRaf.close();
        } catch (Throwable ignored) {
        }
        readRaf = null;
        readWin = null;
        readBuf = null;
        readWinStart = -1;
        readWinFrames = 0;
        framesReady = 0;
        decodeDone = false;
        for (int i = 0; i < PEAK_BINS; i++) {
            peaksArr[i] = 0f;
            peaksLow[i] = 0f;
            peaksMid[i] = 0f;
            peaksHigh[i] = 0f;
        }
        lpLow = 0f;
        lpMid = 0f;
        peaks = null;

        if (pcmFile != null && pcmFile.exists()) {
            pcmFile.delete();
        }
        pcmFile = null;

        prepared = false;
        positionFrames = 0;
        pendingSeek = -1.0;
        framesTotal = 0;
        targetRate = 0;
        audioRate = 0;
        for (int i = 0; i < bands.length; i++) bands[i] = 0f;
        bandNorm = 0.12f;
    }

    /** 把解码出来的数据写入临时 PCM 文件，并处理 float->16bit 的转换 */
    private static class PcmWriter {
        private final FileOutputStream fos;
        private boolean floatMode = false;
        private byte[] pending = new byte[0];
        int bytesWritten = 0;

        PcmWriter(FileOutputStream fos) {
            this.fos = fos;
        }

        void setFloatMode(boolean fm) {
            floatMode = fm;
        }

        void write(byte[] data, int off, int len) throws IOException {
            if (!floatMode) {
                fos.write(data, off, len);
                bytesWritten += len;
                return;
            }
            int pl = pending.length;
            byte[] buf = new byte[pl + len];
            if (pl > 0) System.arraycopy(pending, 0, buf, 0, pl);
            System.arraycopy(data, off, buf, pl, len);

            int groups = buf.length / 4;
            ByteBuffer bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
            byte[] outBytes = new byte[groups * 2];
            ByteBuffer ob = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < groups; i++) {
                float v = bb.getFloat(i * 4);
                int s;
                if (v > 1.0f) s = 32767;
                else if (v < -1.0f) s = -32768;
                else s = (int) (v * 32767.0f);
                ob.putShort(i * 2, (short) s);
            }
            if (groups > 0) {
                fos.write(outBytes, 0, outBytes.length);
                bytesWritten += outBytes.length;
            }
            int rem = buf.length - groups * 4;
            byte[] next = new byte[rem];
            if (rem > 0) System.arraycopy(buf, groups * 4, next, 0, rem);
            pending = next;
        }

        void finish() throws IOException {
            fos.flush();
            pending = new byte[0];
        }
    }
}
