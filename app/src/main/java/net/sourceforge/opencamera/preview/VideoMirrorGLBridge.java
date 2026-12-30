package net.sourceforge.opencamera.preview;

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

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Real-time hardware-accelerated OpenGL ES bridge that mirrors Camera2 video frames
 *  before submitting them to MediaRecorder's input Surface.
 */
public class VideoMirrorGLBridge implements SurfaceTexture.OnFrameAvailableListener {
    private static final String TAG = "VideoMirrorGLBridge";
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    private static final String VERTEX_SHADER =
            "attribute vec4 aPosition;\n" +
            "attribute vec2 aTexCoord;\n" +
            "varying vec2 vTexCoord;\n" +
            "void main() {\n" +
            "    gl_Position = aPosition;\n" +
            "    vTexCoord = aTexCoord;\n" +
            "}\n";

    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "varying vec2 vTexCoord;\n" +
            "uniform samplerExternalOES sTexture;\n" +
            "uniform vec4 uCrop;\n" +
            "uniform float uFlipX;\n" +
            "uniform float uFlipY;\n" +
            "void main() {\n" +
            "    vec2 uv = vTexCoord;\n" +
            "    if (uFlipX > 0.5) uv.x = 1.0 - uv.x;\n" +
            "    if (uFlipY > 0.5) uv.y = 1.0 - uv.y;\n" +
            "    float s = mix(uCrop.x, uCrop.y, uv.x);\n" +
            "    float t = mix(uCrop.z, uCrop.w, 1.0 - uv.y);\n" +
            "    gl_FragColor = texture2D(sTexture, vec2(s, t));\n" +
            "}\n";

    private static final float[] FULL_QUAD_VERTICES = {
            -1.0f, -1.0f,
             1.0f, -1.0f,
            -1.0f,  1.0f,
             1.0f,  1.0f
    };

    private static final float[] FULL_QUAD_TEXCOORDS = {
            0.0f, 0.0f,
            1.0f, 0.0f,
            0.0f, 1.0f,
            1.0f, 1.0f
    };

    private final Surface encoderSurface;
    private final int width;
    private final int height;
    private final boolean flipX;
    private final boolean flipY;

    private final HandlerThread glThread;
    private final Handler glHandler;

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;

    private int program = 0;
    private int aPositionLoc = -1;
    private int aTexCoordLoc = -1;
    private int uCropLoc = -1;
    private int uFlipXLoc = -1;
    private int uFlipYLoc = -1;
    private int oesTexId = 0;

    private FloatBuffer vertexBuffer;
    private FloatBuffer texCoordBuffer;
    private final float[] stMatrix = new float[16];

    private SurfaceTexture surfaceTexture;
    private Surface inputSurface;

    private volatile boolean drawingEnabled = false;
    private volatile boolean drawingStopped = false;
    private volatile boolean paused = false;
    private volatile boolean released = false;

    private final TimestampAligner timestampAligner = new TimestampAligner();

    public VideoMirrorGLBridge(Surface encoderSurface, int width, int height, boolean flipX, boolean flipY) {
        if( MyDebug.LOG ) {
            Log.d(TAG, "new VideoMirrorGLBridge: " + width + "x" + height + " flipX=" + flipX + " flipY=" + flipY);
        }
        this.encoderSurface = encoderSurface;
        this.width = width;
        this.height = height;
        this.flipX = flipX;
        this.flipY = flipY;

        this.glThread = new HandlerThread("VideoMirrorGLThread");
        this.glThread.start();
        this.glHandler = new Handler(this.glThread.getLooper());

        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Throwable> initError = new AtomicReference<>();

        this.glHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    initGL();
                }
                catch(Throwable t) {
                    initError.set(t);
                    releaseGLResources();
                }
                finally {
                    latch.countDown();
                }
            }
        });

        try {
            if( !latch.await(5000, TimeUnit.MILLISECONDS) ) {
                release();
                throw new RuntimeException("Timed out initializing VideoMirrorGLBridge");
            }
        }
        catch(InterruptedException e) {
            Thread.currentThread().interrupt();
            release();
            throw new RuntimeException("Interrupted initializing VideoMirrorGLBridge", e);
        }

        Throwable error = initError.get();
        if( error != null ) {
            release();
            throw new RuntimeException("Failed to initialize VideoMirrorGLBridge", error);
        }
    }

    public Surface getInputSurface() {
        return inputSurface;
    }

    public void startDrawing() {
        if( MyDebug.LOG )
            Log.d(TAG, "startDrawing");
        this.drawingEnabled = true;
    }

    public void setPaused(boolean paused) {
        if( MyDebug.LOG )
            Log.d(TAG, "setPaused: " + paused);
        this.paused = paused;
    }

    /** Stops submitting new frames to the encoder Surface and waits for any in-flight
     *  render to finish. Safe to call right before MediaRecorder.stop().
     */
    public void stopDrawing() {
        if( MyDebug.LOG )
            Log.d(TAG, "stopDrawing");
        this.drawingStopped = true;
        if( released )
            return;
        final CountDownLatch latch = new CountDownLatch(1);
        boolean posted = glHandler.post(new Runnable() {
            @Override
            public void run() {
                drawingStopped = true;
                latch.countDown();
            }
        });
        if( posted ) {
            try {
                latch.await(1500, TimeUnit.MILLISECONDS);
            }
            catch(InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public void release() {
        if( MyDebug.LOG )
            Log.d(TAG, "release");
        if( released )
            return;
        released = true;
        drawingStopped = true;

        final CountDownLatch latch = new CountDownLatch(1);
        boolean posted = glHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    releaseGLResources();
                }
                finally {
                    latch.countDown();
                }
            }
        });
        if( posted ) {
            try {
                latch.await(2000, TimeUnit.MILLISECONDS);
            }
            catch(InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        glThread.quitSafely();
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

        EGLConfig eglConfig = chooseConfig(true);
        if( eglConfig == null ) {
            eglConfig = chooseConfig(false);
        }
        if( eglConfig == null ) {
            throw new RuntimeException("Unable to find suitable EGLConfig");
        }

        int[] contextAttribs = {
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                EGL14.EGL_NONE
        };
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0);
        if( eglContext == null || eglContext == EGL14.EGL_NO_CONTEXT ) {
            throw new RuntimeException("Unable to create EGL context");
        }

        int[] surfaceAttribs = {
                EGL14.EGL_NONE
        };
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, encoderSurface, surfaceAttribs, 0);
        if( eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE ) {
            throw new RuntimeException("Unable to create EGL window surface");
        }

        if( !EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext) ) {
            throw new RuntimeException("eglMakeCurrent failed");
        }

        program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER);
        aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition");
        aTexCoordLoc = GLES20.glGetAttribLocation(program, "aTexCoord");
        uCropLoc = GLES20.glGetUniformLocation(program, "uCrop");
        uFlipXLoc = GLES20.glGetUniformLocation(program, "uFlipX");
        uFlipYLoc = GLES20.glGetUniformLocation(program, "uFlipY");

        vertexBuffer = ByteBuffer.allocateDirect(FULL_QUAD_VERTICES.length * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer();
        vertexBuffer.put(FULL_QUAD_VERTICES).position(0);

        texCoordBuffer = ByteBuffer.allocateDirect(FULL_QUAD_TEXCOORDS.length * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer();
        texCoordBuffer.put(FULL_QUAD_TEXCOORDS).position(0);

        int[] textures = new int[1];
        GLES20.glGenTextures(1, textures, 0);
        oesTexId = textures[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        surfaceTexture = new SurfaceTexture(oesTexId);
        surfaceTexture.setDefaultBufferSize(width, height);
        surfaceTexture.setOnFrameAvailableListener(this, glHandler);
        inputSurface = new Surface(surfaceTexture);
    }

    private EGLConfig chooseConfig(boolean withAlpha) {
        int[] attribList = withAlpha ? new int[]{
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
        } : new int[]{
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        if( !EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, configs.length, numConfigs, 0) ) {
            return null;
        }
        return numConfigs[0] > 0 ? configs[0] : null;
    }

    @Override
    public void onFrameAvailable(SurfaceTexture st) {
        if( released )
            return;
        try {
            st.updateTexImage();
            if( !drawingEnabled || drawingStopped || paused ) {
                return;
            }
            st.getTransformMatrix(stMatrix);

            float[] crop = extractCropBounds(stMatrix);

            GLES20.glViewport(0, 0, width, height);
            GLES20.glUseProgram(program);

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId);

            GLES20.glUniform4f(uCropLoc, crop[0], crop[1], crop[2], crop[3]);
            GLES20.glUniform1f(uFlipXLoc, flipX ? 1.0f : 0.0f);
            GLES20.glUniform1f(uFlipYLoc, flipY ? 1.0f : 0.0f);

            vertexBuffer.position(0);
            GLES20.glEnableVertexAttribArray(aPositionLoc);
            GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer);

            texCoordBuffer.position(0);
            GLES20.glEnableVertexAttribArray(aTexCoordLoc);
            GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer);

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

            GLES20.glDisableVertexAttribArray(aPositionLoc);
            GLES20.glDisableVertexAttribArray(aTexCoordLoc);

            long presentationTimeNs = timestampAligner.alignToMonotonicNs(st.getTimestamp(), System.nanoTime());
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, presentationTimeNs);
            EGL14.eglSwapBuffers(eglDisplay, eglSurface);
        }
        catch(RuntimeException e) {
            if( MyDebug.LOG )
                Log.e(TAG, "Error rendering mirrored frame", e);
        }
    }

    /** Extracts the raw buffer valid crop bounds [sMin, sMax, tMin, tMax] from a
     *  SurfaceTexture 4x4 transform matrix regardless of any buffer rotation or flip flags.
     */
    public static float[] extractCropBounds(float[] m) {
        float sMin = Float.POSITIVE_INFINITY;
        float sMax = Float.NEGATIVE_INFINITY;
        float tMin = Float.POSITIVE_INFINITY;
        float tMax = Float.NEGATIVE_INFINITY;

        for(int i = 0; i < 4; i++) {
            float u = (i & 1) != 0 ? 1.0f : 0.0f;
            float v = (i & 2) != 0 ? 1.0f : 0.0f;
            float s = m[0] * u + m[4] * v + m[12];
            float t = m[1] * u + m[5] * v + m[13];
            if( s < sMin ) sMin = s;
            if( s > sMax ) sMax = s;
            if( t < tMin ) tMin = t;
            if( t > tMax ) tMax = t;
        }
        if( !(sMax > sMin + 1e-4f) || !(tMax > tMin + 1e-4f) ) {
            return new float[]{0.0f, 1.0f, 0.0f, 1.0f};
        }
        return new float[]{sMin, sMax, tMin, tMax};
    }

    /** Aligns Camera2 SurfaceTexture timestamps (which may use CLOCK_BOOTTIME / elapsedRealtimeNanos,
     *  differing from CLOCK_MONOTONIC by hours of device sleep time) onto the CLOCK_MONOTONIC
     *  (System.nanoTime()) clock expected by MediaRecorder's GraphicBufferSource and AudioSource.
     *  Preserves exact sensor frame-to-frame deltas while keeping A/V sync and MP4 duration accurate.
     */
    public static final class TimestampAligner {
        private static final long MAX_DRIFT_NS = 5_000_000_000L; // 5s safety re-anchor threshold
        private boolean hasOffset = false;
        private long clockOffsetNs = 0L;
        private long lastRawTsNs = -1L;
        private long lastOutTsNs = -1L;

        public long alignToMonotonicNs(long rawTimestampNs, long monoNowNs) {
            long outNs;
            if( rawTimestampNs > 0L ) {
                if( !hasOffset ) {
                    clockOffsetNs = monoNowNs - rawTimestampNs;
                    hasOffset = true;
                }
                if( lastRawTsNs >= 0L && rawTimestampNs <= lastRawTsNs ) {
                    outNs = monoNowNs;
                }
                else {
                    outNs = rawTimestampNs + clockOffsetNs;
                    if( Math.abs(outNs - monoNowNs) > MAX_DRIFT_NS ) {
                        clockOffsetNs = monoNowNs - rawTimestampNs;
                        outNs = monoNowNs;
                    }
                }
                lastRawTsNs = rawTimestampNs;
            }
            else {
                outNs = monoNowNs;
            }
            if( lastOutTsNs >= 0L && outNs <= lastOutTsNs ) {
                outNs = lastOutTsNs + 1000L;
            }
            lastOutTsNs = outNs;
            return outNs;
        }
    }

    private void releaseGLResources() {
        if( surfaceTexture != null ) {
            try {
                surfaceTexture.setOnFrameAvailableListener(null);
            }
            catch(RuntimeException ignored) {
            }
        }
        if( inputSurface != null ) {
            inputSurface.release();
            inputSurface = null;
        }
        if( surfaceTexture != null ) {
            surfaceTexture.release();
            surfaceTexture = null;
        }
        if( eglDisplay != EGL14.EGL_NO_DISPLAY ) {
            if( eglContext != EGL14.EGL_NO_CONTEXT && eglSurface != EGL14.EGL_NO_SURFACE ) {
                EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext);
                if( oesTexId != 0 ) {
                    GLES20.glDeleteTextures(1, new int[]{oesTexId}, 0);
                    oesTexId = 0;
                }
                if( program != 0 ) {
                    GLES20.glDeleteProgram(program);
                    program = 0;
                }
            }
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if( eglSurface != EGL14.EGL_NO_SURFACE ) {
                EGL14.eglDestroySurface(eglDisplay, eglSurface);
                eglSurface = EGL14.EGL_NO_SURFACE;
            }
            if( eglContext != EGL14.EGL_NO_CONTEXT ) {
                EGL14.eglDestroyContext(eglDisplay, eglContext);
                eglContext = EGL14.EGL_NO_CONTEXT;
            }
            EGL14.eglTerminate(eglDisplay);
            eglDisplay = EGL14.EGL_NO_DISPLAY;
        }
    }

    public static int createProgram(String vertexSource, String fragmentSource) {
        int vertexShader = loadShader(GLES20.GL_VERTEX_SHADER, vertexSource);
        int fragmentShader = loadShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource);
        int prog = GLES20.glCreateProgram();
        GLES20.glAttachShader(prog, vertexShader);
        GLES20.glAttachShader(prog, fragmentShader);
        GLES20.glLinkProgram(prog);
        int[] linkStatus = new int[1];
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0);
        GLES20.glDeleteShader(vertexShader);
        GLES20.glDeleteShader(fragmentShader);
        if( linkStatus[0] != GLES20.GL_TRUE ) {
            String log = GLES20.glGetProgramInfoLog(prog);
            GLES20.glDeleteProgram(prog);
            throw new RuntimeException("Could not link GL program: " + log);
        }
        return prog;
    }

    private static int loadShader(int shaderType, String source) {
        int shader = GLES20.glCreateShader(shaderType);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if( compiled[0] == 0 ) {
            String log = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new RuntimeException("Could not compile shader " + shaderType + ": " + log);
        }
        return shader;
    }
}
