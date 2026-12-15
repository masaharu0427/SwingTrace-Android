package jp.golfswing.swingtrace;

import android.graphics.Bitmap;

/**
 * Frames for the time-saving mode, read in increasing order.
 *
 * The hardware decoder reads the video once from the start of the range, which is much faster than
 * asking MediaMetadataRetriever for each frame. If that decoder cannot open the video (HDR, an
 * unusual format) or fails part way, the remaining frames come from the original batch reader.
 */
final class HybridFrames implements AutoCloseable {
    private final Clip clip;
    private SequentialFrames sequential;
    private BatchedFrames batched;

    HybridFrames(Clip clip, int firstIndex) {
        this.clip = clip;
        try {
            sequential = new SequentialFrames(clip, clip.time(firstIndex), clip.width, clip.height);
        } catch (Exception unavailable) {
            android.util.Log.w("SwingTrace", "Sequential reader unavailable", unavailable);
        }
    }

    Bitmap frame(int index) throws Exception {
        if (sequential != null) {
            try {
                return sequential.frame(Math.min(clip.time(index), clip.durationMs * 1000 - 1)).bitmap();
            } catch (InterruptedException cancelled) {
                throw cancelled;
            } catch (Exception failure) {
                android.util.Log.w("SwingTrace", "Sequential reader failed, switching to batches", failure);
                sequential.close();
                sequential = null;
            }
        }
        if (batched == null) batched = new BatchedFrames(clip, true);
        return batched.frame(index);
    }

    String label() {
        if (sequential != null) return "順次読み込み";
        return batched != null && batched.usingBatches() ? "一括読み込み" : "互換読み込み";
    }

    @Override public void close() throws Exception {
        try {
            if (sequential != null) sequential.close();
        } finally {
            if (batched != null) batched.close();
        }
    }
}
