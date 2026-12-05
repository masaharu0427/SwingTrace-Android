package jp.golfswing.swingtrace;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Manual points that are close in time are joined by a curve through them, and the AI result
 * between them is ignored. Used where a training aid or the frame edge confuses the AI.
 * The curve is a centripetal Catmull-Rom spline: it passes through every tapped point and
 * does not form loops or overshoot between unevenly spaced points.
 */
final class ManualCurve {
    /** Manual points at most this far apart in time are joined. */
    static final double MAX_GAP_SECONDS = .5;

    private ManualCurve() {}

    /** Largest frame gap joined at this frame rate. */
    static int maxGap(double fps) {
        return Math.max(2, (int) Math.round(MAX_GAP_SECONDS * fps));
    }

    /** Replaces samples between joined manual points with points on the curve. */
    static Track.Sample[] fill(Track.Sample[] samples, Map<Integer, Track.Point> manual,
                               Set<Integer> excluded, double fps) {
        Track.Point[] curve = curve(samples.length, manual, excluded, fps);
        Track.Sample[] result = samples.clone();
        for (int i = 0; i < result.length; i++) {
            if (curve[i] == null || manual.containsKey(i)) continue;
            result[i] = new Track.Sample(curve[i], Track.Kind.ESTIMATE, false);
        }
        return result;
    }

    /** Whether a frame lies on a manual curve (taps included). */
    static boolean covers(int frame, int count, Map<Integer, Track.Point> manual, Set<Integer> excluded, double fps) {
        return frame >= 0 && frame < count && curve(count, manual, excluded, fps)[frame] != null;
    }

    static Track.Point[] curve(int count, Map<Integer, Track.Point> manual, Set<Integer> excluded, double fps) {
        Track.Point[] out = new Track.Point[count];
        var keys = new TreeMap<Integer, Track.Point>();
        for (var entry : manual.entrySet()) {
            int frame = entry.getKey();
            if (frame >= 0 && frame < count && entry.getValue() != null) keys.put(frame, entry.getValue());
        }
        Integer[] frames = keys.keySet().toArray(new Integer[0]);
        int gap = maxGap(fps);
        for (int k = 0; k + 1 < frames.length; k++) {
            int a = frames[k], b = frames[k + 1];
            if (!joined(a, b, gap, excluded)) continue;
            Track.Point p1 = keys.get(a), p2 = keys.get(b);
            Track.Point p0 = k > 0 && joined(frames[k - 1], a, gap, excluded) ? keys.get(frames[k - 1]) : null;
            Track.Point p3 = k + 2 < frames.length && joined(b, frames[k + 2], gap, excluded) ? keys.get(frames[k + 2]) : null;
            // Missing ends: continue the segment's own direction, which keeps the end straight-ish.
            if (p0 == null) p0 = new Track.Point(2 * p1.x() - p2.x(), 2 * p1.y() - p2.y());
            if (p3 == null) p3 = new Track.Point(2 * p2.x() - p1.x(), 2 * p2.y() - p1.y());
            out[a] = p1;
            out[b] = p2;
            for (int i = a + 1; i < b; i++) out[i] = centripetal(p0, p1, p2, p3, (double) (i - a) / (b - a));
        }
        return out;
    }

    private static boolean joined(int a, int b, int gap, Set<Integer> excluded) {
        if (b - a > gap) return false;
        for (int i = a + 1; i < b; i++) if (excluded.contains(i)) return false;
        return true;
    }

    /** Point on the centripetal Catmull-Rom segment from p1 (u = 0) to p2 (u = 1). */
    static Track.Point centripetal(Track.Point p0, Track.Point p1, Track.Point p2, Track.Point p3, double u) {
        double t0 = 0;
        double t1 = t0 + knot(p0, p1);
        double t2 = t1 + knot(p1, p2);
        double t3 = t2 + knot(p2, p3);
        double t = t1 + (t2 - t1) * u;
        double[] a1 = lerp(p0, p1, t0, t1, t), a2 = lerp(p1, p2, t1, t2, t), a3 = lerp(p2, p3, t2, t3, t);
        double[] b1 = lerp(a1, a2, t0, t2, t), b2 = lerp(a2, a3, t1, t3, t);
        double[] c = lerp(b1, b2, t1, t2, t);
        return new Track.Point((float) c[0], (float) c[1]);
    }

    private static double knot(Track.Point a, Track.Point b) {
        // Square root of the distance (centripetal); a tiny floor keeps repeated taps safe.
        return Math.max(1e-4, Math.sqrt(Math.hypot(b.x() - a.x(), b.y() - a.y())));
    }

    private static double[] lerp(Track.Point a, Track.Point b, double ta, double tb, double t) {
        return lerp(new double[]{a.x(), a.y()}, new double[]{b.x(), b.y()}, ta, tb, t);
    }

    private static double[] lerp(double[] a, double[] b, double ta, double tb, double t) {
        double w = (t - ta) / (tb - ta);
        return new double[]{a[0] + (b[0] - a[0]) * w, a[1] + (b[1] - a[1]) * w};
    }
}
