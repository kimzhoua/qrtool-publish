package com.example.qrtool;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.hardware.Camera;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.LuminanceSource;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.ResultPoint;
import com.google.zxing.common.GlobalHistogramBinarizer;
import com.google.zxing.common.HybridBinarizer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 相机扫码页：Camera1 预览 + 逐帧解码。
 *
 * 设备铭牌上那种很细的密集一维码，整幅帧基本认不出来（实测），必须切成横条、
 * 有的还要放大才认得出，所以这里做两级扫描：
 *   · 快扫：整幅帧（二维码多码 + 一维码整幅一遍），反应快；
 *   · 加强扫：把画面切 12 条横带，1 倍与 2 倍（双线性放大）各扫一遍，认不出时零星触发。
 * 一帧里认出多个码时冻结画面、把每个码框出来，点哪个就取哪个。
 */
public class ScanActivity extends Activity
        implements SurfaceHolder.Callback, Camera.PreviewCallback {

    private static final int MODE_QR = 0;
    private static final int MODE_1D = 1;
    private static final int MODE_BOTH = 2;

    private SurfaceView previewView;
    private Camera camera;
    private TextView hintView;
    private TextView torchBtn;
    private FrameLayout pickLayer;

    private volatile boolean decoding = false;
    private volatile boolean finished = false;
    private volatile boolean hasFrame = false;
    private int scanMode = MODE_BOTH;
    private String mode = "both";

    private int previewWidth = 0;
    private int previewHeight = 0;
    private long nextFastAt = 0;
    private long nextHeavyAt = 0;

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            setupUi();
        } catch (Throwable t) {
            android.widget.Toast.makeText(this, "扫码页初始化失败：" + t, android.widget.Toast.LENGTH_LONG).show();
            finish();
        }
    }

    private void setupUi() {
        FrameLayout container = new FrameLayout(this);
        container.setBackgroundColor(Color.BLACK);

        previewView = new SurfaceView(this);
        container.addView(previewView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        previewView.getHolder().addCallback(this);
        previewView.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                // 点画面就在该点对焦：密集码很吃对焦
                if (e.getAction() == MotionEvent.ACTION_UP) focusAtTouch(e.getX(), e.getY());
                return true;
            }
        });

        mode = getIntent().getStringExtra("mode");
        if (mode == null || mode.length() == 0) mode = "both";
        if ("barcode".equals(mode)) scanMode = MODE_1D;
        else if ("qr".equals(mode)) scanMode = MODE_QR;
        else scanMode = MODE_BOTH;

        hintView = new TextView(this);
        hintView.setText(defaultHint());
        hintView.setTextColor(Color.WHITE);
        hintView.setTextSize(14);
        hintView.setGravity(Gravity.CENTER);
        hintView.setBackgroundColor(0x66000000);
        hintView.setPadding(dp(16), dp(10), dp(16), dp(10));
        FrameLayout.LayoutParams hp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        hp.topMargin = dp(28);
        container.addView(hintView, hp);

        android.widget.LinearLayout bar = new android.widget.LinearLayout(this);
        bar.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bp.gravity = Gravity.BOTTOM;
        bp.bottomMargin = dp(30);
        bp.leftMargin = dp(14);
        bp.rightMargin = dp(14);

        TextView close = pill("关闭", 0x88000000);
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        bar.addView(close, weightLp(1f));

        TextView shoot = pill("拍照识别", 0xCC000000);
        shoot.setContentDescription("用系统相机拍一张再识别，太细的条码用它更稳");
        shoot.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                releaseCamera();
                takePhotoFallback();
            }
        });
        android.widget.LinearLayout.LayoutParams slp = weightLp(1.5f);
        slp.leftMargin = dp(8);
        slp.rightMargin = dp(8);
        bar.addView(shoot, slp);

        torchBtn = pill("手电筒", 0x88000000);
        torchBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleTorch();
            }
        });
        bar.addView(torchBtn, weightLp(1f));

        container.addView(bar, bp);

        pickLayer = new FrameLayout(this);
        pickLayer.setVisibility(View.GONE);
        container.addView(pickLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(container);

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 10);
        }
    }

    private String defaultHint() {
        if (scanMode == MODE_1D) return "条形码横着放进取景框，认不出就靠近一点";
        if (scanMode == MODE_QR) return "把二维码放进取景框，自动识别";
        return "二维码或条形码放进取景框即可";
    }

    private TextView pill(String text, int bg) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Color.WHITE);
        t.setTextSize(13);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(10), dp(11), dp(10), dp(11));
        t.setBackgroundColor(bg);
        return t;
    }

    private android.widget.LinearLayout.LayoutParams weightLp(float w) {
        return new android.widget.LinearLayout.LayoutParams(0, dp(44), w);
    }

    private void focusAtTouch(float vx, float vy) {
        if (camera == null) return;
        try {
            Camera.Parameters p = camera.getParameters();
            if (p.getMaxNumFocusAreas() <= 0) {
                camera.autoFocus(null);
                return;
            }
            int viewW = previewView.getWidth();
            int viewH = previewView.getHeight();
            if (viewW <= 0 || viewH <= 0) return;
            int cx = (int) ((vx / viewW) * 2000 - 1000);
            int cy = (int) ((vy / viewH) * 2000 - 1000);
            cx = Math.max(-1000, Math.min(1000, cx));
            cy = Math.max(-1000, Math.min(1000, cy));
            android.graphics.Rect area = new android.graphics.Rect(cx - 220, cy - 220, cx + 220, cy + 220);
            List<Camera.Area> areas = new ArrayList<>();
            areas.add(new Camera.Area(area, 1000));
            p.setFocusAreas(areas);
            p.setMeteringAreas(areas);
            camera.setParameters(p);
            camera.autoFocus(null);
        } catch (Throwable ignored) {
        }
    }

    private boolean torchOn = false;

    private void toggleTorch() {
        if (camera == null) return;
        try {
            Camera.Parameters p = camera.getParameters();
            if (p.getFlashMode() == null) {
                toastUi("这台设备的相机没有闪光灯控制");
                return;
            }
            torchOn = !torchOn;
            p.setFlashMode(torchOn ? Camera.Parameters.FLASH_MODE_TORCH
                    : Camera.Parameters.FLASH_MODE_OFF);
            camera.setParameters(p);
            torchBtn.setText(torchOn ? "关手电" : "手电筒");
        } catch (Throwable t) {
            toastUi("切换手电筒失败：" + t.getMessage());
        }
    }

    private void toastUi(final String msg) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                android.widget.Toast.makeText(ScanActivity.this, msg, android.widget.Toast.LENGTH_SHORT).show();
            }
        });
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 10) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                holderRef = previewView.getHolder();
                openCamera();
            } else {
                hintView.setText("没有相机权限，无法扫码。请到系统设置里允许相机权限");
            }
        }
    }

    private SurfaceHolder holderRef;

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        holderRef = holder;
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            openCamera();
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        holderRef = holder;
        // 某些机型切回前台时 surface 尺寸变化，需要重新绑定并恢复预览
        if (camera != null) {
            try {
                camera.stopPreview();
            } catch (Throwable ignored) {
            }
            try {
                camera.setPreviewDisplay(holder);
                camera.setPreviewCallback(this);
                camera.startPreview();
            } catch (Throwable t) {
                releaseCamera();
                showCameraProblem();
            }
        }
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        releaseCamera();
    }

    /** 保持相机画面比例：等比放大到铺满屏幕并居中裁切，避免上下拉伸 */
    private void applyPreviewLayout() {
        if (previewWidth <= 0 || previewHeight <= 0 || previewView == null) return;
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        // 预览已旋转 90°，所以屏幕上的宽对应 previewHeight，高对应 previewWidth
        double dispW = previewHeight;
        double dispH = previewWidth;
        double scale = Math.max(screenW / dispW, screenH / dispH);
        int vw = (int) (dispW * scale);
        int vh = (int) (dispH * scale);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(vw, vh);
        lp.gravity = Gravity.CENTER;
        previewView.setLayoutParams(lp);
    }

    private boolean surfaceReady() {
        return holderRef != null && holderRef.getSurface() != null
                && holderRef.getSurface().isValid();
    }

    private void openCamera() {
        if (camera != null) return;
        if (!surfaceReady()) {
            // Surface 还没准备好，等 surfaceCreated 回调再来
            return;
        }
        try {
            camera = Camera.open();
        } catch (Throwable t) {
            camera = null;
        }
        if (camera == null) {
            showCameraProblem();
            return;
        }
        try {
            Camera.Parameters p = camera.getParameters();
            // 分辨率越高，密集一维码的条纹像素越多：优先 1920 宽，太大帧率掉
            List<Camera.Size> sizes = p.getSupportedPreviewSizes();
            Camera.Size best = null;
            int bestScore = Integer.MAX_VALUE;
            for (Camera.Size s : sizes) {
                if (s.width < 640 || s.height < 480) continue;
                int score = Math.abs(s.width - 1920) + Math.abs(s.height - 1080);
                if (s.width > 1920) score += (s.width - 1920) / 2;
                if (score < bestScore) {
                    bestScore = score;
                    best = s;
                }
            }
            if (best == null && sizes.size() > 0) best = sizes.get(sizes.size() / 2);
            if (best != null) {
                p.setPreviewSize(best.width, best.height);
                previewWidth = best.width;
                previewHeight = best.height;
            }

            List<String> focusModes = p.getSupportedFocusModes();
            if (focusModes != null) {
                if (focusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                    p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
                } else if (focusModes.contains(Camera.Parameters.FOCUS_MODE_AUTO)) {
                    p.setFocusMode(Camera.Parameters.FOCUS_MODE_AUTO);
                }
            }
            camera.setParameters(p);
            camera.setDisplayOrientation(90);
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    applyPreviewLayout();
                }
            });
            camera.setPreviewDisplay(holderRef);
            camera.setPreviewCallback(this);
            camera.startPreview();
            startAutoFocusLoop();
            if (!hasFrame) {
                // 某些机型首帧不来，重设一次回调促发
                camera.setPreviewCallback(this);
            }
        } catch (Throwable t) {
            releaseCamera();
            showCameraProblem();
        }
    }

    /** 相机不可用时，允许改用系统相机拍一张再识别 */
    private void showCameraProblem() {
        if (isFinishing()) return;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                new android.app.AlertDialog.Builder(ScanActivity.this)
                        .setTitle("无法启动相机预览")
                        .setMessage("这台设备没能打开实时取景（可能是相机权限未授予、相机被其他应用占用，或系统限制）。\n可以改用「拍照识别」：调用系统相机拍一张，再自动识别其中的码。")
                        .setPositiveButton("拍照识别", new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d, int w) {
                                takePhotoFallback();
                            }
                        })
                        .setNegativeButton("关闭", new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d, int w) {
                                finish();
                            }
                        })
                        .show();
            }
        });
    }

    private android.net.Uri pendingPhotoUri;

    private void takePhotoFallback() {
        try {
            android.content.ContentValues values = new android.content.ContentValues();
            values.put(android.provider.MediaStore.Images.Media.DISPLAY_NAME,
                    "scan_" + System.currentTimeMillis() + ".jpg");
            values.put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            if (Build.VERSION.SDK_INT >= 29) {
                values.put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/条码扫描");
            }
            pendingPhotoUri = getContentResolver().insert(
                    android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (pendingPhotoUri == null) {
                hintView.setText("无法创建照片文件");
                return;
            }
            android.content.Intent intent = new android.content.Intent(
                    android.provider.MediaStore.ACTION_IMAGE_CAPTURE);
            intent.putExtra(android.provider.MediaStore.EXTRA_OUTPUT, pendingPhotoUri);
            startActivityForResult(intent, 200);
        } catch (Throwable t) {
            hintView.setText("调用系统相机失败：" + t.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, android.content.Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != 200) return;
        if (resultCode != RESULT_OK || pendingPhotoUri == null) {
            finish();
            return;
        }
        final Bitmap bmp;
        try {
            bmp = android.provider.MediaStore.Images.Media
                    .getBitmap(getContentResolver(), pendingPhotoUri);
        } catch (Throwable t) {
            android.widget.Toast.makeText(this, "读取照片失败：" + t.getMessage(), android.widget.Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        if (bmp == null) {
            android.widget.Toast.makeText(this, "照片读不出来", android.widget.Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        final String imgPath = QrUtils.saveBitmap(bmp, new java.io.File(getFilesDir(), "scanimg"));
        hintView.setText("正在识别照片…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                // 照片按最长边 2000 处理：够细的条纹，又不至于太慢
                Bitmap work = bmp;
                if (Math.max(bmp.getWidth(), bmp.getHeight()) > 2000) {
                    float s = 2000f / Math.max(bmp.getWidth(), bmp.getHeight());
                    work = Bitmap.createScaledBitmap(bmp,
                            Math.max(1, (int) (bmp.getWidth() * s)),
                            Math.max(1, (int) (bmp.getHeight() * s)), true);
                }
                final Bitmap src = work;
                final List<Hit> found = scanPhoto(src);
                if (found.isEmpty()) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            android.widget.Toast.makeText(ScanActivity.this,
                                    "照片里没识别到码，靠近一点、让条纹占满画面再拍",
                                    android.widget.Toast.LENGTH_LONG).show();
                            finish();
                        }
                    });
                    return;
                }
                if (found.size() == 1) {
                    final Hit h0 = found.get(0);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            returnResult(h0.result.getText(), fmt(h0.result), imgPath);
                        }
                    });
                    return;
                }
                Bitmap shown = src;
                if (Math.max(src.getWidth(), src.getHeight()) > 1400) {
                    float s = 1400f / Math.max(src.getWidth(), src.getHeight());
                    shown = Bitmap.createScaledBitmap(src,
                            Math.max(1, (int) (src.getWidth() * s)),
                            Math.max(1, (int) (src.getHeight() * s)), true);
                }
                showPicker(shown, found, src.getWidth(), src.getHeight(), true, imgPath);
            }
        }).start();
    }

    // ─────────────── 相机帧回调 ───────────────

    @Override
    public void onPreviewFrame(byte[] data, Camera cam) {
        if (decoding || finished || data == null) return;
        hasFrame = true;
        long now = System.currentTimeMillis();
        if (previewWidth <= 0 || previewHeight <= 0) {
            Camera.Parameters p = cam.getParameters();
            if (p == null || p.getPreviewSize() == null) return;
            previewWidth = p.getPreviewSize().width;
            previewHeight = p.getPreviewSize().height;
        }
        if (now < nextFastAt) return;
        final int w = previewWidth;
        final int h = previewHeight;
        final byte[] frame = data.clone();
        // 一段时间扫不到就加一次「更努力」的扫描（切条 + 放大）
        final boolean heavy = now >= nextHeavyAt;
        nextFastAt = now + (heavy ? 320 : 140);
        if (heavy) nextHeavyAt = now + 1000;
        decoding = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                List<Hit> found = new ArrayList<>();
                try {
                    found = heavy ? scanFrameHeavy(frame, w, h) : scanFrameFast(frame, w, h);
                } catch (Throwable ignored) {
                }
                decoding = false;
                if (found.isEmpty()) {
                    if (heavy) showRetryHint();
                    return;
                }
                if (finished) return;
                if (found.size() == 1) {
                    final Result only = found.get(0).result;
                    finished = true;
                    final String imgPath = saveFrameImage(frame, w, h);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            returnResult(only.getText(), fmt(only), imgPath);
                        }
                    });
                } else {
                    finished = true;
                    final String imgPath = saveFrameImage(frame, w, h);
                    final List<Hit> list = found;
                    final Bitmap snap = frameToBitmap(frame, w, h, 1200);
                    // 相机帧转正向后的画面尺寸：宽 = 帧高，高 = 帧宽
                    showPicker(snap, list, h, w, false, imgPath);
                }
            }
        }).start();
    }

    private int retryHintCount = 0;

    private void showRetryHint() {
        retryHintCount++;
        if (retryHintCount % 3 != 0) return;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (finished) return;
                hintView.setText(scanMode == MODE_1D
                        ? "还没认出来：让条形码横着、占满宽度，或点一下画面对焦"
                        : "还没认出来：靠近一点，或点一下画面对焦；太细的条码用「拍照识别」");
            }
        });
    }

    // ─────────────── 解码 ───────────────

    /** 一个命中：结果 + 它在「正向画面」里的范围 */
    private static class Hit {
        final Result result;
        final RectF box;

        Hit(Result r, RectF b) {
            result = r;
            box = b;
        }
    }

    private static String fmt(Result r) {
        return r.getBarcodeFormat() == null ? "" : r.getBarcodeFormat().name();
    }

    private boolean wantQr() {
        return scanMode == MODE_QR || scanMode == MODE_BOTH;
    }

    private boolean want1d() {
        return scanMode == MODE_1D || scanMode == MODE_BOTH;
    }

    private Map<DecodeHintType, Object> hintsQr() {
        Map<DecodeHintType, Object> h = new HashMap<>();
        h.put(DecodeHintType.CHARACTER_SET, "UTF-8");
        h.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        List<BarcodeFormat> f = new ArrayList<>();
        f.add(BarcodeFormat.QR_CODE);
        h.put(DecodeHintType.POSSIBLE_FORMATS, f);
        return h;
    }

    private Map<DecodeHintType, Object> hints1d() {
        Map<DecodeHintType, Object> h = new HashMap<>();
        h.put(DecodeHintType.CHARACTER_SET, "UTF-8");
        h.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        List<BarcodeFormat> f = new ArrayList<>();
        f.add(BarcodeFormat.CODE_128);
        f.add(BarcodeFormat.CODE_39);
        f.add(BarcodeFormat.CODE_93);
        f.add(BarcodeFormat.ITF);
        f.add(BarcodeFormat.EAN_13);
        f.add(BarcodeFormat.EAN_8);
        f.add(BarcodeFormat.UPC_A);
        f.add(BarcodeFormat.UPC_E);
        f.add(BarcodeFormat.CODABAR);
        f.add(BarcodeFormat.RSS_14);
        f.add(BarcodeFormat.RSS_EXPANDED);
        h.put(DecodeHintType.POSSIBLE_FORMATS, f);
        return h;
    }

    /** 快扫：整幅帧（二维码多码 + 一维码整幅一遍） */
    private List<Hit> scanFrameFast(byte[] frame, int w, int h) {
        List<Hit> out = new ArrayList<>();
        PlanarYUVLuminanceSource full =
                new PlanarYUVLuminanceSource(frame, w, h, 0, 0, w, h, false);
        if (wantQr()) addQrHits(out, full, h, h, w, true);
        if (want1d()) {
            LuminanceSource up = rotateCW(full);   // 竖屏帧转正向：宽 = 帧高，高 = 帧宽
            add1dHit(out, up, new RectF(0, 0, up.getWidth(), up.getHeight()), 1f, hints1d());
        }
        return merge(out);
    }

    /** 加强扫：切 12 条横带，1 倍与 2 倍各扫一遍 */
    private List<Hit> scanFrameHeavy(byte[] frame, int w, int h) {
        List<Hit> out = new ArrayList<>();
        PlanarYUVLuminanceSource full =
                new PlanarYUVLuminanceSource(frame, w, h, 0, 0, w, h, false);
        if (wantQr()) addQrHits(out, full, h, h, w, true);
        if (want1d()) {
            LuminanceSource up = rotateCW(full);
            scanBands(out, up, 12, true);
        }
        return merge(out);
    }

    /** 照片：本身就是正向，直接整幅 + 切条放大扫 */
    private List<Hit> scanPhoto(Bitmap bmp) {
        List<Hit> out = new ArrayList<>();
        int w = bmp.getWidth(), h = bmp.getHeight();
        int[] px = new int[w * h];
        bmp.getPixels(px, 0, w, 0, 0, w, h);
        byte[] gray = new byte[w * h];
        for (int i = 0; i < px.length; i++) {
            int p = px[i];
            gray[i] = (byte) ((((p >> 16) & 255) * 306 + ((p >> 8) & 255) * 601
                    + (p & 255) * 117) >> 10);
        }
        LuminanceSource full = new PlanarYUVLuminanceSource(gray, w, h, 0, 0, w, h, false);
        if (wantQr()) addQrHits(out, full, h, w, h, false);
        if (want1d()) {
            Map<DecodeHintType, Object> hint = hints1d();
            add1dHit(out, full, new RectF(0, 0, w, h), 1f, hint);
            scanBands(out, full, 12, false);
            if (merge(out).size() < 2) {
                // 条带上认不出时才上 2 倍放大，省一半时间
                scanBands(out, full, 12, true);
            }
        }
        return merge(out);
    }

    /** 二维码：src 是相机帧/照片原始方向；convert=true 时把点换算到顺时针转 90° 后的正向 */
    private void addQrHits(List<Hit> out, LuminanceSource src, int srcH,
                           int upW, int upH, boolean convert) {
        Result[] rs = null;
        try {
            BinaryBitmap bb = new BinaryBitmap(new HybridBinarizer(src));
            rs = new com.google.zxing.multi.qrcode.QRCodeMultiReader()
                    .decodeMultiple(bb, hintsQr());
        } catch (Throwable ignored) {
        }
        if (rs == null) return;
        for (Result r : rs) {
            if (r == null || r.getText() == null || r.getText().length() == 0) continue;
            RectF box = new RectF();
            ResultPoint[] pts = r.getResultPoints();
            if (pts == null || pts.length == 0) {
                box.set(0, 0, upW, upH);
            } else {
                float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
                float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
                for (ResultPoint p : pts) {
                    if (p == null) continue;
                    float ux, uy;
                    if (convert) {
                        ux = srcH - 1 - p.getY();
                        uy = p.getX();
                    } else {
                        ux = p.getX();
                        uy = p.getY();
                    }
                    minX = Math.min(minX, ux);
                    minY = Math.min(minY, uy);
                    maxX = Math.max(maxX, ux);
                    maxY = Math.max(maxY, uy);
                }
                if (minX == Float.MAX_VALUE) {
                    box.set(0, 0, upW, upH);
                } else {
                    box.set(minX, minY, maxX, maxY);
                    // 多码读器常常只给两个点，框会缩成一条细线：按两点距离扩成方块
                    float bw = box.width(), bh2 = box.height();
                    if (pts.length < 3 || Math.min(bw, bh2) < Math.max(bw, bh2) * 0.35f) {
                        float side = Math.max(160f, Math.max(bw, bh2) * 1.25f);
                        float cx = box.centerX(), cy2 = box.centerY();
                        box.set(cx - side / 2f, cy2 - side / 2f, cx + side / 2f, cy2 + side / 2f);
                    }
                }
            }
            out.add(new Hit(r, box));
        }
    }

    /** 把正向画面切成 bands 条横带逐条扫，可叠加 2 倍双线性放大 */
    private void scanBands(List<Hit> out, LuminanceSource up, int bands, boolean upscale2) {
        int W = up.getWidth(), H = up.getHeight();
        if (W <= 0 || H <= 0) return;
        int bh = Math.max(48, H / bands);
        Map<DecodeHintType, Object> hint = hints1d();
        for (int i = 0; i < bands; i++) {
            int top = i * bh;
            if (top + bh > H) top = Math.max(0, H - bh);
            int bhNow = Math.min(bh, H - top);
            if (bhNow <= 8) break;
            RectF region = new RectF(0, top, W, top + bhNow);
            LuminanceSource strip = crop(up, 0, top, W, bhNow);
            add1dHit(out, strip, region, 1f, hint);
            if (upscale2) add1dHit(out, upscale(strip, 2), region, 2f, hint);
            if (top + bhNow >= H) break;
        }
    }

    /** 一维码解码（只用一维码读器），命中则按 region/scale 换算回正向坐标 */
    private void add1dHit(List<Hit> out, LuminanceSource src, RectF region, float scale,
                          Map<DecodeHintType, Object> hint) {
        Result r = null;
        try {
            r = new com.google.zxing.oned.MultiFormatOneDReader(hint)
                    .decode(new BinaryBitmap(new HybridBinarizer(src)), hint);
        } catch (Throwable ignored) {
        }
        if (r == null) {
            try {
                r = new com.google.zxing.oned.MultiFormatOneDReader(hint)
                        .decode(new BinaryBitmap(new GlobalHistogramBinarizer(src)), hint);
            } catch (Throwable ignored) {
            }
        }
        if (r == null || r.getText() == null || r.getText().length() == 0) return;
        out.add(new Hit(r, box1d(r, region, scale)));
    }

    /** 一维码只有两端点，纵向给一个合理高度，便于框选看到 */
    private static RectF box1d(Result r, RectF region, float scale) {
        RectF box = new RectF(region);
        ResultPoint[] pts = r.getResultPoints();
        if (pts == null || pts.length < 2 || pts[0] == null || pts[1] == null) return box;
        float x1 = region.left + pts[0].getX() / scale;
        float y1 = region.top + pts[0].getY() / scale;
        float x2 = region.left + pts[pts.length - 1].getX() / scale;
        float y2 = region.top + pts[pts.length - 1].getY() / scale;
        float left = Math.min(x1, x2), right = Math.max(x1, x2);
        float cy = (y1 + y2) / 2f;
        float hh = Math.min(region.height(), 170f);
        box.set(left, cy - hh / 2f, right, cy + hh / 2f);
        return box;
    }

    /** 同一内容合并（多帧/多条带命中同一个码时并一下框） */
    private static List<Hit> merge(List<Hit> in) {
        List<Hit> out = new ArrayList<>();
        Map<String, Hit> byText = new HashMap<>();
        for (Hit h : in) {
            String t = h.result.getText();
            if (t == null || t.length() == 0) continue;
            Hit old = byText.get(t);
            if (old == null) {
                byText.put(t, h);
                out.add(h);
            } else {
                old.box.union(h.box);
            }
        }
        return out;
    }

    /** 90° 顺时针转：dst(x2,y2) = src(x = y2, y = h-1-x2) */
    private static LuminanceSource rotateCW(LuminanceSource src) {
        int w = src.getWidth(), h = src.getHeight();
        byte[] in = src.getMatrix();
        byte[] out = new byte[w * h];
        for (int y2 = 0; y2 < w; y2++) {
            int base = y2 * h;
            for (int x2 = 0; x2 < h; x2++) {
                out[base + x2] = in[(h - 1 - x2) * w + y2];
            }
        }
        return new PlanarYUVLuminanceSource(out, h, w, 0, 0, h, w, false);
    }

    private static LuminanceSource crop(LuminanceSource src, int left, int top, int w, int h) {
        int sw = src.getWidth();
        byte[] in = src.getMatrix();
        byte[] out = new byte[w * h];
        for (int y = 0; y < h; y++) {
            System.arraycopy(in, (top + y) * sw + left, out, y * w, w);
        }
        return new PlanarYUVLuminanceSource(out, w, h, 0, 0, w, h, false);
    }

    /** 双线性放大：细条纹放大后一维码读得出来（最近邻反而更差） */
    private static LuminanceSource upscale(LuminanceSource src, int f) {
        int w = src.getWidth(), h = src.getHeight();
        int nw = w * f, nh = h * f;
        byte[] out = new byte[nw * nh];
        byte[] in = src.getMatrix();
        for (int ny = 0; ny < nh; ny++) {
            float sy = (ny + 0.5f) / f - 0.5f;
            int y0 = (int) Math.floor(sy);
            float fy = sy - y0;
            int r0 = Math.max(0, Math.min(h - 1, y0)) * w;
            int r1 = Math.max(0, Math.min(h - 1, y0 + 1)) * w;
            int base = ny * nw;
            for (int nx = 0; nx < nw; nx++) {
                float sx = (nx + 0.5f) / f - 0.5f;
                int x0 = (int) Math.floor(sx);
                float fx = sx - x0;
                int i0 = Math.max(0, Math.min(w - 1, x0));
                int i1 = Math.max(0, Math.min(w - 1, x0 + 1));
                float v = (in[r0 + i0] & 255) * (1 - fx) + (in[r0 + i1] & 255) * fx;
                float u = (in[r1 + i0] & 255) * (1 - fx) + (in[r1 + i1] & 255) * fx;
                out[base + nx] = (byte) Math.round(v * (1 - fy) + u * fy);
            }
        }
        return new PlanarYUVLuminanceSource(out, nw, nh, 0, 0, nw, nh, false);
    }

    // ─────────────── 结果 ───────────────

    /** 保存当前帧的缩略图（在后台线程调用） */
    private String saveFrameImage(byte[] frame, int w, int h) {
        try {
            java.io.File dir = new java.io.File(getFilesDir(), "scanimg");
            return QrUtils.saveFrame(frame, w, h, dir);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void returnResult(String text, String format, String imgPath) {
        Intent out = new Intent();
        out.putExtra("text", text);
        out.putExtra("format", format);
        out.putExtra("mode", mode);
        out.putExtra("image", imgPath);
        setResult(RESULT_OK, out);
        finish();
    }

    /**
     * 冻结画面 + 把每个码框出来，点哪个取哪个。
     * snap：底图；srcW/srcH：底图对应的正向画面尺寸（框坐标按这个换算）；
     * photoMode：底图是照片（「重新扫」直接退出），否则是相机帧（重新扫恢复取景）。
     */
    private void showPicker(final Bitmap snap, final List<Hit> list,
                            final int srcW, final int srcH,
                            final boolean photoMode, final String imgPath) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (snap == null) {
                    chooseResult(list, imgPath);
                    return;
                }
                pickLayer.removeAllViews();
                pickLayer.setVisibility(View.VISIBLE);
                hintView.setText("画面里有 " + list.size() + " 个码，点框选中的一个");
                torchBtn.setVisibility(View.GONE);

                final PickView pv = new PickView(snap, list, srcW, srcH);
                pv.onPicked = new OnPicked() {
                    @Override
                    public void picked(int index) {
                        Result r = list.get(index).result;
                        returnResult(r.getText(), fmt(r), imgPath);
                    }
                };
                pickLayer.addView(pv, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

                TextView again = new TextView(ScanActivity.this);
                again.setText("重新扫");
                again.setTextColor(Color.WHITE);
                again.setTextSize(14);
                again.setGravity(Gravity.CENTER);
                again.setBackgroundColor(0x99000000);
                again.setPadding(dp(18), dp(12), dp(18), dp(12));
                again.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        pickLayer.removeAllViews();
                        pickLayer.setVisibility(View.GONE);
                        torchBtn.setVisibility(View.VISIBLE);
                        hintView.setText(defaultHint());
                        if (photoMode) {
                            finish();
                            return;
                        }
                        finished = false;
                        nextFastAt = 0;
                        nextHeavyAt = System.currentTimeMillis() + 700;
                        if (camera == null) openCamera();
                    }
                });
                FrameLayout.LayoutParams alp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                alp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
                alp.bottomMargin = dp(96);
                pickLayer.addView(again, alp);
            }
        });
    }

    /** 兜底：框选图没造出来时用列表选 */
    private void chooseResult(final List<Hit> list, final String imgPath) {
        String[] labels = new String[list.size()];
        for (int i = 0; i < list.size(); i++) {
            String t = list.get(i).result.getText();
            if (t.length() > 40) t = t.substring(0, 40) + "…";
            labels[i] = (i + 1) + ".  " + t;
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("画面里有 " + list.size() + " 个码，选一个")
                .setItems(labels, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        Result r = list.get(which).result;
                        returnResult(r.getText(), fmt(r), imgPath);
                    }
                })
                .setNegativeButton("重新扫", null)
                .show();
    }

    // ─────────────── 冻结帧 → Bitmap ───────────────

    /** NV21 帧转「正向」灰度位图（与预览一致，顺时针 90°），最长边约 maxSide */
    private static Bitmap frameToBitmap(byte[] nv21, int w, int h, int maxSide) {
        try {
            int dw = h, dh = w;                 // 转 90° 后：宽 = 帧高，高 = 帧宽
            int step = 1;
            while (Math.max(dw, dh) / step > maxSide) step++;
            int ow = Math.max(1, dw / step), oh = Math.max(1, dh / step);
            int[] px = new int[ow * oh];
            for (int y2 = 0; y2 < oh; y2++) {
                int fx = y2 * step;              // 源 x
                for (int x2 = 0; x2 < ow; x2++) {
                    int fy = h - 1 - x2 * step;  // 源 y
                    int g = (fx < w && fy >= 0 && fy < h) ? (nv21[fy * w + fx] & 255) : 16;
                    px[y2 * ow + x2] = 0xFF000000 | (g << 16) | (g << 8) | g;
                }
            }
            return Bitmap.createBitmap(px, ow, oh, Bitmap.Config.ARGB_8888);
        } catch (Throwable t) {
            return null;
        }
    }

    // ─────────────── 框选覆盖层 ───────────────

    /** 框选回调 */
    interface OnPicked {
        void picked(int index);
    }

    /** 冻结画面上把每个码框出来，点框取码 */
    private class PickView extends View {
        OnPicked onPicked;
        private final Bitmap bmp;
        private final List<Hit> hits;
        private final List<RectF> boxes = new ArrayList<RectF>();   // 正向画面坐标
        private final Paint imgPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Paint boxPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF dest = new RectF();
        private float drawScale = 1f;
        private final int srcW, srcH;

        PickView(Bitmap bmp, List<Hit> hits, int srcW, int srcH) {
            super(ScanActivity.this);
            this.bmp = bmp;
            this.hits = hits;
            this.srcW = Math.max(1, srcW);
            this.srcH = Math.max(1, srcH);
            boxPaint.setStyle(Paint.Style.STROKE);
            boxPaint.setStrokeWidth(dp(2.5f));
            boxPaint.setColor(0xFF2F6BFF);
            textPaint.setTextSize(dp(13));
            textPaint.setColor(Color.WHITE);
            textPaint.setFakeBoldText(true);
            maskPaint.setColor(0x33000000);
            setBackgroundColor(Color.BLACK);
            buildBoxes();
        }

        private void buildBoxes() {
            float kx = bmp.getWidth() / (float) srcW;
            float ky = bmp.getHeight() / (float) srcH;
            for (Hit h : hits) {
                RectF b = h.box;
                float l = b.left * kx, r = b.right * kx;
                float t = b.top * ky, bt = b.bottom * ky;
                l = Math.max(0, Math.min(bmp.getWidth() - 2, l));
                r = Math.max(l + 2, Math.min(bmp.getWidth(), r));
                t = Math.max(0, Math.min(bmp.getHeight() - 2, t));
                bt = Math.max(t + 2, Math.min(bmp.getHeight(), bt));
                float minH = dp(34);
                if (bt - t < minH) {
                    float cy = (t + bt) / 2f;
                    t = Math.max(0, cy - minH / 2);
                    bt = Math.min(bmp.getHeight(), t + minH);
                }
                float padX = dp(5), padY = dp(5);
                boxes.add(new RectF(l - padX, t - padY, r + padX, bt + padY));
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int vw = getWidth(), vh = getHeight();
            if (vw == 0 || vh == 0) return;
            float s = Math.min(vw / (float) bmp.getWidth(), vh / (float) bmp.getHeight());
            float dw = bmp.getWidth() * s, dh = bmp.getHeight() * s;
            float left = (vw - dw) / 2f, top = (vh - dh) / 2f;
            dest.set(left, top, left + dw, top + dh);
            drawScale = s;

            canvas.drawBitmap(bmp, null, dest, imgPaint);
            canvas.drawRect(0, 0, vw, top, maskPaint);
            canvas.drawRect(0, top + dh, vw, vh, maskPaint);

            Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
            fill.setColor(0xFF2F6BFF);
            for (int i = 0; i < boxes.size(); i++) {
                RectF b = boxes.get(i);
                RectF d = new RectF(dest.left + b.left * s, dest.top + b.top * s,
                        dest.left + b.right * s, dest.top + b.bottom * s);
                canvas.drawRoundRect(d, dp(9), dp(9), boxPaint);
                float cx = d.left + dp(14), cy = d.top + dp(14);
                canvas.drawCircle(cx, cy, dp(12), fill);
                textPaint.setTextAlign(Paint.Align.CENTER);
                canvas.drawText(String.valueOf(i + 1), cx, cy + dp(4.5f), textPaint);
            }
            textPaint.setTextAlign(Paint.Align.CENTER);
            canvas.drawText("点框选中的一个码 · 共 " + hits.size() + " 个",
                    vw / 2f, vh - dp(150), textPaint);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (e.getAction() != MotionEvent.ACTION_UP) return true;
            if (drawScale <= 0) return true;
            float bx = (e.getX() - dest.left) / drawScale;
            float by = (e.getY() - dest.top) / drawScale;
            int best = -1;
            float bestArea = Float.MAX_VALUE;
            for (int i = 0; i < boxes.size(); i++) {
                RectF b = boxes.get(i);
                if (b.contains(bx, by)) {
                    float area = b.width() * b.height();
                    if (area < bestArea) {
                        bestArea = area;
                        best = i;
                    }
                }
            }
            if (best < 0) {
                // 没点中框：取中心最近的那个
                float bestD = Float.MAX_VALUE;
                for (int i = 0; i < boxes.size(); i++) {
                    RectF b = boxes.get(i);
                    float dx = b.centerX() - bx, dy = b.centerY() - by;
                    float dd = dx * dx + dy * dy;
                    if (dd < bestD) {
                        bestD = dd;
                        best = i;
                    }
                }
            }
            if (best >= 0 && onPicked != null) onPicked.picked(best);
            return true;
        }
    }

    // ─────────────── 对焦循环 / 生命周期 ───────────────

    private android.os.Handler focusHandler;
    private Runnable focusTask;

    /** 每 1.2 秒触发一次对焦，帮助条形码在小景深下清晰 */
    private void startAutoFocusLoop() {
        stopAutoFocusLoop();
        focusHandler = new android.os.Handler(android.os.Looper.getMainLooper());
        focusTask = new Runnable() {
            @Override
            public void run() {
                if (camera != null && !finished) {
                    try {
                        Camera.Parameters p = camera.getParameters();
                        String fm = p.getFocusMode();
                        if (fm != null && !Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE.equals(fm)
                                && !Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO.equals(fm)) {
                            camera.autoFocus(null);
                        }
                    } catch (Throwable ignored) {
                    }
                    focusHandler.postDelayed(this, 1200);
                }
            }
        };
        focusHandler.postDelayed(focusTask, 400);
    }

    private void stopAutoFocusLoop() {
        if (focusHandler != null && focusTask != null) {
            focusHandler.removeCallbacks(focusTask);
        }
        focusHandler = null;
        focusTask = null;
    }

    private void releaseCamera() {
        stopAutoFocusLoop();
        if (camera != null) {
            try {
                camera.setPreviewCallback(null);
                camera.stopPreview();
            } catch (Throwable ignored) {
            }
            try {
                camera.release();
            } catch (Throwable ignored) {
            }
            camera = null;
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        releaseCamera();
    }

    @Override
    protected void onResume() {
        super.onResume();
        finished = false;
        nextFastAt = 0;
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                && surfaceReady() && camera == null) {
            openCamera();
        }
    }

    @Override
    protected void onDestroy() {
        releaseCamera();
        super.onDestroy();
    }
}
