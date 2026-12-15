package jp.golfswing.swingtrace;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.SystemClock;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Decodes the whole video once and measures how much the picture changes over time.
 * Only a coarse grid of the brightness plane is read, so this is far cheaper than the detector.
 */
final class MotionScan {
    private static final int GRID = 64;
    private static final long STEP_US = 33_000;
    private static final long CODEC_TIMEOUT_NS = 5_000_000_000L;

    interface Progress { void at(int percent); }

    private MotionScan() {}

    static SwingWindow.Found find(Clip clip, Progress progress) throws Exception {
        double seconds = clip.durationMs / 1000.0;
        if (seconds <= SwingWindow.SHORT_VIDEO_SECONDS) {
            return new SwingWindow.Found(SwingWindow.Range.all(clip.frameCount), false, "短い動画のため全体を解析");
        }
        double[] times = new double[4096];
        float[] motion = new float[4096];
        int count = 0;
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try {
            extractor.setDataSource(clip.context, clip.uri, null);
            int track = -1;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) { track = i; break; }
            }
            if (track < 0) throw new IOException("Missing video track");
            MediaFormat format = extractor.getTrackFormat(track);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            extractor.selectTrack(track);
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
            codec.configure(format, null, null, 0);
            codec.start();

            var info = new MediaCodec.BufferInfo();
            int[] previous = null, current = new int[GRID * GRID];
            long lastSampleUs = Long.MIN_VALUE;
            boolean inputEnded = false, outputEnded = false;
            long lastProgress = SystemClock.elapsedRealtimeNanos();
            int reported = -1;
            while (!outputEnded) {
                VideoOutput.checkCancelled();
                if (!inputEnded) {
                    int in = codec.dequeueInputBuffer(0);
                    if (in >= 0) {
                        ByteBuffer buffer = codec.getInputBuffer(in);
                        if (buffer == null) throw new IOException("No video input buffer");
                        buffer.clear();
                        int size = extractor.readSampleData(buffer, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputEnded = true;
                        } else {
                            codec.queueInputBuffer(in, 0, size, extractor.getSampleTime(), 0);
                            extractor.advance();
                        }
                        lastProgress = SystemClock.elapsedRealtimeNanos();
                    }
                }
                int out = codec.dequeueOutputBuffer(info, 5_000);
                if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || out == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) lastProgress = SystemClock.elapsedRealtimeNanos();
                    if (SystemClock.elapsedRealtimeNanos() - lastProgress > CODEC_TIMEOUT_NS) {
                        throw new IOException("Motion scan decoder timed out");
                    }
                    continue;
                }
                if (out < 0) continue;
                lastProgress = SystemClock.elapsedRealtimeNanos();
                outputEnded = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                try {
                    if (info.size == 0 || (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) continue;
                    // About 30 samples per second is enough, also for 120/240 fps footage.
                    if (lastSampleUs != Long.MIN_VALUE && info.presentationTimeUs - lastSampleUs < STEP_US) continue;
                    try (Image image = codec.getOutputImage(out)) {
                        if (image == null || image.getFormat() != ImageFormat.YUV_420_888) {
                            throw new IOException("Decoder did not provide a flexible YUV image");
                        }
                        sampleLuma(image, current);
                    }
                    if (count == times.length) {
                        times = java.util.Arrays.copyOf(times, count * 2);
                        motion = java.util.Arrays.copyOf(motion, count * 2);
                    }
                    times[count] = info.presentationTimeUs / 1e6;
                    motion[count] = previous == null ? 0 : difference(previous, current);
                    count++;
                    lastSampleUs = info.presentationTimeUs;
                    int[] spare = previous == null ? new int[GRID * GRID] : previous;
                    previous = current;
                    current = spare;
                    int percent = (int) Math.min(99, info.presentationTimeUs / 10 / Math.max(1, clip.durationMs));
                    if (progress != null && percent != reported) {
                        reported = percent;
                        progress.at(percent);
                    }
                } finally {
                    codec.releaseOutputBuffer(out, false);
                }
            }
        } finally {
            try {
                if (codec != null) {
                    try { codec.stop(); } catch (RuntimeException ignored) {}
                    codec.release();
                }
            } finally {
                extractor.release();
            }
        }
        return SwingWindow.locate(java.util.Arrays.copyOf(times, count), java.util.Arrays.copyOf(motion, count),
                seconds, clip.fps, clip.frameCount);
    }

    /** Reads a GRID x GRID grid of brightness values. Orientation does not matter for the motion amount. */
    private static void sampleLuma(Image image, int[] target) {
        Rect crop = image.getCropRect();
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buffer = plane.getBuffer();
        int start = buffer.position(), row = plane.getRowStride(), pixel = plane.getPixelStride();
        for (int gy = 0, i = 0; gy < GRID; gy++) {
            int y = crop.top + (int) ((gy + .5) * crop.height() / GRID);
            for (int gx = 0; gx < GRID; gx++, i++) {
                int x = crop.left + (int) ((gx + .5) * crop.width() / GRID);
                target[i] = buffer.get(start + y * row + x * pixel) & 255;
            }
        }
    }

    /** Percentage of grid points whose brightness changed clearly. Robust to small exposure drift. */
    private static float difference(int[] a, int[] b) {
        int changed = 0;
        for (int i = 0; i < a.length; i++) if (Math.abs(a[i] - b[i]) > 14) changed++;
        return 100f * changed / a.length;
    }
}
