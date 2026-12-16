package jp.golfswing.swingtrace;

/** The color change follows the head's turnaround, not only its highest point. */
final class TurnTest {
    public static void main(String[] args) {
        // Seen from behind: the head peaks at frame 14, keeps moving toward the
        // target while dropping a little, and turns back at frame 17.
        float[][] behind = {
                {.62f, .80f}, {.62f, .80f}, {.62f, .80f}, {.62f, .80f}, {.62f, .80f},
                {.60f, .72f}, {.56f, .62f}, {.52f, .50f}, {.48f, .40f}, {.44f, .32f},
                {.41f, .26f}, {.39f, .23f}, {.37f, .21f}, {.36f, .205f}, {.35f, .20f},
                {.33f, .21f}, {.31f, .225f}, {.30f, .24f},
                {.32f, .29f}, {.36f, .38f}, {.42f, .50f}, {.50f, .63f}, {.57f, .74f}, {.62f, .80f},
                {.66f, .76f}, {.68f, .62f}, {.66f, .48f}
        };
        var found = Track.timing(rows(behind), 30);
        check(found.split() == 17, "turnaround after the highest point: " + found);

        // From behind (as in 2429.png): after the highest point the head drops
        // behind the player's head to a sharp tip (frame 15), then comes back.
        float[][] tip = {
                {.68f, .80f}, {.68f, .80f}, {.68f, .80f}, {.68f, .80f}, {.68f, .80f},
                {.66f, .74f}, {.60f, .62f}, {.50f, .50f}, {.38f, .38f}, {.25f, .30f},
                {.13f, .25f}, {.07f, .23f},
                {.12f, .27f}, {.18f, .31f}, {.22f, .34f}, {.23f, .355f},
                {.18f, .345f}, {.13f, .33f},
                {.11f, .40f}, {.14f, .50f}, {.22f, .60f}, {.32f, .70f}, {.45f, .78f}, {.60f, .83f}, {.68f, .82f},
                {.75f, .70f}, {.80f, .55f}, {.82f, .42f}
        };
        found = Track.timing(rows(tip), 30);
        check(Math.abs(found.split() - 15) <= 1, "tip behind the head: " + found);

        check(found.top() == 11, "highest point kept for the editor: " + found);
        check(Track.turnaround(rows(tip), found.top(), found.impact(), 30) == found.split(),
                "drawn rows give the same tip");
        Track.Sample[] gap = rows(tip);
        gap[13] = new Track.Sample(null, Track.Kind.MISSING, true);
        int filled = Track.turnaround(gap, 11, found.impact(), 30);
        check(Math.abs(filled - 15) <= 1, "tip found across a missing frame: " + filled);

        // As in 2434.png: the head pauses at the top for a few frames, with a
        // little noise toward the upper left, before it drops to the tip.
        java.util.List<float[]> paused = new java.util.ArrayList<>(java.util.Arrays.asList(tip));
        paused.add(12, new float[]{.066f, .228f});
        paused.add(12, new float[]{.068f, .229f});
        paused.add(12, new float[]{.065f, .227f});
        paused.add(12, new float[]{.067f, .229f});
        found = Track.timing(rows(paused.toArray(new float[0][])), 30);
        check(Math.abs(found.split() - 19) <= 1, "tip after a pause at the top: " + found);

        // Turning back right at the highest point keeps the highest point.
        float[][] direct = behind.clone();
        direct[15] = new float[]{.36f, .21f};
        direct[16] = new float[]{.38f, .23f};
        direct[17] = new float[]{.40f, .26f};
        found = Track.timing(rows(direct), 30);
        check(found.split() == 14, "direct turn stays at the top: " + found);

        // A head that keeps moving sideways while falling far is in the downswing.
        float[] x = new float[40], y = new float[40];
        for (int i = 0; i < 40; i++) { x[i] = .30f - .01f * i; y[i] = .20f + (i > 10 ? .03f * (i - 10) : 0); }
        x[0] = .50f; // sideways travel into the top
        int split = Track.turnaround(x, y, 10, 39, .6f, 30);
        check(split <= 16, "stops once the head has clearly dropped: " + split);
        System.out.println("color change at the turnaround: OK");
    }

    private static Track.Sample[] rows(float[][] points) {
        Track.Sample[] rows = new Track.Sample[points.length];
        for (int i = 0; i < points.length; i++) {
            rows[i] = new Track.Sample(new Track.Point(points[i][0], points[i][1]), Track.Kind.HEAD, false);
        }
        return rows;
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
