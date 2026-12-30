package net.sourceforge.opencamera.dualcamera;

import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import net.sourceforge.opencamera.MyDebug;
import net.sourceforge.opencamera.preview.VideoMirrorGLBridge;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** OpenGL ES 2.0 dual-camera compositor for BeReal-style Dual Photo and Xiaomi-style Dual Video.
 *  Composites two Camera2 OES SurfaceTextures (back + front) in real time into:
 *   1. Live preview Surface (TextureView / SurfaceView)
 *   2. Optional MediaRecorder VideoSource.SURFACE (with CLOCK_MONOTONIC aligned timestamps)
 *   3. On-demand high-resolution Bitmap capture for BeReal photos
 */
public class DualCameraGLRenderer implements SurfaceTexture.OnFrameAvailableListener {
    private static final String TAG = "DualCameraGLRenderer";
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    public enum LayoutMode {
        PIP,              // Full-screen main camera + rounded-corner inset PiP card (BeReal / Vlog)
        SPLIT_VERTICAL,   // 50/50 top & bottom split (Xiaomi Dual Video style)
        SPLIT_HORIZONTAL  // 50/50 left & right split
    }

    public enum PipCorner {
        TOP_LEFT,
        TOP_RIGHT,
        BOTTOM_LEFT,
        BOTTOM_RIGHT
    }

    public interface SnapshotCallback {
        void onSnapshotReady(Bitmap bitmap);
    }

    private static final String VERTEX_SHADER =
            "attribute vec4 aPosition;\n" +
            "attribute vec2 aTexCoord;\n" +
            "varying vec2 vTexCoord;\n" +
            "void main() {\n" +
            "    gl_Position = aPosition;\n" +
            "    vTexCoord = aTexCoord;\n" +
            "}\n";

    // Draws an OES camera texture into a target rectangle with exact sensor orientation,
    // optional horizontal mirror, aspect-fill center crop, and optional rounded corners + white border.
    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" +
            "precision highp float;\n" +
            "#else\n" +
            "precision mediump float;\n" +
            "#endif\n" +
            "varying vec2 vTexCoord;\n" +
            "uniform samplerExternalOES sTexture;\n" +
            "uniform vec4 uCrop;\n" +          // (sMin, sMax, tMin, tMax) in raw OES buffer
            "uniform vec2 uScale;\n" +         // (scaleX, scaleY) center-crop scale in upright space
            "uniform float uSensorRot;\n" +    // 0, 90, 180, 270
            "uniform float uMirror;\n" +       // 1.0 to mirror horizontally in upright space
            "uniform vec2 uRectSizePx;\n" +    // target rect size in pixels
            "uniform float uCornerRadiusPx;\n" +
            "uniform float uBorderPx;\n" +
            "float sdRoundedBox(vec2 p, vec2 b, float r) {\n" +
            "    vec2 q = abs(p) - b + vec2(r);\n" +
            "    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;\n" +
            "}\n" +
            "void main() {\n" +
            "    float alpha = 1.0;\n" +
            "    float borderMix = 0.0;\n" +
            "    float d = -100.0;\n" +
            "    if (uCornerRadiusPx > 0.5 || uBorderPx > 0.5) {\n" +
            "        vec2 halfSize = uRectSizePx * 0.5;\n" +
            "        vec2 p = (vTexCoord - 0.5) * uRectSizePx;\n" +
            "        d = sdRoundedBox(p, halfSize, uCornerRadiusPx);\n" +
            "        if (d > 1.0) discard;\n" +
            "        alpha = 1.0 - smoothstep(-0.75, 0.75, d);\n" +
            "        if (uBorderPx > 0.5) {\n" +
            "            borderMix = smoothstep(-uBorderPx - 0.75, -uBorderPx + 0.75, d);\n" +
            "        }\n" +
            "    }\n" +
            "    float ix = (vTexCoord.x - 0.5) * uScale.x + 0.5;\n" +
            "    float iy = ((1.0 - vTexCoord.y) - 0.5) * uScale.y + 0.5;\n" +
            "    if (uMirror > 0.5) ix = 1.0 - ix;\n" +
            "    float u = ix;\n" +
            "    float v = iy;\n" +
            "    if (uSensorRot > 225.0) {\n" +
            "        u = 1.0 - iy;\n" +
            "        v = ix;\n" +
            "    } else if (uSensorRot > 135.0) {\n" +
            "        u = 1.0 - ix;\n" +
            "        v = 1.0 - iy;\n" +
            "    } else if (uSensorRot > 45.0) {\n" +
            "        u = iy;\n" +
            "        v = 1.0 - ix;\n" +
            "    }\n" +
            "    float s = mix(uCrop.x, uCrop.y, clamp(u, 0.0, 1.0));\n" +
            "    float t = mix(uCrop.z, uCrop.w, clamp(v, 0.0, 1.0));\n" +
            "    vec4 texColor = texture2D(sTexture, vec2(s, t));\n" +
            "    vec3 finalRgb = texColor.rgb;\n" +
            "    if (uBorderPx > 0.5) {\n" +
            "        finalRgb = mix(texColor.rgb, vec3(0.0, 0.0, 0.0), borderMix);\n" +
            "    }\n" +
            "    gl_FragColor = vec4(finalRgb, alpha);\n" +
            "}\n";

    private static final float[] QUAD_TEXCOORDS = {
            0.0f, 0.0f,
            1.0f, 0.0f,
            0.0f, 1.0f,
            1.0f, 1.0f
    };

    private final HandlerThread glThread;
    private final Handler glHandler;

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLConfig eglConfig;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface pbufferSurface = EGL14.EGL_NO_SURFACE;
    private EGLSurface previewEglSurface = EGL14.EGL_NO_SURFACE;
    private EGLSurface recorderEglSurface = EGL14.EGL_NO_SURFACE;

    private int previewWidth = 1;
    private int previewHeight = 1;
    private int recorderWidth = 1080;
    private int recorderHeight = 1920;

    private int program = 0;
    private int aPositionLoc = -1;
    private int aTexCoordLoc = -1;
    private int uCropLoc = -1;
    private int uScaleLoc = -1;
    private int uSensorRotLoc = -1;
    private int uMirrorLoc = -1;
    private int uRectSizePxLoc = -1;
    private int uCornerRadiusPxLoc = -1;
    private int uBorderPxLoc = -1;

    private FloatBuffer vertexBuffer;
    private FloatBuffer texCoordBuffer;
    private final float[] tempVertices = new float[8];
    private final float[] stMatrixBack = new float[16];
    private final float[] stMatrixFront = new float[16];

    private int backTexId = 0;
    private int frontTexId = 0;
    private SurfaceTexture backSurfaceTexture;
    private SurfaceTexture frontSurfaceTexture;
    private Surface backInputSurface;
    private Surface frontInputSurface;

    private int backBufWidth = 1280;
    private int backBufHeight = 720;
    private int backSensorOrientation = 90;
    private boolean backHasFrame = false;

    private int frontBufWidth = 1280;
    private int frontBufHeight = 720;
    private int frontSensorOrientation = 270;
    private boolean frontHasFrame = false;

    private volatile LayoutMode layoutMode = LayoutMode.PIP;
    private volatile PipCorner pipCorner = PipCorner.TOP_LEFT;
    private volatile boolean swapCameras = false; // false: back=main/top, front=pip/bottom; true: swapped
    private volatile boolean mirrorFront = true;
    private volatile boolean recordingActive = false;
    private volatile boolean recordingPaused = false;
    private volatile boolean released = false;
    private volatile int previewSingleCameraOverride = 0; // 0 = normal dual/auto, 1 = back only, 2 = front only

    private VideoMirrorGLBridge.TimestampAligner recorderTimestampAligner = new VideoMirrorGLBridge.TimestampAligner();
    private final AtomicReference<PendingSnapshot> pendingSnapshot = new AtomicReference<>(null);

    private static class PendingSnapshot {
        final int width;
        final int height;
        final int singleCameraMode; // 0 = dual composite, 1 = back only, 2 = front only
        final SnapshotCallback callback;

        PendingSnapshot(int width, int height, int singleCameraMode, SnapshotCallback callback) {
            this.width = width;
            this.height = height;
            this.singleCameraMode = singleCameraMode;
            this.callback = callback;
        }
    }

    public DualCameraGLRenderer() {
        glThread = new HandlerThread("DualCameraGLThread");
        glThread.start();
        glHandler = new Handler(glThread.getLooper());

        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Throwable> initErr = new AtomicReference<>();
        glHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    initGL();
                }
                catch(Throwable t) {
                    initErr.set(t);
                    releaseGL();
                }
                finally {
                    latch.countDown();
                }
            }
        });

        try {
            if( !latch.await(5000, TimeUnit.MILLISECONDS) ) {
                release();
                throw new RuntimeException("Timed out initializing DualCameraGLRenderer");
            }
        }
        catch(InterruptedException e) {
            Thread.currentThread().interrupt();
            release();
            throw new RuntimeException("Interrupted initializing DualCameraGLRenderer", e);
        }

        if( initErr.get() != null ) {
            release();
            throw new RuntimeException("Failed to initialize DualCameraGLRenderer", initErr.get());
        }
    }

    public Surface configureBackInput(final int width, final int height, final int sensorOrientation) {
        runSyncOnGL(new Runnable() {
            @Override
            public void run() {
                backBufWidth = width;
                backBufHeight = height;
                backSensorOrientation = ((sensorOrientation % 360) + 360) % 360;
                backHasFrame = false;
                if( backSurfaceTexture != null ) {
                    backSurfaceTexture.setDefaultBufferSize(width, height);
                }
            }
        });
        return backInputSurface;
    }

    public Surface configureFrontInput(final int width, final int height, final int sensorOrientation) {
        runSyncOnGL(new Runnable() {
            @Override
            public void run() {
                frontBufWidth = width;
                frontBufHeight = height;
                frontSensorOrientation = ((sensorOrientation % 360) + 360) % 360;
                frontHasFrame = false;
                if( frontSurfaceTexture != null ) {
                    frontSurfaceTexture.setDefaultBufferSize(width, height);
                }
            }
        });
        return frontInputSurface;
    }

    public void setPreviewSurface(final Surface surface, final int width, final int height) {
        runSyncOnGL(new Runnable() {
            @Override
            public void run() {
            if( previewEglSurface != EGL14.EGL_NO_SURFACE ) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                EGL14.eglDestroySurface(eglDisplay, previewEglSurface);
                previewEglSurface = EGL14.EGL_NO_SURFACE;
            }
            if( surface != null && surface.isValid() && width > 0 && height > 0 ) {
                previewWidth = width;
                previewHeight = height;
                int[] attribs = { EGL14.EGL_NONE };
                previewEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attribs, 0);
                if( previewEglSurface == null ) {
                    previewEglSurface = EGL14.EGL_NO_SURFACE;
                }
            }
            }
        });
    }

    public void updatePreviewSize(final int width, final int height) {
        if( width <= 0 || height <= 0 )
            return;
        glHandler.post(new Runnable() {
            @Override
            public void run() {
                previewWidth = width;
                previewHeight = height;
            }
        });
    }

    public void startRecordingSurface(final Surface encoderSurface, final int width, final int height) {
        runSyncOnGL(new Runnable() {
            @Override
            public void run() {
                destroyRecorderSurfaceLocked();
                if( encoderSurface != null && encoderSurface.isValid() ) {
                    recorderWidth = width;
                    recorderHeight = height;
                    recorderTimestampAligner = new VideoMirrorGLBridge.TimestampAligner();
                    int[] attribs = { EGL14.EGL_NONE };
                    recorderEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, encoderSurface, attribs, 0);
                    recordingPaused = false;
                    recordingActive = (recorderEglSurface != null && recorderEglSurface != EGL14.EGL_NO_SURFACE);
                }
            }
        });
    }

    public void setRecordingPaused(boolean paused) {
        this.recordingPaused = paused;
    }

    public void stopRecordingSurface() {
        this.recordingActive = false;
        runSyncOnGL(new Runnable() {
            @Override
            public void run() {
                recordingActive = false;
                recordingPaused = false;
                destroyRecorderSurfaceLocked();
            }
        });
    }

    public void setLayoutMode(LayoutMode mode) {
        this.layoutMode = mode;
        requestRedraw();
    }

    public LayoutMode getLayoutMode() {
        return layoutMode;
    }

    public void setPipCorner(PipCorner corner) {
        this.pipCorner = corner;
        requestRedraw();
    }

    public PipCorner getPipCorner() {
        return pipCorner;
    }

    public void setSwapCameras(boolean swap) {
        this.swapCameras = swap;
        requestRedraw();
    }

    public boolean isSwapCameras() {
        return swapCameras;
    }

    public void setMirrorFront(boolean mirror) {
        this.mirrorFront = mirror;
        requestRedraw();
    }

    public boolean isMirrorFront() {
        return mirrorFront;
    }

    /** Captures the next composited frame at the requested resolution (e.g. 1080x1440 or 1080x1920). */
    public void captureSnapshot(int width, int height, SnapshotCallback callback) {
        pendingSnapshot.set(new PendingSnapshot(width, height, 0, callback));
        requestRedraw();
    }

    /** Captures a single active camera (used in 2-step sequential BeReal fallback mode). */
    public void captureSingleCameraSnapshot(boolean useFront, int width, int height, SnapshotCallback callback) {
        pendingSnapshot.set(new PendingSnapshot(width, height, useFront ? 2 : 1, callback));
        requestRedraw();
    }

    public void clearCameraFrameState(final boolean isFront) {
        runSyncOnGL(new Runnable() {
            @Override
            public void run() {
                if( isFront ) frontHasFrame = false;
                else backHasFrame = false;
            }
        });
    }

    /** Forces the live preview to display only one camera (1=back, 2=front) or normal dual view (0).
     *  Used during BeReal Jeda (delayed) mode so the user gets a clear full-screen view of Camera 2
     *  while framing/posing for the second shot even when both cameras are streaming concurrently.
     */
    public void setPreviewSingleCameraOverride(int mode) {
        this.previewSingleCameraOverride = mode;
        requestRedraw();
    }

    /** Returns normalized [left, top, right, bottom] (0..1, top-down) of the PiP card for hit testing. */
    public float[] getPipNormalizedRect(int viewW, int viewH) {
        if( layoutMode != LayoutMode.PIP || viewW <= 0 || viewH <= 0 ) {
            return null;
        }
        float pipWFrac = 0.30f;
        float pipW = viewW * pipWFrac;
        float pipH = pipW * (4.0f / 3.0f); // classic 3:4 portrait BeReal card
        float pipHFrac = Math.min(0.45f, pipH / (float) viewH);
        float marginX = 0.045f;
        float marginYTop = 0.13f; // leave space below top controls
        float marginYBottom = 0.18f; // leave space above bottom shutter bar

        float left, top;
        switch( pipCorner ) {
            case TOP_RIGHT:
                left = 1.0f - marginX - pipWFrac;
                top = marginYTop;
                break;
            case BOTTOM_LEFT:
                left = marginX;
                top = 1.0f - marginYBottom - pipHFrac;
                break;
            case BOTTOM_RIGHT:
                left = 1.0f - marginX - pipWFrac;
                top = 1.0f - marginYBottom - pipHFrac;
                break;
            case TOP_LEFT:
            default:
                left = marginX;
                top = marginYTop;
                break;
        }
        return new float[]{left, top, left + pipWFrac, top + pipHFrac};
    }

    /** Computes PiP rect for saved photo/video (uses tighter clean BeReal margins without UI toolbar gaps). */
    private float[] getPipOutputNormalizedRect(int outW, int outH) {
        float pipWFrac = 0.30f;
        float pipW = outW * pipWFrac;
        float pipH = pipW * (4.0f / 3.0f);
        float pipHFrac = Math.min(0.45f, pipH / (float) outH);
        float marginX = 0.045f;
        float marginY = (marginX * outW) / (float) outH;

        float left, top;
        switch( pipCorner ) {
            case TOP_RIGHT:
                left = 1.0f - marginX - pipWFrac;
                top = marginY;
                break;
            case BOTTOM_LEFT:
                left = marginX;
                top = 1.0f - marginY - pipHFrac;
                break;
            case BOTTOM_RIGHT:
                left = 1.0f - marginX - pipWFrac;
                top = 1.0f - marginY - pipHFrac;
                break;
            case TOP_LEFT:
            default:
                left = marginX;
                top = marginY;
                break;
        }
        return new float[]{left, top, left + pipWFrac, top + pipHFrac};
    }

    private void requestRedraw() {
        if( released )
            return;
        glHandler.post(new Runnable() {
            @Override
            public void run() {
                if( !released ) {
                    renderAll(0L, false);
                }
            }
        });
    }

    @Override
    public void onFrameAvailable(SurfaceTexture st) {
        if( released )
            return;
        try {
            st.updateTexImage();
            long rawTs = st.getTimestamp();
            boolean isRecorderDriver;
            if( st == backSurfaceTexture ) {
                st.getTransformMatrix(stMatrixBack);
                backHasFrame = true;
                isRecorderDriver = true;
            }
            else if( st == frontSurfaceTexture ) {
                st.getTransformMatrix(stMatrixFront);
                frontHasFrame = true;
                isRecorderDriver = !backHasFrame;
            }
            else {
                isRecorderDriver = false;
            }
            renderAll(rawTs, isRecorderDriver);
        }
        catch(RuntimeException e) {
            if( MyDebug.LOG )
                Log.e(TAG, "Error in onFrameAvailable", e);
        }
    }

    private void renderAll(long rawTimestampNs, boolean isRecorderDriver) {
        if( !backHasFrame && !frontHasFrame )
            return;

        // 1. Render live preview
        if( previewEglSurface != EGL14.EGL_NO_SURFACE && previewWidth > 0 && previewHeight > 0 ) {
            if( EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext) ) {
                renderScene(previewWidth, previewHeight, true, previewSingleCameraOverride);
                EGL14.eglSwapBuffers(eglDisplay, previewEglSurface);
            }
        }

        // 2. Render to MediaRecorder surface at steady camera frame rate (30fps)
        if( isRecorderDriver && recordingActive && !recordingPaused && recorderEglSurface != EGL14.EGL_NO_SURFACE ) {
            if( EGL14.eglMakeCurrent(eglDisplay, recorderEglSurface, recorderEglSurface, eglContext) ) {
                renderScene(recorderWidth, recorderHeight, false, 0);
                long ptsNs = recorderTimestampAligner.alignToMonotonicNs(rawTimestampNs, System.nanoTime());
                EGLExt.eglPresentationTimeANDROID(eglDisplay, recorderEglSurface, ptsNs);
                EGL14.eglSwapBuffers(eglDisplay, recorderEglSurface);
            }
        }

        // 3. Fulfill high-res BeReal photo snapshot only when the required camera frame(s) are ready!
        PendingSnapshot snap = pendingSnapshot.get();
        if( snap != null ) {
            boolean ready;
            if( snap.singleCameraMode == 1 ) {
                ready = backHasFrame;
            }
            else if( snap.singleCameraMode == 2 ) {
                ready = frontHasFrame;
            }
            else {
                ready = backHasFrame && frontHasFrame;
            }
            if( ready && pendingSnapshot.compareAndSet(snap, null) ) {
                Bitmap bmp = renderOffscreenBitmap(snap.width, snap.height, snap.singleCameraMode);
                snap.callback.onSnapshotReady(bmp);
            }
        }
    }

    private void renderScene(int outW, int outH, boolean isPreview, int singleCameraMode) {
        GLES20.glViewport(0, 0, outW, outH);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(program);
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);

        if( singleCameraMode == 1 ) {
            drawCameraLayer(false, 0f, 0f, 1f, 1f, outW, outH, 0f, 0f);
            return;
        }
        else if( singleCameraMode == 2 ) {
            drawCameraLayer(true, 0f, 0f, 1f, 1f, outW, outH, 0f, 0f);
            return;
        }
        // If only one camera has frames (e.g. sequential BeReal fallback preview), show it full-screen
        if( backHasFrame && !frontHasFrame ) {
            drawCameraLayer(false, 0f, 0f, 1f, 1f, outW, outH, 0f, 0f);
            return;
        }
        if( frontHasFrame && !backHasFrame ) {
            drawCameraLayer(true, 0f, 0f, 1f, 1f, outW, outH, 0f, 0f);
            return;
        }

        boolean primaryIsFront = swapCameras;
        LayoutMode mode = layoutMode;

        if( mode == LayoutMode.SPLIT_VERTICAL ) {
            float dividerFrac = 2.0f / (float) Math.max(1, outH);
            // Top half: primary (default: front on top like Xiaomi Dual Video, or back on top)
            // In Xiaomi Dual Video, top is typically Front (or Back), bottom is the other; swap swaps them!
            drawCameraLayer(!primaryIsFront, 0f, 0f, 1f, 0.5f - dividerFrac * 0.5f, outW, outH, 0f, 0f);
            drawCameraLayer(primaryIsFront, 0f, 0.5f + dividerFrac * 0.5f, 1f, 1f, outW, outH, 0f, 0f);
        }
        else if( mode == LayoutMode.SPLIT_HORIZONTAL ) {
            float dividerFrac = 2.0f / (float) Math.max(1, outW);
            drawCameraLayer(primaryIsFront, 0f, 0f, 0.5f - dividerFrac * 0.5f, 1f, outW, outH, 0f, 0f);
            drawCameraLayer(!primaryIsFront, 0.5f + dividerFrac * 0.5f, 0f, 1f, 1f, outW, outH, 0f, 0f);
        }
        else {
            // PIP (BeReal style)
            // Full-screen background
            drawCameraLayer(primaryIsFront, 0f, 0f, 1f, 1f, outW, outH, 0f, 0f);
            // Rounded inset PiP card
            float[] pipRect = isPreview ? getPipNormalizedRect(outW, outH) : getPipOutputNormalizedRect(outW, outH);
            if( pipRect != null ) {
                float rectWpx = (pipRect[2] - pipRect[0]) * outW;
                float cornerRadiusPx = rectWpx * 0.11f;
                float borderPx = Math.max(3.0f, rectWpx * 0.018f);
                drawCameraLayer(!primaryIsFront, pipRect[0], pipRect[1], pipRect[2], pipRect[3], outW, outH, cornerRadiusPx, borderPx);
            }
        }
    }

    /** Draws one camera stream (front or back) into normalized top-down rect [left, top, right, bottom]. */
    private void drawCameraLayer(boolean useFront, float left, float top, float right, float bottom,
                                 int outW, int outH, float cornerRadiusPx, float borderPx) {
        if( useFront && !frontHasFrame )
            return;
        if( !useFront && !backHasFrame )
            return;

        int texId = useFront ? frontTexId : backTexId;
        float[] stMatrix = useFront ? stMatrixFront : stMatrixBack;
        int bufW = useFront ? frontBufWidth : backBufWidth;
        int bufH = useFront ? frontBufHeight : backBufHeight;
        int sensorRot = useFront ? frontSensorOrientation : backSensorOrientation;
        boolean mirror = useFront && mirrorFront;

        float[] crop = VideoMirrorGLBridge.extractCropBounds(stMatrix);

        float rectWpx = (right - left) * outW;
        float rectHpx = (bottom - top) * outH;
        float[] scale = computeCenterCropScale(bufW, bufH, sensorRot, rectWpx, rectHpx);

        // Convert top-down [0..1] rect into OpenGL NDC [-1..1] (bottom-up)
        float ndcLeft = left * 2.0f - 1.0f;
        float ndcRight = right * 2.0f - 1.0f;
        float ndcTop = 1.0f - top * 2.0f;
        float ndcBottom = 1.0f - bottom * 2.0f;

        tempVertices[0] = ndcLeft;  tempVertices[1] = ndcBottom;
        tempVertices[2] = ndcRight; tempVertices[3] = ndcBottom;
        tempVertices[4] = ndcLeft;  tempVertices[5] = ndcTop;
        tempVertices[6] = ndcRight; tempVertices[7] = ndcTop;
        vertexBuffer.clear();
        vertexBuffer.put(tempVertices).position(0);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);

        GLES20.glUniform4f(uCropLoc, crop[0], crop[1], crop[2], crop[3]);
        GLES20.glUniform2f(uScaleLoc, scale[0], scale[1]);
        GLES20.glUniform1f(uSensorRotLoc, (float) sensorRot);
        GLES20.glUniform1f(uMirrorLoc, mirror ? 1.0f : 0.0f);
        GLES20.glUniform2f(uRectSizePxLoc, rectWpx, rectHpx);
        GLES20.glUniform1f(uCornerRadiusPxLoc, cornerRadiusPx);
        GLES20.glUniform1f(uBorderPxLoc, borderPx);

        GLES20.glEnableVertexAttribArray(aPositionLoc);
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer);

        texCoordBuffer.position(0);
        GLES20.glEnableVertexAttribArray(aTexCoordLoc);
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

        GLES20.glDisableVertexAttribArray(aPositionLoc);
        GLES20.glDisableVertexAttribArray(aTexCoordLoc);
    }

    /** Computes aspect-fill (center-crop) UV scale factors [scaleX, scaleY] in upright space
     *  so the camera feed fills the destination rect cleanly without stretching or distortion.
     */
    public static float[] computeCenterCropScale(int bufW, int bufH, int sensorRot, float dstW, float dstH) {
        if( bufW <= 0 || bufH <= 0 || dstW <= 0f || dstH <= 0f ) {
            return new float[]{1.0f, 1.0f};
        }
        int rot = ((sensorRot % 360) + 360) % 360;
        float uprightW = (rot == 90 || rot == 270) ? (float) bufH : (float) bufW;
        float uprightH = (rot == 90 || rot == 270) ? (float) bufW : (float) bufH;

        float srcAspect = uprightW / uprightH;
        float dstAspect = dstW / dstH;

        if( srcAspect > dstAspect ) {
            // Source is wider than destination -> crop left/right
            return new float[]{dstAspect / srcAspect, 1.0f};
        }
        else {
            // Source is taller than destination -> crop top/bottom
            return new float[]{1.0f, srcAspect / dstAspect};
        }
    }

    private Bitmap renderOffscreenBitmap(int width, int height, int singleCameraMode) {
        if( !makeIdleContextCurrent() ) {
            return null;
        }
        int[] fboIds = new int[1];
        int[] texIds = new int[1];
        GLES20.glGenFramebuffers(1, fboIds, 0);
        GLES20.glGenTextures(1, texIds, 0);

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[0]);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[0]);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, texIds[0], 0);

        renderScene(width, height, false, singleCameraMode);
        GLES20.glFinish();

        ByteBuffer pixelBuf = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder());
        GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixelBuf);

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glDeleteTextures(1, texIds, 0);
        GLES20.glDeleteFramebuffers(1, fboIds, 0);

        // glReadPixels returns rows bottom-to-top; flip vertically into Bitmap
        byte[] raw = new byte[width * height * 4];
        pixelBuf.position(0);
        pixelBuf.get(raw);
        byte[] flipped = new byte[raw.length];
        int rowBytes = width * 4;
        for(int y = 0; y < height; y++) {
            System.arraycopy(raw, (height - 1 - y) * rowBytes, flipped, y * rowBytes, rowBytes);
        }

        Bitmap bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        bmp.copyPixelsFromBuffer(ByteBuffer.wrap(flipped));
        return bmp;
    }

    private void initGL() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if( eglDisplay == EGL14.EGL_NO_DISPLAY ) {
            throw new RuntimeException("Unable to get EGL14 display");
        }
        int[] version = new int[2];
        if( !EGL14.eglInitialize(eglDisplay, version, 0, version, 1) ) {
            throw new RuntimeException("Unable to initialize EGL14");
        }

        eglConfig = chooseWindowConfig();
        if( eglConfig == null ) {
            throw new RuntimeException("Unable to find suitable EGLConfig");
        }

        int[] ctxAttribs = { EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE };
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
        if( eglContext == null || eglContext == EGL14.EGL_NO_CONTEXT ) {
            throw new RuntimeException("Unable to create EGLContext");
        }

        // Try creating a 1x1 pbuffer surface for offscreen/idle context binding.
        // Note: On Qualcomm Adreno GPUs (e.g. Redmi Note 10 Pro Adreno 618), EGL_RECORDABLE_ANDROID
        // configs may not support PBUFFER_BIT; fall back cleanly to surfaceless context if needed.
        int[] pbufferAttribs = { EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE };
        pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufferAttribs, 0);
        if( pbufferSurface == null || pbufferSurface == EGL14.EGL_NO_SURFACE ) {
            pbufferSurface = EGL14.EGL_NO_SURFACE;
            EGL14.eglGetError(); // clear expected EGL_BAD_MATCH
        }

        if( !makeIdleContextCurrent() ) {
            // If pbufferSurface wasn't compatible, try surfaceless EGL_KHR_surfaceless_context
            if( pbufferSurface != EGL14.EGL_NO_SURFACE ) {
                EGL14.eglDestroySurface(eglDisplay, pbufferSurface);
                pbufferSurface = EGL14.EGL_NO_SURFACE;
            }
            if( !EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, eglContext) ) {
                // Last resort: recreate context using a guaranteed pbuffer+window config without EGL_RECORDABLE_ANDROID
                EGL14.eglDestroyContext(eglDisplay, eglContext);
                eglContext = EGL14.EGL_NO_CONTEXT;
                EGLConfig fallbackCfg = chooseConfigWithAttribs(new int[]{
                        EGL14.EGL_RED_SIZE, 8,
                        EGL14.EGL_GREEN_SIZE, 8,
                        EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                        EGL14.EGL_NONE
                });
                if( fallbackCfg == null ) {
                    throw new RuntimeException("Unable to bind EGL context on this GPU");
                }
                eglConfig = fallbackCfg;
                eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
                pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufferAttribs, 0);
                if( eglContext == null || eglContext == EGL14.EGL_NO_CONTEXT
                        || pbufferSurface == null || pbufferSurface == EGL14.EGL_NO_SURFACE
                        || !EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext) ) {
                    throw new RuntimeException("eglMakeCurrent failed for fallback pbuffer");
                }
            }
        }

        program = VideoMirrorGLBridge.createProgram(VERTEX_SHADER, FRAGMENT_SHADER);
        aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition");
        aTexCoordLoc = GLES20.glGetAttribLocation(program, "aTexCoord");
        uCropLoc = GLES20.glGetUniformLocation(program, "uCrop");
        uScaleLoc = GLES20.glGetUniformLocation(program, "uScale");
        uSensorRotLoc = GLES20.glGetUniformLocation(program, "uSensorRot");
        uMirrorLoc = GLES20.glGetUniformLocation(program, "uMirror");
        uRectSizePxLoc = GLES20.glGetUniformLocation(program, "uRectSizePx");
        uCornerRadiusPxLoc = GLES20.glGetUniformLocation(program, "uCornerRadiusPx");
        uBorderPxLoc = GLES20.glGetUniformLocation(program, "uBorderPx");

        vertexBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        texCoordBuffer = ByteBuffer.allocateDirect(QUAD_TEXCOORDS.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        texCoordBuffer.put(QUAD_TEXCOORDS).position(0);

        int[] textures = new int[2];
        GLES20.glGenTextures(2, textures, 0);
        backTexId = textures[0];
        frontTexId = textures[1];
        configureOesTexture(backTexId);
        configureOesTexture(frontTexId);

        backSurfaceTexture = new SurfaceTexture(backTexId);
        backSurfaceTexture.setDefaultBufferSize(backBufWidth, backBufHeight);
        backSurfaceTexture.setOnFrameAvailableListener(this, glHandler);
        backInputSurface = new Surface(backSurfaceTexture);

        frontSurfaceTexture = new SurfaceTexture(frontTexId);
        frontSurfaceTexture.setDefaultBufferSize(frontBufWidth, frontBufHeight);
        frontSurfaceTexture.setOnFrameAvailableListener(this, glHandler);
        frontInputSurface = new Surface(frontSurfaceTexture);
    }

    private void configureOesTexture(int texId) {
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    }

    private boolean makeIdleContextCurrent() {
        if( eglDisplay == EGL14.EGL_NO_DISPLAY || eglContext == EGL14.EGL_NO_CONTEXT ) {
            return false;
        }
        if( pbufferSurface != EGL14.EGL_NO_SURFACE ) {
            if( EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext) ) {
                return true;
            }
        }
        if( previewEglSurface != EGL14.EGL_NO_SURFACE ) {
            if( EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext) ) {
                return true;
            }
        }
        return EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, eglContext);
    }

    private EGLConfig chooseWindowConfig() {
        int[][] candidates = new int[][]{
                // 1. Ideal: RGBA8 + Window + Pbuffer + Recordable
                {
                        EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                        EGL_RECORDABLE_ANDROID, 1,
                        EGL14.EGL_NONE
                },
                // 2. Adreno-friendly: RGBA8 + Window + Recordable (no PBUFFER_BIT requirement)
                {
                        EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                        EGL_RECORDABLE_ANDROID, 1,
                        EGL14.EGL_NONE
                },
                // 3. RGB8 + Window + Recordable
                {
                        EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                        EGL_RECORDABLE_ANDROID, 1,
                        EGL14.EGL_NONE
                },
                // 4. RGBA8 + Window (without EGL_RECORDABLE_ANDROID)
                {
                        EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                        EGL14.EGL_NONE
                },
                // 5. Minimal GLES2 fallback
                {
                        EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_NONE
                }
        };
        for(int[] attribs : candidates) {
            EGLConfig cfg = chooseConfigWithAttribs(attribs);
            if( cfg != null )
                return cfg;
        }
        return null;
    }

    private EGLConfig chooseConfigWithAttribs(int[] attribList) {
        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        if( !EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, configs.length, numConfigs, 0) ) {
            EGL14.eglGetError();
            return null;
        }
        return numConfigs[0] > 0 ? configs[0] : null;
    }

    private void destroyRecorderSurfaceLocked() {
        if( recorderEglSurface != EGL14.EGL_NO_SURFACE ) {
            makeIdleContextCurrent();
            EGL14.eglDestroySurface(eglDisplay, recorderEglSurface);
            recorderEglSurface = EGL14.EGL_NO_SURFACE;
        }
    }

    private void runSyncOnGL(final Runnable task) {
        if( released )
            return;
        final CountDownLatch latch = new CountDownLatch(1);
        boolean posted = glHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if( !released ) {
                        task.run();
                    }
                }
                finally {
                    latch.countDown();
                }
            }
        });
        if( posted ) {
            try {
                latch.await(2500, TimeUnit.MILLISECONDS);
            }
            catch(InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public void release() {
        if( released )
            return;
        released = true;
        recordingActive = false;
        final CountDownLatch latch = new CountDownLatch(1);
        boolean posted = glHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    releaseGL();
                }
                finally {
                    latch.countDown();
                }
            }
        });
        if( posted ) {
            try {
                latch.await(2500, TimeUnit.MILLISECONDS);
            }
            catch(InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        glThread.quitSafely();
    }

    private void releaseGL() {
        if( backSurfaceTexture != null ) {
            try { backSurfaceTexture.setOnFrameAvailableListener(null); } catch(Exception ignored) {}
        }
        if( frontSurfaceTexture != null ) {
            try { frontSurfaceTexture.setOnFrameAvailableListener(null); } catch(Exception ignored) {}
        }
        if( backInputSurface != null ) { backInputSurface.release(); backInputSurface = null; }
        if( frontInputSurface != null ) { frontInputSurface.release(); frontInputSurface = null; }
        if( backSurfaceTexture != null ) { backSurfaceTexture.release(); backSurfaceTexture = null; }
        if( frontSurfaceTexture != null ) { frontSurfaceTexture.release(); frontSurfaceTexture = null; }

        if( eglDisplay != EGL14.EGL_NO_DISPLAY ) {
            if( makeIdleContextCurrent() ) {
                if( backTexId != 0 || frontTexId != 0 ) {
                    GLES20.glDeleteTextures(2, new int[]{backTexId, frontTexId}, 0);
                    backTexId = 0;
                    frontTexId = 0;
                }
                if( program != 0 ) {
                    GLES20.glDeleteProgram(program);
                    program = 0;
                }
            }
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if( recorderEglSurface != EGL14.EGL_NO_SURFACE ) {
                EGL14.eglDestroySurface(eglDisplay, recorderEglSurface);
                recorderEglSurface = EGL14.EGL_NO_SURFACE;
            }
            if( previewEglSurface != EGL14.EGL_NO_SURFACE ) {
                EGL14.eglDestroySurface(eglDisplay, previewEglSurface);
                previewEglSurface = EGL14.EGL_NO_SURFACE;
            }
            if( pbufferSurface != EGL14.EGL_NO_SURFACE ) {
                EGL14.eglDestroySurface(eglDisplay, pbufferSurface);
                pbufferSurface = EGL14.EGL_NO_SURFACE;
            }
            if( eglContext != EGL14.EGL_NO_CONTEXT ) {
                EGL14.eglDestroyContext(eglDisplay, eglContext);
                eglContext = EGL14.EGL_NO_CONTEXT;
            }
            EGL14.eglTerminate(eglDisplay);
            eglDisplay = EGL14.EGL_NO_DISPLAY;
        }
    }
}
