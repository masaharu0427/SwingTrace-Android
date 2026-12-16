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
