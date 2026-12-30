package net.sourceforge.opencamera;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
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
import android.os.ParcelFileDescriptor;
import android.util.Log;
import android.view.Surface;

import net.sourceforge.opencamera.preview.ApplicationInterface;
import net.sourceforge.opencamera.preview.VideoMirrorGLBridge;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Hardware-accelerated GPU post-record video mirror processor.
 *  Used when recording with Camera1 API (where MediaRecorder uses VideoSource.CAMERA)
 *  or when real-time Camera2 GL mirroring is unavailable (e.g. constrained high-speed sessions).
 *
 *  Video frames are decoded via hardware MediaCodec into an OpenGL ES SurfaceTexture,
 *  horizontally mirrored in viewer orientation on the GPU, and re-encoded via hardware MediaCodec.
 *  Audio tracks are copied losslessly without re-encoding.
 */
public class VideoMirrorProcessor {
    private static final String TAG = "VideoMirrorProcessor";
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    private static final long CODEC_TIMEOUT_US = 10000L;
    private static final long FRAME_WAIT_TIMEOUT_MS = 2500L;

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

    private static final Pattern ISO6709_PATTERN = Pattern.compile("([+-]\\d+(?:\\.\\d+)?)([+-]\\d+(?:\\.\\d+)?)");

    /** Mirrors the recorded video file horizontally in viewer coordinates and replaces it in place.
     *  If anything fails or the format is unsupported, the original video is left completely intact.
     *  @return true if the video was mirrored and replaced successfully.
     */
    public static boolean mirrorVideo(Context context, ApplicationInterface.VideoMethod video_method, Uri uri, String filename) {
        if( MyDebug.LOG ) {
            Log.d(TAG, "mirrorVideo: method=" + video_method + " uri=" + uri + " filename=" + filename);
        }
        if( video_method == ApplicationInterface.VideoMethod.FILE && (filename == null || filename.isEmpty()) ) {
            return false;
        }
        if( video_method != ApplicationInterface.VideoMethod.FILE && uri == null ) {
            return false;
        }

        File tempOutFile = new File(context.getCacheDir(), "oc_mirror_" + System.currentTimeMillis() + ".mp4");
        ParcelFileDescriptor readPfd = null;
        ParcelFileDescriptor audioReadPfd = null;
        MediaExtractor videoExtractor = null;
        MediaExtractor audioExtractor = null;
        MediaCodec decoder = null;
        MediaCodec encoder = null;
        MediaMuxer muxer = null;
        GlTranscodeSurface glSurface = null;
        boolean muxerStarted = false;

        try {
            // 1. Read metadata (rotation, bitrate, location)
            int rotation = 0;
            int sourceBitrate = 0;
            String locationStr = null;
            MediaMetadataRetriever retriever = new MediaMetadataRetriever();
            ParcelFileDescriptor metaPfd = null;
            try {
                if( video_method == ApplicationInterface.VideoMethod.FILE ) {
                    retriever.setDataSource(filename);
                }
                else {
                    metaPfd = context.getContentResolver().openFileDescriptor(uri, "r");
                    if( metaPfd == null )
                        return false;
                    retriever.setDataSource(metaPfd.getFileDescriptor());
                }
                String rotStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
                if( rotStr != null ) {
                    try {
                        rotation = Integer.parseInt(rotStr);
                    }
                    catch(NumberFormatException ignored) {
                    }
                }
                String brStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE);
                if( brStr != null ) {
                    try {
                        sourceBitrate = Integer.parseInt(brStr);
                    }
                    catch(NumberFormatException ignored) {
                    }
                }
                locationStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION);
            }
            catch(Exception e) {
                if( MyDebug.LOG )
                    Log.w(TAG, "Failed reading metadata", e);
            }
            finally {
                try {
                    retriever.release();
                }
                catch(Exception ignored) {
                }
                closeQuietly(metaPfd);
            }

            // 2. Open video extractor
            videoExtractor = new MediaExtractor();
            if( video_method == ApplicationInterface.VideoMethod.FILE ) {
                videoExtractor.setDataSource(filename);
            }
            else {
                readPfd = context.getContentResolver().openFileDescriptor(uri, "r");
                if( readPfd == null )
                    return false;
                videoExtractor.setDataSource(readPfd.getFileDescriptor());
            }

            int videoTrackIndex = -1;
            int audioTrackIndex = -1;
            MediaFormat videoFormat = null;
            MediaFormat audioFormat = null;
            int trackCount = videoExtractor.getTrackCount();
            for(int i = 0; i < trackCount; i++) {
                MediaFormat fmt = videoExtractor.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if( mime == null )
                    continue;
                if( videoTrackIndex < 0 && mime.startsWith("video/") ) {
                    videoTrackIndex = i;
                    videoFormat = fmt;
                }
                else if( audioTrackIndex < 0 && mime.startsWith("audio/") ) {
                    audioTrackIndex = i;
                    audioFormat = fmt;
                }
            }

            if( videoTrackIndex < 0 || videoFormat == null ) {
                if( MyDebug.LOG )
                    Log.w(TAG, "No video track found");
                return false;
            }

            String videoMime = videoFormat.getString(MediaFormat.KEY_MIME);
            if( videoMime == null || (!"video/avc".equals(videoMime) && !"video/hevc".equals(videoMime) && !"video/mp4v-es".equals(videoMime)) ) {
                if( MyDebug.LOG )
                    Log.w(TAG, "Unsupported video mime for MP4 mirroring: " + videoMime);
                return false;
            }

            // Also check audio mime compatibility with MP4 muxer
            if( audioFormat != null ) {
                String audioMime = audioFormat.getString(MediaFormat.KEY_MIME);
                if( audioMime == null || (!audioMime.equals("audio/mp4a-latm") && !audioMime.equals("audio/3gpp") && !audioMime.equals("audio/amr-wb")) ) {
                    if( MyDebug.LOG )
                        Log.w(TAG, "Unsupported audio mime for MP4 muxer: " + audioMime);
                    return false;
                }
            }

            int width = videoFormat.getInteger(MediaFormat.KEY_WIDTH);
            int height = videoFormat.getInteger(MediaFormat.KEY_HEIGHT);
            if( width <= 0 || height <= 0 ) {
                return false;
            }

            if( rotation == 0 && videoFormat.containsKey(MediaFormat.KEY_ROTATION) ) {
                try {
                    rotation = videoFormat.getInteger(MediaFormat.KEY_ROTATION);
                }
                catch(Exception ignored) {
                }
            }
            rotation = ((rotation % 360) + 360) % 360;

            int frameRate = 30;
            if( videoFormat.containsKey(MediaFormat.KEY_FRAME_RATE) ) {
                try {
                    int fr = videoFormat.getInteger(MediaFormat.KEY_FRAME_RATE);
                    if( fr > 0 )
                        frameRate = fr;
                }
                catch(Exception ignored) {
                }
            }

            int bitrate = sourceBitrate;
            if( bitrate <= 0 ) {
                bitrate = (int) Math.max(4_000_000L, Math.min(24_000_000L, (long) width * height * 6L));
            }

            // Mirror horizontally in viewer orientation:
            // If playback rotates 90 or 270 CW, screen horizontal is raw buffer Y; else raw buffer X.
            boolean is90Or270 = (rotation == 90 || rotation == 270);
            boolean flipX = !is90Or270;
            boolean flipY = is90Or270;

            if( MyDebug.LOG ) {
                Log.d(TAG, "Transcoding " + width + "x" + height + " rot=" + rotation + " fps=" + frameRate
                        + " br=" + bitrate + " mime=" + videoMime + " flipX=" + flipX + " flipY=" + flipY);
            }

            // 3. Configure hardware video encoder
            String encoderMime = "video/hevc".equals(videoMime) ? "video/hevc" : "video/avc";
            encoder = createAndConfigureEncoder(encoderMime, width, height, bitrate, frameRate);
            if( encoder == null && !"video/avc".equals(encoderMime) ) {
                encoderMime = "video/avc";
                encoder = createAndConfigureEncoder(encoderMime, width, height, bitrate, frameRate);
            }
            if( encoder == null ) {
                Log.e(TAG, "Unable to configure hardware video encoder");
                return false;
            }
            Surface encoderInputSurface = encoder.createInputSurface();
            encoder.start();

            // 4. Configure OpenGL ES mirror bridge
            glSurface = new GlTranscodeSurface(encoderInputSurface, width, height, flipX, flipY);

            // 5. Configure hardware video decoder
            // Clear KEY_ROTATION so the decoder outputs unrotated raw frames matching encoder width x height
            videoFormat.setInteger(MediaFormat.KEY_ROTATION, 0);
            decoder = MediaCodec.createDecoderByType(videoMime);
            decoder.configure(videoFormat, glSurface.getDecoderSurface(), null, 0);
            decoder.start();

            // 6. Configure MediaMuxer
            muxer = new MediaMuxer(tempOutFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            muxer.setOrientationHint(rotation);
            if( locationStr != null ) {
                Matcher matcher = ISO6709_PATTERN.matcher(locationStr);
                if( matcher.find() ) {
                    try {
                        float lat = Float.parseFloat(matcher.group(1));
                        float lon = Float.parseFloat(matcher.group(2));
                        muxer.setLocation(lat, lon);
                    }
                    catch(Exception ignored) {
                    }
                }
            }

            // 7. Video decode -> GPU mirror -> encode loop
            videoExtractor.selectTrack(videoTrackIndex);
            long baseVideoPtsUs = videoExtractor.getSampleTime();
            if( baseVideoPtsUs < 0L ) {
                baseVideoPtsUs = 0L;
            }
            MediaCodec.BufferInfo decoderBufferInfo = new MediaCodec.BufferInfo();
            MediaCodec.BufferInfo encoderBufferInfo = new MediaCodec.BufferInfo();

            int muxerVideoTrack = -1;
            int muxerAudioTrack = -1;
            boolean extractorDone = false;
            boolean decoderDone = false;
            boolean encoderDone = false;
            int framesRendered = 0;
            long lastVideoOutPtsUs = -1L;

            while( !encoderDone ) {
                // Feed compressed video packets into decoder
                if( !extractorDone ) {
                    int inIdx = decoder.dequeueInputBuffer(CODEC_TIMEOUT_US);
                    if( inIdx >= 0 ) {
                        ByteBuffer inBuf = decoder.getInputBuffer(inIdx);
                        if( inBuf != null ) {
                            int sampleSize = videoExtractor.readSampleData(inBuf, 0);
                            if( sampleSize < 0 ) {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                extractorDone = true;
                            }
                            else {
                                long ptsUs = Math.max(0L, videoExtractor.getSampleTime() - baseVideoPtsUs);
                                int sampleFlags = videoExtractor.getSampleFlags();
                                int codecFlags = ((sampleFlags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0)
                                        ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                                decoder.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, codecFlags);
                                videoExtractor.advance();
                            }
                        }
                    }
                }

                // Drain encoder output buffers
                boolean encoderOutputAvailable = true;
                while( encoderOutputAvailable ) {
                    int encOutIdx = encoder.dequeueOutputBuffer(encoderBufferInfo, 0);
                    if( encOutIdx == MediaCodec.INFO_TRY_AGAIN_LATER ) {
                        encoderOutputAvailable = false;
                    }
                    else if( encOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ) {
                        if( !muxerStarted ) {
                            MediaFormat newFormat = encoder.getOutputFormat();
                            muxerVideoTrack = muxer.addTrack(newFormat);
                            if( audioFormat != null ) {
                                muxerAudioTrack = muxer.addTrack(audioFormat);
                            }
                            muxer.start();
                            muxerStarted = true;
                        }
                    }
                    else if( encOutIdx >= 0 ) {
                        ByteBuffer encodedData = encoder.getOutputBuffer(encOutIdx);
                        if( (encoderBufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 ) {
                            encoderBufferInfo.size = 0;
                        }
                        if( encoderBufferInfo.size > 0 && muxerStarted && encodedData != null ) {
                            if( encoderBufferInfo.presentationTimeUs < 0L ) {
                                encoderBufferInfo.presentationTimeUs = (lastVideoOutPtsUs >= 0L) ? lastVideoOutPtsUs + 1L : 0L;
                            }
                            else if( lastVideoOutPtsUs >= 0L && encoderBufferInfo.presentationTimeUs < lastVideoOutPtsUs ) {
                                encoderBufferInfo.presentationTimeUs = lastVideoOutPtsUs;
                            }
                            lastVideoOutPtsUs = encoderBufferInfo.presentationTimeUs;
                            encodedData.position(encoderBufferInfo.offset);
                            encodedData.limit(encoderBufferInfo.offset + encoderBufferInfo.size);
                            muxer.writeSampleData(muxerVideoTrack, encodedData, encoderBufferInfo);
                        }
                        boolean isEos = (encoderBufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        encoder.releaseOutputBuffer(encOutIdx, false);
                        if( isEos ) {
                            encoderDone = true;
                            encoderOutputAvailable = false;
                        }
                    }
                }

                // Drain decoder output frames -> render mirrored -> submit to encoder
                if( !decoderDone ) {
                    int decOutIdx = decoder.dequeueOutputBuffer(decoderBufferInfo, CODEC_TIMEOUT_US);
                    if( decOutIdx >= 0 ) {
                        boolean isEos = (decoderBufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        boolean doRender = (decoderBufferInfo.size > 0);
                        if( doRender ) {
                            glSurface.prepareForNewFrame();
                        }
                        decoder.releaseOutputBuffer(decOutIdx, doRender);
                        if( doRender ) {
                            long normPtsUs = Math.max(0L, decoderBufferInfo.presentationTimeUs);
                            if( glSurface.awaitAndDrawMirroredFrame(normPtsUs * 1000L) ) {
                                framesRendered++;
                            }
                        }
                        if( isEos ) {
                            decoderDone = true;
                            encoder.signalEndOfInputStream();
                        }
                    }
                }
            }

            if( framesRendered == 0 || !muxerStarted ) {
                if( MyDebug.LOG )
                    Log.w(TAG, "No frames rendered during mirror transcode");
                return false;
            }

            // 8. Copy audio track losslessly without re-encoding
            if( audioTrackIndex >= 0 && muxerAudioTrack >= 0 ) {
                audioExtractor = new MediaExtractor();
                if( video_method == ApplicationInterface.VideoMethod.FILE ) {
                    audioExtractor.setDataSource(filename);
                }
                else {
                    audioReadPfd = context.getContentResolver().openFileDescriptor(uri, "r");
                    if( audioReadPfd != null ) {
                        audioExtractor.setDataSource(audioReadPfd.getFileDescriptor());
                    }
                }
                if( video_method == ApplicationInterface.VideoMethod.FILE || audioReadPfd != null ) {
                    audioExtractor.selectTrack(audioTrackIndex);
                    long baseAudioPtsUs = audioExtractor.getSampleTime();
                    if( baseAudioPtsUs < 0L ) {
                        baseAudioPtsUs = 0L;
                    }
                    ByteBuffer audioBuf = ByteBuffer.allocate(256 * 1024);
                    MediaCodec.BufferInfo audioInfo = new MediaCodec.BufferInfo();
                    long lastAudioPts = -1L;
                    while( true ) {
                        audioBuf.clear();
                        int sampleSize = audioExtractor.readSampleData(audioBuf, 0);
                        if( sampleSize < 0 ) {
                            break;
                        }
                        long rawPtsUs = audioExtractor.getSampleTime();
                        if( rawPtsUs < 0 ) {
                            audioExtractor.advance();
                            continue;
                        }
                        long ptsUs = Math.max(0L, rawPtsUs - baseAudioPtsUs);
                        if( lastAudioPts >= 0 && ptsUs < lastAudioPts ) {
                            ptsUs = lastAudioPts;
                        }
                        lastAudioPts = ptsUs;
                        audioInfo.offset = 0;
                        audioInfo.size = sampleSize;
                        audioInfo.presentationTimeUs = ptsUs;
                        int flags = audioExtractor.getSampleFlags();
                        audioInfo.flags = ((flags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0)
                                ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                        muxer.writeSampleData(muxerAudioTrack, audioBuf, audioInfo);
                        audioExtractor.advance();
                    }
                }
            }

            // Finalize muxer BEFORE replacing the original file
            muxer.stop();
            muxer.release();
            muxer = null;
            muxerStarted = false;

            // Close extractors before overwriting source file
            videoExtractor.release();
            videoExtractor = null;
            closeQuietly(readPfd);
            readPfd = null;
            if( audioExtractor != null ) {
                audioExtractor.release();
                audioExtractor = null;
            }
            closeQuietly(audioReadPfd);
            audioReadPfd = null;

            if( !tempOutFile.exists() || tempOutFile.length() == 0 ) {
                return false;
            }

            // 9. Replace original file with mirrored MP4
            replaceOriginalVideo(context, video_method, uri, filename, tempOutFile);
            if( MyDebug.LOG )
                Log.d(TAG, "Successfully mirrored video (" + framesRendered + " frames)");
            return true;
        }
        catch(Throwable t) {
            Log.e(TAG, "Failed to mirror video, keeping original", t);
            return false;
        }
        finally {
            if( decoder != null ) {
                try {
                    decoder.stop();
                }
                catch(Exception ignored) {
                }
                try {
                    decoder.release();
                }
                catch(Exception ignored) {
                }
            }
            if( encoder != null ) {
                try {
                    encoder.stop();
                }
                catch(Exception ignored) {
                }
                try {
                    encoder.release();
                }
                catch(Exception ignored) {
                }
            }
            if( glSurface != null ) {
                glSurface.release();
            }
            if( muxer != null ) {
                if( muxerStarted ) {
                    try {
                        muxer.stop();
                    }
                    catch(Exception ignored) {
                    }
                }
                try {
                    muxer.release();
                }
                catch(Exception ignored) {
                }
            }
            if( videoExtractor != null ) {
                try {
                    videoExtractor.release();
                }
                catch(Exception ignored) {
                }
            }
            if( audioExtractor != null ) {
                try {
                    audioExtractor.release();
                }
                catch(Exception ignored) {
                }
            }
            closeQuietly(readPfd);
            closeQuietly(audioReadPfd);
            if( tempOutFile.exists() ) {
                //noinspection ResultOfMethodCallIgnored
                tempOutFile.delete();
            }
        }
    }

    private static MediaCodec createAndConfigureEncoder(String mime, int width, int height, int bitrate, int frameRate) {
        MediaCodec codec = null;
        try {
            MediaFormat format = MediaFormat.createVideoFormat(mime, width, height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            codec = MediaCodec.createEncoderByType(mime);
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            return codec;
        }
        catch(Exception e) {
            if( MyDebug.LOG )
                Log.w(TAG, "Failed configuring encoder for " + mime, e);
            if( codec != null ) {
                try {
                    codec.release();
                }
                catch(Exception ignored) {
                }
            }
            return null;
        }
    }

    private static void replaceOriginalVideo(Context context, ApplicationInterface.VideoMethod video_method, Uri uri, String filename, File tempOutFile) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        if( video_method == ApplicationInterface.VideoMethod.FILE ) {
            File targetFile = new File(filename);
            try( FileInputStream in = new FileInputStream(tempOutFile);
                 FileOutputStream out = new FileOutputStream(targetFile, false) ) {
                int len;
                while( (len = in.read(buffer)) != -1 ) {
                    out.write(buffer, 0, len);
                }
                out.flush();
                out.getFD().sync();
            }
        }
        else {
            ParcelFileDescriptor writePfd = null;
            try {
                try {
                    writePfd = context.getContentResolver().openFileDescriptor(uri, "wt");
                }
                catch(Exception e) {
                    writePfd = context.getContentResolver().openFileDescriptor(uri, "w");
                }
                if( writePfd == null ) {
                    throw new IOException("Unable to open output Uri for writing: " + uri);
                }
                try( FileInputStream in = new FileInputStream(tempOutFile);
                     FileOutputStream out = new FileOutputStream(writePfd.getFileDescriptor()) ) {
                    int len;
                    while( (len = in.read(buffer)) != -1 ) {
                        out.write(buffer, 0, len);
                    }
                    out.flush();
                    out.getFD().sync();
                }
            }
            finally {
                closeQuietly(writePfd);
            }
        }
    }

    private static void closeQuietly(ParcelFileDescriptor pfd) {
        if( pfd != null ) {
            try {
                pfd.close();
            }
            catch(IOException ignored) {
            }
        }
    }

    /** Synchronous OpenGL ES surface bridge used during MediaCodec transcode. */
    private static class GlTranscodeSurface implements SurfaceTexture.OnFrameAvailableListener {
        private final int width;
        private final int height;
        private final boolean flipX;
        private final boolean flipY;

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

        private final FloatBuffer vertexBuffer;
        private final FloatBuffer texCoordBuffer;
        private final float[] stMatrix = new float[16];

        private final HandlerThread callbackThread;
        private final Object frameSyncLock = new Object();
        private boolean frameAvailable = false;

        private SurfaceTexture surfaceTexture;
        private Surface decoderSurface;

        GlTranscodeSurface(Surface encoderSurface, int width, int height, boolean flipX, boolean flipY) {
            this.width = width;
            this.height = height;
            this.flipX = flipX;
            this.flipY = flipY;

            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if( eglDisplay == EGL14.EGL_NO_DISPLAY ) {
                throw new RuntimeException("Unable to get EGL14 display");
            }
            int[] version = new int[2];
            if( !EGL14.eglInitialize(eglDisplay, version, 0, version, 1) ) {
                throw new RuntimeException("Unable to initialize EGL14");
            }

            EGLConfig config = chooseConfig(true);
            if( config == null )
                config = chooseConfig(false);
            if( config == null )
                throw new RuntimeException("Unable to find EGLConfig");

            int[] ctxAttribs = { EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE };
            eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
            if( eglContext == null || eglContext == EGL14.EGL_NO_CONTEXT ) {
                throw new RuntimeException("Unable to create EGLContext");
            }

            int[] surfAttribs = { EGL14.EGL_NONE };
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, encoderSurface, surfAttribs, 0);
            if( eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE ) {
                throw new RuntimeException("Unable to create EGLSurface");
            }

            if( !EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext) ) {
                throw new RuntimeException("eglMakeCurrent failed");
            }

            program = VideoMirrorGLBridge.createProgram(VERTEX_SHADER, FRAGMENT_SHADER);
            aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition");
            aTexCoordLoc = GLES20.glGetAttribLocation(program, "aTexCoord");
            uCropLoc = GLES20.glGetUniformLocation(program, "uCrop");
            uFlipXLoc = GLES20.glGetUniformLocation(program, "uFlipX");
            uFlipYLoc = GLES20.glGetUniformLocation(program, "uFlipY");

            vertexBuffer = ByteBuffer.allocateDirect(FULL_QUAD_VERTICES.length * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            vertexBuffer.put(FULL_QUAD_VERTICES).position(0);

            texCoordBuffer = ByteBuffer.allocateDirect(FULL_QUAD_TEXCOORDS.length * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            texCoordBuffer.put(FULL_QUAD_TEXCOORDS).position(0);

            int[] textures = new int[1];
            GLES20.glGenTextures(1, textures, 0);
            oesTexId = textures[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

            callbackThread = new HandlerThread("VideoMirrorCallbackThread");
            callbackThread.start();
            Handler callbackHandler = new Handler(callbackThread.getLooper());

            surfaceTexture = new SurfaceTexture(oesTexId);
            surfaceTexture.setOnFrameAvailableListener(this, callbackHandler);
            decoderSurface = new Surface(surfaceTexture);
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

        Surface getDecoderSurface() {
            return decoderSurface;
        }

        void prepareForNewFrame() {
            synchronized( frameSyncLock ) {
                frameAvailable = false;
            }
        }

        @Override
        public void onFrameAvailable(SurfaceTexture st) {
            synchronized( frameSyncLock ) {
                frameAvailable = true;
                frameSyncLock.notifyAll();
            }
        }

        boolean awaitAndDrawMirroredFrame(long presentationTimeNs) {
            synchronized( frameSyncLock ) {
                long deadline = System.currentTimeMillis() + FRAME_WAIT_TIMEOUT_MS;
                while( !frameAvailable ) {
                    long remaining = deadline - System.currentTimeMillis();
                    if( remaining <= 0 ) {
                        return false;
                    }
                    try {
                        frameSyncLock.wait(remaining);
                    }
                    catch(InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
                frameAvailable = false;
            }

            surfaceTexture.updateTexImage();
            surfaceTexture.getTransformMatrix(stMatrix);
            float[] crop = VideoMirrorGLBridge.extractCropBounds(stMatrix);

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

            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, presentationTimeNs);
            EGL14.eglSwapBuffers(eglDisplay, eglSurface);
            return true;
        }

        void release() {
            if( surfaceTexture != null ) {
                try {
                    surfaceTexture.setOnFrameAvailableListener(null);
                }
                catch(Exception ignored) {
                }
            }
            if( decoderSurface != null ) {
                decoderSurface.release();
                decoderSurface = null;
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
            callbackThread.quitSafely();
        }
    }
}
