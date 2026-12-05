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
    /** Manual points at most this far apart in video time are joined (setting; infinite joins all). */
    static volatile double maxGapSeconds = 1;
    static final double[] GAP_CHOICES = {.5, 1, 2, Double.POSITIVE_INFINITY};
    static final String[] GAP_LABELS = {"0.5秒以内", "1秒以内", "2秒以内", "すべてつなぐ"};

    /** Smoothing of the joined line: 0 none (passes through every tap), 1 weak, 2 medium, 3 strong. */
    static volatile int smoothing = 2;
    static final String[] SMOOTHING_LABELS = {"なし（点を必ず通る）", "弱", "中", "強"};
    /** Jerk penalty at 30 fps; the curve keeps features longer than roughly 8, 10 and 14 frames. */
    private static final double[] LAMBDA = {0, 3, 20, 150};

    private ManualCurve() {}

    /** Largest frame gap joined at this frame rate. */
    static int maxGap(double fps) {
        if (Double.isInfinite(maxGapSeconds)) return Integer.MAX_VALUE / 2;
        return Math.max(2, (int) Math.round(maxGapSeconds * fps));
    }

    /** Replaces samples between joined manual points with points on the curve. */
    static Track.Sample[] fill(Track.Sample[] samples, Map<Integer, Track.Point> manual,
                               Set<Integer> excluded, double fps) {
        return fill(samples, null, manual, excluded, fps);
    }

    /** As above; ai, when given, lets the ends of each group of taps join the AI line. */
    static Track.Sample[] fill(Track.Sample[] samples, Track.Sample[] ai, Map<Integer, Track.Point> manual,
                               Set<Integer> excluded, double fps) {
        Track.Point[] curve = curve(samples.length, manual, excluded, fps, ai);
        Track.Sample[] result = samples.clone();
        for (int i = 0; i < result.length; i++) {
            if (curve[i] == null || manual.containsKey(i)) continue;
            result[i] = new Track.Sample(curve[i], Track.Kind.CURVE, false);
        }
        return result;
    }

    static Track.Point[] curve(int count, Map<Integer, Track.Point> manual, Set<Integer> excluded, double fps) {
        return curve(count, manual, excluded, fps, null);
    }

    static Track.Point[] curve(int count, Map<Integer, Track.Point> manual, Set<Integer> excluded, double fps,
                               Track.Sample[] ai) {
        Track.Point[] out = new Track.Point[count];
        var keys = new TreeMap<Integer, Track.Point>();
        for (var entry : manual.entrySet()) {
            int frame = entry.getKey();
            if (frame >= 0 && frame < count && entry.getValue() != null) keys.put(frame, entry.getValue());
        }
        int gap = maxGap(fps);
        if (ai != null && ai.length == count) joinAi(keys, ai, excluded, gap);
        Integer[] frames = keys.keySet().toArray(new Integer[0]);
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
        if (smoothing > 0) smooth(out, keys, LAMBDA[smoothing] * Math.pow(Math.max(.5, fps / 30), 6));
        return out;
    }

    /**
     * Evens out the small wobbles that come from tapping a few pixels off. Each joined run is
     * fitted with a penalty on the third difference over time (jerk), which keeps steady
     * accelerating arcs such as the downswing. The first and last tap of a run stay fixed.
     */
    static void smooth(Track.Point[] curve, Map<Integer, Track.Point> taps, double lambda) {
        for (int start = 0; start < curve.length;) {
            if (curve[start] == null) { start++; continue; }
            int stop = start;
            while (stop + 1 < curve.length && curve[stop + 1] != null) stop++;
            int n = stop - start + 1;
            if (n >= 5) {
                double[] x = new double[n], y = new double[n], w = new double[n];
                for (int i = 0; i < n; i++) {
                    x[i] = curve[start + i].x();
                    y[i] = curve[start + i].y();
                    // Taps count more than the frames between them; ends are pinned.
                    w[i] = i == 0 || i == n - 1 ? 1e6 : taps.containsKey(start + i) ? 3 : 1;
                }
                double[] sx = whittaker(x, w, lambda), sy = whittaker(y, w, lambda);
                for (int i = 0; i < n; i++) curve[start + i] = new Track.Point((float) sx[i], (float) sy[i]);
            }
            start = stop + 1;
        }
    }

    /** Solves (W + lambda D'D) z = W v with D the third difference; banded, no pivoting (SPD). */
    static double[] whittaker(double[] v, double[] w, double lambda) {
        int n = v.length, band = 3;
        int[] d = {-1, 3, -3, 1};
        double[][] a = new double[n][2 * band + 1]; // a[i][band + j - i] = A[i][j]
        double[] b = new double[n];
        for (int i = 0; i < n; i++) {
            a[i][band] += w[i];
            b[i] = w[i] * v[i];
        }
        for (int r = 0; r + 3 < n; r++) {
            for (int i = 0; i < 4; i++) {
                for (int j = 0; j < 4; j++) a[r + i][band + j - i] += lambda * d[i] * d[j];
            }
        }
        for (int k = 0; k < n; k++) {
            for (int i = k + 1; i <= Math.min(n - 1, k + band); i++) {
                double f = a[i][band + k - i] / a[k][band];
                if (f == 0) continue;
                for (int j = k; j <= Math.min(n - 1, k + band); j++) a[i][band + j - i] -= f * a[k][band + j - k];
                b[i] -= f * b[k];
            }
        }
        double[] z = new double[n];
        for (int i = n - 1; i >= 0; i--) {
            double sum = b[i];
            for (int j = i + 1; j <= Math.min(n - 1, i + band); j++) sum -= a[i][band + j - i] * z[j];
            z[i] = sum / a[i][band];
        }
        return z;
    }

    /**
     * Joins each group of taps to the AI line: the nearest confident AI head within the gap
     * before the first tap and after the last tap is added as an extra point, together with
     * the AI point two frames further out so the joint keeps the AI line's direction.
     */
    static void joinAi(TreeMap<Integer, Track.Point> keys, Track.Sample[] ai, Set<Integer> excluded, int gap) {
        if (keys.isEmpty()) return;
        var added = new TreeMap<Integer, Track.Point>();
        Integer[] taps = keys.keySet().toArray(new Integer[0]);
        for (int k = 0; k < taps.length; k++) {
            boolean groupStart = k == 0 || !joined(taps[k - 1], taps[k], gap, excluded);
            boolean groupEnd = k + 1 == taps.length || !joined(taps[k], taps[k + 1], gap, excluded);
            if (groupStart) anchor(added, keys, ai, excluded, gap, taps[k], -1);
            if (groupEnd) anchor(added, keys, ai, excluded, gap, taps[k], 1);
        }
        for (var entry : added.entrySet()) keys.putIfAbsent(entry.getKey(), entry.getValue());
    }

    private static void anchor(TreeMap<Integer, Track.Point> added, TreeMap<Integer, Track.Point> keys,
                               Track.Sample[] ai, Set<Integer> excluded, int gap, int tap, int step) {
        int reach = Math.min(gap, Integer.MAX_VALUE / 4);
        for (int j = tap + step, n = 1; n <= reach && j >= 0 && j < ai.length; j += step, n++) {
            if (excluded.contains(j) || keys.containsKey(j)) return;
            if (!confident(ai[j])) continue;
            added.put(j, ai[j].point());
            int outer = j + 2 * step;
            if (outer >= 0 && outer < ai.length && !excluded.contains(outer) && !keys.containsKey(outer)
                    && !excluded.contains(j + step) && confident(ai[outer])) added.put(outer, ai[outer].point());
            return;
        }
    }

    private static boolean confident(Track.Sample sample) {
        return sample != null && sample.point() != null && sample.kind() == Track.Kind.HEAD && !sample.review();
    }

    /** Taps are joined when close enough in time; excluded frames between them do not split the line. */
    private static boolean joined(int a, int b, int gap, Set<Integer> excluded) {
        return b - a <= gap;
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
