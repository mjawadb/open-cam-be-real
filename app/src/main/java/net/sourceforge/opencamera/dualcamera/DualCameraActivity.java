package net.sourceforge.opencamera.dualcamera;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.camera2.params.TonemapCurve;
import android.media.MediaMetadataRetriever;
import android.media.MediaRecorder;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.preference.PreferenceManager;
import android.provider.MediaStore;
import android.util.Log;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowCompat;

import net.sourceforge.opencamera.MyDebug;
import net.sourceforge.opencamera.PreferenceKeys;
import net.sourceforge.opencamera.R;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Dedicated Xiaomi-style Dual Video & simultaneous BeReal Dual Photo activity
 *  using the proven concurrent-safe Camera2 pipeline (<=1440x1080 single surface per camera).
 *  For full native Open Camera Camera2 API BeReal photos, use the BeReal toggle directly in MainActivity!
 */
public class DualCameraActivity extends AppCompatActivity {
    private static final String TAG = "DualCameraActivity";

    public static final String EXTRA_INITIAL_MODE = "dual_initial_mode";
    public static final int MODE_BEREAL = 0;
    public static final int MODE_DUAL_VIDEO = 1;

    private static final String PREF_BEREAL_TIMING = "dual_bereal_capture_timing";
    public static final int TIMING_INSTANT = 0;
    public static final int TIMING_DELAY_3S = 1;
    public static final int TIMING_MANUAL = 2;

    private static final int CTRL_TARGET_BOTH = 0;
    private static final int CTRL_TARGET_BACK = 1;
    private static final int CTRL_TARGET_FRONT = 2;

    private static final int[] WB_MODES = {
            CaptureRequest.CONTROL_AWB_MODE_AUTO,
            CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT,
            CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
            CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT,
            CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT
    };

    private static final int REQ_PERMISSIONS = 201;
    private static final int BEREAL_PHOTO_W = 1080;
    private static final int BEREAL_PHOTO_H = 1440;

    private TextureView previewTextureView;
    private View focusRingView;
    private View shutterFlashView;
    private View step1Card;
    private ImageView step1Thumb;
    private TextView countdownText;
    private TextView statusBadge;
    private TextView centerHint;
    private ImageButton btnBack;
    private ImageButton btnExposure;
    private ImageButton btnTopAeLock;
    private ImageButton btnMirror;
    private ImageButton btnLayout;
    private ImageButton btnSwap;

    private View controlsPanel;
    private TextView ctrlTargetBoth;
    private TextView ctrlTargetBack;
    private TextView ctrlTargetFront;
    private TextView ctrlReset;
    private SeekBar seekExposure;
    private TextView valExposure;
    private SeekBar seekZoom;
    private TextView valZoom;
    private TextView ctrlFlash;
    private TextView ctrlAeLock;
    private TextView ctrlWb;

    private View berealTimingBar;
    private TextView timingInstantBtn;
    private TextView timingDelay3sBtn;
    private TextView timingManualBtn;
    private TextView tabBeReal;
    private TextView tabDualVideo;
    private ImageButton btnGallery;
    private View shutterContainer;
    private View shutterRing;
    private View shutterInner;
    private TextView shutterLabel;
    private ImageButton btnPause;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private ExecutorService ioExecutor;

    private CameraManager cameraManager;
    private String backCameraId;
    private String frontCameraId;
    private CameraCharacteristics backCharacteristics;
    private CameraCharacteristics frontCharacteristics;
    private boolean backUsingFallbackBuilder = false;
    private boolean frontUsingFallbackBuilder = false;
    private int backSensorOrientation = 90;
    private int frontSensorOrientation = 270;
    private Size backStreamSize = new Size(1280, 720);
    private Size frontStreamSize = new Size(1280, 720);

    private Range<Integer> backAeRange = new Range<>(-12, 12);
    private float backAeStep = 1f / 3f;
    private Range<Integer> frontAeRange = new Range<>(-12, 12);
    private float frontAeStep = 1f / 3f;
    private Rect backActiveArray;
    private Rect frontActiveArray;
    private float backMaxZoom = 1.0f;
    private float frontMaxZoom = 1.0f;
    private boolean backFlashAvailable = false;
    private int backMaxAfRegions = 0;
    private int backMaxAeRegions = 0;
    private int frontMaxAfRegions = 0;
    private int frontMaxAeRegions = 0;

    private boolean controlsPanelOpen = false;
    private int controlTarget = CTRL_TARGET_BOTH;
    private float backExposureEv = 0.0f;
    private float frontExposureEv = 0.0f;
    private float backZoom = 1.0f;
    private float frontZoom = 1.0f;
    private int backWbIndex = 0;
    private int frontWbIndex = 0;
    private boolean backTorchOn = false;
    private boolean backAeLocked = false;
    private boolean frontAeLocked = false;
    private boolean updatingSeekBars = false;

    private CameraDevice backCameraDevice;
    private CameraDevice frontCameraDevice;
    private CameraCaptureSession backCaptureSession;
    private CameraCaptureSession frontCaptureSession;
    private CaptureRequest.Builder backPreviewBuilder;
    private CaptureRequest.Builder frontPreviewBuilder;

    private DualCameraGLRenderer glRenderer;
    private Surface previewSurface;
    private ScaleGestureDetector scaleGestureDetector;

    private int currentMode = MODE_DUAL_VIDEO;
    private int berealTimingMode = TIMING_INSTANT;
    private boolean concurrentSupported = true;
    private boolean isCapturingPhoto = false;
    private boolean isActivityResumed = false;

    private boolean step2Active = false;
    private boolean step1WasFront = false;
    private Bitmap step1Bitmap = null;
    private int countdownRemaining = 0;
    private Runnable pendingStep2Runnable = null;

    private MediaRecorder mediaRecorder;
    private boolean isRecording = false;
    private boolean isPaused = false;
    private long recordStartElapsedMs = 0L;
    private long recordAccumulatedMs = 0L;
    private Uri activeVideoUri;
    private String activeVideoPath;
    private ParcelFileDescriptor activeVideoPfd;

    private Uri lastSavedUri;
    private String lastSavedMimeType;

    private boolean touchStartedOnPip = false;
    private boolean isPinchZooming = false;
    private float touchDownX = 0f;
    private float touchDownY = 0f;

    private int primaryOpenRetries = 0;
    private static final int MAX_PRIMARY_OPEN_RETRIES = 4;

    private final Runnable timerRunnable = new Runnable() {
        @Override
        public void run() {
            if( isRecording ) {
                long totalMs = recordAccumulatedMs;
                if( !isPaused ) {
                    totalMs += (System.currentTimeMillis() - recordStartElapsedMs);
                }
                long secs = totalMs / 1000L;
                long mins = secs / 60L;
                long hrs = mins / 60L;
                String text;
                if( hrs > 0 ) {
                    text = String.format(Locale.US, "● %02d:%02d:%02d", hrs, mins % 60, secs % 60);
                }
                else {
                    text = String.format(Locale.US, "● %02d:%02d", mins, secs % 60);
                }
                if( isPaused ) {
                    text = "❚❚ " + text.substring(2);
                }
                statusBadge.setText(text);
                mainHandler.postDelayed(this, 250L);
            }
        }
    };

    private final Runnable hideFocusRingRunnable = new Runnable() {
        @Override
        public void run() {
            focusRingView.animate().alpha(0f).setDuration(250L).withEndAction(new Runnable() {
                @Override
                public void run() {
                    focusRingView.setVisibility(View.GONE);
                }
            }).start();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        setContentView(R.layout.activity_dual_camera);

        currentMode = getIntent().getIntExtra(EXTRA_INITIAL_MODE, MODE_DUAL_VIDEO);
        SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(this);
        berealTimingMode = sp.getInt(PREF_BEREAL_TIMING, TIMING_INSTANT);

        cameraManager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        ioExecutor = Executors.newSingleThreadExecutor();

        bindViews();
        initFocusRingDrawable();
        setupPinchZoomDetector();
        setupListeners();
        discoverCameras();

        updateModeUI();
        updateTimingUI();
        updateShutterUI();
        updateMirrorUI();
        updateLayoutIconUI();
        updateControlsPanelUI();
        updateStatusBadge();
    }

    private void bindViews() {
        previewTextureView = findViewById(R.id.dual_preview_texture);
        focusRingView = findViewById(R.id.dual_focus_ring);
        shutterFlashView = findViewById(R.id.dual_shutter_flash);
        step1Card = findViewById(R.id.dual_step1_card);
        step1Thumb = findViewById(R.id.dual_step1_thumb);
        countdownText = findViewById(R.id.dual_countdown_text);
        statusBadge = findViewById(R.id.dual_status_badge);
        centerHint = findViewById(R.id.dual_center_hint);
        btnBack = findViewById(R.id.dual_btn_back);
        btnExposure = findViewById(R.id.dual_btn_exposure);
        btnTopAeLock = findViewById(R.id.dual_btn_ae_lock);
        btnMirror = findViewById(R.id.dual_btn_mirror);
        btnLayout = findViewById(R.id.dual_btn_layout);
        btnSwap = findViewById(R.id.dual_btn_swap);

        controlsPanel = findViewById(R.id.dual_controls_panel);
        ctrlTargetBoth = findViewById(R.id.dual_ctrl_target_both);
        ctrlTargetBack = findViewById(R.id.dual_ctrl_target_back);
        ctrlTargetFront = findViewById(R.id.dual_ctrl_target_front);
        ctrlReset = findViewById(R.id.dual_ctrl_reset);
        seekExposure = findViewById(R.id.dual_seek_exposure);
        valExposure = findViewById(R.id.dual_val_exposure);
        seekZoom = findViewById(R.id.dual_seek_zoom);
        valZoom = findViewById(R.id.dual_val_zoom);
        ctrlFlash = findViewById(R.id.dual_ctrl_flash);
        ctrlAeLock = findViewById(R.id.dual_ctrl_aelock);
        ctrlWb = findViewById(R.id.dual_ctrl_wb);

        berealTimingBar = findViewById(R.id.dual_bereal_timing_bar);
        timingInstantBtn = findViewById(R.id.dual_timing_instant);
        timingDelay3sBtn = findViewById(R.id.dual_timing_delay3s);
        timingManualBtn = findViewById(R.id.dual_timing_manual);
        tabBeReal = findViewById(R.id.dual_tab_bereal);
        tabDualVideo = findViewById(R.id.dual_tab_video);
        btnGallery = findViewById(R.id.dual_btn_gallery);
        shutterContainer = findViewById(R.id.dual_shutter_container);
        shutterRing = findViewById(R.id.dual_shutter_ring);
        shutterInner = findViewById(R.id.dual_shutter_inner);
        shutterLabel = findViewById(R.id.dual_shutter_label);
        btnPause = findViewById(R.id.dual_btn_pause);
    }

    private void initFocusRingDrawable() {
        float dp = getResources().getDisplayMetrics().density;
        GradientDrawable ring = new GradientDrawable();
        ring.setShape(GradientDrawable.OVAL);
        ring.setColor(Color.TRANSPARENT);
        ring.setStroke((int) (2.5f * dp), Color.parseColor("#FFD60A"));
        focusRingView.setBackground(ring);
    }

    private void setupPinchZoomDetector() {
        scaleGestureDetector = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScaleBegin(@NonNull ScaleGestureDetector detector) {
                isPinchZooming = true;
                return true;
            }

            @Override
            public boolean onScale(@NonNull ScaleGestureDetector detector) {
                float factor = detector.getScaleFactor();
                boolean activeIsFront = isActiveMainCameraFront();
                if( activeIsFront ) {
                    float maxZ = Math.max(1.0f, Math.min(6.0f, frontMaxZoom));
                    frontZoom = Math.max(1.0f, Math.min(maxZ, frontZoom * factor));
                    applyCameraControls(true);
                }
                else {
                    float maxZ = Math.max(1.0f, Math.min(6.0f, backMaxZoom));
                    backZoom = Math.max(1.0f, Math.min(maxZ, backZoom * factor));
                    applyCameraControls(false);
                }
                updateControlsPanelUI();
                return true;
            }

            @Override
            public void onScaleEnd(@NonNull ScaleGestureDetector detector) {
                mainHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        isPinchZooming = false;
                    }
                }, 120L);
            }
        });
    }

    @SuppressLint("ClickableViewAccessibility")
    private void setupListeners() {
        btnBack.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if( step2Active ) {
                    cancelBeRealStep2(true);
                }
                else {
                    finish();
                }
            }
        });

        btnExposure.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                controlsPanelOpen = !controlsPanelOpen;
                updateControlsPanelUI();
            }
        });

        btnTopAeLock.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleAeLock(true);
            }
        });

        btnMirror.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if( glRenderer == null )
                    return;
                boolean next = !glRenderer.isMirrorFront();
                glRenderer.setMirrorFront(next);
                SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(DualCameraActivity.this);
                sp.edit().putBoolean(PreferenceKeys.VideoFrontCameraMirrorKey, next).apply();
                updateMirrorUI();
                showToast(next ? R.string.dual_mirror_on : R.string.dual_mirror_off);
            }
        });

        btnLayout.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if( glRenderer == null )
                    return;
                DualCameraGLRenderer.LayoutMode next;
                switch( glRenderer.getLayoutMode() ) {
                    case PIP:
                        next = DualCameraGLRenderer.LayoutMode.SPLIT_VERTICAL;
                        break;
                    case SPLIT_VERTICAL:
                        next = DualCameraGLRenderer.LayoutMode.SPLIT_HORIZONTAL;
                        break;
                    case SPLIT_HORIZONTAL:
                    default:
                        next = DualCameraGLRenderer.LayoutMode.PIP;
                        break;
                }
                glRenderer.setLayoutMode(next);
                updateLayoutIconUI();
                updateStatusBadge();
            }
        });

        btnSwap.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if( glRenderer == null || step2Active || isCapturingPhoto )
                    return;
                glRenderer.setSwapCameras(!glRenderer.isSwapCameras());
                if( !concurrentSupported ) {
                    reopenSequentialPreviewCamera();
                }
            }
        });

        ctrlTargetBoth.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                controlTarget = CTRL_TARGET_BOTH;
                updateControlsPanelUI();
            }
        });
        ctrlTargetBack.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                controlTarget = CTRL_TARGET_BACK;
                updateControlsPanelUI();
            }
        });
        ctrlTargetFront.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                controlTarget = CTRL_TARGET_FRONT;
                updateControlsPanelUI();
            }
        });

        ctrlReset.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if( controlTarget == CTRL_TARGET_BOTH || controlTarget == CTRL_TARGET_BACK ) {
                    backExposureEv = 0.0f;
                    backZoom = 1.0f;
                    backWbIndex = 0;
                    backTorchOn = false;
                    backAeLocked = false;
                    applyCameraControls(false);
                }
                if( controlTarget == CTRL_TARGET_BOTH || controlTarget == CTRL_TARGET_FRONT ) {
                    frontExposureEv = 0.0f;
                    frontZoom = 1.0f;
                    frontWbIndex = 0;
                    frontAeLocked = false;
                    applyCameraControls(true);
                }
                updateControlsPanelUI();
            }
        });

        seekExposure.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if( !fromUser || updatingSeekBars )
                    return;
                float ev = ((progress - 50) / 50.0f) * 2.0f;
                if( controlTarget == CTRL_TARGET_BOTH || controlTarget == CTRL_TARGET_BACK ) {
                    backExposureEv = ev;
                    applyCameraControls(false);
                }
                if( controlTarget == CTRL_TARGET_BOTH || controlTarget == CTRL_TARGET_FRONT ) {
                    frontExposureEv = ev;
                    applyCameraControls(true);
                }
                valExposure.setText(formatEv(ev));
                updateExposureIconHighlight();
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });

        seekZoom.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if( !fromUser || updatingSeekBars )
                    return;
                float frac = progress / 100.0f;
                float displayZoom = 1.0f;
                if( controlTarget == CTRL_TARGET_BOTH || controlTarget == CTRL_TARGET_BACK ) {
                    float maxZ = Math.max(1.0f, Math.min(6.0f, backMaxZoom));
                    backZoom = 1.0f + frac * (maxZ - 1.0f);
                    displayZoom = backZoom;
                    applyCameraControls(false);
                }
                if( controlTarget == CTRL_TARGET_BOTH || controlTarget == CTRL_TARGET_FRONT ) {
                    float maxZ = Math.max(1.0f, Math.min(6.0f, frontMaxZoom));
                    frontZoom = 1.0f + frac * (maxZ - 1.0f);
                    if( controlTarget == CTRL_TARGET_FRONT ) {
                        displayZoom = frontZoom;
                    }
                    applyCameraControls(true);
                }
                valZoom.setText(String.format(Locale.US, "%.1fx", displayZoom));
                updateExposureIconHighlight();
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });

        ctrlFlash.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if( !backFlashAvailable ) {
                    Toast.makeText(DualCameraActivity.this, "Flash tidak tersedia", Toast.LENGTH_SHORT).show();
                    return;
                }
                backTorchOn = !backTorchOn;
                applyCameraControls(false);
                updateControlsPanelUI();
            }
        });

        ctrlAeLock.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleAeLock(true);
            }
        });

        ctrlWb.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if( controlTarget == CTRL_TARGET_FRONT ) {
                    frontWbIndex = (frontWbIndex + 1) % WB_MODES.length;
                    applyCameraControls(true);
                }
                else if( controlTarget == CTRL_TARGET_BACK ) {
                    backWbIndex = (backWbIndex + 1) % WB_MODES.length;
                    applyCameraControls(false);
                }
                else {
                    int next = (backWbIndex + 1) % WB_MODES.length;
                    backWbIndex = next;
                    frontWbIndex = next;
                    applyCameraControls(false);
                    applyCameraControls(true);
                }
                updateControlsPanelUI();
            }
        });

        timingInstantBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setBeRealTimingMode(TIMING_INSTANT);
            }
        });
        timingDelay3sBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setBeRealTimingMode(TIMING_DELAY_3S);
            }
        });
        timingManualBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setBeRealTimingMode(TIMING_MANUAL);
            }
        });

        tabBeReal.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if( isRecording || step2Active || isCapturingPhoto || currentMode == MODE_BEREAL )
                    return;
                currentMode = MODE_BEREAL;
                if( glRenderer != null ) {
                    glRenderer.setLayoutMode(DualCameraGLRenderer.LayoutMode.PIP);
                }
                applyCameraControls(false);
                applyCameraControls(true);
                updateModeUI();
                updateTimingUI();
                updateShutterUI();
                updateLayoutIconUI();
                updateStatusBadge();
            }
        });

        tabDualVideo.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if( isRecording || step2Active || isCapturingPhoto || currentMode == MODE_DUAL_VIDEO )
                    return;
                currentMode = MODE_DUAL_VIDEO;
                if( glRenderer != null ) {
                    glRenderer.setLayoutMode(DualCameraGLRenderer.LayoutMode.SPLIT_VERTICAL);
                }
                applyCameraControls(false);
                applyCameraControls(true);
                updateModeUI();
                updateTimingUI();
                updateShutterUI();
                updateLayoutIconUI();
                updateStatusBadge();
                if( !concurrentSupported ) {
                    showCenterHint(getString(R.string.dual_video_not_supported_hw), 4000L);
                }
            }
        });

        shutterContainer.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if( currentMode == MODE_BEREAL ) {
                    if( step2Active && berealTimingMode == TIMING_MANUAL && !isCapturingPhoto ) {
                        captureBeRealStep2Now();
                    }
                    else if( !step2Active ) {
                        takeBeRealPhoto();
                    }
                }
                else {
                    if( isRecording ) {
                        stopDualVideoRecording(false);
                    }
                    else {
                        startDualVideoRecording();
                    }
                }
            }
        });

        btnPause.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if( step2Active ) {
                    cancelBeRealStep2(true);
                }
                else {
                    togglePauseRecording();
                }
            }
        });

        btnGallery.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openLastMediaInGallery();
            }
        });

        previewTextureView.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                scaleGestureDetector.onTouchEvent(event);
                if( isPinchZooming || event.getPointerCount() > 1 ) {
                    touchStartedOnPip = false;
                    return true;
                }
                if( glRenderer == null )
                    return false;
                int vw = v.getWidth();
                int vh = v.getHeight();
                if( vw <= 0 || vh <= 0 )
                    return false;
                float nx = event.getX() / (float) vw;
                float ny = event.getY() / (float) vh;

                switch( event.getActionMasked() ) {
                    case MotionEvent.ACTION_DOWN:
                        touchDownX = event.getX();
                        touchDownY = event.getY();
                        if( !step2Active && glRenderer.getLayoutMode() == DualCameraGLRenderer.LayoutMode.PIP ) {
                            float[] pip = glRenderer.getPipNormalizedRect(vw, vh);
                            if( pip != null && nx >= pip[0] && nx <= pip[2] && ny >= pip[1] && ny <= pip[3] ) {
                                touchStartedOnPip = true;
                                return true;
                            }
                        }
                        touchStartedOnPip = false;
                        return true;

                    case MotionEvent.ACTION_UP:
                        float dx = event.getX() - touchDownX;
                        float dy = event.getY() - touchDownY;
                        float distSq = dx * dx + dy * dy;
                        float tapThresholdPx = 24f * getResources().getDisplayMetrics().density;

                        if( touchStartedOnPip ) {
                            touchStartedOnPip = false;
                            if( distSq < tapThresholdPx * tapThresholdPx ) {
                                glRenderer.setSwapCameras(!glRenderer.isSwapCameras());
                            }
                            else {
                                DualCameraGLRenderer.PipCorner corner;
                                if( ny < 0.5f ) {
                                    corner = (nx < 0.5f)
                                            ? DualCameraGLRenderer.PipCorner.TOP_LEFT
                                            : DualCameraGLRenderer.PipCorner.TOP_RIGHT;
                                }
                                else {
                                    corner = (nx < 0.5f)
                                            ? DualCameraGLRenderer.PipCorner.BOTTOM_LEFT
                                            : DualCameraGLRenderer.PipCorner.BOTTOM_RIGHT;
                                }
                                glRenderer.setPipCorner(corner);
                            }
                            return true;
                        }
                        else if( distSq < tapThresholdPx * tapThresholdPx ) {
                            triggerTapToFocus(event.getX(), event.getY(), vw, vh);
                            return true;
                        }
                        return false;

                    case MotionEvent.ACTION_CANCEL:
                        touchStartedOnPip = false;
                        return false;
                }
                return true;
            }
        });

        previewTextureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(@NonNull SurfaceTexture surface, int width, int height) {
                previewSurface = new Surface(surface);
                if( glRenderer != null ) {
                    glRenderer.setPreviewSurface(previewSurface, width, height);
                }
                if( isActivityResumed && hasCameraPermission() ) {
                    startCameras();
                }
            }

            @Override
            public void onSurfaceTextureSizeChanged(@NonNull SurfaceTexture surface, int width, int height) {
                if( glRenderer != null ) {
                    glRenderer.updatePreviewSize(width, height);
                }
            }

            @Override
            public boolean onSurfaceTextureDestroyed(@NonNull SurfaceTexture surface) {
                if( glRenderer != null ) {
                    glRenderer.setPreviewSurface(null, 0, 0);
                }
                if( previewSurface != null ) {
                    previewSurface.release();
                    previewSurface = null;
                }
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(@NonNull SurfaceTexture surface) {
            }
        });
    }

    private boolean isActiveMainCameraFront() {
        if( step2Active ) {
            return !step1WasFront;
        }
        return glRenderer != null && glRenderer.isSwapCameras();
    }

    private void setBeRealTimingMode(int mode) {
        if( step2Active || isCapturingPhoto || berealTimingMode == mode )
            return;
        berealTimingMode = mode;
        SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(this);
        sp.edit().putInt(PREF_BEREAL_TIMING, mode).apply();
        updateTimingUI();
        updateStatusBadge();
    }

    private void discoverCameras() {
        if( cameraManager == null )
            return;
        try {
            if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ) {
                try {
                    Set<Set<String>> concurrentSets = cameraManager.getConcurrentCameraIds();
                    for(Set<String> idSet : concurrentSets) {
                        String foundBack = null;
                        String foundFront = null;
                        for(String id : idSet) {
                            try {
                                CameraCharacteristics chars = cameraManager.getCameraCharacteristics(id);
                                if( !hasUsableSurfaceTextureOutput(chars) )
                                    continue;
                                Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
                                if( facing != null ) {
                                    if( facing == CameraCharacteristics.LENS_FACING_BACK && foundBack == null ) {
                                        foundBack = id;
                                    }
                                    else if( facing == CameraCharacteristics.LENS_FACING_FRONT && foundFront == null ) {
                                        foundFront = id;
                                    }
                                }
                            }
                            catch(Exception e) {
                                Log.w(TAG, "Skipping concurrent camera id " + id, e);
                            }
                        }
                        if( foundBack != null && foundFront != null ) {
                            backCameraId = foundBack;
                            frontCameraId = foundFront;
                            break;
                        }
                    }
                }
                catch(Exception e) {
                    Log.w(TAG, "getConcurrentCameraIds failed, falling back to cameraIdList", e);
                }
            }

            if( backCameraId == null || frontCameraId == null ) {
                for(String id : cameraManager.getCameraIdList()) {
                    try {
                        CameraCharacteristics chars = cameraManager.getCameraCharacteristics(id);
                        if( !hasUsableSurfaceTextureOutput(chars) )
                            continue;
                        Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
                        if( facing == null )
                            continue;
                        if( facing == CameraCharacteristics.LENS_FACING_BACK && backCameraId == null ) {
                            backCameraId = id;
                        }
                        else if( facing == CameraCharacteristics.LENS_FACING_FRONT && frontCameraId == null ) {
                            frontCameraId = id;
                        }
                    }
                    catch(Exception e) {
                        Log.w(TAG, "Skipping camera id " + id, e);
                    }
                }
            }

            if( backCameraId != null ) {
                CameraCharacteristics c = cameraManager.getCameraCharacteristics(backCameraId);
                backCharacteristics = c;
                Integer ori = c.get(CameraCharacteristics.SENSOR_ORIENTATION);
                if( ori != null ) backSensorOrientation = ori;
                backStreamSize = chooseConcurrentSafeSize(c);
                Range<Integer> r = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
                if( r != null ) backAeRange = r;
                Rational step = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
                if( step != null && step.floatValue() > 0f ) backAeStep = step.floatValue();
                backActiveArray = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
                Float mz = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
                if( mz != null && mz >= 1.0f ) backMaxZoom = mz;
                Boolean flash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                backFlashAvailable = (flash != null && flash);
                Integer afReg = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
                backMaxAfRegions = (afReg != null) ? afReg : 0;
                Integer aeReg = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
                backMaxAeRegions = (aeReg != null) ? aeReg : 0;
            }
            if( frontCameraId != null ) {
                CameraCharacteristics c = cameraManager.getCameraCharacteristics(frontCameraId);
                frontCharacteristics = c;
                Integer ori = c.get(CameraCharacteristics.SENSOR_ORIENTATION);
                if( ori != null ) frontSensorOrientation = ori;
                frontStreamSize = chooseConcurrentSafeSize(c);
                Range<Integer> r = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
                if( r != null ) frontAeRange = r;
                Rational step = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
                if( step != null && step.floatValue() > 0f ) frontAeStep = step.floatValue();
                frontActiveArray = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
                Float mz = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
                if( mz != null && mz >= 1.0f ) frontMaxZoom = mz;
                Integer afReg = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
                frontMaxAfRegions = (afReg != null) ? afReg : 0;
                Integer aeReg = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
                frontMaxAeRegions = (aeReg != null) ? aeReg : 0;
            }
        }
        catch(Exception e) {
            Log.e(TAG, "Failed discovering cameras", e);
        }
    }

    private boolean hasUsableSurfaceTextureOutput(CameraCharacteristics chars) {
        if( chars == null )
            return false;
        StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if( map == null )
            return false;
        Size[] sizes = map.getOutputSizes(SurfaceTexture.class);
        return sizes != null && sizes.length > 0;
    }

    private Size chooseConcurrentSafeSize(CameraCharacteristics characteristics) {
        StreamConfigurationMap map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if( map == null )
            return new Size(1280, 720);
        Size[] sizes = map.getOutputSizes(SurfaceTexture.class);
        if( sizes == null || sizes.length == 0 )
            return new Size(1280, 720);

        Size best = null;
        int bestArea = -1;
        for(Size s : sizes) {
            if( s.getWidth() <= 1440 && s.getHeight() <= 1080 ) {
                int area = s.getWidth() * s.getHeight();
                if( area > bestArea ) {
                    bestArea = area;
                    best = s;
                }
            }
        }
        if( best != null )
            return best;
        best = sizes[0];
        for(Size s : sizes) {
            if( s.getWidth() * s.getHeight() < best.getWidth() * best.getHeight() ) {
                best = s;
            }
        }
        return best;
    }

    private boolean hasCameraPermission() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasAudioPermission() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    protected void onResume() {
        super.onResume();
        isActivityResumed = true;

        startCameraThread();
        if( glRenderer == null ) {
            try {
                glRenderer = new DualCameraGLRenderer();
                SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(this);
                boolean mirrorPref = sp.getBoolean(PreferenceKeys.VideoFrontCameraMirrorKey, true);
                glRenderer.setMirrorFront(mirrorPref);
                glRenderer.setLayoutMode(currentMode == MODE_DUAL_VIDEO
                        ? DualCameraGLRenderer.LayoutMode.SPLIT_VERTICAL
                        : DualCameraGLRenderer.LayoutMode.PIP);
                updateMirrorUI();
                updateLayoutIconUI();
            }
            catch(Throwable t) {
                Log.e(TAG, "Failed to initialize DualCameraGLRenderer", t);
                Throwable root = (t.getCause() != null) ? t.getCause() : t;
                Toast.makeText(this, "Dual Camera error: " + root.getMessage(), Toast.LENGTH_LONG).show();
                finish();
                return;
            }
        }
        if( previewTextureView.isAvailable() ) {
            if( previewSurface == null ) {
                previewSurface = new Surface(previewTextureView.getSurfaceTexture());
            }
            glRenderer.setPreviewSurface(previewSurface, previewTextureView.getWidth(), previewTextureView.getHeight());
        }

        if( !hasCameraPermission() ) {
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO},
                    REQ_PERMISSIONS);
            return;
        }
        if( backCameraId == null || frontCameraId == null ) {
            showToast(R.string.dual_cameras_unavailable);
            finish();
            return;
        }

        if( previewTextureView.isAvailable() ) {
            startCameras();
        }
    }

    @Override
    protected void onPause() {
        isActivityResumed = false;
        if( step2Active ) {
            cancelBeRealStep2(false);
        }
        if( isRecording ) {
            stopDualVideoRecording(true);
        }
        closeAllCameras();
        if( glRenderer != null ) {
            glRenderer.release();
            glRenderer = null;
        }
        if( previewSurface != null ) {
            previewSurface.release();
            previewSurface = null;
        }
        stopCameraThread();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if( ioExecutor != null ) {
            ioExecutor.shutdown();
            ioExecutor = null;
        }
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if( requestCode == REQ_PERMISSIONS ) {
            if( hasCameraPermission() && previewTextureView.isAvailable() ) {
                startCameras();
            }
            else if( !hasCameraPermission() ) {
                showToast(R.string.dual_cameras_unavailable);
                finish();
            }
        }
    }

    private void startCameraThread() {
        if( cameraThread == null ) {
            cameraThread = new HandlerThread("DualCameraThread");
            cameraThread.start();
            cameraHandler = new Handler(cameraThread.getLooper());
        }
    }

    private void stopCameraThread() {
        if( cameraThread != null ) {
            cameraThread.quitSafely();
            try {
                cameraThread.join(1500);
            }
            catch(InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            cameraThread = null;
            cameraHandler = null;
        }
    }

    @SuppressLint("MissingPermission")
    private void startCameras() {
        if( cameraHandler == null || glRenderer == null || backCameraId == null || frontCameraId == null )
            return;
        closeAllCameras();
        concurrentSupported = true;
        primaryOpenRetries = 0;
        openSingleCamera(false, new Runnable() {
            @Override
            public void run() {
                if( !isActivityResumed )
                    return;
                openSingleCamera(true, null);
            }
        });
    }

    @SuppressLint("MissingPermission")
    private void reopenSequentialPreviewCamera() {
        if( glRenderer == null )
            return;
        closeAllCameras();
        boolean showFront = glRenderer.isSwapCameras();
        glRenderer.clearCameraFrameState(!showFront);
        openSingleCamera(showFront, null);
    }

    @SuppressLint("MissingPermission")
    private void openSingleCamera(final boolean isFront, final Runnable onOpenedAndStreaming) {
        if( cameraManager == null || cameraHandler == null || glRenderer == null )
            return;
        final String camId = isFront ? frontCameraId : backCameraId;
        final Size size = isFront ? frontStreamSize : backStreamSize;
        final int sensorOri = isFront ? frontSensorOrientation : backSensorOrientation;

        final Surface targetSurface = isFront
                ? glRenderer.configureFrontInput(size.getWidth(), size.getHeight(), sensorOri)
                : glRenderer.configureBackInput(size.getWidth(), size.getHeight(), sensorOri);

        try {
            cameraManager.openCamera(camId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(@NonNull CameraDevice camera) {
                    if( !isActivityResumed ) {
                        camera.close();
                        return;
                    }
                    if( isFront ) frontCameraDevice = camera;
                    else backCameraDevice = camera;

                    createPreviewSession(camera, targetSurface, isFront, onOpenedAndStreaming);
                }

                @Override
                public void onDisconnected(@NonNull CameraDevice camera) {
                    camera.close();
                    if( isFront && frontCameraDevice == camera ) frontCameraDevice = null;
                    if( !isFront && backCameraDevice == camera ) backCameraDevice = null;
                }

                @Override
                public void onError(@NonNull CameraDevice camera, int error) {
                    Log.w(TAG, "Camera " + camId + " (front=" + isFront + ") error=" + error);
                    camera.close();
                    if( isFront && frontCameraDevice == camera ) frontCameraDevice = null;
                    if( !isFront && backCameraDevice == camera ) backCameraDevice = null;

                    if( !isFront && !step2Active && isActivityResumed && primaryOpenRetries < MAX_PRIMARY_OPEN_RETRIES ) {
                        primaryOpenRetries++;
                        mainHandler.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                if( isActivityResumed && backCameraDevice == null ) {
                                    openSingleCamera(false, onOpenedAndStreaming);
                                }
                            }
                        }, 300L * primaryOpenRetries);
                        return;
                    }

                    if( isFront && backCameraDevice != null && !step2Active ) {
                        concurrentSupported = false;
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                updateStatusBadge();
                                if( currentMode == MODE_DUAL_VIDEO ) {
                                    showCenterHint(getString(R.string.dual_video_not_supported_hw), 4000L);
                                }
                                else {
                                    showCenterHint(getString(R.string.dual_bereal_sequential_hint), 2500L);
                                }
                            }
                        });
                    }
                }
            }, cameraHandler);
        }
        catch(CameraAccessException | SecurityException | IllegalArgumentException e) {
            Log.w(TAG, "Exception opening camera " + camId + " (front=" + isFront + ")", e);
            if( !isFront && !step2Active && isActivityResumed && primaryOpenRetries < MAX_PRIMARY_OPEN_RETRIES ) {
                primaryOpenRetries++;
                mainHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if( isActivityResumed && backCameraDevice == null ) {
                            openSingleCamera(false, onOpenedAndStreaming);
                        }
                    }
                }, 300L * primaryOpenRetries);
                return;
            }
            if( isFront && backCameraDevice != null && !step2Active ) {
                concurrentSupported = false;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        updateStatusBadge();
                        if( currentMode == MODE_DUAL_VIDEO ) {
                            showCenterHint(getString(R.string.dual_video_not_supported_hw), 4000L);
                        }
                    }
                });
            }
        }
    }

    private void createPreviewSession(final CameraDevice camera, final Surface targetSurface,
                                      final boolean isFront, final Runnable onStarted) {
        try {
            if( isFront ) frontUsingFallbackBuilder = false;
            else backUsingFallbackBuilder = false;

            final CaptureRequest.Builder builder = createStyledVideoBuilder(camera, targetSurface, isFront);
            if( isFront ) frontPreviewBuilder = builder;
            else backPreviewBuilder = builder;

            camera.createCaptureSession(Collections.singletonList(targetSurface), new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(@NonNull CameraCaptureSession session) {
                    if( !isActivityResumed ) {
                        session.close();
                        return;
                    }
                    if( isFront ) frontCaptureSession = session;
                    else backCaptureSession = session;
                    try {
                        session.setRepeatingRequest(builder.build(), null, cameraHandler);
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                updateStatusBadge();
                            }
                        });
                        if( onStarted != null ) {
                            onStarted.run();
                        }
                    }
                    catch(CameraAccessException | IllegalArgumentException | IllegalStateException e) {
                        Log.w(TAG, "Styled repeating request rejected (front=" + isFront + "), falling back to baseline", e);
                        try {
                            if( isFront ) frontUsingFallbackBuilder = true;
                            else backUsingFallbackBuilder = true;
                            CaptureRequest.Builder fallback = createBaselinePreviewBuilder(camera, targetSurface, isFront);
                            if( isFront ) frontPreviewBuilder = fallback;
                            else backPreviewBuilder = fallback;
                            session.setRepeatingRequest(fallback.build(), null, cameraHandler);
                            mainHandler.post(new Runnable() {
                                @Override
                                public void run() {
                                    updateStatusBadge();
                                }
                            });
                            if( onStarted != null ) {
                                onStarted.run();
                            }
                        }
                        catch(CameraAccessException | IllegalStateException e2) {
                            Log.w(TAG, "Failed starting baseline repeating request (front=" + isFront + ")", e2);
                        }
                    }
                }

                @Override
                public void onConfigureFailed(@NonNull CameraCaptureSession session) {
                    Log.w(TAG, "CaptureSession configure failed (front=" + isFront + ")");
                    if( isFront && backCameraDevice != null && !step2Active ) {
                        concurrentSupported = false;
                        if( frontCameraDevice != null ) {
                            frontCameraDevice.close();
                            frontCameraDevice = null;
                        }
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                updateStatusBadge();
                                if( currentMode == MODE_DUAL_VIDEO ) {
                                    showCenterHint(getString(R.string.dual_video_not_supported_hw), 4000L);
                                }
                            }
                        });
                    }
                }
            }, cameraHandler);
        }
        catch(CameraAccessException | IllegalStateException e) {
            Log.w(TAG, "Failed creating capture session (front=" + isFront + ")", e);
        }
    }

    /** Creates a CaptureRequest.Builder using Open Camera's Camera2 video pipeline (TEMPLATE_RECORD + synced ISP looks),
     *  without touching stream sizes or output surfaces so concurrent dual camera stays 100% stable. */
    private CaptureRequest.Builder createStyledVideoBuilder(CameraDevice camera, Surface targetSurface, boolean isFront)
            throws CameraAccessException {
        CaptureRequest.Builder builder;
        try {
            builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
            builder.set(CaptureRequest.CONTROL_CAPTURE_INTENT, CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD);
        }
        catch(CameraAccessException | IllegalArgumentException e) {
            builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
        }
        builder.addTarget(targetSurface);
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);

        CameraCharacteristics chars = isFront ? frontCharacteristics : backCharacteristics;
        int preferredAf = (currentMode == MODE_BEREAL)
                ? CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                : CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO;
        int secondaryAf = (currentMode == MODE_BEREAL)
                ? CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                : CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE;
        if( supportsIntMode(chars, CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES, preferredAf) ) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, preferredAf);
        }
        else if( supportsIntMode(chars, CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES, secondaryAf) ) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, secondaryAf);
        }

        applyBuilderControls(builder, isFront);
        applyOpenCameraVideoLooks(builder, isFront);
        return builder;
    }

    private CaptureRequest.Builder createBaselinePreviewBuilder(CameraDevice camera, Surface targetSurface, boolean isFront)
            throws CameraAccessException {
        CaptureRequest.Builder builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
        builder.addTarget(targetSurface);
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
        applyBuilderControls(builder, isFront);
        return builder;
    }

    /** Syncs Open Camera's Camera2 video look preferences (Edge/Sharpness, Noise Reduction, Video Log/Flat/Gamma/sRGB/Rec.709,
     *  Color Effect, Anti-banding, Video Stabilization) safely with per-camera CameraCharacteristics guards. */
    private void applyOpenCameraVideoLooks(CaptureRequest.Builder builder, boolean isFront) {
        if( builder == null )
            return;
        boolean usingFallback = isFront ? frontUsingFallbackBuilder : backUsingFallbackBuilder;
        if( usingFallback )
            return;
        CameraCharacteristics chars = isFront ? frontCharacteristics : backCharacteristics;
        if( chars == null )
            return;
        try {
            SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(this);

            // 1. Color Effect
            String colorEffect = sp.getString(PreferenceKeys.ColorEffectPreferenceKey, "none");
            int effectMode = mapColorEffectPref(colorEffect);
            if( supportsIntMode(chars, CameraCharacteristics.CONTROL_AVAILABLE_EFFECTS, effectMode) ) {
                builder.set(CaptureRequest.CONTROL_EFFECT_MODE, effectMode);
            }

            // 2. Anti-banding
            String antibandingPref = sp.getString(PreferenceKeys.AntiBandingPreferenceKey, "auto");
            int antibandingMode = mapAntiBandingPref(antibandingPref);
            if( antibandingMode >= 0 && supportsIntMode(chars, CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES, antibandingMode) ) {
                builder.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, antibandingMode);
            }

            // 3. Video Stabilization (EIS / OIS) matching Camera2Settings.setStabilization
            boolean videoStab = sp.getBoolean(PreferenceKeys.VideoStabilizationPreferenceKey, false);
            if( videoStab && supportsIntMode(chars, CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) ) {
                builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON);
                if( supportsIntMode(chars, CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF) ) {
                    builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF);
                }
            }
            else if( supportsIntMode(chars, CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF) ) {
                builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
            }

            // 4. Edge Mode (Sharpness) matching Open Camera's preference_edge_mode
            String edgePref = sp.getString(PreferenceKeys.EdgeModePreferenceKey, "default");
            int edgeMode = mapEdgeModePref(edgePref);
            if( edgeMode >= 0 && supportsIntMode(chars, CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, edgeMode) ) {
                builder.set(CaptureRequest.EDGE_MODE, edgeMode);
            }

            // 5. Noise Reduction Mode matching Open Camera's preference_noise_reduction_mode
            String nrPref = sp.getString(PreferenceKeys.CameraNoiseReductionModePreferenceKey, "default");
            int nrMode = mapNoiseReductionPref(nrPref);
            if( nrMode >= 0 && supportsIntMode(chars, CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, nrMode) ) {
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, nrMode);
            }

            // 6. Video Log / Flat / Gamma / sRGB / Rec.709 Tonemap Profile matching Camera2Settings.setTonemapProfile
            String videoLog = sp.getString(PreferenceKeys.VideoLogPreferenceKey, "off");
            if( videoLog != null && !"off".equals(videoLog) ) {
                applyOpenCameraTonemapProfile(builder, chars, videoLog, sp);
            }
        }
        catch(Exception e) {
            Log.w(TAG, "Skipping optional Open Camera look key (front=" + isFront + ")", e);
        }
    }

    private void applyOpenCameraTonemapProfile(CaptureRequest.Builder builder, CameraCharacteristics chars,
                                               String videoLog, SharedPreferences sp) {
        boolean supportsPreset = supportsIntMode(chars, CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES,
                CaptureRequest.TONEMAP_MODE_PRESET_CURVE);
        boolean supportsContrast = supportsIntMode(chars, CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES,
                CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE);

        if( supportsPreset && "rec709".equals(videoLog) ) {
            builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_PRESET_CURVE);
            builder.set(CaptureRequest.TONEMAP_PRESET_CURVE, CaptureRequest.TONEMAP_PRESET_CURVE_REC709);
            return;
        }
        if( supportsPreset && "srgb".equals(videoLog) ) {
            builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_PRESET_CURVE);
            builder.set(CaptureRequest.TONEMAP_PRESET_CURVE, CaptureRequest.TONEMAP_PRESET_CURVE_SRGB);
            return;
        }
        if( !supportsContrast )
            return;

        Integer maxPtsObj = chars.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS);
        int maxPts = (maxPtsObj != null && maxPtsObj >= 16) ? Math.min(maxPtsObj, 64) : 32;
        float[] curveValues = null;

        switch( videoLog ) {
            case "rec709": {
                int n = Math.min(16, maxPts);
                curveValues = new float[2 * n];
                for(int i = 0; i < n; i++) {
                    float x = (float) i / (float) (n - 1);
                    float y = (x < 0.018f) ? (4.5f * x) : (float) (1.099 * Math.pow(x, 0.45) - 0.099);
                    curveValues[2 * i] = x;
                    curveValues[2 * i + 1] = Math.max(0f, Math.min(1f, y));
                }
                break;
            }
            case "srgb": {
                int n = Math.min(16, maxPts);
                curveValues = new float[2 * n];
                for(int i = 0; i < n; i++) {
                    float x = (float) i / (float) (n - 1);
                    float y = (x <= 0.0031308f) ? (12.92f * x) : (float) (1.055 * Math.pow(x, 1.0 / 2.4) - 0.055);
                    curveValues[2 * i] = x;
                    curveValues[2 * i + 1] = Math.max(0f, Math.min(1f, y));
                }
                break;
            }
            case "fine":
            case "low":
            case "medium":
            case "strong":
            case "extra_strong": {
                float logA;
                switch( videoLog ) {
                    case "fine": logA = 10.0f; break;
                    case "low": logA = 32.0f; break;
                    case "medium": logA = 100.0f; break;
                    case "strong": logA = 224.0f; break;
                    default: logA = 500.0f; break;
                }
                curveValues = new float[2 * maxPts];
                double denom = Math.log1p(logA);
                for(int i = 0; i < maxPts; i++) {
                    float in = (float) i / (float) (maxPts - 1);
                    float out = (float) (Math.log1p(logA * in) / denom);
                    curveValues[2 * i] = in;
                    curveValues[2 * i + 1] = Math.max(0f, Math.min(1f, out));
                }
                break;
            }
            case "gamma": {
                float gamma = 2.2f;
                try {
                    gamma = Float.parseFloat(sp.getString(PreferenceKeys.VideoProfileGammaPreferenceKey, "2.2"));
                }
                catch(NumberFormatException ignored) {}
                if( gamma > 0.1f ) {
                    curveValues = new float[2 * maxPts];
                    for(int i = 0; i < maxPts; i++) {
                        float in = (float) i / (float) (maxPts - 1);
                        float out = (float) Math.pow(in, 1.0f / gamma);
                        curveValues[2 * i] = in;
                        curveValues[2 * i + 1] = Math.max(0f, Math.min(1f, out));
                    }
                }
                break;
            }
            default:
                break;
        }

        if( curveValues != null ) {
            builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE);
            builder.set(CaptureRequest.TONEMAP_CURVE, new TonemapCurve(curveValues, curveValues, curveValues));
        }
    }

    private static boolean supportsIntMode(CameraCharacteristics chars,
                                           CameraCharacteristics.Key<int[]> key,
                                           int targetMode) {
        if( chars == null )
            return false;
        int[] modes = chars.get(key);
        if( modes == null )
            return false;
        for(int m : modes) {
            if( m == targetMode )
                return true;
        }
        return false;
    }

    private static int mapColorEffectPref(String value) {
        if( value == null )
            return CameraMetadata.CONTROL_EFFECT_MODE_OFF;
        switch( value ) {
            case "mono": return CameraMetadata.CONTROL_EFFECT_MODE_MONO;
            case "negative": return CameraMetadata.CONTROL_EFFECT_MODE_NEGATIVE;
            case "solarize": return CameraMetadata.CONTROL_EFFECT_MODE_SOLARIZE;
            case "sepia": return CameraMetadata.CONTROL_EFFECT_MODE_SEPIA;
            case "posterize": return CameraMetadata.CONTROL_EFFECT_MODE_POSTERIZE;
            case "whiteboard": return CameraMetadata.CONTROL_EFFECT_MODE_WHITEBOARD;
            case "blackboard": return CameraMetadata.CONTROL_EFFECT_MODE_BLACKBOARD;
            case "aqua": return CameraMetadata.CONTROL_EFFECT_MODE_AQUA;
            default: return CameraMetadata.CONTROL_EFFECT_MODE_OFF;
        }
    }

    private static int mapAntiBandingPref(String value) {
        if( value == null )
            return -1;
        switch( value ) {
            case "off": return CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_OFF;
            case "50hz": return CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ;
            case "60hz": return CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_60HZ;
            case "auto": return CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO;
            default: return -1;
        }
    }

    private static int mapEdgeModePref(String value) {
        if( value == null || "default".equals(value) )
            return -1;
        switch( value ) {
            case "off": return CameraMetadata.EDGE_MODE_OFF;
            case "fast": return CameraMetadata.EDGE_MODE_FAST;
            case "high_quality": return CameraMetadata.EDGE_MODE_HIGH_QUALITY;
            case "zero_shutter_lag": return CameraMetadata.EDGE_MODE_ZERO_SHUTTER_LAG;
            default: return -1;
        }
    }

    private static int mapNoiseReductionPref(String value) {
        if( value == null || "default".equals(value) )
            return -1;
        switch( value ) {
            case "off": return CameraMetadata.NOISE_REDUCTION_MODE_OFF;
            case "fast": return CameraMetadata.NOISE_REDUCTION_MODE_FAST;
            case "high_quality": return CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY;
            case "minimal": return CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL;
            case "zero_shutter_lag": return CameraMetadata.NOISE_REDUCTION_MODE_ZERO_SHUTTER_LAG;
            default: return -1;
        }
    }

    private int resolveOpenCameraVideoBitrate(int defaultBitrate) {
        try {
            SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(this);
            String pref = sp.getString(PreferenceKeys.VideoBitratePreferenceKey, "default");
            if( pref != null && !"default".equals(pref) ) {
                int parsed = Integer.parseInt(pref);
                if( parsed > 0 ) {
                    return Math.max(4_000_000, Math.min(30_000_000, parsed));
                }
            }
        }
        catch(Exception ignored) {}
        return defaultBitrate;
    }

    private void applyBuilderControls(CaptureRequest.Builder builder, boolean isFront) {
        if( builder == null )
            return;
        try {
            Range<Integer> aeRange = isFront ? frontAeRange : backAeRange;
            float aeStep = isFront ? frontAeStep : backAeStep;
            float targetEv = isFront ? frontExposureEv : backExposureEv;
            if( aeRange != null && aeStep > 0f ) {
                int evIndex = Math.round(targetEv / aeStep);
                evIndex = Math.max(aeRange.getLower(), Math.min(aeRange.getUpper(), evIndex));
                builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIndex);
            }

            boolean aeLocked = isFront ? frontAeLocked : backAeLocked;
            builder.set(CaptureRequest.CONTROL_AE_LOCK, aeLocked);

            CameraCharacteristics chars = isFront ? frontCharacteristics : backCharacteristics;
            int preferredAf = (currentMode == MODE_BEREAL)
                    ? CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                    : CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO;
            if( supportsIntMode(chars, CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES, preferredAf) ) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, preferredAf);
            }

            int wbIdx = isFront ? frontWbIndex : backWbIndex;
            int wbMode = WB_MODES[wbIdx % WB_MODES.length];
            builder.set(CaptureRequest.CONTROL_AWB_MODE, wbMode);

            if( !isFront && backFlashAvailable ) {
                builder.set(CaptureRequest.FLASH_MODE, backTorchOn
                        ? CaptureRequest.FLASH_MODE_TORCH
                        : CaptureRequest.FLASH_MODE_OFF);
            }

            Rect activeArray = isFront ? frontActiveArray : backActiveArray;
            float maxZoom = isFront ? frontMaxZoom : backMaxZoom;
            float zoom = Math.max(1.0f, Math.min(Math.max(1.0f, maxZoom), isFront ? frontZoom : backZoom));
            if( activeArray != null && activeArray.width() > 0 && activeArray.height() > 0 ) {
                if( zoom <= 1.01f ) {
                    builder.set(CaptureRequest.SCALER_CROP_REGION, activeArray);
                }
                else {
                    int cropW = Math.max(1, Math.round(activeArray.width() / zoom));
                    int cropH = Math.max(1, Math.round(activeArray.height() / zoom));
                    int left = activeArray.left + (activeArray.width() - cropW) / 2;
                    int top = activeArray.top + (activeArray.height() - cropH) / 2;
                    builder.set(CaptureRequest.SCALER_CROP_REGION, new Rect(left, top, left + cropW, top + cropH));
                }
            }
        }
        catch(Exception e) {
            Log.w(TAG, "Failed applying camera controls (front=" + isFront + ")", e);
        }
    }

    private void applyCameraControls(final boolean isFront) {
        if( cameraHandler == null )
            return;
        cameraHandler.post(new Runnable() {
            @Override
            public void run() {
                CameraCaptureSession session = isFront ? frontCaptureSession : backCaptureSession;
                CaptureRequest.Builder builder = isFront ? frontPreviewBuilder : backPreviewBuilder;
                if( session == null || builder == null )
                    return;
                try {
                    applyBuilderControls(builder, isFront);
                    session.setRepeatingRequest(builder.build(), null, cameraHandler);
                }
                catch(CameraAccessException | IllegalStateException e) {
                    Log.w(TAG, "Failed updating repeating request controls (front=" + isFront + ")", e);
                }
            }
        });
    }

    private void triggerTapToFocus(float tapX, float tapY, int viewW, int viewH) {
        float ringSize = focusRingView.getWidth();
        if( ringSize <= 0f ) {
            ringSize = 68f * getResources().getDisplayMetrics().density;
        }
        focusRingView.setX(tapX - ringSize * 0.5f);
        focusRingView.setY(tapY - ringSize * 0.5f);
        focusRingView.setAlpha(1f);
        focusRingView.setScaleX(1.35f);
        focusRingView.setScaleY(1.35f);
        focusRingView.setVisibility(View.VISIBLE);
        focusRingView.animate().scaleX(1.0f).scaleY(1.0f).setDuration(180L).start();
        mainHandler.removeCallbacks(hideFocusRingRunnable);
        mainHandler.postDelayed(hideFocusRingRunnable, 1100L);

        final boolean targetFront = isActiveMainCameraFront();
        final float normX = Math.max(0f, Math.min(1f, tapX / (float) viewW));
        final float normY = Math.max(0f, Math.min(1f, tapY / (float) viewH));

        if( cameraHandler == null )
            return;
        cameraHandler.post(new Runnable() {
            @Override
            public void run() {
                CameraCaptureSession session = targetFront ? frontCaptureSession : backCaptureSession;
                CaptureRequest.Builder builder = targetFront ? frontPreviewBuilder : backPreviewBuilder;
                Rect activeArray = targetFront ? frontActiveArray : backActiveArray;
                int sensorRot = targetFront ? frontSensorOrientation : backSensorOrientation;
                int maxAf = targetFront ? frontMaxAfRegions : backMaxAfRegions;
                int maxAe = targetFront ? frontMaxAeRegions : backMaxAeRegions;
                if( session == null || builder == null || activeArray == null )
                    return;
                if( maxAf <= 0 && maxAe <= 0 )
                    return;

                float ix = (targetFront && glRenderer != null && glRenderer.isMirrorFront()) ? (1f - normX) : normX;
                float iy = normY;
                float u, v;
                int rot = ((sensorRot % 360) + 360) % 360;
                if( rot == 270 ) {
                    u = 1f - iy;
                    v = ix;
                }
                else if( rot == 180 ) {
                    u = 1f - ix;
                    v = 1f - iy;
                }
                else if( rot == 90 ) {
                    u = iy;
                    v = 1f - ix;
                }
                else {
                    u = ix;
                    v = iy;
                }

                int cx = activeArray.left + Math.round(u * activeArray.width());
                int cy = activeArray.top + Math.round(v * activeArray.height());
                int halfW = Math.max(32, activeArray.width() / 12);
                int halfH = Math.max(32, activeArray.height() / 12);
                Rect meterRect = new Rect(
                        Math.max(activeArray.left, cx - halfW),
                        Math.max(activeArray.top, cy - halfH),
                        Math.min(activeArray.right, cx + halfW),
                        Math.min(activeArray.bottom, cy + halfH)
                );
                MeteringRectangle[] regions = new MeteringRectangle[]{
                        new MeteringRectangle(meterRect, MeteringRectangle.METERING_WEIGHT_MAX - 1)
                };

                try {
                    if( maxAe > 0 ) {
                        builder.set(CaptureRequest.CONTROL_AE_REGIONS, regions);
                    }
                    if( maxAf > 0 ) {
                        builder.set(CaptureRequest.CONTROL_AF_REGIONS, regions);
                        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
                        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
                        session.capture(builder.build(), null, cameraHandler);
                        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                    }
                    session.setRepeatingRequest(builder.build(), null, cameraHandler);
                }
                catch(CameraAccessException | IllegalStateException e) {
                    Log.w(TAG, "Tap-to-focus failed (front=" + targetFront + ")", e);
                }
            }
        });
    }

    private void closeAllCameras() {
        if( frontCaptureSession != null ) {
            try { frontCaptureSession.close(); } catch(Exception ignored) {}
            frontCaptureSession = null;
        }
        if( backCaptureSession != null ) {
            try { backCaptureSession.close(); } catch(Exception ignored) {}
            backCaptureSession = null;
        }
        frontPreviewBuilder = null;
        backPreviewBuilder = null;
        if( frontCameraDevice != null ) {
            try { frontCameraDevice.close(); } catch(Exception ignored) {}
            frontCameraDevice = null;
        }
        if( backCameraDevice != null ) {
            try { backCameraDevice.close(); } catch(Exception ignored) {}
            backCameraDevice = null;
        }
    }

    // ==================== BEREAL DUAL PHOTO ====================

    private void takeBeRealPhoto() {
        if( glRenderer == null || isCapturingPhoto || step2Active )
            return;

        boolean canSimultaneous = concurrentSupported && backCameraDevice != null && frontCameraDevice != null;

        if( berealTimingMode == TIMING_INSTANT && canSimultaneous ) {
            isCapturingPhoto = true;
            triggerShutterFlash();
            glRenderer.captureSnapshot(BEREAL_PHOTO_W, BEREAL_PHOTO_H, new DualCameraGLRenderer.SnapshotCallback() {
                @Override
                public void onSnapshotReady(final Bitmap bitmap) {
                    if( bitmap == null ) {
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                isCapturingPhoto = false;
                                showToast(R.string.dual_save_failed);
                            }
                        });
                        return;
                    }
                    saveBeRealBitmapAsync(bitmap);
                }
            });
        }
        else {
            startBeRealStep1(canSimultaneous);
        }
    }

    private void startBeRealStep1(final boolean camerasConcurrent) {
        if( glRenderer == null )
            return;
        isCapturingPhoto = true;
        step1WasFront = glRenderer.isSwapCameras();
        final boolean secondIsFront = !step1WasFront;

        triggerShutterFlash();
        glRenderer.captureSingleCameraSnapshot(step1WasFront, BEREAL_PHOTO_W, BEREAL_PHOTO_H, new DualCameraGLRenderer.SnapshotCallback() {
            @Override
            public void onSnapshotReady(final Bitmap firstBitmap) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if( firstBitmap == null || !isActivityResumed || glRenderer == null ) {
                            if( firstBitmap != null ) firstBitmap.recycle();
                            isCapturingPhoto = false;
                            showToast(R.string.dual_save_failed);
                            return;
                        }

                        if( step1Bitmap != null && !step1Bitmap.isRecycled() ) {
                            step1Bitmap.recycle();
                        }
                        step1Bitmap = firstBitmap;
                        step2Active = true;
                        isCapturingPhoto = false;

                        step1Thumb.setImageBitmap(step1Bitmap);
                        step1Card.setVisibility(View.VISIBLE);
                        updateStep2ControlsUI();

                        Runnable onCamera2Ready = new Runnable() {
                            @Override
                            public void run() {
                                if( !isActivityResumed || !step2Active )
                                    return;
                                if( berealTimingMode == TIMING_MANUAL ) {
                                    showCenterHint(getString(secondIsFront
                                            ? R.string.dual_manual_step2_front
                                            : R.string.dual_manual_step2_back), 0L);
                                }
                                else if( berealTimingMode == TIMING_DELAY_3S ) {
                                    showCenterHint(getString(secondIsFront
                                            ? R.string.dual_capturing_front
                                            : R.string.dual_capturing_back), 3200L);
                                    startStep2Countdown(3);
                                }
                                else {
                                    showCenterHint(getString(secondIsFront
                                            ? R.string.dual_capturing_front
                                            : R.string.dual_capturing_back), 1200L);
                                    scheduleStep2Runnable(new Runnable() {
                                        @Override
                                        public void run() {
                                            captureBeRealStep2Now();
                                        }
                                    }, 950L);
                                }
                            }
                        };

                        if( camerasConcurrent ) {
                            glRenderer.setPreviewSingleCameraOverride(secondIsFront ? 2 : 1);
                            onCamera2Ready.run();
                        }
                        else {
                            closeAllCameras();
                            glRenderer.clearCameraFrameState(step1WasFront);
                            openSingleCamera(secondIsFront, new Runnable() {
                                @Override
                                public void run() {
                                    mainHandler.post(onCamera2Ready);
                                }
                            });
                        }
                    }
                });
            }
        });
    }

    private void startStep2Countdown(int seconds) {
        countdownRemaining = seconds;
        countdownText.setVisibility(View.VISIBLE);
        runCountdownTick();
    }

    private void runCountdownTick() {
        if( !step2Active || !isActivityResumed )
            return;
        if( countdownRemaining <= 0 ) {
            countdownText.setVisibility(View.GONE);
            captureBeRealStep2Now();
            return;
        }
        countdownText.setText(String.valueOf(countdownRemaining));
        countdownText.setScaleX(1.35f);
        countdownText.setScaleY(1.35f);
        countdownText.setAlpha(1.0f);
        countdownText.animate().scaleX(1.0f).scaleY(1.0f).setDuration(260L).start();
        countdownRemaining--;
        scheduleStep2Runnable(new Runnable() {
            @Override
            public void run() {
                runCountdownTick();
            }
        }, 950L);
    }

    private void scheduleStep2Runnable(Runnable r, long delayMs) {
        if( pendingStep2Runnable != null ) {
            mainHandler.removeCallbacks(pendingStep2Runnable);
        }
        pendingStep2Runnable = r;
        mainHandler.postDelayed(r, delayMs);
    }

    private void captureBeRealStep2Now() {
        if( !step2Active || isCapturingPhoto || glRenderer == null || step1Bitmap == null )
            return;
        isCapturingPhoto = true;
        countdownText.setVisibility(View.GONE);
        centerHint.setVisibility(View.GONE);
        final boolean secondIsFront = !step1WasFront;

        triggerShutterFlash();
        glRenderer.captureSingleCameraSnapshot(secondIsFront, BEREAL_PHOTO_W, BEREAL_PHOTO_H, new DualCameraGLRenderer.SnapshotCallback() {
            @Override
            public void onSnapshotReady(final Bitmap secondBitmap) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        Bitmap firstBmp = step1Bitmap;
                        step1Bitmap = null;
                        step1Thumb.setImageDrawable(null);
                        step1Card.setVisibility(View.GONE);
                        step2Active = false;
                        if( pendingStep2Runnable != null ) {
                            mainHandler.removeCallbacks(pendingStep2Runnable);
                            pendingStep2Runnable = null;
                        }
                        if( glRenderer != null ) {
                            glRenderer.setPreviewSingleCameraOverride(0);
                        }
                        updateStep2ControlsUI();

                        if( firstBmp != null && secondBitmap != null && glRenderer != null ) {
                            Bitmap backBmp = step1WasFront ? secondBitmap : firstBmp;
                            Bitmap frontBmp = step1WasFront ? firstBmp : secondBitmap;
                            Bitmap composite = compositeBeRealBitmaps(
                                    backBmp, frontBmp,
                                    backBmp.getWidth(), backBmp.getHeight(),
                                    glRenderer.getLayoutMode(),
                                    glRenderer.getPipCorner(),
                                    glRenderer.isSwapCameras()
                            );
                            firstBmp.recycle();
                            secondBitmap.recycle();
                            saveBeRealBitmapAsync(composite);
                        }
                        else {
                            if( firstBmp != null ) firstBmp.recycle();
                            if( secondBitmap != null ) secondBitmap.recycle();
                            isCapturingPhoto = false;
                            showToast(R.string.dual_save_failed);
                        }

                        if( !concurrentSupported && isActivityResumed ) {
                            reopenSequentialPreviewCamera();
                        }
                    }
                });
            }
        });
    }

    private void cancelBeRealStep2(boolean showFeedback) {
        if( pendingStep2Runnable != null ) {
            mainHandler.removeCallbacks(pendingStep2Runnable);
            pendingStep2Runnable = null;
        }
        step2Active = false;
        isCapturingPhoto = false;
        countdownText.setVisibility(View.GONE);
        centerHint.setVisibility(View.GONE);
        step1Thumb.setImageDrawable(null);
        step1Card.setVisibility(View.GONE);
        if( step1Bitmap != null ) {
            if( !step1Bitmap.isRecycled() ) step1Bitmap.recycle();
            step1Bitmap = null;
        }
        if( glRenderer != null ) {
            glRenderer.setPreviewSingleCameraOverride(0);
        }
        updateStep2ControlsUI();
        if( !concurrentSupported && isActivityResumed ) {
            reopenSequentialPreviewCamera();
        }
        if( showFeedback ) {
            showToast(R.string.dual_cancelled_step1);
        }
    }

    /** Composites two upright bitmaps (primary + secondary) into a crisp BeReal PiP or Split-Screen image. */
    public static Bitmap compositeBeRealBitmaps(Bitmap backBmp, Bitmap frontBmp,
                                                int outW, int outH,
                                                DualCameraGLRenderer.LayoutMode layoutMode,
                                                DualCameraGLRenderer.PipCorner pipCorner,
                                                boolean swapCameras) {
        Bitmap result = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(result);
        canvas.drawColor(Color.BLACK);

        Bitmap primary = swapCameras ? frontBmp : backBmp;
        Bitmap secondary = swapCameras ? backBmp : frontBmp;

        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);

        if( layoutMode == DualCameraGLRenderer.LayoutMode.SPLIT_VERTICAL ) {
            int halfH = outH / 2;
            drawCenterCrop(canvas, secondary, new RectF(0, 0, outW, halfH - 1), paint);
            drawCenterCrop(canvas, primary, new RectF(0, halfH + 1, outW, outH), paint);
        }
        else if( layoutMode == DualCameraGLRenderer.LayoutMode.SPLIT_HORIZONTAL ) {
            int halfW = outW / 2;
            drawCenterCrop(canvas, primary, new RectF(0, 0, halfW - 1, outH), paint);
            drawCenterCrop(canvas, secondary, new RectF(halfW + 1, 0, outW, outH), paint);
        }
        else {
            drawCenterCrop(canvas, primary, new RectF(0, 0, outW, outH), paint);

            float pipW = Math.min(outW, outH) * 0.30f;
            float pipH = pipW * (4.0f / 3.0f);
            float margin = Math.min(outW, outH) * 0.045f;
            float left, top;
            switch( pipCorner ) {
                case TOP_RIGHT:
                    left = outW - margin - pipW;
                    top = margin;
                    break;
                case BOTTOM_LEFT:
                    left = margin;
                    top = outH - margin - pipH;
                    break;
                case BOTTOM_RIGHT:
                    left = outW - margin - pipW;
                    top = outH - margin - pipH;
                    break;
                case TOP_LEFT:
                default:
                    left = margin;
                    top = margin;
                    break;
            }
            RectF pipRect = new RectF(left, top, left + pipW, top + pipH);
            float radius = pipW * 0.11f;
            float borderW = Math.max(4f, pipW * 0.018f);

            canvas.save();
            Path clipPath = new Path();
            clipPath.addRoundRect(pipRect, radius, radius, Path.Direction.CW);
            canvas.clipPath(clipPath);
            drawCenterCrop(canvas, secondary, pipRect, paint);
            canvas.restore();

            Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setColor(Color.BLACK);
            borderPaint.setStrokeWidth(borderW);
            canvas.drawRoundRect(pipRect, radius, radius, borderPaint);
        }

        return result;
    }

    private static void drawCenterCrop(Canvas canvas, Bitmap src, RectF dst, Paint paint) {
        float srcW = src.getWidth();
        float srcH = src.getHeight();
        float dstW = dst.width();
        float dstH = dst.height();
        float srcAspect = srcW / srcH;
        float dstAspect = dstW / dstH;

        Rect srcRect;
        if( srcAspect > dstAspect ) {
            int cropW = Math.round(srcH * dstAspect);
            int left = (src.getWidth() - cropW) / 2;
            srcRect = new Rect(left, 0, left + cropW, src.getHeight());
        }
        else {
            int cropH = Math.round(srcW / dstAspect);
            int top = (src.getHeight() - cropH) / 2;
            srcRect = new Rect(0, top, src.getWidth(), top + cropH);
        }
        canvas.drawBitmap(src, srcRect, dst, paint);
    }

    private void saveBeRealBitmapAsync(final Bitmap bitmap) {
        if( ioExecutor == null ) {
            bitmap.recycle();
            isCapturingPhoto = false;
            return;
        }
        ioExecutor.execute(new Runnable() {
            @Override
            public void run() {
                Uri savedUri = null;
                try {
                    String timestamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
                    String fileName = "BEREAL_" + timestamp + ".jpg";
                    if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ) {
                        ContentValues values = new ContentValues();
                        values.put(MediaStore.Images.Media.DISPLAY_NAME, fileName);
                        values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                        values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/OpenCamera");
                        values.put(MediaStore.Images.Media.IS_PENDING, 1);

                        ContentResolver resolver = getContentResolver();
                        Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                        if( uri != null ) {
                            try( OutputStream out = resolver.openOutputStream(uri) ) {
                                if( out != null ) {
                                    bitmap.compress(Bitmap.CompressFormat.JPEG, 94, out);
                                }
                            }
                            ContentValues doneValues = new ContentValues();
                            doneValues.put(MediaStore.Images.Media.IS_PENDING, 0);
                            resolver.update(uri, doneValues, null, null);
                            savedUri = uri;
                        }
                    }
                    else {
                        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "OpenCamera");
                        if( !dir.exists() ) {
                            //noinspection ResultOfMethodCallIgnored
                            dir.mkdirs();
                        }
                        File file = new File(dir, fileName);
                        try( FileOutputStream out = new FileOutputStream(file) ) {
                            bitmap.compress(Bitmap.CompressFormat.JPEG, 94, out);
                        }
                        MediaScannerConnection.scanFile(DualCameraActivity.this,
                                new String[]{file.getAbsolutePath()},
                                new String[]{"image/jpeg"}, null);
                        savedUri = Uri.fromFile(file);
                    }
                }
                catch(Exception e) {
                    Log.e(TAG, "Failed saving BeReal photo", e);
                }

                final Uri finalUri = savedUri;
                final Bitmap thumb = (savedUri != null) ? Bitmap.createScaledBitmap(bitmap, 128, 128, true) : null;
                bitmap.recycle();

                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        isCapturingPhoto = false;
                        if( finalUri != null ) {
                            lastSavedUri = finalUri;
                            lastSavedMimeType = "image/jpeg";
                            if( thumb != null ) {
                                btnGallery.setPadding(0, 0, 0, 0);
                                btnGallery.setImageBitmap(thumb);
                            }
                            showToast(R.string.dual_bereal_saved);
                        }
                        else {
                            showToast(R.string.dual_save_failed);
                        }
                    }
                });
            }
        });
    }

    // ==================== XIAOMI-STYLE DUAL VIDEO ====================

    private void startDualVideoRecording() {
        if( glRenderer == null || isRecording )
            return;
        if( !concurrentSupported || backCameraDevice == null || frontCameraDevice == null ) {
            showCenterHint(getString(R.string.dual_video_not_supported_hw), 4000L);
            return;
        }

        int videoW = 1080;
        int videoH = 1920;
        int bitrate = resolveOpenCameraVideoBitrate(16_000_000);
        if( !prepareMediaRecorder(videoW, videoH, bitrate) ) {
            releaseMediaRecorderAndOutput(true);
            videoW = 720;
            videoH = 1280;
            bitrate = resolveOpenCameraVideoBitrate(10_000_000);
            if( !prepareMediaRecorder(videoW, videoH, bitrate) ) {
                releaseMediaRecorderAndOutput(true);
                showToast(R.string.dual_video_start_failed);
                return;
            }
        }

        try {
            Surface encoderSurface = mediaRecorder.getSurface();
            mediaRecorder.start();
            glRenderer.startRecordingSurface(encoderSurface, videoW, videoH);

            isRecording = true;
            isPaused = false;
            recordAccumulatedMs = 0L;
            recordStartElapsedMs = System.currentTimeMillis();

            updateShutterUI();
            updateRecordingControlsVisibility();
            mainHandler.removeCallbacks(timerRunnable);
            mainHandler.post(timerRunnable);
        }
        catch(RuntimeException e) {
            Log.e(TAG, "Failed starting Dual Video MediaRecorder", e);
            if( glRenderer != null ) {
                glRenderer.stopRecordingSurface();
            }
            releaseMediaRecorderAndOutput(true);
            showToast(R.string.dual_video_start_failed);
        }
    }

    private boolean prepareMediaRecorder(int videoW, int videoH, int bitrate) {
        try {
            boolean withAudio = hasAudioPermission();
            String timestamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            String fileName = "DUALVID_" + timestamp + ".mp4";

            mediaRecorder = new MediaRecorder();
            if( withAudio ) {
                mediaRecorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
            }
            mediaRecorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            mediaRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);

            if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Video.Media.DISPLAY_NAME, fileName);
                values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/OpenCamera");
                values.put(MediaStore.Video.Media.IS_PENDING, 1);

                ContentResolver resolver = getContentResolver();
                activeVideoUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
                if( activeVideoUri == null ) {
                    return false;
                }
                activeVideoPfd = resolver.openFileDescriptor(activeVideoUri, "rw");
                if( activeVideoPfd == null ) {
                    return false;
                }
                mediaRecorder.setOutputFile(activeVideoPfd.getFileDescriptor());
            }
            else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "OpenCamera");
                if( !dir.exists() ) {
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                }
                File outFile = new File(dir, fileName);
                activeVideoPath = outFile.getAbsolutePath();
                mediaRecorder.setOutputFile(activeVideoPath);
            }

            mediaRecorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
            mediaRecorder.setVideoSize(videoW, videoH);
            mediaRecorder.setVideoFrameRate(30);
            mediaRecorder.setVideoEncodingBitRate(bitrate);
            if( withAudio ) {
                mediaRecorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                mediaRecorder.setAudioEncodingBitRate(128000);
                mediaRecorder.setAudioSamplingRate(44100);
            }
            mediaRecorder.setOrientationHint(0);
            mediaRecorder.prepare();
            return true;
        }
        catch(IOException | RuntimeException e) {
            Log.w(TAG, "prepareMediaRecorder failed for " + videoW + "x" + videoH, e);
            return false;
        }
    }

    private void togglePauseRecording() {
        if( !isRecording || mediaRecorder == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N )
            return;
        try {
            if( isPaused ) {
                mediaRecorder.resume();
                if( glRenderer != null ) {
                    glRenderer.setRecordingPaused(false);
                }
                isPaused = false;
                recordStartElapsedMs = System.currentTimeMillis();
                btnPause.setImageResource(R.drawable.ic_pause_circle_outline_white_48dp);
                showToast(R.string.video_resume);
            }
            else {
                if( glRenderer != null ) {
                    glRenderer.setRecordingPaused(true);
                }
                mediaRecorder.pause();
                isPaused = true;
                recordAccumulatedMs += (System.currentTimeMillis() - recordStartElapsedMs);
                btnPause.setImageResource(R.drawable.ic_play_circle_outline_white_48dp);
                showToast(R.string.video_pause);
            }
        }
        catch(RuntimeException e) {
            Log.e(TAG, "Failed pausing/resuming Dual Video", e);
        }
    }

    private void stopDualVideoRecording(boolean quiet) {
        if( !isRecording )
            return;
        isRecording = false;
        isPaused = false;
        mainHandler.removeCallbacks(timerRunnable);

        if( glRenderer != null ) {
            glRenderer.stopRecordingSurface();
        }

        boolean stoppedOk = false;
        if( mediaRecorder != null ) {
            try {
                mediaRecorder.stop();
                stoppedOk = true;
            }
            catch(RuntimeException e) {
                Log.w(TAG, "MediaRecorder.stop() threw (recording too short?)", e);
            }
        }

        final Uri savedUri = activeVideoUri;
        final String savedPath = activeVideoPath;
        releaseMediaRecorderAndOutput(!stoppedOk);

        updateShutterUI();
        updateRecordingControlsVisibility();
        updateStatusBadge();

        if( stoppedOk ) {
            if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && savedUri != null ) {
                ContentValues doneValues = new ContentValues();
                doneValues.put(MediaStore.Video.Media.IS_PENDING, 0);
                getContentResolver().update(savedUri, doneValues, null, null);
                lastSavedUri = savedUri;
                lastSavedMimeType = "video/mp4";
                loadVideoThumbnailAsync(savedUri, null);
            }
            else if( savedPath != null ) {
                MediaScannerConnection.scanFile(this,
                        new String[]{savedPath},
                        new String[]{"video/mp4"}, null);
                lastSavedUri = Uri.fromFile(new File(savedPath));
                lastSavedMimeType = "video/mp4";
                loadVideoThumbnailAsync(null, savedPath);
            }
            if( !quiet ) {
                showToast(R.string.dual_video_saved);
            }
        }
    }

    private void releaseMediaRecorderAndOutput(boolean deleteUnused) {
        if( mediaRecorder != null ) {
            try { mediaRecorder.reset(); } catch(Exception ignored) {}
            try { mediaRecorder.release(); } catch(Exception ignored) {}
            mediaRecorder = null;
        }
        if( activeVideoPfd != null ) {
            try { activeVideoPfd.close(); } catch(IOException ignored) {}
            activeVideoPfd = null;
        }
        if( deleteUnused ) {
            if( activeVideoUri != null ) {
                try { getContentResolver().delete(activeVideoUri, null, null); } catch(Exception ignored) {}
            }
            if( activeVideoPath != null ) {
                //noinspection ResultOfMethodCallIgnored
                new File(activeVideoPath).delete();
            }
        }
        activeVideoUri = null;
        activeVideoPath = null;
    }

    private void loadVideoThumbnailAsync(final Uri uri, final String path) {
        if( ioExecutor == null )
            return;
        ioExecutor.execute(new Runnable() {
            @Override
            public void run() {
                Bitmap frame = null;
                MediaMetadataRetriever retriever = new MediaMetadataRetriever();
                ParcelFileDescriptor pfd = null;
                try {
                    if( path != null ) {
                        retriever.setDataSource(path);
                    }
                    else if( uri != null ) {
                        pfd = getContentResolver().openFileDescriptor(uri, "r");
                        if( pfd != null ) {
                            retriever.setDataSource(pfd.getFileDescriptor());
                        }
                    }
                    frame = retriever.getFrameAtTime(0);
                }
                catch(Exception ignored) {
                }
                finally {
                    try { retriever.release(); } catch(Exception ignored) {}
                    if( pfd != null ) {
                        try { pfd.close(); } catch(IOException ignored) {}
                    }
                }
                if( frame != null ) {
                    final Bitmap thumb = Bitmap.createScaledBitmap(frame, 128, 128, true);
                    if( thumb != frame ) frame.recycle();
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            btnGallery.setPadding(0, 0, 0, 0);
                            btnGallery.setImageBitmap(thumb);
                        }
                    });
                }
            }
        });
    }

    private void openLastMediaInGallery() {
        try {
            Intent intent;
            if( lastSavedUri != null && lastSavedMimeType != null ) {
                intent = new Intent(Intent.ACTION_VIEW);
                intent.setDataAndType(lastSavedUri, lastSavedMimeType);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
            else {
                intent = new Intent(Intent.ACTION_VIEW, MediaStore.Images.Media.EXTERNAL_CONTENT_URI);
            }
            startActivity(intent);
        }
        catch(Exception e) {
            Log.w(TAG, "Unable to open gallery", e);
        }
    }

    // ==================== UI HELPERS ====================

    private void updateControlsPanelUI() {
        controlsPanel.setVisibility(controlsPanelOpen ? View.VISIBLE : View.GONE);
        float dp = getResources().getDisplayMetrics().density;
        float radius = 12f * dp;

        styleSmallChip(ctrlTargetBoth, controlTarget == CTRL_TARGET_BOTH, radius, Color.parseColor("#FFD60A"));
        styleSmallChip(ctrlTargetBack, controlTarget == CTRL_TARGET_BACK, radius, Color.parseColor("#FFD60A"));
        styleSmallChip(ctrlTargetFront, controlTarget == CTRL_TARGET_FRONT, radius, Color.parseColor("#FFD60A"));

        float ev = (controlTarget == CTRL_TARGET_FRONT) ? frontExposureEv : backExposureEv;
        float zoom = (controlTarget == CTRL_TARGET_FRONT) ? frontZoom : backZoom;
        float maxZ = Math.max(1.0f, Math.min(6.0f, (controlTarget == CTRL_TARGET_FRONT) ? frontMaxZoom : backMaxZoom));
        int wbIdx = (controlTarget == CTRL_TARGET_FRONT) ? frontWbIndex : backWbIndex;
        boolean aeLocked = (controlTarget == CTRL_TARGET_FRONT) ? frontAeLocked
                : (controlTarget == CTRL_TARGET_BACK ? backAeLocked : (backAeLocked || frontAeLocked));

        updatingSeekBars = true;
        int evProgress = Math.max(0, Math.min(100, Math.round((ev / 2.0f) * 50.0f + 50.0f)));
        seekExposure.setProgress(evProgress);
        valExposure.setText(formatEv(ev));

        int zoomProgress = (maxZ > 1.01f)
                ? Math.max(0, Math.min(100, Math.round(((zoom - 1.0f) / (maxZ - 1.0f)) * 100.0f)))
                : 0;
        seekZoom.setProgress(zoomProgress);
        valZoom.setText(String.format(Locale.US, "%.1fx", zoom));
        updatingSeekBars = false;

        ctrlFlash.setText(backTorchOn ? R.string.dual_flash_on : R.string.dual_flash_off);
        styleSmallChip(ctrlFlash, backTorchOn, radius, Color.parseColor("#FFD60A"));

        ctrlAeLock.setText(aeLocked ? R.string.dual_ae_lock : R.string.dual_ae_unlock);
        styleSmallChip(ctrlAeLock, aeLocked, radius, Color.parseColor("#FFD60A"));

        String wbLabel = getWbName(wbIdx);
        ctrlWb.setText(getString(R.string.dual_label_wb) + ": " + wbLabel);
        styleSmallChip(ctrlWb, wbIdx != 0, radius, Color.parseColor("#FFD60A"));

        updateExposureIconHighlight();
    }

    private void toggleAeLock(boolean showFeedback) {
        boolean nextLock;
        if( controlTarget == CTRL_TARGET_FRONT ) {
            nextLock = !frontAeLocked;
            frontAeLocked = nextLock;
            applyCameraControls(true);
        }
        else if( controlTarget == CTRL_TARGET_BACK ) {
            nextLock = !backAeLocked;
            backAeLocked = nextLock;
            applyCameraControls(false);
        }
        else {
            nextLock = !(backAeLocked || frontAeLocked);
            backAeLocked = nextLock;
            frontAeLocked = nextLock;
            applyCameraControls(false);
            applyCameraControls(true);
        }
        updateControlsPanelUI();
        if( showFeedback ) {
            showToast(nextLock ? R.string.dual_ae_locked_toast : R.string.dual_ae_unlocked_toast);
        }
    }

    private void updateExposureIconHighlight() {
        boolean anyAeLocked = backAeLocked || frontAeLocked;
        if( btnTopAeLock != null ) {
            btnTopAeLock.setImageResource(anyAeLocked ? R.drawable.exposure_locked : R.drawable.exposure_unlocked);
            btnTopAeLock.setAlpha(anyAeLocked ? 1.0f : 0.78f);
            if( anyAeLocked ) {
                btnTopAeLock.setColorFilter(Color.parseColor("#FFD60A"));
            }
            else {
                btnTopAeLock.clearColorFilter();
            }
        }
        boolean modified = Math.abs(backExposureEv) > 0.05f || Math.abs(frontExposureEv) > 0.05f
                || backZoom > 1.05f || frontZoom > 1.05f
                || backWbIndex != 0 || frontWbIndex != 0
                || backTorchOn || anyAeLocked;
        btnExposure.setAlpha((controlsPanelOpen || modified) ? 1.0f : 0.72f);
        if( modified ) {
            btnExposure.setColorFilter(Color.parseColor("#FFD60A"));
        }
        else {
            btnExposure.clearColorFilter();
        }
    }

    private void styleSmallChip(TextView tv, boolean active, float radius, int activeColor) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(radius);
        if( active ) {
            bg.setColor(activeColor);
            tv.setTextColor(Color.BLACK);
        }
        else {
            bg.setColor(Color.parseColor("#44FFFFFF"));
            tv.setTextColor(Color.WHITE);
        }
        tv.setBackground(bg);
    }

    private String formatEv(float ev) {
        if( Math.abs(ev) < 0.05f ) {
            return "0.0 EV";
        }
        return String.format(Locale.US, "%+.1f EV", ev);
    }

    private String getWbName(int wbIndex) {
        switch( wbIndex % WB_MODES.length ) {
            case 1: return getString(R.string.dual_wb_daylight);
            case 2: return getString(R.string.dual_wb_cloudy);
            case 3: return getString(R.string.dual_wb_fluorescent);
            case 4: return getString(R.string.dual_wb_incandescent);
            case 0:
            default: return getString(R.string.dual_wb_auto);
        }
    }

    private void updateModeUI() {
        GradientDrawable activePill = new GradientDrawable();
        activePill.setColor(Color.WHITE);
        activePill.setCornerRadius(18f * getResources().getDisplayMetrics().density);

        if( currentMode == MODE_BEREAL ) {
            tabBeReal.setBackground(activePill);
            tabBeReal.setTextColor(Color.BLACK);
            tabDualVideo.setBackground(null);
            tabDualVideo.setTextColor(Color.parseColor("#CCCCCC"));
        }
        else {
            tabDualVideo.setBackground(activePill);
            tabDualVideo.setTextColor(Color.BLACK);
            tabBeReal.setBackground(null);
            tabBeReal.setTextColor(Color.parseColor("#CCCCCC"));
        }
        berealTimingBar.setVisibility((currentMode == MODE_BEREAL && !step2Active) ? View.VISIBLE : View.GONE);
    }

    private void updateTimingUI() {
        berealTimingBar.setVisibility((currentMode == MODE_BEREAL && !step2Active) ? View.VISIBLE : View.GONE);
        float radius = 15f * getResources().getDisplayMetrics().density;
        styleTimingPill(timingInstantBtn, berealTimingMode == TIMING_INSTANT, radius);
        styleTimingPill(timingDelay3sBtn, berealTimingMode == TIMING_DELAY_3S, radius);
        styleTimingPill(timingManualBtn, berealTimingMode == TIMING_MANUAL, radius);
    }

    private void styleTimingPill(TextView tv, boolean active, float radius) {
        if( active ) {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.parseColor("#FFD60A"));
            bg.setCornerRadius(radius);
            tv.setBackground(bg);
            tv.setTextColor(Color.BLACK);
        }
        else {
            tv.setBackground(null);
            tv.setTextColor(Color.parseColor("#DDDDDD"));
        }
    }

    private void updateStep2ControlsUI() {
        berealTimingBar.setVisibility((currentMode == MODE_BEREAL && !step2Active) ? View.VISIBLE : View.GONE);
        findViewById(R.id.dual_mode_tabs).setVisibility(step2Active ? View.INVISIBLE : View.VISIBLE);
        btnGallery.setVisibility(step2Active ? View.INVISIBLE : View.VISIBLE);
        btnSwap.setVisibility(step2Active ? View.INVISIBLE : View.VISIBLE);
        if( step2Active ) {
            btnPause.setVisibility(View.VISIBLE);
            btnPause.setImageResource(R.drawable.baseline_close_white_48);
            btnPause.setContentDescription(getString(R.string.dual_cancel_step1));
        }
        else if( !isRecording ) {
            btnPause.setVisibility(View.INVISIBLE);
            btnPause.setImageResource(R.drawable.ic_pause_circle_outline_white_48dp);
            btnPause.setContentDescription(getString(R.string.pause_video));
        }
        updateShutterUI();
        updateStatusBadge();
    }

    private void updateShutterUI() {
        float dp = getResources().getDisplayMetrics().density;

        GradientDrawable ring = new GradientDrawable();
        ring.setShape(GradientDrawable.OVAL);
        ring.setColor(Color.TRANSPARENT);
        ring.setStroke((int) (4f * dp), step2Active ? Color.parseColor("#FFD60A") : Color.WHITE);
        shutterRing.setBackground(ring);

        GradientDrawable inner = new GradientDrawable();
        if( currentMode == MODE_BEREAL ) {
            inner.setShape(GradientDrawable.OVAL);
            inner.setColor(step2Active ? Color.parseColor("#FFD60A") : Color.WHITE);
            shutterLabel.setVisibility(step2Active ? View.VISIBLE : View.GONE);
            shutterLabel.setText("2/2");
        }
        else if( isRecording ) {
            inner.setShape(GradientDrawable.RECTANGLE);
            inner.setCornerRadius(10f * dp);
            inner.setColor(Color.parseColor("#FF3B30"));
            shutterInner.getLayoutParams().width = (int) (34f * dp);
            shutterInner.getLayoutParams().height = (int) (34f * dp);
            shutterInner.requestLayout();
            shutterLabel.setVisibility(View.GONE);
        }
        else {
            inner.setShape(GradientDrawable.OVAL);
            inner.setColor(Color.parseColor("#FF3B30"));
            shutterLabel.setVisibility(View.GONE);
        }
        if( !isRecording ) {
            shutterInner.getLayoutParams().width = (int) (58f * dp);
            shutterInner.getLayoutParams().height = (int) (58f * dp);
            shutterInner.requestLayout();
        }
        shutterInner.setBackground(inner);
    }

    private void updateRecordingControlsVisibility() {
        findViewById(R.id.dual_mode_tabs).setVisibility(isRecording ? View.INVISIBLE : View.VISIBLE);
        berealTimingBar.setVisibility((!isRecording && currentMode == MODE_BEREAL && !step2Active) ? View.VISIBLE : View.GONE);
        btnBack.setVisibility(isRecording ? View.INVISIBLE : View.VISIBLE);
        btnGallery.setVisibility(isRecording ? View.INVISIBLE : View.VISIBLE);
        if( isRecording && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N ) {
            btnPause.setVisibility(View.VISIBLE);
            btnPause.setImageResource(isPaused
                    ? R.drawable.ic_play_circle_outline_white_48dp
                    : R.drawable.ic_pause_circle_outline_white_48dp);
            btnPause.setContentDescription(getString(R.string.pause_video));
        }
        else if( !step2Active ) {
            btnPause.setVisibility(View.INVISIBLE);
        }
    }

    private void updateMirrorUI() {
        boolean on = (glRenderer != null) ? glRenderer.isMirrorFront() : true;
        btnMirror.setAlpha(on ? 1.0f : 0.45f);
    }

    private void updateLayoutIconUI() {
        if( glRenderer == null )
            return;
        switch( glRenderer.getLayoutMode() ) {
            case SPLIT_VERTICAL:
                btnLayout.setImageResource(R.drawable.ic_dual_split_v_24dp);
                break;
            case SPLIT_HORIZONTAL:
                btnLayout.setImageResource(R.drawable.ic_dual_split_h_24dp);
                break;
            case PIP:
            default:
                btnLayout.setImageResource(R.drawable.ic_dual_camera_white_24dp);
                break;
        }
    }

    private void updateStatusBadge() {
        if( isRecording )
            return;
        if( step2Active ) {
            statusBadge.setText(berealTimingMode == TIMING_MANUAL
                    ? "BeReal 2/2 • Tap Shutter"
                    : "BeReal 2/2 • Siap-siap…");
            return;
        }
        if( !concurrentSupported ) {
            statusBadge.setText(currentMode == MODE_BEREAL
                    ? R.string.dual_badge_bereal_2step
                    : R.string.dual_badge_video_unsupported);
            return;
        }
        if( currentMode == MODE_BEREAL ) {
            if( berealTimingMode == TIMING_DELAY_3S ) {
                statusBadge.setText("BeReal • Jeda 3d");
            }
            else if( berealTimingMode == TIMING_MANUAL ) {
                statusBadge.setText("BeReal • Manual");
            }
            else {
                statusBadge.setText("BeReal • Sekaligus");
            }
        }
        else {
            if( glRenderer != null && glRenderer.getLayoutMode() == DualCameraGLRenderer.LayoutMode.PIP ) {
                statusBadge.setText(R.string.dual_mode_video_pip);
            }
            else {
                statusBadge.setText(R.string.dual_mode_video_split);
            }
        }
    }

    private void triggerShutterFlash() {
        shutterFlashView.setVisibility(View.VISIBLE);
        shutterFlashView.setAlpha(0.75f);
        shutterFlashView.animate()
                .alpha(0f)
                .setDuration(180L)
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        shutterFlashView.setVisibility(View.GONE);
                    }
                })
                .start();
    }

    private void showCenterHint(String msg, long durationMs) {
        centerHint.setText(msg);
        centerHint.setVisibility(View.VISIBLE);
        mainHandler.removeCallbacks(hideHintRunnable);
        if( durationMs > 0 ) {
            mainHandler.postDelayed(hideHintRunnable, durationMs);
        }
    }

    private final Runnable hideHintRunnable = new Runnable() {
        @Override
        public void run() {
            centerHint.setVisibility(View.GONE);
        }
    };

    private void showToast(int stringResId) {
        Toast.makeText(this, stringResId, Toast.LENGTH_SHORT).show();
    }
}
