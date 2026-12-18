package jp.golfswing.swingtrace;

/**
 * Finds the part of a video that holds the swing, so only those frames go to the detector.
 *
 * The motion pass decodes the video once and compares a coarse grid of luma samples between
 * frames about 1/30 s apart. The downswing and follow-through move the most pixels, so the
 * strongest burst of motion marks the impact area. The window keeps enough still frames before
 * it for the address and enough after it for the finish.
 */
final class SwingWindow {
    /**
     * Seconds kept before the strongest motion: address, takeaway and backswing. A slow backswing
     * with a pause at the top can take 3.5 s from takeaway to impact (1442.mp4), and the trace
     * needs the still address before it, so this is generous.
     */
    static final double BEFORE_SECONDS = 5.0;
    /** Seconds kept after the strongest motion: follow-through and finish. */
    static final double AFTER_SECONDS = 2.5;
    /** Videos up to this length are analyzed whole: a window would save little. */
    static final double SHORT_VIDEO_SECONDS = 8.0;
    /** Motion at the very start and end is usually the phone being touched. */
    static final double EDGE_SECONDS = 0.4;

    /** First and last frame to analyze, both inclusive, on the clip's frame grid. */
    record Range(int first, int last) {
        int length() { return last - first + 1; }
        boolean whole(int frameCount) { return first <= 0 && last >= frameCount - 1; }
        /** Part of a cache name. The whole video keeps the original names so older checkpoints still resume. */
        String key(int frameCount) { return whole(frameCount) ? "" : "-range" + first + "-" + last; }
        boolean contains(int frame) { return frame >= first && frame <= last; }

        static Range all(int frameCount) { return new Range(0, Math.max(0, frameCount - 1)); }

        static Range clamp(int first, int last, int frameCount) {
            int lo = Math.max(0, Math.min(frameCount - 1, first));
            int hi = Math.max(lo, Math.min(frameCount - 1, last));
            return new Range(lo, hi);
        }
    }

    /** Result of the automatic search, with the reason shown to the user when it falls back. */
    record Found(Range range, boolean automatic, String note) {}

    private SwingWindow() {}

    /**
     * Picks the swing window from motion samples.
     *
     * @param times  sample times in seconds, increasing
     * @param motion motion between each sample and the one before it (the first value is ignored)
     */
    static Found locate(double[] times, float[] motion, double durationSeconds, double fps, int frameCount) {
        Range all = Range.all(frameCount);
        if (durationSeconds <= SHORT_VIDEO_SECONDS) return new Found(all, false, "短い動画のため全体を解析");
        int n = Math.min(times.length, motion.length);
        if (n < 8) return new Found(all, false, "動きを読み取れなかったため全体を解析");

        // Take the median over about 0.2 s, not the mean. A refocus or exposure jump changes most
        // of the picture for one or two frames (2499.mp4, frames 238-239: 36% and 16% against
        // about 4% at impact). Its mean over 0.2 s beat the swing and the window started at the
        // top, so the address and backswing were never analyzed. A swing keeps moving for the
        // whole 0.2 s, so its median stays high.
        double[] smooth = new double[n];
        float[] recent = new float[n];
        for (int i = 1; i < n; i++) {
            int count = 0;
            for (int j = i; j >= 1 && times[i] - times[j] <= 0.2; j--) recent[count++] = motion[j];
            if (count == 0) continue;
            java.util.Arrays.sort(recent, 0, count);
            smooth[i] = count % 2 == 1 ? recent[count / 2] : (recent[count / 2 - 1] + recent[count / 2]) / 2.0;
        }
        int peak = -1;
        for (int i = 1; i < n; i++) {
            if (times[i] < EDGE_SECONDS || times[i] > durationSeconds - EDGE_SECONDS) continue;
            if (peak < 0 || smooth[i] > smooth[peak]) peak = i;
        }
        if (peak < 0) return new Found(all, false, "動きを読み取れなかったため全体を解析");

        // A swing stands out from the background motion. Without a clear burst, keep everything.
        double[] sorted = java.util.Arrays.copyOfRange(smooth, 1, n);
        java.util.Arrays.sort(sorted);
        double median = sorted[sorted.length / 2];
        if (smooth[peak] < 2.0 * median + 0.5) {
            return new Found(all, false, "スイングの動きがはっきりしないため全体を解析");
        }

        double impact = times[peak];
        int first = (int) Math.floor((impact - BEFORE_SECONDS) * fps);
        int last = (int) Math.ceil((impact + AFTER_SECONDS) * fps);
        Range range = Range.clamp(first, last, frameCount);
        if (range.whole(frameCount)) return new Found(all, false, "動画のほぼ全体がスイング区間のため全体を解析");
        return new Found(range, true, "スイング部分を自動で判定");
    }
}
