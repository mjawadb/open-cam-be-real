package net.sourceforge.opencamera;

import net.sourceforge.opencamera.dualcamera.DualCameraGLRenderer;
import net.sourceforge.opencamera.preview.VideoMirrorGLBridge;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class VideoMirrorTest {
    private static final float EPS = 1e-5f;

    @Test
    public void extractCropBounds_standardYFlip() {
        // Standard GLConsumer mtxFlipV with no crop
        float[] m = {
                1f,  0f, 0f, 0f,
                0f, -1f, 0f, 0f,
                0f,  0f, 1f, 0f,
                0f,  1f, 0f, 1f
        };
        float[] crop = VideoMirrorGLBridge.extractCropBounds(m);
        assertEquals(0f, crop[0], EPS);
        assertEquals(1f, crop[1], EPS);
        assertEquals(0f, crop[2], EPS);
        assertEquals(1f, crop[3], EPS);
    }

    @Test
    public void extractCropBounds_rot270FlipHWithPaddedHeight() {
        // Simulates Camera2 front-camera SurfaceTexture (ROT_270 | FLIP_H) on 1920x1088 padded to 1080
        // Column-major: s = -0.992647 * v + 0.992647, t = -1.0 * u + 1.0 (swapped axes with crop)
        float cropS = 1080f / 1088f;
        float[] m = {
                0f,    -1f,    0f, 0f,
                -cropS, 0f,    0f, 0f,
                0f,     0f,    1f, 0f,
                cropS,  1f,    0f, 1f
        };
        float[] crop = VideoMirrorGLBridge.extractCropBounds(m);
        assertEquals(0f, crop[0], EPS);
        assertEquals(cropS, crop[1], EPS);
        assertEquals(0f, crop[2], EPS);
        assertEquals(1f, crop[3], EPS);
    }

    @Test
    public void extractCropBounds_degenerateFallback() {
        float[] zero = new float[16];
        float[] crop = VideoMirrorGLBridge.extractCropBounds(zero);
        assertEquals(0f, crop[0], EPS);
        assertEquals(1f, crop[1], EPS);
        assertEquals(0f, crop[2], EPS);
        assertEquals(1f, crop[3], EPS);
    }

    @Test
    public void timestampAligner_removesBoottimeSleepOffset() {
        // Simulate phone asleep 12h 50m (CLOCK_BOOTTIME ahead of CLOCK_MONOTONIC by 46,200s)
        long sleepOffsetNs = (12L * 3600L + 50L * 60L) * 1_000_000_000L;
        long monoStartNs = 1_000_000_000_000L;
        long rawStartNs = monoStartNs + sleepOffsetNs;

        VideoMirrorGLBridge.TimestampAligner aligner = new VideoMirrorGLBridge.TimestampAligner();
        long t0 = aligner.alignToMonotonicNs(rawStartNs, monoStartNs);
        // 20 seconds later (600 frames at 30fps)
        long twentySecNs = 20L * 1_000_000_000L;
        long tEnd = aligner.alignToMonotonicNs(rawStartNs + twentySecNs, monoStartNs + twentySecNs + 5_000_000L);

        assertEquals(monoStartNs, t0);
        assertEquals(twentySecNs, tEnd - t0);
    }

    @Test
    public void centerCropScale_portraitCameraToSquareHalfSplit() {
        // 1280x720 sensor rotated 90 deg -> upright 720x1280 (aspect 9/16 = 0.5625)
        // Destination top-half split on 1080x1920 -> 1080x960 (aspect 1.125)
        // Source is taller than destination -> crop top/bottom: scaleX = 1.0, scaleY = 0.5625 / 1.125 = 0.5
        float[] scale = DualCameraGLRenderer.computeCenterCropScale(1280, 720, 90, 1080f, 960f);
        assertEquals(1.0f, scale[0], EPS);
        assertEquals(0.5f, scale[1], EPS);
    }

    @Test
    public void centerCropScale_portraitCameraToPortraitPiP() {
        // 1280x960 sensor rotated 270 deg -> upright 960x1280 (aspect 3:4 = 0.75)
        // Destination 3:4 BeReal PiP card (324x432, aspect 0.75) -> exact 1:1 fit
        float[] scale = DualCameraGLRenderer.computeCenterCropScale(1280, 960, 270, 324f, 432f);
        assertEquals(1.0f, scale[0], EPS);
        assertEquals(1.0f, scale[1], EPS);
    }
}
