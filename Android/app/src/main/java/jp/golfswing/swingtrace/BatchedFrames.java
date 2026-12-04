package jp.golfswing.swingtrace;

import android.graphics.Bitmap;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;

import java.util.Arrays;
import java.util.List;

/** Bounded batches from the same retriever used by timestamp-based compatibility reads. */
final class BatchedFrames implements AutoCloseable {
    private final int batch;
    private final Clip clip;
    private final MediaMetadataRetriever reader;
    private final long[] timestamps;
    private List<Bitmap> frames = java.util.Collections.emptyList();
    private int firstIndex = -1;
    private boolean batchEnabled;
    private boolean checked;

    BatchedFrames(Clip clip, boolean allowBatch) {
        this.clip = clip;
        // Each batch decodes from the previous key frame, so larger batches read less often.
        // Keep memory bounded: up to 8 frames only for small videos.
        batch = (long) clip.originalWidth * clip.originalHeight <= 1_100_000 ? 8 : 4;
        timestamps = allowBatch && (long) clip.originalWidth * clip.originalHeight <= 2_500_000
                ? videoTimestamps(clip) : new long[0];
        reader = clip.open();
        batchEnabled = timestamps.length > 0;
    }

    boolean usingBatches() { return batchEnabled; }

    /** Size and pixel format of the first decoded batch frame, for diagnostics. */
    static volatile String firstRaw;

    Bitmap frame(int index) {
        if (batchEnabled) {
            long time = clip.time(index);
            int source = nearest(timestamps, time);
            try {
                if (firstIndex < 0 || source < firstIndex || source >= firstIndex + frames.size()) {
                    releaseFrames();
                    frames = reader.getFramesAtIndex(source, Math.min(batch, timestamps.length - source));
                    firstIndex = source;
                    if (frames == null || frames.isEmpty()) throw new IllegalStateException("Empty frame batch");
                }
                Bitmap raw = frames.get(source - firstIndex);
                if (firstRaw == null) firstRaw = raw.getWidth() + "×" + raw.getHeight() + " " + raw.getConfig();
                if (raw.getWidth() != clip.originalWidth || raw.getHeight() != clip.originalHeight)
                    throw new IllegalStateException("Different frame orientation");
                Bitmap candidate = Bitmap.createScaledBitmap(raw, clip.width, clip.height, true);
                if (candidate == raw) candidate = raw.copy(Bitmap.Config.ARGB_8888, false);
                if (candidate == null) throw new IllegalStateException("Frame copy failed");
                if (!checked) {
                    Bitmap reference = null;
                    try {
                        reference = clip.frame(reader, time);
                        if (!matches(candidate, reference)) throw new IllegalStateException("Different frame pixels");
                        checked = true;
                    } catch (RuntimeException failure) {
                        candidate.recycle();
                        throw failure;
                    } finally {
                        if (reference != null) reference.recycle();
                    }
                }
                return candidate;
            } catch (RuntimeException failure) {
                batchEnabled = false;
                releaseFrames();
            }
        }
        return clip.frame(reader, clip.time(index));
    }

    static int nearest(long[] times, long target) {
        int index = Arrays.binarySearch(times, target);
        if (index >= 0) return index;
        int high = -index - 1;
        if (high == 0) return 0;
        if (high == times.length) return high - 1;
        return target - times[high - 1] <= times[high] - target ? high - 1 : high;
    }

    private static long[] videoTimestamps(Clip clip) {
        var extractor = new MediaExtractor();
        try {
            extractor.setDataSource(clip.context, clip.uri, null);
            for (int track = 0; track < extractor.getTrackCount(); track++) {
                String mime = extractor.getTrackFormat(track).getString(MediaFormat.KEY_MIME);
                if (mime == null || !mime.startsWith("video/")) continue;
                if (clip.sourceFrameCount <= 0 || clip.sourceFrameCount > 7200) break;
                var times = new long[(int) clip.sourceFrameCount];
                extractor.selectTrack(track);
                for (int i = 0; i < times.length; i++) {
                    times[i] = extractor.getSampleTime();
                    if (times[i] < 0) return new long[0];
                    extractor.advance();
                }
                if (extractor.getSampleTime() >= 0) break;
                Arrays.sort(times);
                for (int i = 1; i < times.length; i++) if (times[i] == times[i - 1]) return new long[0];
                return times;
            }
        } catch (java.io.IOException | RuntimeException unavailable) {
            // Keep timestamp-based compatibility for unsupported providers.
        } finally {
            extractor.release();
        }
        return new long[0];
    }

    private static boolean matches(Bitmap a, Bitmap b) {
        int error = 0;
        for (int i = 1; i <= 7; i++) {
            for (int j = 1; j <= 7; j++) {
                int x = a.getWidth() * i / 8, y = a.getHeight() * j / 8;
                int p = a.getPixel(x, y), q = b.getPixel(x, y);
                error += Math.abs(((p >>> 16) & 255) - ((q >>> 16) & 255));
                error += Math.abs(((p >>> 8) & 255) - ((q >>> 8) & 255));
                error += Math.abs((p & 255) - (q & 255));
            }
        }
        return error <= 49 * 3 * 18;
    }

    private void releaseFrames() {
        if (frames != null) for (Bitmap bitmap : frames) if (bitmap != null) bitmap.recycle();
        frames = java.util.Collections.emptyList();
        firstIndex = -1;
    }

    @Override public void close() throws java.io.IOException {
        releaseFrames();
        reader.close();
    }
}
