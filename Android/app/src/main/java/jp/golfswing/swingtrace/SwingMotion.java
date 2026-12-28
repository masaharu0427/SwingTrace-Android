package jp.golfswing.swingtrace;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import jp.golfswing.swingtrace.SwingPath.Found;
import jp.golfswing.swingtrace.SwingPath.Hit;
import jp.golfswing.swingtrace.SwingPath.Pt;
import jp.golfswing.swingtrace.SwingPath.Source;
import jp.golfswing.swingtrace.SwingPath.Spot;

/**
 * The blurred club head, found from movement where the detector sees nothing: motion.py (from the
 * top to impact) and follow.py (from impact until the club goes behind the player) of SwingTrace
 * Web. The comments there tell which video each limit comes from (tests: WebParityTest).
 */
final class SwingMotion {
    /** Hands over the wanted frames in increasing order as 0xAARRGGBB; the array may be reused. */
    interface Frames {
        void read(TreeSet<Integer> wanted, Sink sink) throws Exception;
    }
    interface Sink { void frame(int index, int[] pixels) throws Exception; }
    record Info(int width, int height, double fps) {
        double diagonal() { return Math.hypot(width, height); }
        double scale() { return Math.min(width, height) / 1080.0; }
    }

    static final double CONFIDENCE = SwingPath.STRONG_HEAD + .02;
    private static final int THRESHOLD = 22, FAINT = 13;
    private static final double MAX_CLUTTER = .07, REPEATED = .004;
    private static final double SLOWEST = .008, FASTEST = .07, SKIPPED = .010, MOST_CLUTTER = .12;
    private static final int MAX_GAP = 5, LEAST = 3;

    private SwingMotion() {}

    static Spot[] path(List<Found> found, Info info) {
        return SwingPath.estimate(found, Map.of(), info.fps, info.width, info.height);
    }

    // ---- From the top to impact ----

    static List<Found> fillBlurredHeads(Frames video, Info info, List<Found> found) throws Exception {
        Spot[] path = path(found, info);
        var timing = SwingCurve.timing(path, info.fps, info.height, info.width);
        if (timing.top() < 0 || !timing.occluded()) return found;
        var gaps = gaps(path, timing.top(), timing.end(), info.fps);
        if (gaps.isEmpty()) return found;
        int offset = Math.max(1, SwingPath.round(info.fps / 15));
        var wanted = new TreeSet<Integer>();
        for (int[] gap : gaps) for (int i = gap[0] + 1; i < gap[1]; i++) wanted.add(i);
        var streaks = new TreeMap<Integer, List<Streak>>();
        var detail = new Change(info);
        around(video, wanted, offset, found.size(), (index, before, frame, after) -> {
            detail.set(before, frame, after, THRESHOLD);
            streaks.put(index, streaks(detail));
        });
        var tips = SwingPath.fixSwappedTips(found, info.diagonal());
        var result = new ArrayList<>(found);
        for (int[] gap : gaps) {
            var points = track(path, streaks, tips, gap[0], gap[1], info);
            if (!points.isEmpty()) for (int i : gap) {
                if (found.get(i).confidence() < SwingPath.STRONG_HEAD) points.put(i, path[i].point());
            }
            points.forEach((i, point) -> {
                path[i] = new Spot(point, Source.HEAD, true);
                result.set(i, withHead(found.get(i), point, CONFIDENCE, false));
            });
        }
        return result;
    }

    static Found withHead(Found old, Pt point, double score, boolean first) {
        var heads = new ArrayList<>(old.heads());
        heads.add(first ? 0 : heads.size(), new Hit(point, score));
        return new Found(point, score, old.tip(), heads, old.shafts());
    }

    static List<int[]> gaps(Spot[] path, int top, int end, double fps) {
        var result = new ArrayList<int[]>();
        int left = -1;
        for (int i = 0; i <= Math.min(end, path.length - 1); i++) {
            if (path[i].source() != Source.HEAD) continue;
            if (left >= 0 && left >= top && i - left >= 3 && i - left <= SwingPath.round(fps * 1.6)) result.add(new int[]{left, i});
            left = i;
        }
        return result;
    }

    private interface Triple { void accept(int index, int[] before, int[] frame, int[] after); }

    /** Every wanted frame together with the ones {@code offset} before and after it. */
    private static void around(Frames video, TreeSet<Integer> wanted, int offset, int count, Triple use) throws Exception {
        var needed = new TreeSet<Integer>();
        for (int i : wanted) {
            if (i - offset < 0 || i + offset >= count) continue;
            needed.add(i - offset);
            needed.add(i);
            needed.add(i + offset);
        }
        if (needed.isEmpty()) return;
        var kept = new TreeMap<Integer, int[]>();
        var spare = new ArrayList<int[]>();
        video.read(needed, (index, pixels) -> {
            int[] copy = spare.isEmpty() ? new int[pixels.length] : spare.remove(spare.size() - 1);
            System.arraycopy(pixels, 0, copy, 0, pixels.length);
            kept.put(index, copy);
            int middle = index - offset;
            if (wanted.contains(middle) && kept.containsKey(middle - offset) && kept.containsKey(middle)) {
                use.accept(middle, kept.get(middle - offset), kept.get(middle), copy);
            }
            while (!kept.isEmpty() && kept.firstKey() <= index - 2 * offset) spare.add(kept.pollFirstEntry().getValue());
        });
    }

    private record Streak(double[] end, double[] center, double clutter) {}

    /** What is only here in this frame, and its connected parts without the thin noise. */
    private static final class Change {
        final int width, height;
        final double scale;
        final byte[] mask, solid;
        private final byte[] thin;
        private final int[] labels, queue, sums, kernel;
        private final int radius;
        final List<int[]> parts = new ArrayList<>(); // {left, top, right, bottom (exclusive), area}

        Change(Info info) {
            width = info.width;
            height = info.height;
            scale = info.scale();
            mask = new byte[width * height];
            solid = new byte[mask.length];
            thin = new byte[mask.length];
            labels = new int[mask.length];
            queue = new int[mask.length];
            sums = new int[width + 1];
            // The ellipse of OpenCV: half its width in every row.
            int size = Math.max(3, SwingPath.round(7 * scale)) | 1;
            radius = size / 2;
            kernel = new int[size];
            for (int row = 0; row < size; row++) {
                int dy = row - radius;
                kernel[row] = SwingPath.round(radius * Math.sqrt((radius * radius - dy * dy) / (double) (radius * radius)));
            }
        }

        void set(int[] before, int[] frame, int[] after, int threshold) {
            for (int i = 0; i < mask.length; i++) {
                int a = before[i], b = frame[i], c = after[i];
                mask[i] = (byte) (moved(a, b, c, 0, threshold) || moved(a, b, c, 8, threshold) || moved(a, b, c, 16, threshold) ? 1 : 0);
            }
            open();
            label();
        }

        private static boolean moved(int a, int b, int c, int shift, int threshold) {
            int value = b >> shift & 255;
            return Math.abs(value - (a >> shift & 255)) > threshold && Math.abs(value - (c >> shift & 255)) > threshold;
        }

        private void open() {
            // Erosion: a pixel stays where the whole kernel (inside the picture) is set.
            Arrays.fill(thin, (byte) 1);
            for (int y = 0; y < height; y++) {
                sums[0] = 0;
                for (int x = 0; x < width; x++) sums[x + 1] = sums[x] + mask[y * width + x];
                for (int k = 0; k < kernel.length; k++) {
                    int target = y - (k - radius), reach = kernel[k];
                    if (target < 0 || target >= height) continue;
                    for (int x = 0, at = target * width; x < width; x++, at++) {
                        if (thin[at] == 0) continue;
                        int from = Math.max(0, x - reach), to = Math.min(width, x + reach + 1);
                        if (sums[to] - sums[from] != to - from) thin[at] = 0;
                    }
                }
            }
            Arrays.fill(solid, (byte) 0);
            for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
                if (thin[y * width + x] == 0) continue;
                for (int k = 0; k < kernel.length; k++) {
                    int row = y + k - radius;
                    if (row < 0 || row >= height) continue;
                    Arrays.fill(solid, row * width + Math.max(0, x - kernel[k]), row * width + Math.min(width, x + kernel[k] + 1), (byte) 1);
                }
            }
        }

        private void label() {
            Arrays.fill(labels, 0);
            parts.clear();
            for (int start = 0; start < solid.length; start++) {
                if (solid[start] == 0 || labels[start] != 0) continue;
                int label = parts.size() + 1, count = 0;
                int[] box = {width, height, 0, 0, 0};
                queue[count++] = start;
                labels[start] = label;
                for (int n = 0; n < count; n++) {
                    int x = queue[n] % width, y = queue[n] / width;
                    box[0] = Math.min(box[0], x);
                    box[1] = Math.min(box[1], y);
                    box[2] = Math.max(box[2], x + 1);
                    box[3] = Math.max(box[3], y + 1);
                    for (int v = Math.max(0, y - 1); v <= Math.min(height - 1, y + 1); v++) {
                        for (int u = Math.max(0, x - 1); u <= Math.min(width - 1, x + 1); u++) {
                            int at = v * width + u;
                            if (solid[at] != 0 && labels[at] == 0) { labels[at] = label; queue[count++] = at; }
                        }
                    }
                }
                box[4] = count;
                parts.add(box);
            }
        }

        boolean large(int[] box) {
            return box[4] >= 300 * scale * scale && Math.max(box[2] - box[0], box[3] - box[1]) >= 30 * scale;
        }

        /** Row by row, so that equally far points give the same one as on the Web. */
        int[] points(int part) {
            int[] box = parts.get(part), result = new int[2 * box[4]];
            int n = 0;
            for (int y = box[1]; y < box[3]; y++) for (int x = box[0]; x < box[2]; x++) {
                if (labels[y * width + x] == part + 1) { result[n++] = x; result[n++] = y; }
            }
            return result;
        }

        /** Middle (median) of everything that moves, mostly the player. */
        double[] body() {
            int[] columns = new int[width], rows = new int[height];
            int total = 0;
            for (int y = 0, at = 0; y < height; y++) for (int x = 0; x < width; x++, at++) {
                if (solid[at] != 0) { columns[x]++; rows[y]++; total++; }
            }
            return total == 0 ? null : new double[]{middle(columns, total), middle(rows, total)};
        }

        private static double middle(int[] counts, int total) {
            return (nth(counts, (total - 1) / 2) + nth(counts, total / 2)) / 2.0;
        }

        private static int nth(int[] counts, int n) {
            int i = 0;
            while (n >= counts[i]) n -= counts[i++];
            return i;
        }

        /** Share of other movement around this place: high over the player. */
        double clutter(int part, double[] at) {
            int reach = SwingPath.round(70 * scale), margin = SwingPath.round(4 * scale);
            int cx = SwingPath.round(at[0]), cy = SwingPath.round(at[1]);
            int left = Math.max(0, cx - reach), right = Math.min(width, cx + reach + 1);
            int top = Math.max(0, cy - reach), bottom = Math.min(height, cy + reach + 1);
            int w = right - left, h = bottom - top;
            int[] own = new int[(w + 1) * (h + 1)];
            for (int y = 0; y < h; y++) for (int x = 0, sum = 0; x < w; x++) {
                if (labels[(top + y) * width + left + x] == part + 1) sum++;
                own[(y + 1) * (w + 1) + x + 1] = own[y * (w + 1) + x + 1] + sum;
            }
            int around = 0, moving = 0;
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                int x0 = Math.max(0, x - margin), x1 = Math.min(w, x + margin + 1);
                int y0 = Math.max(0, y - margin) * (w + 1), y1 = Math.min(h, y + margin + 1) * (w + 1);
                if (own[y1 + x1] - own[y0 + x1] - own[y1 + x0] + own[y0 + x0] > 0) continue;
                around++;
                moving += mask[(top + y) * width + left + x];
            }
            return moving / (double) Math.max(1, around);
        }
    }

    private static double[] farthest(int[] points, double[] from) {
        int best = 0;
        double most = -1;
        for (int i = 0; i < points.length; i += 2) {
            double dx = points[i] - from[0], dy = points[i + 1] - from[1], value = dx * dx + dy * dy;
            if (value > most) { most = value; best = i; }
        }
        return new double[]{points[best], points[best + 1]};
    }

    private static double[] meanNear(int[] points, double[] end, double reach) {
        double x = 0, y = 0;
        int n = 0;
        for (int i = 0; i < points.length; i += 2) {
            if (Math.hypot(points[i] - end[0], points[i + 1] - end[1]) > reach) continue;
            x += points[i];
            y += points[i + 1];
            n++;
        }
        return new double[]{x / n, y / n};
    }

    private static List<Streak> streaks(Change change) {
        var result = new ArrayList<Streak>();
        double[] body = change.body();
        for (int k = 0; body != null && k < change.parts.size(); k++) {
            if (!change.large(change.parts.get(k))) continue;
            int[] points = change.points(k);
            double[] far = farthest(points, body), opposite = farthest(points, far);
            for (double[] end : new double[][]{far, opposite}) {
                result.add(new Streak(end, meanNear(points, end, 60 * change.scale), change.clutter(k, end)));
            }
        }
        return result;
    }

    private static double length(double[] v) { return Math.hypot(v[0], v[1]); }
    private static double[] minus(double[] a, double[] b) { return new double[]{a[0] - b[0], a[1] - b[1]}; }
    private static double[] point(Pt p) { return new double[]{p.x(), p.y()}; }

    private static TreeMap<Integer, Pt> track(Spot[] path, Map<Integer, List<Streak>> streaks, List<Found> tips,
                                              int left, int right, Info info) {
        double diagonal = info.diagonal();
        var sides = new ArrayList<TreeMap<Integer, double[]>>();
        for (int step = 1; step >= -1; step -= 2) {
            int start = step > 0 ? left : right, stop = step > 0 ? right : left;
            var found = new TreeMap<Integer, double[]>();
            double[] last = point(path[start].point());
            int earlier = -1;
            for (int k = 1; k < 4 && earlier < 0; k++) {
                int i = start - k * step;
                if (i >= 0 && i < path.length && path[i].source() == Source.HEAD
                        && path[i].point().distance(path[start].point()) > REPEATED * diagonal) earlier = i;
            }
            boolean known = earlier >= 0 && (earlier == start - step || path[start - step].source() == Source.HEAD);
            double[] velocity = known ? minus(last, point(path[earlier].point())) : new double[2];
            double reach = (known ? .04 : .075) * diagonal;
            boolean repeated = false;
            double[] gain = new double[2];
            for (int index = start + step; index != stop; index += step) {
                double[] expected = {last[0] + velocity[0] + .5 * gain[0], last[1] + velocity[1] + .5 * gain[1]};
                Streak best = null;
                double error = Double.POSITIVE_INFINITY;
                for (Streak streak : streaks.getOrDefault(index, List.of())) {
                    double value = length(minus(streak.center, expected));
                    if (streak.clutter <= MAX_CLUTTER && value < error) { error = value; best = streak; }
                }
                if (best == null) break;
                double[] center = best.center, end = best.end;
                Pt tip = tips.get(index).tip();
                double previous = length(velocity);
                if (error > reach + .5 * previous || tip != null && length(minus(point(tip), center)) > .05 * diagonal) break;
                reach = .04 * diagonal;
                double moved = length(minus(center, last));
                boolean same = moved <= REPEATED * diagonal && !repeated;
                if (previous > .04 * diagonal && moved < .3 * previous && !same) break;
                // Nor does it turn a corner: this is a sleeve (Golf_FaceOn_RH with the INT8 model: 179).
                double[] turned = minus(center, last);
                if (previous > .01 * diagonal && moved > .01 * diagonal
                        && turned[0] * velocity[0] + turned[1] * velocity[1] < .5 * previous * moved) break;
                if (!same) {
                    double[] change = minus(center, last);
                    gain = step == -1 || previous == 0 || moved < previous ? new double[2] : minus(change, velocity);
                    velocity = change;
                }
                repeated = same;
                last = center;
                boolean inside = Math.min(Math.min(end[0], end[1]),
                        Math.min(info.width - 1 - end[0], info.height - 1 - end[1])) >= .003 * diagonal;
                if (inside && (tip == null || moved * info.fps >= .6 * diagonal)) found.put(index, center);
            }
            sides.add(found);
        }
        return join(path[left].point(), path[right].point(), left, right, sides.get(0), sides.get(1), diagonal);
    }

    private record At(int frame, double[] point) {}

    private static double turn(double[] before, double[] after) {
        double wx = before[0] + after[0], wy = before[1] + after[1], norm = Math.max(Math.hypot(wx, wy), 1e-6);
        wx /= norm;
        wy /= norm;
        double cx = after[0] - before[0], cy = after[1] - before[1], along = cx * wx + cy * wy;
        return Math.hypot(along / 3, Math.hypot(cx - along * wx, cy - along * wy));
    }

    private static double[] speed(At a, At b) {
        double frames = b.frame - a.frame;
        return new double[]{(b.point[0] - a.point[0]) / frames, (b.point[1] - a.point[1]) / frames};
    }

    private static double roughness(List<At> track) {
        if (track.size() == 2) return length(speed(track.get(0), track.get(1)));
        double worst = 0;
        for (int i = 2; i < track.size(); i++) {
            worst = Math.max(worst, turn(speed(track.get(i - 2), track.get(i - 1)), speed(track.get(i - 1), track.get(i))));
        }
        return worst;
    }

    private static TreeMap<Integer, Pt> join(Pt start, Pt stop, int left, int right, TreeMap<Integer, double[]> forward,
                                             TreeMap<Integer, double[]> backward, double diagonal) {
        var ahead = new ArrayList<At>();
        ahead.add(new At(left, point(start)));
        forward.forEach((i, p) -> ahead.add(new At(i, p)));
        var behind = new ArrayList<At>();
        backward.forEach((i, p) -> behind.add(new At(i, p)));
        behind.add(new At(right, point(stop)));
        var all = new TreeSet<>(forward.keySet());
        all.addAll(backward.keySet());
        double best = Double.POSITIVE_INFINITY;
        List<At> used = List.of();
        for (int m = 1; m <= ahead.size(); m++) for (int n = 0; n < behind.size(); n++) {
            if (behind.get(n).frame <= ahead.get(m - 1).frame) continue;
            var track = new ArrayList<>(ahead.subList(0, m));
            track.addAll(behind.subList(n, behind.size()));
            double cost = roughness(track) + .03 * diagonal * (all.size() - (track.size() - 2));
            if (cost < best) { best = cost; used = track.subList(1, track.size() - 1); }
        }
        var result = new TreeMap<Integer, Pt>();
        for (At at : used) result.put(at.frame, new Pt(SwingPath.round(at.point[0]), SwingPath.round(at.point[1])));
        return result;
    }

    // ---- From impact until the club goes behind the player ----

    static List<Found> findFollowHeads(Frames video, Info info, List<Found> found) throws Exception {
        for (int round = 0; round < 2; round++) {
            var more = followOnce(video, info, found);
            if (more == null) break;
            found = more;
        }
        return found;
    }

    private static List<Found> followOnce(Frames video, Info info, List<Found> found) throws Exception {
        Spot[] path = path(found, info);
        var timing = SwingCurve.timing(path, info.fps, info.height, info.width);
        if (timing.top() < 0 || !timing.occluded()) return null;
        int left = timing.end(), last = path.length - 1;
        while (left > timing.top() && path[left].source() != Source.HEAD) left--;
        if (left <= timing.top()) return null;
        int right = SwingCurve.firstOut(path, timing.end(), last);
        while (right >= 0 && right - left < 5 && right <= timing.end() + SwingPath.round(.3 * info.fps)) {
            boolean shaft = false;
            for (int i = left + 1; i < right; i++) shaft |= path[i].source() == Source.SHAFT;
            if (!shaft) break;
            left = right;
            right = SwingCurve.firstOut(path, right, last);
        }
        if (right < 0 || right - left < 5 || right - left > SwingPath.round(info.fps)) return null;
        var wanted = new TreeSet<Integer>();
        for (int i = left + 1; i < right; i++) wanted.add(i);
        var candidates = candidates(video, wanted, info, found.size());
        var points = follow(path, candidates, left, right, info, false);
        if (points.isEmpty()) return null;
        var result = new ArrayList<>(found);
        points.forEach((i, point) -> result.set(i, withHead(result.get(i), point, CONFIDENCE, true)));
        return result;
    }

    // ---- From the ball to the top ----

    /**
     * The same on the way up, which the Web version does not have: 2578.mp4 shows the blurred head at
     * 77-91 where the detector found only the hosel or nothing, and the line ran 100 px behind it.
     */
    static List<Found> findBackswingHeads(Frames video, Info info, List<Found> found) throws Exception {
        Spot[] path = path(found, info);
        int top = SwingCurve.timing(path, info.fps, info.height, info.width).top();
        if (top < 0) return found;
        var result = new ArrayList<>(found);
        int left = -1;
        for (int right = 0; right <= top; right++) {
            if (path[right].source() != Source.HEAD) continue;
            int from = left;
            left = right;
            if (from < 0 || right - from < 5 || right - from > SwingPath.round(info.fps)) continue;
            Pt a = path[from].point(), b = path[right].point();
            if (a.y() - b.y() < .1 * info.height) continue;
            var wanted = new TreeSet<Integer>();
            for (int i = from + 1; i < right; i++) wanted.add(i);
            blurred(path, found, candidates(video, wanted, info, found.size()), from, right, info).forEach(result::set);
        }
        return result;
    }

    /** The frames between two heads that change: with the blurred head, or without the hosel. */
    static TreeMap<Integer, Found> blurred(Spot[] path, List<Found> found, TreeMap<Integer, List<double[]>> candidates,
                                           int from, int right, Info info) {
        var result = new TreeMap<Integer, Found>();
        Pt a = path[from].point(), b = path[right].point();
        var points = follow(path, candidates, from, right, info, true);
        if (points.isEmpty()) return result;
        fillBetween(points, candidates, path, from, right, info.diagonal());
        boolean agrees = true;
        for (var entry : points.entrySet()) {
            Spot spot = path[entry.getKey()];
            agrees &= spot.source() != Source.SHAFT || spot.point().distance(entry.getValue()) <= .08 * info.diagonal();
        }
        if (!agrees) return result;
        points.forEach((i, point) -> result.put(i, withHead(found.get(i), point, CONFIDENCE, true)));
        // Next to these heads a shaft tip is the hosel, and the line went down to it (2488.mp4: 108-109).
        points.put(from, a);
        points.put(right, b);
        for (int i = from + 1; i < right; i++) {
            if (points.containsKey(i) || path[i].source() != Source.SHAFT) continue;
            var before = points.lowerEntry(i);
            var after = points.higherEntry(i);
            if (after.getKey() - before.getKey() <= Math.max(3, SwingPath.round(.1 * info.fps))
                    && path[i].point().distance(between(before, after, i)) > .01 * info.diagonal()) {
                result.put(i, found.get(i).withShafts(null, List.of()));
            }
        }
        return result;
    }

    private static Pt between(Map.Entry<Integer, Pt> before, Map.Entry<Integer, Pt> after, int i) {
        double ratio = (i - before.getKey()) / (double) (after.getKey() - before.getKey());
        Pt a = before.getValue(), b = after.getValue();
        return new Pt(SwingPath.round(a.x() + (b.x() - a.x()) * ratio), SwingPath.round(a.y() + (b.y() - a.y()) * ratio));
    }

    /** What moves right where the head must be between the ones that were found. */
    private static void fillBetween(TreeMap<Integer, Pt> points, TreeMap<Integer, List<double[]>> candidates,
                                    Spot[] path, int left, int right, double diagonal) {
        var known = new TreeMap<>(points);
        known.put(left, path[left].point());
        known.put(right, path[right].point());
        candidates.forEach((i, centers) -> {
            if (known.containsKey(i) || known.higherKey(i) - known.lowerKey(i) > 4) return;
            double[] expected = point(between(known.lowerEntry(i), known.higherEntry(i), i));
            double error = .015 * diagonal;
            for (double[] center : centers) {
                if (length(minus(center, expected)) > error) continue;
                error = length(minus(center, expected));
                points.put(i, new Pt(SwingPath.round(center[0]), SwingPath.round(center[1])));
            }
        });
    }

    private static TreeMap<Integer, List<double[]>> candidates(Frames video, TreeSet<Integer> wanted, Info info, int count)
            throws Exception {
        var candidates = new TreeMap<Integer, List<double[]>>();
        var change = new Change(info);
        around(video, wanted, Math.max(1, SwingPath.round(info.fps / 15)), count, (index, before, frame, after) -> {
            var centers = new ArrayList<double[]>();
            for (int threshold : new int[]{THRESHOLD, FAINT}) {
                change.set(before, frame, after, threshold);
                centers.addAll(centers(change));
            }
            candidates.put(index, centers);
        });
        return candidates;
    }

    private static List<double[]> centers(Change change) {
        var result = new ArrayList<double[]>();
        for (int k = 0; k < change.parts.size(); k++) {
            int[] box = change.parts.get(k);
            if (!change.large(box)) continue;
            int[] points = change.points(k);
            double[] center = meanNear(points, new double[2], Double.POSITIVE_INFINITY);
            if (Math.max(box[2] - box[0], box[3] - box[1]) <= 150 * change.scale) {
                if (change.clutter(k, center) <= MOST_CLUTTER) result.add(center);
                continue;
            }
            double[] far = farthest(points, center), opposite = farthest(points, far);
            for (double[] end : new double[][]{far, opposite}) {
                if (change.clutter(k, end) <= MOST_CLUTTER) result.add(meanNear(points, end, 60 * change.scale));
            }
        }
        return result;
    }

    /** Distance from the straight line between the two others. */
    private static double beside(double[] a, double[] p, double[] b) {
        double[] way = minus(b, a), to = minus(p, a);
        return Math.abs(way[0] * to[1] - way[1] * to[0]) / Math.max(length(way), 1e-6);
    }

    private record Link(int from, double[] speed, double skipped) {}
    /** Cheapest way that ends with this link; {@code before} is the link before it, or null. */
    private record State(Link link, int to, double cost, State before) {}

    /** The smoothest way through the streaks from the ball to where the club comes out. */
    static TreeMap<Integer, Pt> follow(Spot[] path, TreeMap<Integer, List<double[]>> candidates, int left, int right, Info info,
                                         boolean weakEnds) {
        double diagonal = info.diagonal(), rate = info.fps / 30;
        double[] start = point(path[left].point()), goal = point(path[right].point());
        double[] way = minus(goal, start);
        double[] leaving = null;
        for (int i = right + 1; i < Math.min(right + 4, path.length) && leaving == null; i++) {
            if (path[i].seen()) leaving = speed(new At(right, goal), new At(i, point(path[i].point())));
        }
        var nodes = new ArrayList<At>();
        nodes.add(new At(left, start));
        candidates.forEach((i, points) -> points.forEach(p -> nodes.add(new At(i, p))));
        nodes.add(new At(right, goal));
        int last = nodes.size() - 1, longest = SwingPath.round(MAX_GAP * rate) + 1;
        var states = new ArrayList<List<State>>();
        states.add(List.of());
        for (int b = 1; b <= last; b++) {
            var here = new ArrayList<State>();
            for (int a = 0; a < b; a++) {
                int step = nodes.get(b).frame - nodes.get(a).frame;
                if (step < 1 || step > longest) continue;
                double[] speed = speed(nodes.get(a), nodes.get(b));
                double length = length(speed) * rate / diagonal;
                if (length < SLOWEST || length > FASTEST || speed[0] * way[0] + speed[1] * way[1] <= 0) continue;
                Link link = new Link(a, speed, (step - 1) * SKIPPED * diagonal / rate);
                if (a == 0) { here.add(new State(link, b, link.skipped, null)); continue; }
                State best = null;
                double cost = Double.POSITIVE_INFINITY;
                for (State state : states.get(a)) {
                    double value = state.cost + turn(state.link.speed, speed);
                    if (value < cost) { cost = value; best = state; }
                }
                if (best != null) here.add(new State(link, b, cost + link.skipped, best));
            }
            states.add(here);
        }
        State chosen = null;
        double least = Double.POSITIVE_INFINITY;
        for (State state : states.get(last)) {
            double cost = state.cost + (leaving == null ? 0 : .5 * turn(state.link.speed, leaving));
            if (cost < least) { least = cost; chosen = state; }
        }
        var chain = new ArrayList<State>();
        for (State state = chosen; state != null; state = state.before) chain.add(0, state);
        var result = new TreeMap<Integer, Pt>();
        if (chain.size() - 1 < LEAST) return result;
        for (int k = 1; k < chain.size(); k++) {
            // A weak head at the end may itself be beside the way: .39 on the hosel (2578.mp4: 92).
            if (weakEnds && (k == 1 && path[left].suspect() || k == chain.size() - 1 && path[right].suspect())) continue;
            if (turn(chain.get(k - 1).link.speed, chain.get(k).link.speed) > .012 * diagonal / rate) return new TreeMap<>();
        }
        for (int k = 1; k < chain.size(); k++) {
            At before = nodes.get(chain.get(k - 1).link.from), at = nodes.get(chain.get(k).link.from), after = nodes.get(chain.get(k).to);
            // A single position in the middle of the hidden part is a fold or a hand after all.
            if (Math.min(at.frame - before.frame, after.frame - at.frame) >= Math.max(3, SwingPath.round(3 * rate))
                    && !(weakEnds && beside(before.point, at.point, after.point) <= .015 * diagonal)) continue;
            result.put(at.frame, new Pt(SwingPath.round(at.point[0]), SwingPath.round(at.point[1])));
        }
        return result;
    }
}
