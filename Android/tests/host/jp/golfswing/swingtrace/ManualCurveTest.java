package jp.golfswing.swingtrace;

import java.util.HashMap;
import java.util.HashSet;

final class ManualCurveTest {
    public static void main(String[] args) {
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
    }
}
