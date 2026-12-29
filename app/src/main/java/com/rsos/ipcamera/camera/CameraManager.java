package com.rsos.ipcamera.camera;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.util.Log;
import android.util.Size;
import androidx.annotation.NonNull;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.LifecycleOwner;
import com.google.common.util.concurrent.ListenableFuture;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class CameraManager {
    private static final String TAG = "CameraManager";
    private static final long IDLE_SNAPSHOT_INTERVAL_NS = 1_000_000_000L;
    private static CameraManager instance;

    public enum QualityPreset {
        ECO("eco", "Eco 240p", 320, 240, 8, 42, 640, 480),
        BALANCED("balanced", "Balanced 360p", 480, 360, 12, 52, 640, 480),
        SMOOTH("smooth", "Smooth 480p", 640, 480, 18, 58, 640, 480),
        HD("hd", "HD 720p", 1280, 720, 15, 64, 1280, 720);

        public final String id;
        public final String label;
        public final int maxWidth;
        public final int maxHeight;
        public final int targetFps;
        public final int jpegQuality;
        public final int captureWidth;
        public final int captureHeight;

        QualityPreset(String id, String label, int maxWidth, int maxHeight,
                      int targetFps, int jpegQuality, int captureWidth, int captureHeight) {
            this.id = id;
            this.label = label;
            this.maxWidth = maxWidth;
            this.maxHeight = maxHeight;
            this.targetFps = targetFps;
            this.jpegQuality = jpegQuality;
            this.captureWidth = captureWidth;
            this.captureHeight = captureHeight;
        }

        public static QualityPreset fromId(String id) {
            if (id == null) {
                return BALANCED;
            }
            String normalized = id.trim().toLowerCase(Locale.ROOT);
            for (QualityPreset preset : values()) {
                if (preset.id.equals(normalized)) {
                    return preset;
                }
            }
            return BALANCED;
        }
    }

    private final Context context;
    private ProcessCameraProvider cameraProvider;
    private ExecutorService cameraExecutor;
    private LifecycleOwner currentLifecycleOwner;

    private volatile boolean isBackCamera = false; // Default to front camera
    private volatile QualityPreset qualityPreset = QualityPreset.BALANCED;
    private volatile int cameraGeneration = 0;
    private volatile byte[] latestJpegFrame = null;
    private volatile boolean snapshotRequested = true;
    private volatile long lastEncodedTimeNs = 0L;
    private volatile int activeCaptureWidth = 0;
    private volatile int activeCaptureHeight = 0;
    private final CopyOnWriteArrayList<FrameListener> frameListeners = new CopyOnWriteArrayList<>();

    // Reusable buffers accessed strictly on cameraExecutor
    private byte[] reusableNv21 = null;
    private byte[] reusableScaledNv21 = null;
    private final ByteArrayOutputStream reusableJpegOut = new ByteArrayOutputStream(32 * 1024);

    public interface FrameListener {
        void onJpegFrameAvailable(byte[] jpegBytes);
    }

    private CameraManager(Context context) {
        this.context = context.getApplicationContext();
        this.cameraExecutor = Executors.newSingleThreadExecutor();
    }

    public static synchronized CameraManager getInstance(Context context) {
        if (instance == null) {
            instance = new CameraManager(context);
        }
        return instance;
    }

    public QualityPreset getQualityPreset() {
        return qualityPreset;
    }

    /**
     * Switches video quality preset. Switching between ECO, BALANCED, and SMOOTH
     * updates instantly on the next frame with zero camera rebind flicker.
     */
    public synchronized QualityPreset setQualityPreset(QualityPreset preset) {
        if (preset == null) {
            return this.qualityPreset;
        }
        QualityPreset previous = this.qualityPreset;
        this.qualityPreset = preset;
        this.lastEncodedTimeNs = 0L;
        boolean captureChanged = (preset.captureWidth != activeCaptureWidth || preset.captureHeight != activeCaptureHeight)
                && (preset.captureWidth != previous.captureWidth || preset.captureHeight != previous.captureHeight);
        if (captureChanged && currentLifecycleOwner != null) {
            startCamera(currentLifecycleOwner, isBackCamera);
        }
        return this.qualityPreset;
    }

    public synchronized void startCamera(LifecycleOwner lifecycleOwner, boolean backCamera) {
        this.currentLifecycleOwner = lifecycleOwner;
        this.isBackCamera = backCamera;
        this.latestJpegFrame = null;
        this.snapshotRequested = true;
        this.lastEncodedTimeNs = 0L;
        if (cameraExecutor == null || cameraExecutor.isShutdown()) {
            cameraExecutor = Executors.newSingleThreadExecutor();
        }

        final QualityPreset presetAtBind = this.qualityPreset;
        final int captureW = presetAtBind.captureWidth;
        final int captureH = presetAtBind.captureHeight;
        final int requestGeneration = ++cameraGeneration;

        ListenableFuture<ProcessCameraProvider> cameraProviderFuture = ProcessCameraProvider.getInstance(context);
        cameraProviderFuture.addListener(() -> {
            try {
                synchronized (CameraManager.this) {
                    if (requestGeneration != cameraGeneration || currentLifecycleOwner != lifecycleOwner) {
                        return;
                    }
                }
                cameraProvider = cameraProviderFuture.get();
                cameraProvider.unbindAll();
                activeCaptureWidth = captureW;
                activeCaptureHeight = captureH;

                CameraSelector cameraSelector = backCamera ?
                        CameraSelector.DEFAULT_BACK_CAMERA : CameraSelector.DEFAULT_FRONT_CAMERA;

                ImageAnalysis imageAnalysis = new ImageAnalysis.Builder()
                        .setTargetResolution(new Size(captureW, captureH))
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build();

                imageAnalysis.setAnalyzer(cameraExecutor, new ImageAnalysis.Analyzer() {
                    @Override
                    public void analyze(@NonNull ImageProxy imageProxy) {
                        try {
                            if (requestGeneration != cameraGeneration) {
                                return;
                            }
                            QualityPreset preset = qualityPreset;
                            long nowNs = System.nanoTime();
                            boolean hasListeners = !frameListeners.isEmpty();
                            if (!hasListeners && !snapshotRequested) {
                                if (nowNs - lastEncodedTimeNs < IDLE_SNAPSHOT_INTERVAL_NS) {
                                    return;
                                }
                            } else if (hasListeners) {
                                long minIntervalNs = 1_000_000_000L / Math.max(1, preset.targetFps);
                                if (nowNs - lastEncodedTimeNs < minIntervalNs) {
                                    return;
                                }
                            }

                            byte[] jpeg = imageProxyToJpeg(imageProxy, preset);
                            if (jpeg != null) {
                                lastEncodedTimeNs = nowNs;
                                snapshotRequested = false;
                                latestJpegFrame = jpeg;
                                for (FrameListener listener : frameListeners) {
                                    try {
                                        listener.onJpegFrameAvailable(jpeg);
                                    } catch (Exception e) {
                                        Log.e(TAG, "Frame listener error", e);
                                    }
                                }
                            }
                        } finally {
                            imageProxy.close();
                        }
                    }
                });

                cameraProvider.bindToLifecycle(lifecycleOwner, cameraSelector, imageAnalysis);
                Log.d(TAG, "Camera started (" + (backCamera ? "Back" : "Front") + ", capture " + captureW + "x" + captureH + ")");
            } catch (Exception e) {
                Log.e(TAG, "Failed to start camera", e);
            }
        }, ContextCompat.getMainExecutor(context));
    }

    public synchronized String switchCamera() {
        boolean nextBack = !isBackCamera;
        isBackCamera = nextBack;
        if (currentLifecycleOwner != null) {
            startCamera(currentLifecycleOwner, nextBack);
        }
        return getCameraFacing();
    }

    public synchronized String setCameraFacing(boolean backCamera) {
        isBackCamera = backCamera;
        if (currentLifecycleOwner != null) {
            startCamera(currentLifecycleOwner, backCamera);
        }
        return getCameraFacing();
    }

    public String getCameraFacing() {
        return isBackCamera ? "back" : "front";
    }

    public synchronized void stopCamera() {
        cameraGeneration++;
        currentLifecycleOwner = null;
        activeCaptureWidth = 0;
        activeCaptureHeight = 0;
        if (cameraProvider != null) {
            try {
                cameraProvider.unbindAll();
            } catch (Exception e) {
                Log.e(TAG, "Error stopping camera", e);
            }
        }
        if (cameraExecutor != null && !cameraExecutor.isShutdown()) {
            cameraExecutor.shutdown();
        }
        latestJpegFrame = null;
    }

    public byte[] getLatestJpegFrame() {
        if (latestJpegFrame == null) {
            snapshotRequested = true;
        }
        return latestJpegFrame;
    }

    public void addFrameListener(FrameListener listener) {
        if (listener != null && !frameListeners.contains(listener)) {
            frameListeners.add(listener);
        }
    }

    public void removeFrameListener(FrameListener listener) {
        if (listener != null) {
            frameListeners.remove(listener);
        }
    }

    public boolean isBackCamera() {
        return isBackCamera;
    }

    public static int[] fitEvenDimensions(int srcW, int srcH, int maxW, int maxH) {
        int evenSrcW = Math.max(2, srcW & ~1);
        int evenSrcH = Math.max(2, srcH & ~1);
        if (evenSrcW <= maxW && evenSrcH <= maxH) {
            return new int[]{evenSrcW, evenSrcH};
        }
        double scale = Math.min((double) maxW / evenSrcW, (double) maxH / evenSrcH);
        int dstW = Math.max(2, ((int) Math.round(evenSrcW * scale)) & ~1);
        int dstH = Math.max(2, ((int) Math.round(evenSrcH * scale)) & ~1);
        return new int[]{dstW, dstH};
    }

    public static byte[] downscaleNv21(byte[] src, int srcW, int srcH, int dstW, int dstH, byte[] reusableDst) {
        if (dstW >= srcW && dstH >= srcH) {
            return src;
        }
        int dstYSize = dstW * dstH;
        int dstChromaW = (dstW + 1) / 2;
        int dstChromaH = (dstH + 1) / 2;
        int requiredSize = dstYSize + dstChromaW * dstChromaH * 2;
        byte[] dst = (reusableDst != null && reusableDst.length == requiredSize)
                ? reusableDst
                : new byte[requiredSize];

        // Scale Y plane
        int outIdx = 0;
        for (int dy = 0; dy < dstH; dy++) {
            int sy = (dy * srcH) / dstH;
            int srcRow = sy * srcW;
            for (int dx = 0; dx < dstW; dx++) {
                int sx = (dx * srcW) / dstW;
                dst[outIdx++] = src[srcRow + sx];
            }
        }

        // Scale interleaved VU plane
        int srcYSize = srcW * srcH;
        int srcChromaW = (srcW + 1) / 2;
        int srcChromaH = (srcH + 1) / 2;
        for (int dy = 0; dy < dstChromaH; dy++) {
            int sy = (dy * srcChromaH) / dstChromaH;
            int srcRow = srcYSize + sy * srcChromaW * 2;
            for (int dx = 0; dx < dstChromaW; dx++) {
                int sx = (dx * srcChromaW) / dstChromaW;
                int srcIdx = srcRow + sx * 2;
                dst[outIdx++] = src[srcIdx];
                dst[outIdx++] = src[srcIdx + 1];
            }
        }
        return dst;
    }

    /**
     * Converts Android YUV_420_888 plane buffers into tightly packed NV21 bytes,
     * handling arbitrary rowStride and pixelStride values (both planar and semi-planar).
     */
    public static byte[] yuv420ToNv21(
            int width,
            int height,
            ByteBuffer yBuffer,
            int yRowStride,
            int yPixelStride,
            ByteBuffer uBuffer,
            int uRowStride,
            int uPixelStride,
            ByteBuffer vBuffer,
            int vRowStride,
            int vPixelStride
    ) {
        return yuv420ToNv21(width, height, yBuffer, yRowStride, yPixelStride,
                uBuffer, uRowStride, uPixelStride, vBuffer, vRowStride, vPixelStride, null);
    }

    public static byte[] yuv420ToNv21(
            int width,
            int height,
            ByteBuffer yBuffer,
            int yRowStride,
            int yPixelStride,
            ByteBuffer uBuffer,
            int uRowStride,
            int uPixelStride,
            ByteBuffer vBuffer,
            int vRowStride,
            int vPixelStride,
            byte[] reusableOut
    ) {
        int ySize = width * height;
        int chromaWidth = (width + 1) / 2;
        int chromaHeight = (height + 1) / 2;
        int requiredSize = ySize + chromaWidth * chromaHeight * 2;
        byte[] nv21 = (reusableOut != null && reusableOut.length == requiredSize)
                ? reusableOut
                : new byte[requiredSize];

        ByteBuffer yDup = yBuffer.duplicate();
        ByteBuffer uDup = uBuffer.duplicate();
        ByteBuffer vDup = vBuffer.duplicate();

        int yBase = yDup.position();
        int uBase = uDup.position();
        int vBase = vDup.position();

        int yLimit = yDup.limit();
        int uLimit = uDup.limit();
        int vLimit = vDup.limit();

        // Copy Y plane
        int outOffset = 0;
        if (yPixelStride == 1 && yRowStride == width) {
            int copyLen = Math.min(ySize, yLimit - yBase);
            yDup.get(nv21, 0, copyLen);
            outOffset = ySize;
        } else {
            for (int row = 0; row < height; row++) {
                int rowStart = yBase + row * yRowStride;
                if (yPixelStride == 1) {
                    int copyLen = Math.min(width, Math.max(0, yLimit - rowStart));
                    if (copyLen > 0) {
                        yDup.position(rowStart);
                        yDup.get(nv21, outOffset, copyLen);
                    }
                    outOffset += width;
                } else {
                    for (int col = 0; col < width; col++) {
                        int idx = rowStart + col * yPixelStride;
                        nv21[outOffset++] = idx < yLimit ? yDup.get(idx) : 0;
                    }
                }
            }
        }

        // Copy UV planes interleaved as VU (NV21)
        for (int row = 0; row < chromaHeight; row++) {
            int uRowStart = uBase + row * uRowStride;
            int vRowStart = vBase + row * vRowStride;
            for (int col = 0; col < chromaWidth; col++) {
                int vIdx = vRowStart + col * vPixelStride;
                int uIdx = uRowStart + col * uPixelStride;
                nv21[outOffset++] = vIdx < vLimit ? vDup.get(vIdx) : (byte) 128;
                nv21[outOffset++] = uIdx < uLimit ? uDup.get(uIdx) : (byte) 128;
            }
        }

        return nv21;
    }

    private byte[] imageProxyToJpeg(ImageProxy imageProxy, QualityPreset preset) {
        try {
            ImageProxy.PlaneProxy[] planes = imageProxy.getPlanes();
            if (planes == null || planes.length < 3) {
                return null;
            }

            int width = imageProxy.getWidth();
            int height = imageProxy.getHeight();
            if (width <= 0 || height <= 0) {
                return null;
            }

            reusableNv21 = yuv420ToNv21(
                    width,
                    height,
                    planes[0].getBuffer(),
                    planes[0].getRowStride(),
                    planes[0].getPixelStride(),
                    planes[1].getBuffer(),
                    planes[1].getRowStride(),
                    planes[1].getPixelStride(),
                    planes[2].getBuffer(),
                    planes[2].getRowStride(),
                    planes[2].getPixelStride(),
                    reusableNv21
            );

            int[] dstSize = fitEvenDimensions(width, height, preset.maxWidth, preset.maxHeight);
            byte[] encodeSrc = reusableNv21;
            int encodeW = width;
            int encodeH = height;
            if (dstSize[0] < width || dstSize[1] < height) {
                reusableScaledNv21 = downscaleNv21(reusableNv21, width, height, dstSize[0], dstSize[1], reusableScaledNv21);
                encodeSrc = reusableScaledNv21;
                encodeW = dstSize[0];
                encodeH = dstSize[1];
            }

            YuvImage yuvImage = new YuvImage(encodeSrc, ImageFormat.NV21, encodeW, encodeH, null);
            reusableJpegOut.reset();
            yuvImage.compressToJpeg(new Rect(0, 0, encodeW, encodeH), preset.jpegQuality, reusableJpegOut);
            return reusableJpegOut.toByteArray();
        } catch (Exception e) {
            Log.e(TAG, "NV21 to JPEG conversion failed", e);
            return null;
        }
    }
}
