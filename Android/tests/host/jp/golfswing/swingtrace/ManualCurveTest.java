package jp.golfswing.swingtrace;

import java.util.HashMap;
import java.util.HashSet;

final class ManualCurveTest {
    public static void main(String[] args) {
        ManualCurve.smoothing = 0;
        var manual = new HashMap<Integer, Track.Point>();
        // Taps every 3 frames around the top of the swing, then one far away.
        manual.put(10, new Track.Point(.50f, .40f));
        manual.put(13, new Track.Point(.45f, .20f));
        manual.put(16, new Track.Point(.40f, .05f));
        manual.put(19, new Track.Point(.38f, .02f));
        manual.put(60, new Track.Point(.70f, .80f));
        var excluded = new HashSet<Integer>();
        Track.Point[] curve = ManualCurve.curve(80, manual, excluded, 30);
        for (var e : manual.entrySet()) {
            if (e.getKey() == 60) continue;
            if (curve[e.getKey()] == null || curve[e.getKey()].distance(e.getValue()) > 1e-6f)
                throw new AssertionError("curve must pass through tap " + e.getKey());
        }
        for (int i = 10; i <= 19; i++) if (curve[i] == null) throw new AssertionError("gap at " + i);
        if (curve[9] != null || curve[20] != null || curve[40] != null || curve[60] != null)
            throw new AssertionError("far taps must not be joined");
        // Between taps the curve stays near the taps (no loops or overshoot).
        for (int i = 10; i <= 19; i++) {
            if (curve[i].y() < -.01f || curve[i].y() > .41f || curve[i].x() < .37f || curve[i].x() > .51f)
                throw new AssertionError("overshoot at " + i + ": " + curve[i]);
        }
        excluded.add(14);
        Track.Point[] cut = ManualCurve.curve(80, manual, excluded, 30);
        if (cut[14] != null || cut[11] == null || cut[17] == null) throw new AssertionError("exclusion must split the curve");
        System.out.println("Manual curve through taps: OK");
        smoothing();
    }

    /** Taps a few pixels off a true arc: smoothing must bring the line closer to the arc. */
    static void smoothing() {
        var taps = new HashMap<Integer, Track.Point>();
        java.util.Random random = new java.util.Random(7);
        int first = 0, last = 36;
        for (int f = first; f <= last; f += 3) {
            double angle = Math.PI * f / last;
            float noise = f == first || f == last ? 0 : .008f; // about 6 px on a 720 px frame
            taps.put(f, new Track.Point((float) (.5 + .3 * Math.cos(angle) + noise * random.nextGaussian()),
                    (float) (.5 - .3 * Math.sin(angle) + noise * random.nextGaussian())));
        }
        var none = new HashSet<Integer>();
        double[] error = new double[2];
        for (int level : new int[]{0, 2}) {
            ManualCurve.smoothing = level;
            Track.Point[] curve = ManualCurve.curve(40, taps, none, 30);
            if (curve[first].distance(taps.get(first)) > 1e-4f || curve[last].distance(taps.get(last)) > 1e-4f)
                throw new AssertionError("ends must stay on the first and last tap");
            double worst = 0;
            for (int f = first; f <= last; f++) {
                double r = Math.hypot(curve[f].x() - .5, curve[f].y() - .5);
                worst = Math.max(worst, Math.abs(r - .3));
            }
            error[level == 0 ? 0 : 1] = worst;
        }
        if (!(error[1] < error[0])) throw new AssertionError("smoothing did not help: " + error[0] + " -> " + error[1]);
        ManualCurve.smoothing = 2;
        System.out.printf("Manual curve smoothing: OK (worst distance from arc %.4f -> %.4f)%n", error[0], error[1]);
    }
}
