package jp.golfswing.swingtrace;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Values shared by the editor, and the rules by which the analysis decides whether to look again
 * at some frames. The drawn line itself comes from {@link SwingLine}.
 */
final class Track {
    record Point(float x, float y) {
        Point plus(Point p) { return new Point(x + p.x, y + p.y); }
        Point minus(Point p) { return new Point(x - p.x, y - p.y); }
        Point times(float s) { return new Point(s * x, s * y); }
        float distance(Point p) { return (float) Math.hypot(x - p.x, y - p.y); }
        Point clip() { return new Point(Math.max(0, Math.min(1, x)), Math.max(0, Math.min(1, y))); }
        boolean inside() { return x >= 0 && x <= 1 && y >= 0 && y <= 1; }
    }
    enum Kind { HEAD, SHAFT, ESTIMATE, MISSING, MANUAL, EXCLUDED }
    record Sample(Point point, Kind kind, boolean review) {}
    record Shaft(int start, Point first, Point second) {}
    /** Colors of the backswing, the downswing and the follow-through. */
    record Style(int before, int after, int follow, int width, boolean dashed) {
        Style color(int phase, int color) {
            return new Style(phase == 0 ? color : before, phase == 1 ? color : after, phase == 2 ? color : follow, width, dashed);
        }
        Style width(int value) { return new Style(before, after, follow, value, dashed); }
        Style dashed(boolean value) { return new Style(before, after, follow, width, value); }
    }
    /**
     * {@code lines}: per frame the curves (or dashes) that end there, as {x0, y0, x1, y1, ...}.
     * The color changes after {@code split} and after {@code impact}; -1 for no change.
     */
    record Drawing(Sample[] samples, java.util.TreeMap<Integer, List<float[]>> lines, int split, int impact, int end,
                   Shaft shaft, Style style) {
        Drawing with(Shaft other) { return new Drawing(samples, lines, split, impact, end, other, style); }
        int phase(int frame) { return split < 0 || frame <= split ? 0 : impact >= 0 && frame > impact ? 2 : 1; }
        int lastTraceFrame() {
            for (int i : lines.descendingKeySet()) {
                for (float[] line : lines.get(i)) {
                    if (Math.hypot(line[line.length - 2] - line[0], line[line.length - 1] - line[1]) > .0005) return i;
                }
            }
            return -1;
        }
    }

    static Sample[] estimate(List<Detector.Result> detections, Map<Integer, Point> manual,
                             Set<Integer> excluded, double fps, int width, int height) {
        int count = detections.size();
        Sample[] samples = new Sample[count];
        Sample missing = new Sample(null, Kind.MISSING, true);
        double diagonal = Math.hypot(width, height);
        for (int i = 0; i < count; i++) {
            var d = detections.get(i);
            if (excluded.contains(i)) samples[i] = new Sample(null, Kind.EXCLUDED, false);
            else if (manual.containsKey(i)) samples[i] = new Sample(manual.get(i), Kind.MANUAL, false);
            else if (d.confidence() >= .28f) samples[i] = new Sample(d.heads().get(0).center().clip(), Kind.HEAD, d.confidence() < .5f);
            else samples[i] = missing;
        }
        Sample[] raw = samples.clone();
        for (int i = 1; i + 1 < count; i++) {
            Point a = raw[i - 1].point, b = raw[i + 1].point;
            if (a == null || b == null || raw[i].kind != Kind.HEAD) continue;
            if (distance(raw[i].point, mix(a, b, .5f), width, height)
                    > Math.max(.045 * diagonal, 1.15 * distance(a, b, width, height))) samples[i] = missing;
        }
        raw = samples.clone();
        int near = Math.max(2, (int) Math.round(fps * .16));
        for (int i = 0; i < count; i++) {
            if (raw[i].kind != Kind.MISSING) continue;
            int before = seek(raw, i, -1, near), after = seek(raw, i, 1, near);
            Point left = before >= 0 ? raw[before].point : null;
            Point right = after >= 0 ? raw[after].point : null;
            Point reference = left == null ? right : right == null ? left : mix(left, right, (float) (i - before) / (after - before));
            var d = detections.get(i);
            Point tip = d.tip();
            if (atEdge(tip, width, height)) tip = null;
            // A shaft box can consistently point to the grip end. When a head
            // anchor is available, consecutive shaft estimates cannot override it.
            double tipTolerance = left != null && right != null ? .055 : .15;
            boolean tipAgrees = close(reference, tip, tipTolerance * diagonal, width, height);
            if (reference == null) {
                for (int j = Math.max(0, i - 1); j <= Math.min(count - 1, i + 1) && !tipAgrees; j++) {
                    if (j != i && raw[j].kind != Kind.EXCLUDED) {
                        tipAgrees = close(detections.get(j).tip(), tip, .12 * diagonal, width, height);
                    }
                }
            }
            for (Detector.Hit hit : d.heads()) {
                Point point = hit.center();
                if ((tipAgrees && close(tip, point, .08 * diagonal, width, height)
                        || close(reference, point, .055 * diagonal, width, height))
                        && (reference == null || close(reference, point, .18 * diagonal, width, height))) {
                    samples[i] = new Sample(point.clip(), Kind.HEAD, true);
                    break;
                }
            }
            if (samples[i].point == null && tipAgrees) samples[i] = new Sample(tip.clip(), Kind.SHAFT, true);
        }
        // Recover low-confidence detections supported on both sides in time,
        // even when the nearest high-confidence anchor is far away.
        // Never overwrite manual corrections or explicitly excluded frames.
        Sample[] anchors = samples.clone();
        int window = Math.max(2, (int) Math.round(fps * .12));
        for (int i = 0; i < count; i++) {
            if (anchors[i].kind != Kind.MISSING && anchors[i].kind != Kind.SHAFT) continue;
            Detector.Hit best = null;
            double bestScore = -1;
            for (Detector.Hit hit : detections.get(i).heads()) {
                if (hit.score() < .09f || hit.y() > .58f) continue;
                int support = 0;
                boolean before = false, after = false;
                for (int step : new int[]{-1, 1}) {
                    for (int k = 1; k <= window; k++) {
                        int j = i + step * k;
                        if (j < 0 || j >= count || anchors[j].kind == Kind.EXCLUDED) break;
                        if (detections.get(j).heads().stream().anyMatch(other -> other.score() >= .09f
                                && close(hit.center(), other.center(), .045 * diagonal, width, height))) {
                            support++;
                            if (step < 0) before = true; else after = true;
                        }
                    }
                }
                if (!before || !after || support < Math.min(3, 2 * window)) continue;
                // Shaft evidence helps distinguish a stationary background object.
                Point tip = detections.get(i).tip();
                boolean shaft = close(tip, hit.center(), .10 * diagonal, width, height);
                boolean linked = false;
                for (int step : new int[]{-1, 1}) {
                    int j = seek(anchors, i, step, Math.max(window, (int)Math.round(fps * .6)));
                    if (j >= 0 && close(anchors[j].point, hit.center(), .18 * diagonal, width, height)) linked = true;
                }
                if (!shaft && !linked) continue;
                double score = hit.score() + .015 * support + (shaft ? .15 : 0);
                if (score > bestScore) { best = hit; bestScore = score; }
            }
            if (best != null) samples[i] = new Sample(best.center().clip(), Kind.HEAD, true);
        }
        // A shaft tip between two detected heads is weaker evidence than the heads
        // themselves. When it lies well off the line joining them, the trace zigzags
        // (2497.mp4 frames 72 and 76, 2499.mp4 frame 154: 24-32 px off at 720x1280),
        // so leave the frame to the interpolation below instead.
        for (int i = 1; i + 1 < count; i++) {
            if (samples[i].kind != Kind.SHAFT) continue;
            Sample a = samples[i - 1], b = samples[i + 1];
            if (!direct(a) || !direct(b)) continue;
            double off = distance(samples[i].point, mix(a.point, b.point, .5f), width, height);
            if (off > Math.max(.008 * diagonal, .35 * distance(a.point, b.point, width, height))) samples[i] = missing;
        }
        moveTipsToHead(samples, detections, width, height, diagonal);
        int left = -1, gap = Math.max(1, (int) Math.round(fps * .14));
        for (int i = 0; i < count; i++) {
            if (samples[i].kind == Kind.EXCLUDED) { left = -1; continue; }
            if (samples[i].point == null) continue;
            if (left >= 0 && i - left <= gap + 1
                    && distance(samples[left].point, samples[i].point, width, height)
                        <= diagonal * Math.min(.34, (i - left) * .11)) {
                bridge(samples, left, i);
            }
            left = i;
        }
        return samples;
    }

    /**
     * A shaft box cut off by the image edge, or merged with a net wire running to
     * it (げんき1.mp4, frames 208-212), does not show where the head is, so its far
     * corner on the edge is not used as the head.
     */
    static boolean atEdge(Point point, int width, int height) {
        if (point == null) return false;
        double margin = .012 * Math.hypot(width, height);
        return point.x * width < margin || point.y * height < margin
                || (1 - point.x) * width < margin || (1 - point.y) * height < margin;
    }

    private static int seek(Sample[] rows, int index, int step, int limit) {
        for (int n = 1; n <= limit; n++) {
            int j = index + n * step;
            if (j < 0 || j >= rows.length || rows[j].kind == Kind.EXCLUDED) break;
            if (rows[j].point != null) return j;
        }
        return -1;
    }

    record Timing(int split, int end, int impact, Point address, int lowPoint, int top) {
        Timing(int split, int end, int impact, Point address, int lowPoint) {
            this(split, end, impact, address, lowPoint, split);
        }
    }

    static Timing timing(Sample[] rows, double fps) {
        int end = rows.length - 1;
        while (end > 0 && rows[end].point == null) end--;
        int first = -1;
        for (int i = 0; i <= end; i++) if (rows[i].point != null) { first = i; break; }
        if (first < 0 || end - first < 4) return new Timing(-1, end, -1, null, -1);
        float[] values = new float[rows.length], across = new float[rows.length];
        for (int left = first, right; left < end; left = right) {
            right = left + 1;
            while (rows[right].point == null) right++;
            for (int i = left; i < right; i++) {
                Point p = mix(rows[left].point, rows[right].point, (float) (i - left) / (right - left));
                values[i] = p.y;
                across[i] = p.x;
            }
        }
        values[end] = rows[end].point.y;
        across[end] = rows[end].point.x;
        int radius = Math.max(1, (int) Math.round(fps * .035));
        float[] smooth = average(values, first, end, radius);
        float[] smoothX = average(across, first, end, radius);
        float[] address = Arrays.copyOfRange(smooth, first, Math.min(end + 1, first + Math.max(3, (int) Math.round(fps * .16))));
        Arrays.sort(address);
        int chosenTop = -1, chosenImpact = -1;
        float bestLift = 0;
        for (int top = first + 1; top < end; top++) {
            float lift = address[address.length / 2] - smooth[top];
            if (lift < .16f || smooth[top] > smooth[top - 1] || smooth[top] >= smooth[top + 1]) continue;
            if (rows[top].point == null && seek(rows, top, -1, radius * 2) < 0 && seek(rows, top, 1, radius * 2) < 0) continue;
            int impact = top + 1;
            while (impact <= end && smooth[impact] < smooth[top] + .78f * lift) impact++;
            if (impact > end) continue;
            // Compare peaks within the first swing, not with the later follow-through.
            if (chosenImpact >= 0 && top >= chosenImpact) break;
            if (lift > bestLift) { chosenTop = top; chosenImpact = impact; bestLift = lift; }
        }
        if (chosenTop >= 0) {
            int top = chosenTop, impact = chosenImpact;
            float lift = bestLift;
            int split = turnaround(smoothX, smooth, top, impact, lift, fps);
            int nearImpact = impact;
            while (nearImpact <= end && smooth[nearImpact] < smooth[top] + .9f * lift) nearImpact++;
            if (nearImpact <= end) impact = nearImpact;
            Point addressPoint = stableAddress(rows, first, fps);
            int lowPoint = addressPoint == null ? -1 : findLowPoint(rows, split, impact, addressPoint, fps);
            int minimum = lowPoint >= 0 ? lowPoint + 1
                    : Math.max(split + 1, impact - (int) Math.round(fps * .08));
            int maximum = impact + (int) Math.round(fps * .45);
            int gap = Math.max(3, (int) Math.round(fps * .10));
            for (int i = Math.max(1, minimum); i <= Math.min(maximum, rows.length - gap); i++) {
                if (!visible(rows, i - 1)) continue;
                int j = i;
                while (j < rows.length && !visible(rows, j)) j++;
                if (j - i >= gap) return new Timing(split, i - 1, impact, addressPoint, lowPoint, top);
            }
            return new Timing(split, end, impact, addressPoint, lowPoint, top);
        }
        return new Timing(-1, end, -1, null, -1);
    }

    private static float[] average(float[] values, int first, int end, int radius) {
        float[] smooth = values.clone();
        for (int i = first; i <= end; i++) {
            int a = Math.max(first, i - radius), b = Math.min(end, i + radius);
            float sum = 0;
            for (int j = a; j <= b; j++) sum += values[j];
            smooth[i] = sum / (b - a + 1);
        }
        return smooth;
    }

    /**
     * The color changes where the head turns back, not at its highest point.
     * Seen from behind, the head often keeps travelling toward the target and
     * drops slightly after its highest point before the downswing begins.
     */
    static int turnaround(float[] x, float[] y, int top, int impact, float lift, double fps) {
        // The head can drift behind the player's head slowly, for well over a second
        // (2273.mp4: frames 81 to 127), so search up to the downswing, not a fixed time.
        int limit = impact - 1;
        int tip = backTip(x, y, top, limit, lift);
        if (tip < 0) tip = behindTip(x, y, top, limit, lift);
        return tip >= 0 ? tip : sideways(x, y, top, impact, lift, fps);
    }

    /**
     * When the top is very high (the club points up early, げんき1.mp4), the
     * downswing also moves away from it, so the farthest point is not a
     * turnaround. Use the point farthest behind the player, on the side away
     * from where the head comes down, if the head clearly went there.
     */
    static int behindTip(float[] x, float[] y, int top, int limit, float lift) {
        if (limit <= top || limit >= x.length) return -1;
        float side = Math.signum(x[top] - x[limit]);
        if (side == 0) return -1;
        int best = -1;
        for (int i = top + 1; i <= limit; i++) {
            if (y[i] - y[top] > .35f * lift) break;
            if (best < 0 || side * x[i] > side * x[best]) best = i;
        }
        return best >= 0 && side * (x[best] - x[top]) >= .04f ? best : -1;
    }

    /**
     * Seen from behind, the head often drops behind the player's head after
     * its highest point and comes back from a sharp tip. That tip is where the
     * backswing ends: the head moves out from the top and then returns toward it.
     */
    static int backTip(float[] x, float[] y, int top, int limit, float lift) {
        int tip = -1;
        float reach = 0;
        for (int i = top + 1; i <= limit; i++) {
            // The head can drop far behind the player's head before it turns back
            // (2503.mp4: about 42% of the lift, frames 129-142), so allow half the lift.
            // A real downswing keeps moving away from the top and never turns back here.
            if (y[i] - y[top] > .50f * lift) break;
            float ox = x[i] - x[top], oy = y[i] - y[top];
            float length = (float) Math.hypot(ox, oy);
            // Follow the head while it is still moving away from the top. The
            // direction is not fixed early: the head can pause at the top, and
            // its first small steps there are only detection noise.
            if (length > reach) {
                tip = i;
                reach = length;
            } else if (reach >= .04f && Math.hypot(x[i] - x[tip], y[i] - y[tip]) >= .25f * reach) {
                // No farther from the top, yet clearly away from the tip: it turned back.
                return tip;
            }
        }
        return -1;
    }

    private static int sideways(float[] x, float[] y, int top, int impact, float lift, double fps) {
        int back = Math.max(2, (int) Math.round(fps * .10));
        int from = Math.max(0, top - back);
        float travel = x[top] - x[from];
        // Without clear sideways travel into the top, keep the highest point.
        if (Math.abs(travel) < .012f) return top;
        float side = Math.signum(travel);
        int limit = Math.min(impact - 1, top + (int) Math.round(fps * .40));
        int best = top;
        float farthest = side * x[top];
        for (int i = top + 1; i <= limit; i++) {
            // A head well below the top is already in the downswing.
            if (y[i] - y[top] > .30f * lift) break;
            float reach = side * x[i];
            if (reach > farthest) { farthest = reach; best = i; }
            else if (farthest - reach > .008f) break;
        }
        return side * (x[best] - x[top]) >= .004f ? best : top;
    }

    private static Point stableAddress(Sample[] rows, int first, double fps) {
        Point start = rows[first].point;
        Point total = new Point(0, 0);
        int count = 0;
        int end = Math.min(rows.length, first + Math.max(3, (int) Math.round(fps * .16)));
        for (int i = first; i < end; i++) {
            Sample row = rows[i];
            if (row.kind == Kind.EXCLUDED) break;
            if (!direct(row)) continue;
            if (start.distance(row.point) > .045f) return null;
            total = total.plus(row.point);
            count++;
        }
        return count >= 3 ? total.times(1f / count) : null;
    }

    static int impactStart(int split, int impact, double fps) {
        return Math.max(split + 1, impact - (int) Math.ceil(fps * .12));
    }

    static int impactStop(int impact, double fps, int frameCount) {
        return Math.min(frameCount - 1, impact + (int) Math.ceil(fps * .16));
    }

    static boolean nearAddress(Point point, Point address) {
        return Math.abs(point.x - address.x) <= .17f
                && point.y >= address.y - .065f && point.y <= address.y + .055f;
    }

    private static int findLowPoint(Sample[] rows, int split, int impact, Point address, double fps) {
        int first = impactStart(split, impact, fps);
        int stop = impactStop(impact, fps, rows.length);
        int low = -1;
        for (int i = first; i <= stop; i++) {
            Sample row = rows[i];
            if (row.kind == Kind.EXCLUDED) return -1;
            if (visible(rows, i) && nearAddress(row.point, address)
                    && (low < 0 || row.point.y > rows[low].point.y)) low = i;
        }
        return low;
    }

    private static boolean visible(Sample[] rows, int i) {
        if (rows[i].kind == Kind.MANUAL) return true;
        return rows[i].kind == Kind.HEAD && (!rows[i].review
                || i > 0 && direct(rows[i - 1]) || i + 1 < rows.length && direct(rows[i + 1]));
    }

    /**
     * Shifts runs of shaft tips onto the head center (as SwingTrace Web does).
     *
     * <p>The shaft tip is the hosel, not the middle of the head. When the head blurs for several
     * frames in a row, the line ran along the hosel and came back to the head at both ends: an
     * S-bend in the backswing (Golf_FaceOn_RH: tips 71-78 are 30-40 px inside the head at
     * 1080x1920). The frames right next to such a run show both, so their head-to-tip offset is
     * added, changing linearly across the run when both sides have one.
     *
     * <p>Only runs of 3 or more frames are moved, and only with an offset seen in at least two
     * frames that start right next to the run and agree. Near impact the club turns so fast that
     * the offset a few frames away no longer holds (2487.mp4: 162-168 were pushed into the mat).
     */
    static void moveTipsToHead(Sample[] samples, List<Detector.Result> detections,
                               int width, int height, double diagonal) {
        int count = samples.length;
        for (int first = 0; first < count; ) {
            if (samples[first].kind != Kind.SHAFT) { first++; continue; }
            int last = first;
            while (last + 1 < count && samples[last + 1].kind == Kind.SHAFT) last++;
            if (last - first + 1 >= 3) {
                double[] before = tipOffset(samples, detections, first - 1, -1, width, height, diagonal);
                double[] after = tipOffset(samples, detections, last + 1, 1, width, height, diagonal);
                if (before != null || after != null) {
                    for (int i = first; i <= last; i++) {
                        double ratio = (i - first + 1.0) / (last - first + 2.0);
                        double dx = before == null ? after[0] : after == null ? before[0]
                                : before[0] * (1 - ratio) + after[0] * ratio;
                        double dy = before == null ? after[1] : after == null ? before[1]
                                : before[1] * (1 - ratio) + after[1] * ratio;
                        Point p = samples[i].point;
                        samples[i] = new Sample(new Point((float) (p.x() + dx / width),
                                (float) (p.y() + dy / height)).clip(), Kind.SHAFT, true);
                    }
                }
            }
            first = last + 1;
        }
    }

    /** Median head-to-tip offset in pixels over up to 3 frames from {@code start}, or null. */
    private static double[] tipOffset(Sample[] samples, List<Detector.Result> detections, int start,
                                      int step, int width, int height, double diagonal) {
        double[] dx = new double[3], dy = new double[3];
        int found = 0;
        for (int i = start; i >= 0 && i < samples.length && found < 3; i += step) {
            Point tip = i < detections.size() ? detections.get(i).tip() : null;
            if (samples[i].kind != Kind.HEAD || tip == null || atEdge(tip, width, height)) break;
            dx[found] = (samples[i].point.x() - tip.x()) * width;
            dy[found] = (samples[i].point.y() - tip.y()) * height;
            found++;
        }
        if (found < 2) return null;
        double mx = median(dx, found), my = median(dy, found);
        double spread = 0;
        for (int k = 0; k < found; k++) spread = Math.max(spread, Math.hypot(dx[k] - mx, dy[k] - my));
        if (Math.hypot(mx, my) > .04 * diagonal || spread > .01 * diagonal) return null;
        return new double[] {mx, my};
    }

    private static double median(double[] values, int count) {
        double[] sorted = java.util.Arrays.copyOf(values, count);
        java.util.Arrays.sort(sorted);
        return count % 2 == 1 ? sorted[count / 2] : (sorted[count / 2 - 1] + sorted[count / 2]) / 2;
    }

    private static boolean direct(Sample row) { return row.kind == Kind.HEAD || row.kind == Kind.MANUAL; }

    private static void bridge(Sample[] rows, int left, int right) {
        for (int i = left + 1; i < right; i++) {
            rows[i] = new Sample(mix(rows[left].point, rows[right].point, (float) (i - left) / (right - left)), Kind.ESTIMATE, true);
        }
    }

    record Quality(boolean turn, int jumps, int heads, double span) {
        boolean hasTrace(int width, int height) {
            return heads >= 2 && span >= Math.min(width, height) * .02;
        }

        boolean usable(int width, int height) {
            return turn && jumps == 0 && span >= Math.min(width, height) * .02;
        }

        boolean betterThan(Quality other) {
            if (turn != other.turn) return turn;
            if ((jumps == 0) != (other.jumps == 0)) return jumps == 0;
            if (heads != other.heads) return heads > other.heads;
            return span > other.span;
        }
    }

    static Quality quality(Sample[] samples, double fps, int width, int height) {
        int split = timing(samples, fps).split;
        Point start = null;
        double span = 0;
        int jumps = 0, heads = 0, last = -1, topHeads = 0;
        int aroundTop = Math.max(2, (int) Math.round(fps * .16));
        for (int i = 0; i < samples.length; i++) {
            Sample row = samples[i];
            if (row.point == null) continue;
            if (row.kind == Kind.HEAD) {
                heads++;
                if (split >= 0 && Math.abs(i - split) <= aroundTop) topHeads++;
            }
            boolean jumped = last >= 0 && jump(samples[last], row, i - last, fps, width, height);
            if (jumped) jumps++;
            if (jumped || i != last + 1 || start == null) start = row.point;
            span = Math.max(span, distance(start, row.point, width, height));
            last = i;
        }
        return new Quality(split >= 0 && topHeads >= 3, jumps, heads, span);
    }

    private static boolean jump(Sample a, Sample b, int frames, double fps, int width, int height) {
        if (a.point == null || b.point == null || a.kind == Kind.MANUAL || b.kind == Kind.MANUAL) return false;
        double limit = Math.min(.65, .14 * frames * 30 / fps);
        return distance(a.point, b.point, width, height) > limit * Math.hypot(width, height);
    }

    static boolean[] segmentBreaks(Sample[] samples, double fps, int width, int height) {
        boolean[] breaks = new boolean[samples.length];
        for (int i = 1; i < samples.length; i++) {
            breaks[i] = jump(samples[i - 1], samples[i], 1, fps, width, height);
        }
        return breaks;
    }

    static java.util.BitSet repairTargets(Sample[] samples, double fps, int width, int height) {
        boolean[] breaks = segmentBreaks(samples, fps, width, height);
        var targets = new java.util.BitSet(samples.length);
        int padding = Math.max(1, (int) Math.round(fps * .07));
        for (int i = 0; i < samples.length; i++) {
            if (samples[i].kind != Kind.HEAD || breaks[i]) {
                targets.set(Math.max(0, i - padding), Math.min(samples.length, i + padding + 1));
            }
        }
        return targets;
    }

    private static Point mix(Point a, Point b, float t) { return a.times(1 - t).plus(b.times(t)); }
    private static double distance(Point a, Point b, int w, int h) { return Math.hypot((a.x - b.x) * w, (a.y - b.y) * h); }
    private static boolean close(Point a, Point b, double bound, int w, int h) {
        return a != null && b != null && distance(a, b, w, h) <= bound;
    }

    static final class Renderer {
        private final Drawing drawing;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path[] phases = {new Path(), new Path(), new Path()};
        private final RectF bounds = new RectF();
        private int rendered;

        Renderer(Drawing drawing) { this.drawing = drawing; }

        static float stroke(Style style, float width, float height) {
            return Math.max(2.5f, style.width * Math.min(width, height) / 1080f);
        }

        void draw(Canvas canvas, RectF area, int frame) {
            draw(canvas, area, frame, drawing.shaft);
        }

        void draw(Canvas canvas, RectF area, int frame, Shaft shaft) {
            if (area.isEmpty()) return;
            if (frame < rendered || !bounds.equals(area)) {
                for (Path path : phases) path.rewind();
                rendered = 0;
                bounds.set(area);
            }
            int end = Math.min(frame, drawing.end);
            for (int i = rendered + 1; i <= end; i++) {
                for (float[] line : drawing.lines.getOrDefault(i, List.of())) {
                    Path path = phases[drawing.phase(i)];
                    path.moveTo(area.left + line[0] * area.width(), area.top + line[1] * area.height());
                    for (int k = 2; k < line.length; k += 2) {
                        path.lineTo(area.left + line[k] * area.width(), area.top + line[k + 1] * area.height());
                    }
                }
            }
            rendered = Math.max(0, end);
            canvas.save();
            canvas.clipRect(area);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            float stroke = stroke(drawing.style, area.width(), area.height());
            paint.setStrokeWidth(stroke + 2f);
            paint.setColor(0xb0000000);
            for (Path path : phases) canvas.drawPath(path, paint);
            paint.setStrokeWidth(stroke);
            int[] colors = {drawing.style.before, drawing.style.after, drawing.style.follow};
            for (int k = 0; k < phases.length; k++) {
                paint.setColor(colors[k]);
                canvas.drawPath(phases[k], paint);
            }
            if (shaft != null && frame >= shaft.start) {
                Point a = shaft.first, b = a.plus(shaft.second.minus(a).times(2.2f));
                float shaftWidth = Math.max(2, Math.min(area.width(), area.height()) / 360f);
                paint.setColor(0xb0000000);
                paint.setStrokeWidth(shaftWidth + 2);
                canvas.drawLine(x(area, a), y(area, a), x(area, b), y(area, b), paint);
                paint.setColor(0xffffffff);
                paint.setStrokeWidth(shaftWidth);
                canvas.drawLine(x(area, a), y(area, a), x(area, b), y(area, b), paint);
            }
            canvas.restore();
        }

        private static float x(RectF area, Point point) { return area.left + point.x * area.width(); }
        private static float y(RectF area, Point point) { return area.top + point.y * area.height(); }
    }
}
