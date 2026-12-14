package com.taker.gyrovinyl;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.hardware.Camera;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.LuminanceSource;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.HashMap;

/**
 * 内置扫码页：Camera1 预览 + zxing 解码二维码。
 * 扫到 airvinyl://connect?.. 或裸 IP(:port) 后，把文本回传给 MainActivity 回填地址栏。
 */
public class ScanActivity extends Activity implements SurfaceHolder.Callback {

    public static final String EXTRA_TEXT = "scan_text";
    private static final int REQ_PERMISSION = 2001;

    private Camera camera;
    private SurfaceView preview;
    private FrameLayout root;
    private SurfaceHolder holder;
    private HandlerThread decodeThread;
    private Handler decodeHandler;
    private final MultiFormatReader reader = new MultiFormatReader();
    private boolean decoding = false;
    private boolean surfaceReady = false;
    private boolean finished = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Map<DecodeHintType, Object> hints = new HashMap<>();
        hints.put(DecodeHintType.POSSIBLE_FORMATS,
                Collections.singletonList(BarcodeFormat.QR_CODE));
        hints.put(DecodeHintType.CHARACTER_SET, "UTF-8");
        reader.setHints(hints);

        root = new FrameLayout(this);
        preview = new SurfaceView(this);
        holder = preview.getHolder();
        holder.addCallback(this);
        root.addView(preview, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        TextView tip = new TextView(this);
        tip.setText("对准电脑上的配对二维码");
        tip.setTextColor(0xFFFFFFFF);
        tip.setTextSize(16f);
        tip.setGravity(Gravity.CENTER);
        tip.setShadowLayer(8f, 0, 0, 0xFF000000);
        FrameLayout.LayoutParams tipLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        tipLp.gravity = Gravity.CENTER_HORIZONTAL | Gravity.TOP;
        tipLp.topMargin = dp(48);
        root.addView(tip, tipLp);

        Button close = new Button(this);
        close.setText("取消");
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setResult(RESULT_CANCELED);
                finish();
            }
        });
        FrameLayout.LayoutParams closeLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        closeLp.gravity = Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM;
        closeLp.bottomMargin = dp(40);
        root.addView(close, closeLp);

        setContentView(root);

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_PERMISSION);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMISSION) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startPreviewIfReady();
            } else {
                finish();
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        decodeThread = new HandlerThread("scan-decode", Process.THREAD_PRIORITY_BACKGROUND);
        decodeThread.start();
        decodeHandler = new Handler(decodeThread.getLooper());
    }

    @Override
    protected void onPause() {
        releaseCamera();
        if (decodeThread != null) {
            decodeThread.quitSafely();
            decodeThread = null;
            decodeHandler = null;
        }
        super.onPause();
    }

    // ---------------- SurfaceHolder.Callback ----------------

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        startPreviewIfReady();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        releaseCamera();
    }

    private void startPreviewIfReady() {
        if (!surfaceReady || camera != null || finished) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        try {
            camera = Camera.open(0);
            Camera.Parameters params = camera.getParameters();
            List<Camera.Size> sizes = params.getSupportedPreviewSizes();
            if (sizes != null && !sizes.isEmpty()) {
                Camera.Size best = sizes.get(0);
                for (Camera.Size s : sizes) {
                    if (s.width >= 480 && s.width <= 960) { best = s; break; }
                }
                params.setPreviewSize(best.width, best.height);
            }
            camera.setParameters(params);
            camera.setDisplayOrientation(90);
            camera.setPreviewDisplay(holder);
            camera.setPreviewCallbackWithBuffer(new Camera.PreviewCallback() {
                @Override
                public void onPreviewFrame(byte[] data, Camera cam) {
                    if (decoding || finished || data == null) return;
                    Camera.Size sz = cam.getParameters().getPreviewSize();
                    final byte[] frame = data.clone();
                    final int fw = sz.width;
                    final int fh = sz.height;
                    decoding = true;
                    decodeHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            decodeFrame(frame, fw, fh);
                        }
                    });
                }
            });
            Camera.Size sz = camera.getParameters().getPreviewSize();
            byte[] buf = new byte[sz.width * sz.height * 3 / 2];
            camera.addCallbackBuffer(buf);
            camera.startPreview();
        } catch (Throwable t) {
            releaseCamera();
        }
    }

    private void decodeFrame(byte[] data, int w, int h) {
        Result result = null;
        try {
            PlanarYUVLuminanceSource src = new PlanarYUVLuminanceSource(
                    data, w, h, 0, 0, w, h, false);
            result = decode(src);
            if (result == null) {
                // 竖屏持机：帧相对码旋转了 90°，逆时针转回来再试
                result = decode(src.rotateCounterClockwise());
            }
        } catch (Throwable ignored) {
        }
        if (result != null && result.getText() != null && result.getText().length() > 0) {
            final String text = result.getText();
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    deliver(text);
                }
            });
            return;
        }
        decoding = false;
        if (camera != null) {
            Camera.Size sz = camera.getParameters().getPreviewSize();
            camera.addCallbackBuffer(new byte[sz.width * sz.height * 3 / 2]);
        }
    }

    private Result decode(LuminanceSource src) {
        try {
            BinaryBitmap bitmap = new BinaryBitmap(new HybridBinarizer(src));
            return reader.decodeWithState(bitmap);
        } catch (Throwable t) {
            return null;
        } finally {
            reader.reset();
        }
    }

    private void deliver(String text) {
        if (finished) return;
        finished = true;
        android.content.Intent data = new android.content.Intent();
        data.putExtra(EXTRA_TEXT, text);
        setResult(RESULT_OK, data);
        finish();
    }

    private void releaseCamera() {
        if (camera != null) {
            try {
                camera.setPreviewCallbackWithBuffer(null);
                camera.stopPreview();
                camera.release();
            } catch (Throwable ignored) {
            }
            camera = null;
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
}
