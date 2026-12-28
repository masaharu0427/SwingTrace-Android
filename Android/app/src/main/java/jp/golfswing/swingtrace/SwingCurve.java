package jp.golfswing.swingtrace;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;
import jp.golfswing.swingtrace.SwingPath.Pt;
import jp.golfswing.swingtrace.SwingPath.Source;
import jp.golfswing.swingtrace.SwingPath.Spot;

/**
 * Swing landmarks and the drawn line: trajectory.py of SwingTrace Web, in pixels.
 * The comments there tell which video each rule comes from (tests: WebParityTest).
 */
final class SwingCurve {
    /** Frames of the highest point, the turnaround and the impact; -1 where not found. */
    record Timing(int split, int end, boolean occluded, int top, int impact) {}
    record Range(int first, int last) {}

    /** Seconds from the highest point of the backswing to impact, in the videos measured. */
    static final double SWING_SECONDS = 2.2;

    private SwingCurve() {}

    // ---- Landmarks ----

    static Timing timing(Spot[] path, double fps, int height, int width) {
        int first = -1, last = -1, seen = 0;
        for (int i = 0; i < path.length; i++) if (path[i].seen()) { if (first < 0) first = i; last = i; seen++; }
        Timing fallback = new Timing(-1, last >= 0 ? last : path.length - 1, false, -1, -1);
        if (seen < 5) return fallback;
        int n = last - first + 1;
        double[] x = new double[n], y = new double[n];
        for (int left = first, right; left < last; left = right) {
            right = left + 1;
            while (!path[right].seen()) right++;
            Pt a = path[left].point(), b = path[right].point();
            for (int i = left; i <= right; i++) {
                double t = (i - left) / (double) (right - left);
                x[i - first] = a.x() + (b.x() - a.x()) * t;
                y[i - first] = a.y() + (b.y() - a.y()) * t;
            }
        }
        double sigma = Math.max(.7, fps * .035);
        x = gaussian(x, sigma);
        y = gaussian(y, sigma);
        double address = SwingPath.median(Arrays.copyOf(y, Math.min(n, Math.max(3, SwingPath.round(fps * .16)))));
        double[] nx = Arrays.stream(x).map(v -> v / width).toArray(), ny = Arrays.stream(y).map(v -> v / height).toArray();
        for (int top : tops(y, height * .13)) {
            double lift = address - y[top];
            if (lift < height * .16) continue;
            int impact = top + 1;
            while (impact < n && y[impact] < y[top] + .78 * lift) impact++;
            if (impact >= n) continue;
            int reach = (int) Math.max(1, SwingPath.round(fps * .08));
            boolean near = false;
            for (int i = Math.max(0, top + first - reach); i <= Math.min(path.length - 1, top + first + reach); i++) near |= path[i].seen();
            if (!near && !abovePicture(path, top + first, height)) continue;
            int split = first + turnaround(nx, ny, top, impact, lift / height, fps);
            int low = impact;
            while (low < n && y[low] < y[top] + .90 * lift) low++;
            int impactFrame = first + (low < n ? low : impact);
            int end = occlusionEnd(path, impactFrame, split, fps, y[top] + .60 * lift);
            return new Timing(split, end >= 0 ? end : last, end >= 0, first + top, impactFrame);
        }
        return fallback;
    }

    /** scipy.ndimage.gaussian_filter1d(mode="nearest"). */
    static double[] gaussian(double[] values, double sigma) {
        int radius = (int) (4 * sigma + .5);
        double[] kernel = new double[2 * radius + 1];
        double sum = 0;
        for (int k = -radius; k <= radius; k++) sum += kernel[k + radius] = Math.exp(-.5 * k * k / (sigma * sigma));
        double[] result = new double[values.length];
        for (int i = 0; i < values.length; i++) {
            for (int k = -radius; k <= radius; k++) {
                result[i] += kernel[k + radius] / sum * values[Math.max(0, Math.min(values.length - 1, i + k))];
            }
        }
        return result;
    }

    /** Highest points (smallest y) that stand out by {@code prominence}: scipy.signal.find_peaks. */
    private static List<Integer> tops(double[] y, double prominence) {
        var result = new ArrayList<Integer>();
        for (int i = 1; i < y.length - 1; i++) {
            if (!(y[i] < y[i - 1])) continue;
            int ahead = i + 1;
            while (ahead < y.length - 1 && y[ahead] == y[i]) ahead++;
            if (!(y[ahead] > y[i])) continue;
            int peak = (i + ahead - 1) / 2;
            double left = y[peak], right = y[peak];
            for (int j = peak; j >= 0 && y[j] >= y[peak]; j--) left = Math.max(left, y[j]);
            for (int j = peak; j < y.length && y[j] >= y[peak]; j++) right = Math.max(right, y[j]);
            if (Math.min(left, right) - y[peak] >= prominence) result.add(peak);
            i = ahead - 1;
        }
        return result;
    }

    private static boolean abovePicture(Spot[] path, int top, int height) {
        int before = top - 1, after = top + 1;
        while (before >= 0 && !path[before].seen()) before--;
        while (after < path.length && !path[after].seen()) after++;
        return before >= 0 && after < path.length
                && Math.max(path[before].point().y(), path[after].point().y()) < .05 * height;
    }

    /**
     * Frames per second of the swing itself, which a slow-motion video shows more slowly. All
     * time limits are for a swing at normal speed (Robert_Rock_Slow_Motion_DTL: about 3 times).
     */
    static double swingFps(java.util.function.DoubleFunction<Spot[]> pathAt, double fps, int height, int width) {
        Timing timing = timing(pathAt.apply(fps), fps, height, width);
        if (timing.top < 0 || timing.impact < 0) return fps;
        double slower = (timing.impact - timing.top) / (SWING_SECONDS * fps);
        return slower >= 1.8 ? fps * Math.min(slower, 8) : fps;
    }

    /** Frame where the drawn line reaches the ball: the follow-through color starts after it. */
    static int lowestFrame(Spot[] path, int impact, int split, double fps) {
        if (impact < 0 || split < 0) return -1;
        int best = -1;
        int stop = Math.min(path.length - 1, impact + SwingPath.round(.25 * fps));
        for (int i = Math.max(split + 1, impact - SwingPath.round(.10 * fps)); i <= stop; i++) {
            if (path[i].seen() && (best < 0 || path[i].point().y() > path[best].point().y())) best = i;
        }
        return best;
    }

    private static int turnaround(double[] x, double[] y, int top, int impact, double lift, double fps) {
        int limit = Math.min(impact - 1, y.length - 1);
        int tip = backTip(x, y, top, limit, lift);
        if (tip < 0) tip = behindTip(x, y, top, impact - 1, limit, lift);
        return tip >= 0 ? tip : sideways(x, y, top, limit, lift, fps);
    }

    private static int backTip(double[] x, double[] y, int top, int limit, double lift) {
        int tip = -1;
        double reach = 0;
        for (int i = top + 1; i <= limit; i++) {
            if (y[i] - y[top] > .50 * lift) break;
            double length = Math.hypot(x[i] - x[top], y[i] - y[top]);
            if (length > reach) { tip = i; reach = length; }
            else if (reach >= .04 && Math.hypot(x[i] - x[tip], y[i] - y[tip]) >= .25 * reach) return tip;
        }
        return -1;
    }

    private static int behindTip(double[] x, double[] y, int top, int far, int limit, double lift) {
        double side = Math.signum(x[top] - x[far]);
        if (side == 0) return -1;
        int best = -1;
        for (int i = top + 1; i <= limit; i++) {
            if (y[i] - y[top] > .35 * lift) break;
            if (best < 0 || side * x[i] > side * x[best]) best = i;
        }
        return best >= 0 && side * (x[best] - x[top]) >= .04 ? best : -1;
    }

    private static int sideways(double[] x, double[] y, int top, int limit, double lift, double fps) {
        double travel = x[top] - x[Math.max(0, top - Math.max(2, SwingPath.round(fps * .10)))];
        if (Math.abs(travel) < .012) return top;
        double side = Math.signum(travel), farthest = side * x[top];
        int best = top;
        for (int i = top + 1; i <= Math.min(limit, top + SwingPath.round(fps * .40)); i++) {
            if (y[i] - y[top] > .30 * lift) break;
            double reach = side * x[i];
            if (reach > farthest) { best = i; farthest = reach; }
            else if (farthest - reach > .008) break;
        }
        return side * (x[best] - x[top]) >= .004 ? best : top;
    }

    /** Last frame before the player hides the club after impact, or -1. */
    private static int occlusionEnd(Spot[] path, int impact, int split, double fps, double lowest) {
        int end = occlusionEnd(path, impact, split, fps, lowest, true);
        // At impact often a single head is seen, and the phone gave it .45 where the computer gave .50.
        // Without it neither the blurred heads nor the hidden part were looked for (2565.mp4: 215).
        return end >= 0 ? end : occlusionEnd(path, impact, split, fps, lowest, false);
    }

    private static int occlusionEnd(Spot[] path, int impact, int split, double fps, double lowest, boolean sure) {
        int gap = Math.max(3, SwingPath.round(fps * .10));
        int earliest = Math.max(split + 1, impact - SwingPath.round(fps * .08)), latest = impact + SwingPath.round(fps * .65);
        int left = -1;
        for (int right = 0; right <= path.length; right++) {
            if (right < path.length && !(sure ? visible(path, right) : path[right].direct())) continue;
            if (left >= 0 && left + 1 >= earliest && left + 1 <= latest && right - left - 1 >= gap
                    && path[left].point().y() >= lowest) return left;
            left = right;
        }
        return -1;
    }

    private static boolean visible(Spot[] path, int i) {
        return path[i].direct() && (!path[i].suspect() || i > 0 && path[i - 1].direct()
                || i + 1 < path.length && path[i + 1].direct());
    }

    /** Where the club is seen again after it went behind the player, or -1. */
    static int firstOut(Spot[] path, int left, int end) {
        int right = -1;
        for (int i = left + 1; i <= end && right < 0; i++) if (path[i].direct()) right = i;
        for (int i = left + 1; i <= end && right < 0; i++) if (path[i].seen()) right = i;
        if (right < 0) return -1;
        int out = right;
        while (out - 1 > left && path[out - 1].seen()) out--;
        return out - left > 3 && right - out >= 3 ? out : right;
    }

    /** Frames after impact in which the player hides the club, or null. */
    static Range hidden(Spot[] path, int downswingEnd, double fps, int width, int height) {
        Range longest = null;
        for (int i = downswingEnd + 1; i < path.length && i <= downswingEnd + SwingPath.round(.6 * fps); i++) {
            if (!unseen(path[i])) continue;
            int last = i;
            while (last + 1 < path.length && unseen(path[last + 1])) last++;
            // A fast club comes out after two frames, but it went a long way in them (2582.mp4: 97-98).
            boolean fast = last - i + 1 == 2 && last + 1 < path.length && path[i - 1].seen()
                    && path[i - 1].point().distance(path[last + 1].point()) >= .15 * Math.hypot(width, height);
            if (last + 1 < path.length && (last - i + 1 >= 3 || fast) && !atTop(path[i - 1], height) && !atTop(path[last + 1], height)
                    && (longest == null || last - i > longest.last - longest.first)) longest = new Range(i, last);
            i = last;
        }
        return longest;
    }

    private static boolean unseen(Spot spot) { return spot.source() == Source.MISSING || spot.source() == Source.INTERPOLATED; }
    private static boolean atTop(Spot spot, int height) { return spot.seen() && spot.point().y() <= .04 * height; }

    // ---- The drawn path ----

    private record Address(double x, double y, double awayX, double awayY) {
        double distance(Pt p) { return Math.hypot(p.x() - x, p.y() - y); }
    }

    /** Smoothed, with gaps joined and the downswing reaching the ball. {@code occlusionEnd}: -1 for none. */
    static Spot[] render(Spot[] path, double fps, int width, int height, int end, int occlusionEnd) {
        Address address = address(path, fps, width, height);
        Spot[] result = renderGap(path, fps, width, height, end, occlusionEnd, address);
        int impact = impactFrame(path, address, width, height);
        if (impact >= 0 && impact <= end) {
            result[impact] = new Spot(new Pt(SwingPath.round(address.x), SwingPath.round(address.y)), Source.INTERPOLATED, true);
        }
        return result;
    }

    private static Spot[] renderGap(Spot[] path, double fps, int width, int height, int end, int left, Address address) {
        int right = left >= 0 && left < end ? firstOut(path, left, end) : -1;
        boolean shafts = true, excluded = false;
        for (int i = left + 1; i < right; i++) {
            shafts &= path[i].source() == Source.SHAFT;
            excluded |= path[i].source() == Source.EXCLUDED;
        }
        // Without a gap, or with the shaft in view all the time, there is nothing to join.
        if (right < 0 || right == left + 1 || !path[left].seen() || shafts) return smooth(path, fps, width, height, end, 0, address);
        Spot[] before = smooth(path, fps, width, height, left, 0, address);
        Spot[] after = smooth(path, fps, width, height, end, right, address);
        Spot[] result = path.clone();
        System.arraycopy(before, 0, result, 0, left + 1);
        System.arraycopy(after, right, result, right, path.length - right);
        if (excluded) return result;
        Pt p0 = before[left].point(), p1 = after[right].point();
        double[] t0 = left > 0 && before[left - 1].seen() ? step(before[left - 1].point(), p0) : null;
        double[] t1 = right < end && after[right + 1].seen() ? step(p1, after[right + 1].point()) : null;
        bridge(result, p0, p1, t0, t1, left, right, width, height, true, null);
        return result;
    }

    private static double[] step(Pt a, Pt b) { return new double[]{b.x() - a.x(), b.y() - a.y()}; }

    private static Address address(Spot[] path, double fps, int width, int height) {
        var direct = new ArrayList<Pt>();
        for (Spot spot : path) if (spot.direct()) direct.add(spot.point());
        int count = Math.max(3, SwingPath.round(fps * .16));
        if (direct.size() <= count) return null;
        double diagonal = Math.hypot(width, height);
        double[] point = SwingPath.median(direct.subList(0, count).stream().map(p -> new double[]{p.x(), p.y()}).toList());
        for (Pt p : direct.subList(0, count)) if (Math.hypot(p.x() - point[0], p.y() - point[1]) > .03 * diagonal) return null;
        for (Pt p : direct.subList(count, direct.size())) {
            double length = Math.hypot(p.x() - point[0], p.y() - point[1]);
            if (length >= .08 * diagonal) return new Address(point[0], point[1], (p.x() - point[0]) / length, (p.y() - point[1]) / length);
        }
        return null;
    }

    /** The frame to draw at the ball when no frame shows the head there, or -1. */
    private static int impactFrame(Spot[] path, Address address, int width, int height) {
        if (address == null) return -1;
        double diagonal = Math.hypot(width, height);
        int top = 0;
        while (top < path.length && !(path[top].seen() && address.y - path[top].point().y() >= .16 * height)) top++;
        for (int i = top + 1; i < path.length - 1; i++) {
            if (!path[i].direct() || address.distance(path[i].point()) > .06 * diagonal) continue;
            if (path[i + 1].direct() || path[i + 1].source() == Source.EXCLUDED) return -1;
            double dx = address.x - path[i].point().x(), dy = address.y - path[i].point().y();
            return Math.hypot(dx, dy) <= .015 * diagonal || -(dx * address.awayX + dy * address.awayY) <= 0 ? -1 : i + 1;
        }
        return -1;
    }

    /** Points outside the picture are kept near it; the drawing clips. */
    private static double loose(double value, int size) { return Math.max(-.25 * size, Math.min(1.25 * size, value)); }

    private static Pt loosePoint(double x, double y, int width, int height) {
        return new Pt(SwingPath.round(loose(x, width)), SwingPath.round(loose(y, height)));
    }

    /** Joins the frames between left and right by the tangents at both sides. */
    private static void bridge(Spot[] target, Pt a, Pt b, double[] t0, double[] t1, int left, int right,
                               int width, int height, boolean alongStart, Address arrival) {
        int span = right - left;
        double mx = (b.x() - a.x()) / (double) span, my = (b.y() - a.y()) / (double) span, mean = Math.hypot(mx, my);
        double limit = Math.max(.005 * Math.hypot(width, height), 2.4 * mean);
        double length = Math.max(Math.hypot(b.x() - a.x(), b.y() - a.y()), 1e-6);
        double cx = (b.x() - a.x()) / length, cy = (b.y() - a.y()) / length;
        double[][] tangents = {t0 == null ? new double[]{mx, my} : t0.clone(), t1 == null ? new double[]{mx, my} : t1.clone()};
        for (double[] t : tangents) {
            double back = Math.min(0, t[0] * cx + t[1] * cy);
            t[0] -= back * cx;
            t[1] -= back * cy;
        }
        if (arrival != null && t1 != null) {
            double speed = Math.hypot(t1[0], t1[1]);
            if (t1[0] * cx + t1[1] * cy < 0) {
                tangents[1] = new double[]{-arrival.awayX * 2.4 * mean, -arrival.awayY * 2.4 * mean};
            } else if (speed < .5 * mean && -(t1[0] * arrival.awayX + t1[1] * arrival.awayY) > .8 * speed) {
                double dx = t1[0] / speed + cx, dy = t1[1] / speed + cy, norm = Math.hypot(dx, dy);
                tangents[1] = new double[]{dx / norm * 2.4 * mean, dy / norm * 2.4 * mean};
            }
        }
        if (alongStart) {
            double along = Math.max(0, tangents[0][0] * cx + tangents[0][1] * cy);
            tangents[0] = new double[]{along * cx, along * cy};
        }
        for (double[] t : tangents) {
            double scale = Math.min(1, limit / Math.max(Math.hypot(t[0], t[1]), 1e-6));
            t[0] *= scale;
            t[1] *= scale;
        }
        for (int i = left + 1; i < right; i++) {
            double t = (i - left) / (double) span;
            target[i] = new Spot(loosePoint(hermite(a.x(), b.x(), tangents[0][0] * span, tangents[1][0] * span, t),
                    hermite(a.y(), b.y(), tangents[0][1] * span, tangents[1][1] * span, t), width, height),
                    Source.INTERPOLATED, true);
        }
    }

    private static double hermite(double a, double b, double entry, double exit, double t) {
        double u = 1 - t;
        return a * (1 + 2 * t) * u * u + entry * t * u * u + b * (3 - 2 * t) * t * t - exit * t * t * u;
    }

    private record Fitted(int first, double[][] points) {
        int last() { return first + points.length - 1; }
        Pt at(int index) { return new Pt((int) points[index][0], (int) points[index][1]); }
    }

    private static Spot[] smooth(Spot[] path, double fps, int width, int height, int end, int start, Address address) {
        Spot[] updated = path.clone();
        int stop = Math.min(end + 1, path.length), longGap = Math.max(3, SwingPath.round(fps * .15));
        double diagonal = Math.hypot(width, height);
        for (int from = start; from < stop;) {
            int finish = from;
            var known = new ArrayList<Integer>();
            while (finish < stop && path[finish].source() != Source.EXCLUDED) {
                if (path[finish].seen()) known.add(finish);
                finish++;
            }
            from = finish + 1;
            if (known.size() < 2) continue;
            var fitted = new ArrayList<Fitted>();
            for (int[] run : absorb(path, SwingPath.runs(known, longGap + 1))) {
                double[][] points = run.length == 1 ? new double[][]{{path[run[0]].point().x(), path[run[0]].point().y()}}
                        : run.length < 3 || run[run.length - 1] - run[0] < 3 ? pchip(path, run)
                        : fit(path, run, fps, diagonal);
                for (double[] p : points) {
                    p[0] = SwingPath.round(loose(p[0], width));
                    p[1] = SwingPath.round(loose(p[1], height));
                }
                fitted.add(new Fitted(run[0], points));
            }
            for (int k = 0; k + 1 < fitted.size(); k++) {
                Fitted a = fitted.get(k), b = fitted.get(k + 1);
                int n = a.points.length;
                Pt p0 = a.at(n - 1), p1 = b.at(0);
                double[] t0 = n > 1 ? step(a.at(n - 2), p0) : null, t1 = b.points.length > 1 ? step(p1, b.at(1)) : null;
                boolean arrives = address != null && address.distance(p1) <= .06 * diagonal && address.distance(p0) >= .2 * diagonal;
                bridge(updated, p0, p1, t0, t1, a.last(), b.first, width, height, false, arrives ? address : null);
            }
            for (Fitted run : fitted) for (int k = 0; k < run.points.length; k++) {
                Spot original = path[run.first + k];
                if (original.source() == Source.MANUAL) continue;
                updated[run.first + k] = original.seen() ? new Spot(run.at(k), original.source(), original.suspect())
                        : new Spot(run.at(k), Source.INTERPOLATED, true);
            }
        }
        return updated;
    }

    /** A run of up to three frames that the head passes in a straight line joins its neighbors. */
    private static List<int[]> absorb(Spot[] path, List<int[]> runs) {
        for (int k = 1; k < runs.size() - 1;) {
            int[] before = runs.get(k - 1), run = runs.get(k), after = runs.get(k + 1);
            if (run.length < 4 && before.length >= 2 && after.length >= 2) {
                double[] in = step(path[before[before.length - 1]].point(), path[run[0]].point());
                double[] out = step(path[run[run.length - 1]].point(), path[after[0]].point());
                double norms = Math.hypot(in[0], in[1]) * Math.hypot(out[0], out[1]);
                if (norms > 0 && Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, (in[0] * out[0] + in[1] * out[1]) / norms)))) <= 20) {
                    int[] joined = Arrays.copyOf(before, before.length + run.length + after.length);
                    System.arraycopy(run, 0, joined, before.length, run.length);
                    System.arraycopy(after, 0, joined, before.length + run.length, after.length);
                    runs.set(k - 1, joined);
                    runs.remove(k + 1);
                    runs.remove(k);
                    continue;
                }
            }
            k++;
        }
        return runs;
    }

    /** scipy.interpolate.PchipInterpolator through a few positions, at every frame. */
    private static double[][] pchip(Spot[] path, int[] run) {
        int n = run.length;
        double[][] points = new double[run[n - 1] - run[0] + 1][2];
        for (int axis = 0; axis < 2; axis++) {
            double[] h = new double[n - 1], slope = new double[n - 1], d = new double[n], v = new double[n];
            for (int i = 0; i < n; i++) v[i] = axis == 0 ? path[run[i]].point().x() : path[run[i]].point().y();
            for (int i = 0; i < n - 1; i++) { h[i] = run[i + 1] - run[i]; slope[i] = (v[i + 1] - v[i]) / h[i]; }
            if (n == 2) d[0] = d[1] = slope[0];
            else {
                for (int i = 1; i < n - 1; i++) {
                    double w1 = 2 * h[i] + h[i - 1], w2 = h[i] + 2 * h[i - 1];
                    d[i] = slope[i - 1] * slope[i] <= 0 ? 0 : (w1 + w2) / (w1 / slope[i - 1] + w2 / slope[i]);
                }
                d[0] = pchipEnd(h[0], h[1], slope[0], slope[1]);
                d[n - 1] = pchipEnd(h[n - 2], h[n - 3], slope[n - 2], slope[n - 3]);
            }
            for (int i = 0; i < n - 1; i++) for (int f = run[i]; f <= run[i + 1]; f++) {
                points[f - run[0]][axis] = hermite(v[i], v[i + 1], d[i] * h[i], d[i + 1] * h[i], (f - run[i]) / h[i]);
            }
        }
        return points;
    }

    private static double pchipEnd(double h0, double h1, double s0, double s1) {
        double d = ((2 * h0 + h1) * s0 - h0 * s1) / (h0 + h1);
        if (Math.signum(d) != Math.signum(s0)) return 0;
        return Math.signum(s0) != Math.signum(s1) && Math.abs(d) > 3 * Math.abs(s0) ? 3 * s0 : d;
    }

    /** Weighted third-difference smoothing; relaxed where the head itself is seen moving fast. */
    private static double[][] fit(Spot[] path, int[] known, double fps, double diagonal) {
        int first = known[0], count = known[known.length - 1] - first + 1, m = known.length;
        double[][] observed = new double[count][2];
        double[] base = new double[count], fast = new double[count], speeds = new double[Math.max(0, m - 1)];
        for (int i : known) observed[i - first] = new double[]{path[i].point().x(), path[i].point().y()};
        for (int k = 0; k + 1 < m; k++) if (known[k + 1] - known[k] == 1) {
            speeds[k] = path[known[k]].point().distance(path[known[k + 1]].point());
        }
        for (int k = 0; k < m; k++) {
            Spot spot = path[known[k]];
            double weight = spot.source() == Source.HEAD ? spot.suspect() ? .55 : 1 : spot.source() == Source.SHAFT ? .25 : .08;
            if (spot.source() == Source.HEAD) {
                double speed = Math.max(k > 0 ? speeds[k - 1] : 0, k + 1 < m ? speeds[k] : 0) * fps / diagonal;
                weight *= 1 + 8 * Math.min(1, speed * speed);
            }
            base[known[k] - first] = weight;
        }
        double[] weights = base.clone();
        var fixed = new TreeSet<Integer>();
        if (path[first].source() != Source.SHAFT) fixed.add(0);
        if (path[first + count - 1].source() != Source.SHAFT) fixed.add(count - 1);
        for (int i : known) if (path[i].source() == Source.MANUAL) fixed.add(i - first);

        for (int k = 0; k + 1 < m; k++) {
            int a = known[k], b = known[k + 1];
            Source sa = path[a].source(), sb = path[b].source();
            double speed = path[a].point().distance(path[b].point()) / (b - a) * fps / diagonal;
            if (b - a <= 2 && sa == Source.HEAD && sb == Source.HEAD) {
                for (int i = a - first; i <= b - first; i++) fast[i] = Math.max(fast[i], Math.max(0, Math.min(1, (speed - .6) / .4)));
            } else if (b - a <= 3 && speed > 2 && (sa == Source.HEAD && sb == Source.SHAFT || sa == Source.SHAFT && sb == Source.HEAD)) {
                Arrays.fill(fast, a - first, b - first + 1, 1);
                base[a - first] = Math.max(base[a - first], 2);
                base[b - first] = Math.max(base[b - first], 2);
            }
        }
        for (int k = 0; k + 3 < m; k++) {
            boolean even = known[k + 3] - known[k] == 3;
            double slowest = Double.POSITIVE_INFINITY;
            for (int j = k; j < k + 4 && even; j++) {
                even = path[known[j]].source() == Source.SHAFT;
                if (j < k + 3) slowest = Math.min(slowest, speeds[j]);
            }
            if (!even || slowest * fps / diagonal < .6) continue;
            double[] p = observed[known[k] - first], q = observed[known[k + 1] - first],
                    r = observed[known[k + 2] - first], s = observed[known[k + 3] - first];
            if (Math.hypot(s[0] - 3 * r[0] + 3 * q[0] - p[0], s[1] - 3 * r[1] + 3 * q[1] - p[1]) > .01 * diagonal) continue;
            for (int j = k; j < k + 4; j++) base[known[j] - first] = 9;
        }
        System.arraycopy(base, 0, weights, 0, count);

        double strength = 110 * Math.pow(Math.max(.65, Math.min(6, fps / 30)), 6);
        double[][] stiffness = new double[count][4];
        double[] difference = {-1, 3, -3, 1};
        for (int row = 0; row + 3 < count; row++) {
            double window = Math.max(Math.max(fast[row], fast[row + 1]), Math.max(fast[row + 2], fast[row + 3]));
            double relaxed = strength / (1 + 40 * window);
            for (int i = 0; i < 4; i++) for (int j = 0; j <= i; j++) {
                stiffness[row + i][i - j] += relaxed * difference[i] * difference[j];
            }
        }
        double[][] points = new double[count][];
        for (int i = 0; i < count; i++) points[i] = observed[i].clone();
        if (fixed.size() == count) return points;
        for (int pass = 0; pass < 2; pass++) {
            double[][] band = new double[count][4];
            double[][] right = new double[count][2];
            for (int i = 0; i < count; i++) {
                boolean held = fixed.contains(i);
                band[i][0] = held ? 1 : stiffness[i][0] + weights[i];
                for (int axis = 0; axis < 2; axis++) right[i][axis] = held ? observed[i][axis] : weights[i] * observed[i][axis];
            }
            for (int i = 0; i < count; i++) for (int j = Math.max(0, i - 3); j < i; j++) {
                double term = stiffness[i][i - j];
                boolean hi = fixed.contains(i), hj = fixed.contains(j);
                if (!hi && !hj) band[i][i - j] = term;
                else if (hi && !hj) for (int axis = 0; axis < 2; axis++) right[j][axis] -= term * observed[i][axis];
                else if (!hi) for (int axis = 0; axis < 2; axis++) right[i][axis] -= term * observed[j][axis];
            }
            solve(band, right);
            for (int i = 0; i < count; i++) {
                if (fixed.contains(i)) continue;
                points[i] = right[i];
                double residual = Math.hypot(points[i][0] - observed[i][0], points[i][1] - observed[i][1]);
                weights[i] = base[i] * Math.max(.60, Math.min(1, diagonal * .012 / Math.max(residual, 1e-6)));
            }
        }
        return points;
    }

    /** Symmetric banded Cholesky and two triangular solves, in place. */
    private static void solve(double[][] band, double[][] right) {
        int n = band.length;
        for (int i = 0; i < n; i++) {
            int first = Math.max(0, i - 3);
            for (int j = first; j <= i; j++) {
                double value = band[i][i - j];
                for (int k = Math.max(first, j - 3); k < j; k++) value -= band[i][i - k] * band[j][j - k];
                band[i][i - j] = i == j ? Math.sqrt(value) : value / band[j][0];
            }
            for (int axis = 0; axis < 2; axis++) {
                for (int j = first; j < i; j++) right[i][axis] -= band[i][i - j] * right[j][axis];
                right[i][axis] /= band[i][0];
            }
        }
        for (int i = n - 1; i >= 0; i--) for (int axis = 0; axis < 2; axis++) {
            for (int j = i + 1; j < Math.min(n, i + 4); j++) right[i][axis] -= band[j][j - i] * right[j][axis];
            right[i][axis] /= band[i][0];
        }
    }

    // ---- Lines to draw ----

    /** Per frame: the short curve that ends there, as {x0, y0, x1, y1, ...} in pixels. */
    static TreeMap<Integer, float[]> segments(Spot[] path, int end, int width, int height) {
        var result = new TreeMap<Integer, float[]>();
        int stop = Math.min(end, path.length - 1);
        for (int first = 0; first <= stop; first++) {
            if (!path[first].seen()) continue;
            int last = first;
            while (last < stop && path[last + 1].seen()) last++;
            int n = last - first + 1;
            if (n >= 2) {
                double[][] v = new double[2][n];
                for (int i = 0; i < n; i++) { v[0][i] = path[first + i].point().x(); v[1][i] = path[first + i].point().y(); }
                double[] mx = naturalSpline(v[0]), my = naturalSpline(v[1]);
                for (int i = 1; i < n; i++) {
                    float[] line = new float[20];
                    for (int k = 0; k < 10; k++) {
                        double t = k / 9.0;
                        line[2 * k] = (float) loose(spline(v[0], mx, i, t), width);
                        line[2 * k + 1] = (float) loose(spline(v[1], my, i, t), height);
                    }
                    result.put(first + i, line);
                }
            }
            first = last;
        }
        return result;
    }

    /** Second derivatives of the natural cubic spline through values one frame apart. */
    private static double[] naturalSpline(double[] v) {
        int n = v.length;
        double[] m = new double[n], c = new double[n];
        for (int i = 1; i < n - 1; i++) {
            double p = 4 - c[i - 1];
            c[i] = 1 / p;
            m[i] = (6 * (v[i + 1] - 2 * v[i] + v[i - 1]) - m[i - 1]) / p;
        }
        for (int i = n - 2; i > 0; i--) m[i] -= c[i] * m[i + 1];
        return m;
    }

    private static double spline(double[] v, double[] m, int i, double t) {
        double u = 1 - t;
        return u * v[i - 1] + t * v[i] + ((u * u * u - u) * m[i - 1] + (t * t * t - t) * m[i]) / 6;
    }

    /** The curves of these frames cut into even dashes, whatever the speed of the head. */
    static TreeMap<Integer, List<float[]>> dashes(TreeMap<Integer, float[]> curves, Range hidden, double dash, double gap) {
        var result = new TreeMap<Integer, List<float[]>>();
        double position = 0;
        for (int frame = hidden.first; frame <= hidden.last + 1; frame++) {
            float[] line = curves.get(frame);
            if (line == null) continue;
            int n = line.length / 2;
            double[] along = new double[n];
            for (int i = 1; i < n; i++) {
                along[i] = along[i - 1] + Math.hypot(line[2 * i] - line[2 * i - 2], line[2 * i + 1] - line[2 * i - 1]);
            }
            var pieces = new ArrayList<float[]>();
            for (double start = -(position % (dash + gap)); start < along[n - 1]; start += dash + gap) {
                double begin = Math.max(0, start), finish = Math.min(along[n - 1], start + dash);
                if (finish <= begin) continue;
                var at = new ArrayList<Double>();
                at.add(begin);
                for (double value : along) if (value > begin && value < finish) at.add(value);
                at.add(finish);
                float[] piece = new float[2 * at.size()];
                for (int k = 0, i = 1; k < at.size(); k++) {
                    while (i < n - 1 && along[i] < at.get(k)) i++;
                    double t = along[i] == along[i - 1] ? 0 : (at.get(k) - along[i - 1]) / (along[i] - along[i - 1]);
                    piece[2 * k] = (float) (line[2 * i - 2] + (line[2 * i] - line[2 * i - 2]) * t);
                    piece[2 * k + 1] = (float) (line[2 * i - 1] + (line[2 * i + 1] - line[2 * i - 1]) * t);
                }
                pieces.add(piece);
            }
            result.put(frame, pieces);
            position += along[n - 1];
        }
        return result;
    }
}
