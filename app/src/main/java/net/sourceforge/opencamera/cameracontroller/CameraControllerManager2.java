package net.sourceforge.opencamera.cameracontroller;

import net.sourceforge.opencamera.MyDebug;
import net.sourceforge.opencamera.R;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Build;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.util.SizeF;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Provides support using Android 5's Camera 2 API
 *  android.hardware.camera2.*.
 */
public class CameraControllerManager2 extends CameraControllerManager {
    private static final String TAG = "CControllerManager2";

    private final Context context;

    private static volatile String[] cachedExtendedCameraIds;
    private static volatile Set<String> cachedHiddenAuxCameraIds;

    public CameraControllerManager2(Context context) {
        this.context = context;
    }

    /** Returns Camera2 IDs from getCameraIdList() plus at most one verified hidden ultra-wide
     *  back auxiliary lens (e.g. Xiaomi MIUI IDs "2"/"21") when not already exposed.
     */
    public static String[] getExtendedCameraIdList(Context context) {
        String[] cached = cachedExtendedCameraIds;
        if( cached != null ) {
            return cached;
        }
        synchronized( CameraControllerManager2.class ) {
            if( cachedExtendedCameraIds != null ) {
                return cachedExtendedCameraIds;
            }
            CameraManager manager = (CameraManager)context.getSystemService(Context.CAMERA_SERVICE);
            List<String> ids = new ArrayList<>();
            Set<String> existing = new HashSet<>();
            Set<String> hiddenAux = new HashSet<>();
            try {
                String[] rawIds = manager.getCameraIdList();
                if( rawIds != null ) {
                    for(String id : rawIds) {
                        ids.add(id);
                        existing.add(id);
                    }
                }

                float mainBackFov = 68.0f;
                boolean alreadyHasUltraWide = false;
                for(String id : ids) {
                    try {
                        CameraCharacteristics chars = manager.getCameraCharacteristics(id);
                        Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
                        if( facing == null || facing != CameraMetadata.LENS_FACING_BACK )
                            continue;
                        float fov = computeViewAngles(chars).getWidth();
                        if( mainBackFov == 68.0f && fov > 40.0f && fov < 90.0f ) {
                            mainBackFov = fov;
                        }
                        if( fov > 85.0f ) {
                            alreadyHasUltraWide = true;
                        }
                        if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ) {
                            Range<Float> zr = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
                            if( zr != null && zr.getLower() < 0.85f ) {
                                alreadyHasUltraWide = true;
                            }
                        }
                        if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ) {
                            Set<String> physIds = chars.getPhysicalCameraIds();
                            if( physIds != null ) {
                                for(String pid : physIds) {
                                    try {
                                        CameraCharacteristics pc = manager.getCameraCharacteristics(pid);
                                        if( computeViewAngles(pc).getWidth() > 85.0f ) {
                                            alreadyHasUltraWide = true;
                                        }
                                    }
                                    catch(Throwable ignored) {}
                                }
                            }
                        }
                    }
                    catch(Throwable ignored) {}
                }

                if( !alreadyHasUltraWide ) {
                    // Safely probe common Xiaomi / Qualcomm auxiliary ultra-wide IDs
                    String[] auxCandidates = {"2", "3", "4", "5", "20", "21", "22", "23", "24"};
                    String bestAuxId = null;
                    float bestAuxFov = 0f;
                    int bestAuxArea = 0;
                    for(String cid : auxCandidates) {
                        if( existing.contains(cid) )
                            continue;
                        try {
                            CameraCharacteristics chars = manager.getCameraCharacteristics(cid);
                            Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
                            if( facing == null || facing != CameraMetadata.LENS_FACING_BACK )
                                continue;
                            if( !isHardwareLevelSupported(chars, CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED) )
                                continue;
                            StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                            if( map == null )
                                continue;
                            Size[] previewSizes = map.getOutputSizes(SurfaceTexture.class);
                            Size[] jpegSizes = map.getOutputSizes(ImageFormat.JPEG);
                            if( previewSizes == null || previewSizes.length == 0 || jpegSizes == null || jpegSizes.length == 0 )
                                continue;
                            int maxJpegW = 0;
                            int maxJpegArea = 0;
                            for(Size s : jpegSizes) {
                                if( s.getWidth() > maxJpegW )
                                    maxJpegW = s.getWidth();
                                int area = s.getWidth() * s.getHeight();
                                if( area > maxJpegArea )
                                    maxJpegArea = area;
                            }
                            // Filter out 2MP depth / bokeh / macro sensors (ultra-wide is typically 8MP+ / >= 1920px wide)
                            if( maxJpegW < 1920 )
                                continue;
                            float fov = computeViewAngles(chars).getWidth();
                            if( fov > Math.max(85.0f, mainBackFov + 14.0f) ) {
                                if( bestAuxId == null || maxJpegArea > bestAuxArea || (maxJpegArea == bestAuxArea && fov > bestAuxFov) ) {
                                    bestAuxId = cid;
                                    bestAuxFov = fov;
                                    bestAuxArea = maxJpegArea;
                                }
                            }
                        }
                        catch(Throwable ignored) {
                            // Expected for non-existent or restricted auxiliary IDs
                        }
                    }
                    if( bestAuxId != null ) {
                        if( MyDebug.LOG )
                            Log.d(TAG, "Discovered hidden ultra-wide AUX camera id=" + bestAuxId + " fov=" + bestAuxFov);
                        ids.add(bestAuxId);
                        hiddenAux.add(bestAuxId);
                    }
                }
            }
            catch(Throwable e) {
                MyDebug.logStackTrace(TAG, "exception building extended camera id list", e);
            }
            cachedHiddenAuxCameraIds = hiddenAux;
            cachedExtendedCameraIds = ids.toArray(new String[0]);
            return cachedExtendedCameraIds;
        }
    }

    public static String getCameraIdString(Context context, int cameraId) {
        String[] list = getExtendedCameraIdList(context);
        if( cameraId >= 0 && cameraId < list.length ) {
            return list[cameraId];
        }
        return null;
    }

    public static boolean isHiddenAuxCameraId(Context context, int cameraId) {
        String idS = getCameraIdString(context, cameraId);
        return idS != null && cachedHiddenAuxCameraIds != null && cachedHiddenAuxCameraIds.contains(idS);
    }

    public static float getHorizontalFov(Context context, String cameraIdS) {
        if( cameraIdS == null )
            return 0f;
        try {
            CameraManager manager = (CameraManager)context.getSystemService(Context.CAMERA_SERVICE);
            CameraCharacteristics chars = manager.getCameraCharacteristics(cameraIdS);
            return computeViewAngles(chars).getWidth();
        }
        catch(Throwable e) {
            return 0f;
        }
    }

    @Override
    public int getNumberOfCameras() {
        try {
            return getExtendedCameraIdList(context).length;
        }
        catch(Throwable e) {
            // in theory we should only get CameraAccessException, but Google Play shows we can get a variety of exceptions
            // from some devices, e.g., AssertionError, IllegalArgumentException, RuntimeException, so just catch everything!
            // We don't want users to experience a crash just because of buggy camera2 drivers - instead the user can switch
            // back to old camera API.
            MyDebug.logStackTrace(TAG, "exception trying to get camera ids", e);
        }
        return 0;
    }

    @Override
    public CameraController.Facing getFacing(int cameraId) {
        CameraManager manager = (CameraManager)context.getSystemService(Context.CAMERA_SERVICE);
        try {
            String cameraIdS = getExtendedCameraIdList(context)[cameraId];
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(cameraIdS);
            switch( characteristics.get(CameraCharacteristics.LENS_FACING) ) {
                case CameraMetadata.LENS_FACING_FRONT:
                    return CameraController.Facing.FACING_FRONT;
                case CameraMetadata.LENS_FACING_BACK:
                    return CameraController.Facing.FACING_BACK;
                case CameraMetadata.LENS_FACING_EXTERNAL:
                    return CameraController.Facing.FACING_EXTERNAL;
            }
            Log.e(TAG, "unknown camera_facing: " + characteristics.get(CameraCharacteristics.LENS_FACING));
        }
        catch(Throwable e) {
            // in theory we should only get CameraAccessException, but Google Play shows we can get a variety of exceptions
            // from some devices, e.g., AssertionError, IllegalArgumentException, RuntimeException, so just catch everything!
            // We don't want users to experience a crash just because of buggy camera2 drivers - instead the user can switch
            // back to old camera API.
            MyDebug.logStackTrace(TAG, "exception trying to get camera characteristics", e);
        }
        return CameraController.Facing.FACING_UNKNOWN;
    }

    @Override
    public String getDescription(Context context, int cameraId) {
        String description = null;
        try {
            String cameraIdS = getExtendedCameraIdList(context)[cameraId];
            description = getDescription(null, context, cameraIdS, true, false);
        }
        catch(Throwable e) {
            // see note under isFrontFacing() why we catch anything, not just CameraAccessException
            MyDebug.logStackTrace(TAG, "exception trying to get camera characteristics", e);
        }
        return description;
    }

    @Override
    public String getDescription(CameraInfo info, Context context, String cameraIdS, boolean include_type, boolean include_angles) {
        long debug_time = 0;
        if( MyDebug.LOG ) {
            debug_time = System.currentTimeMillis();
        }
        CameraManager manager = (CameraManager)context.getSystemService(Context.CAMERA_SERVICE);
        String description = "";
        try {
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(cameraIdS);
            if( MyDebug.LOG )
                Log.d(TAG, "getDescription: time after getCameraCharacteristics: " + (System.currentTimeMillis() - debug_time));

            if( include_type ) {
                switch( characteristics.get(CameraCharacteristics.LENS_FACING) ) {
                    case CameraMetadata.LENS_FACING_FRONT:
                        description = context.getResources().getString(R.string.front_camera);
                        break;
                    case CameraMetadata.LENS_FACING_BACK:
                        description = context.getResources().getString(R.string.back_camera);
                        break;
                    case CameraMetadata.LENS_FACING_EXTERNAL:
                        description = context.getResources().getString(R.string.external_camera);
                        break;
                    default:
                        Log.e(TAG, "unknown camera type");
                        return null;
                }
            }

            SizeF view_angle = CameraControllerManager2.computeViewAngles(characteristics);
            if( info != null )
                info.view_angle = view_angle;
            if( MyDebug.LOG )
                Log.d(TAG, "getDescription: time after computeViewAngles: " + (System.currentTimeMillis() - debug_time));
            if( view_angle.getWidth() > 90.5f ) {
                // count as ultra-wide
                if( !description.isEmpty() )
                    description += ", ";
                description += context.getResources().getString(R.string.ultrawide);
            }
            else if( view_angle.getWidth() < 29.5f ) {
                // count as telephoto
                // Galaxy S24+ telephoto is 29x22 degrees
                if( !description.isEmpty() )
                    description += ", ";
                description += context.getResources().getString(R.string.telephoto);
            }

            if( include_angles ) {
                if( !description.isEmpty() )
                    description += ", ";
                description += ((int)(view_angle.getWidth()+0.5f)) + String.valueOf((char)0x00B0) + " x " + ((int)(view_angle.getHeight()+0.5f)) + (char) 0x00B0;
            }
        }
        catch(Throwable e) {
            // see note under isFrontFacing() why we catch anything, not just CameraAccessException
            MyDebug.logStackTrace(TAG, "exception trying to get camera characteristics", e);
        }
        return description;
    }

    /** Helper class to compute view angles from the CameraCharacteristics.
     * @return The width and height of the returned size represent the x and y view angles in
     *         degrees.
     */
    static SizeF computeViewAngles(CameraCharacteristics characteristics) {
        // Note this is an approximation (see http://stackoverflow.com/questions/39965408/what-is-the-android-camera2-api-equivalent-of-camera-parameters-gethorizontalvie ).
        // This does not take into account the aspect ratio of the preview or camera, it's up to the caller to do this (e.g., see Preview.getViewAngleX(), getViewAngleY()).
        Rect active_size = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        SizeF physical_size = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        android.util.Size pixel_size = characteristics.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        float [] focal_lengths = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        if( active_size == null || physical_size == null || pixel_size == null || focal_lengths == null || focal_lengths.length == 0 ) {
            // in theory this should never happen according to the documentation, but I've had a report of physical_size (SENSOR_INFO_PHYSICAL_SIZE)
            // being null on an EXTERNAL Camera2 device, see https://sourceforge.net/p/opencamera/tickets/754/
            if( MyDebug.LOG ) {
                Log.e(TAG, "can't get camera view angles");
            }
            // fall back to a default
            return new SizeF(55.0f, 43.0f);
        }
        //camera_features.view_angle_x = (float)Math.toDegrees(2.0 * Math.atan2(physical_size.getWidth(), (2.0 * focal_lengths[0])));
        //camera_features.view_angle_y = (float)Math.toDegrees(2.0 * Math.atan2(physical_size.getHeight(), (2.0 * focal_lengths[0])));
        float frac_x = ((float)active_size.width())/(float)pixel_size.getWidth();
        float frac_y = ((float)active_size.height())/(float)pixel_size.getHeight();
        float view_angle_x = (float)Math.toDegrees(2.0 * Math.atan2(physical_size.getWidth() * frac_x, (2.0 * focal_lengths[0])));
        float view_angle_y = (float)Math.toDegrees(2.0 * Math.atan2(physical_size.getHeight() * frac_y, (2.0 * focal_lengths[0])));
        if( MyDebug.LOG ) {
            Log.d(TAG, "frac_x: " + frac_x);
            Log.d(TAG, "frac_y: " + frac_y);
            Log.d(TAG, "view_angle_x: " + view_angle_x);
            Log.d(TAG, "view_angle_y: " + view_angle_y);
        }
        return new SizeF(view_angle_x, view_angle_y);
    }

    /* Returns true if the device supports the required hardware level, or better.
     * See https://developer.android.com/reference/android/hardware/camera2/CameraCharacteristics#INFO_SUPPORTED_HARDWARE_LEVEL .
     * From Android N, higher levels than "FULL" are possible, that will have higher integer values.
     * Also see https://sourceforge.net/p/opencamera/tickets/141/ .
     */
    static boolean isHardwareLevelSupported(CameraCharacteristics c, int requiredLevel) {
        int deviceLevel = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
        if( MyDebug.LOG ) {
            switch (deviceLevel) {
                case CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY:
                    Log.d(TAG, "Camera has LEGACY Camera2 support");
                    break;
                case CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL:
                    Log.d(TAG, "Camera has EXTERNAL Camera2 support");
                    break;
                case CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED:
                    Log.d(TAG, "Camera has LIMITED Camera2 support");
                    break;
                case CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL:
                    Log.d(TAG, "Camera has FULL Camera2 support");
                    break;
                case CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3:
                    Log.d(TAG, "Camera has Level 3 Camera2 support");
                    break;
                default:
                    Log.d(TAG, "Camera has unknown Camera2 support: " + deviceLevel);
                    break;
            }
        }

        // need to treat legacy and external as special cases; otherwise can then use numerical comparison

        if( deviceLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY ) {
            return requiredLevel == deviceLevel;
        }

        if( deviceLevel == CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL ) {
            deviceLevel = CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED;
        }
        if( requiredLevel == CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL ) {
            requiredLevel = CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED;
        }

        return requiredLevel <= deviceLevel;
    }

    /* Rather than allowing Camera2 API on all Android 5+ devices, we restrict it to certain cases.
     * This returns whether the specified camera has at least LIMITED support.
     */
    public boolean allowCamera2Support(int cameraId) {
        CameraManager manager = (CameraManager)context.getSystemService(Context.CAMERA_SERVICE);
        try {
            String cameraIdS = getExtendedCameraIdList(context)[cameraId];
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(cameraIdS);
            //return isHardwareLevelSupported(characteristics, CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY);
            return isHardwareLevelSupported(characteristics, CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED);
        }
        catch(Throwable e) {
            // in theory we should only get CameraAccessException, but Google Play shows we can get a variety of exceptions
            // from some devices, e.g., AssertionError, IllegalArgumentException, RuntimeException, so just catch everything!
            // We don't want users to experience a crash just because of buggy camera2 drivers - instead the user can switch
            // back to old camera API.
            MyDebug.logStackTrace(TAG, "exception trying to get camera characteristics", e);
        }
        return false;
    }
}
