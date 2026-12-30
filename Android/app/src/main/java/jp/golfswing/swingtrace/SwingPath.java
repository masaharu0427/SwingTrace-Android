package jp.golfswing.swingtrace;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Head position of every frame from the detections: tracking.py of SwingTrace Web, in pixels.
 *
 * <p>Kept close to the Web source on purpose, also in rounding and in the order of equal
 * candidates, so both apps draw the same line from the same detections (tests: WebParityTest).
 * The comments there tell which video each rule comes from.
 */
final class SwingPath {
    static final double STRONG_HEAD = .28;

    record Pt(int x, int y) {
        double distance(Pt other) { return Math.hypot(x - other.x, y - other.y); }
    }
    record Box(int x1, int y1, int x2, int y2) {
        double length() { return Math.hypot(x2 - x1, y2 - y1); }
        /** Corner 0..3 = (left, top), (left, bottom), (right, top), (right, bottom). */
        Pt corner(int which) { return new Pt((which & 2) != 0 ? x2 : x1, (which & 1) != 0 ? y2 : y1); }
        Pt first() { return new Pt(x1, y1); }
        Pt last() { return new Pt(x2, y2); }
    }
    record Hit(Pt point, double score) {}
    record Found(Pt head, double confidence, Pt tip, List<Hit> heads, List<Box> shafts) {
        Found withHead(Pt point, double score) { return new Found(point, score, tip, heads, shafts); }
        Found withTip(Pt point) { return new Found(head, confidence, point, heads, shafts); }
        Found withShafts(Pt point, List<Box> boxes) { return new Found(head, confidence, point, heads, boxes); }
        boolean strong() { return head != null && confidence >= STRONG_HEAD; }
    }
    enum Source { HEAD, SHAFT, INTERPOLATED, MISSING, MANUAL, EXCLUDED }
    record Spot(Pt point, Source source, boolean suspect) {
        boolean seen() { return point != null; }
        boolean direct() { return point != null && (source == Source.HEAD || source == Source.MANUAL); }
    }
    static final Spot MISSING = new Spot(null, Source.MISSING, true);

    private final int width, height;
    private final double fps, diagonal;

    private SwingPath(double fps, int width, int height) {
        this.fps = fps;
        this.width = width;
        this.height = height;
        diagonal = Math.hypot(width, height);
    }

    static int round(double value) { return (int) Math.rint(value); }

    /** {@code corrections}: a corrected position, or null for an excluded frame. */
    static Spot[] estimate(List<Found> detections, Map<Integer, Pt> corrections, double fps, int width, int height) {
        return new SwingPath(fps, width, height).run(detections, corrections);
    }

    private Pt clip(Pt p) {
        return new Pt(Math.min(width - 1, Math.max(0, p.x)), Math.min(height - 1, Math.max(0, p.y)));
    }

    private static Pt mix(Pt a, Pt b, double ratio) {
        return new Pt(round(a.x + (b.x - a.x) * ratio), round(a.y + (b.y - a.y) * ratio));
    }

    static boolean atBorder(Pt p, int width, int height, double diagonal) {
        double margin = .012 * diagonal;
        return p.x < margin || p.y < margin || width - p.x < margin || height - p.y < margin;
    }

    private Spot[] run(List<Found> input, Map<Integer, Pt> corrections) {
        input = dropScenery(dropAwayFromClub(input));
        List<Found> found = dropBackground(dropMarks(dropJumps(input, fps, diagonal), fps, diagonal), diagonal);
        found = dropResting(found, fps, diagonal);
        found = dropMerged(fixSwappedTips(found, diagonal), diagonal);
        found = keepHeadAtShaft(found, fps, diagonal);
        int count = found.size();
        Spot[] path = new Spot[count];
        for (int i = 0; i < count; i++) {
            Found d = found.get(i);
            path[i] = d.strong() ? new Spot(clip(d.head), Source.HEAD, d.confidence < .5) : MISSING;
        }
        corrections.forEach((i, p) -> {
            if (i >= 0 && i < count) path[i] = p == null ? new Spot(null, Source.EXCLUDED, false)
                    : new Spot(clip(p), Source.MANUAL, false);
        });
        for (int i = 1; i < count - 1; i++) {
            Pt before = path[i - 1].point, after = path[i + 1].point;
            if (path[i].source != Source.HEAD || before == null || after == null) continue;
            if (path[i].point.distance(mix(before, after, .5)) > Math.max(.045 * diagonal, 1.15 * before.distance(after))) {
                path[i] = MISSING;
            }
        }

        int nearby = Math.max(2, round(fps * .16));
        Pt[] references = new Pt[count];
        boolean[] bracketed = new boolean[count];
        int[] next = new int[count];
        for (int i = count - 1, after = -1; i >= 0; i--) {
            if (anchor(path[i])) after = i;
            next[i] = after;
        }
        for (int i = 0, before = -1; i < count; i++) {
            if (anchor(path[i])) { before = i; continue; }
            int after = next[i];
            Pt left = before >= 0 && i - before <= nearby ? path[before].point : null;
            Pt right = after >= 0 && after - i <= nearby ? path[after].point : null;
            if (left != null && right != null) {
                references[i] = mix(left, right, (i - before) / (double) (after - before));
                bracketed[i] = true;
            } else references[i] = left != null ? left : right;
        }

        Spot[] earlier = path.clone();
        var fromTip = new TreeSet<Integer>();
        for (int i = 0; i < count; i++) {
            if (earlier[i].source != Source.MISSING) continue;
            Found d = found.get(i);
            Pt reference = references[i], tip = d.tip;
            if (tip != null && atBorder(tip, width, height, diagonal)) tip = null;
            boolean agrees = tip != null && reference != null && reference.distance(tip) <= .15 * diagonal;
            for (int j = i - 1; tip != null && !agrees && j <= i + 1; j += 2) {
                if (j < 0 || j >= count || earlier[j].source == Source.EXCLUDED) continue;
                Pt other = found.get(j).tip;
                agrees = other != null && tip.distance(other) <= .12 * diagonal;
            }
            Hit best = null;
            for (Hit hit : d.heads) {
                boolean supported = agrees && tip.distance(hit.point) <= .08 * diagonal
                        || reference != null && reference.distance(hit.point) <= .055 * diagonal;
                if (!supported || reference != null && reference.distance(hit.point) > .18 * diagonal) continue;
                if ((reference == null || reference.distance(hit.point) > .055 * diagonal) && besideShaft(found, i, tip, hit.point)) continue;
                if (best == null || hit.score > best.score) best = hit;
            }
            if (best != null) path[i] = new Spot(clip(best.point), Source.HEAD, true);
            else if (agrees) {
                path[i] = new Spot(clip(tip), Source.SHAFT, true);
                fromTip.add(i);
            } else if (bracketed[i] && !d.shafts.isEmpty()) {
                Pt closest = null;
                for (Box box : d.shafts) for (int k = 0; k < 4; k++) {
                    if (closest == null || reference.distance(box.corner(k)) < reference.distance(closest)) closest = box.corner(k);
                }
                if (reference.distance(closest) <= .055 * diagonal) path[i] = new Spot(clip(closest), Source.SHAFT, true);
            }
        }
        moveTipsToHead(path, found, fromTip);
        followShaftBoxes(path, found);
        dropLoneTips(path, fromTip);
        dropJumpsAside(path);

        int span = Math.max(1, round(fps * .14)), left = -1;
        for (int right = 0; right < count; right++) {
            if (!anchor(path[right])) continue;
            if (left >= 0 && path[left].point != null && path[right].point != null && right - left <= span + 1
                    && path[left].point.distance(path[right].point) <= diagonal * Math.min(.34, (right - left) * .11)) {
                for (int i = left + 1; i < right; i++) {
                    path[i] = new Spot(mix(path[left].point, path[right].point, (i - left) / (double) (right - left)),
                            Source.INTERPOLATED, true);
                }
            }
            left = right;
        }
        return path;
    }

    /**
     * A weak head that does not fit a shaft at rest: too far from where the head was, seen from the tip,
     * in the nearest frame that clearly showed both (at most .6 s away). The INT8 model gave one on
     * the shoulder, 44 px from the tip, and the turn at the top bulged (Golf_FaceOn_RH: 174).
     */
    private boolean besideShaft(List<Found> found, int index, Pt tip, Pt head) {
        for (int i = index - 1; i <= index + 1; i += 2) {
            Pt other = i < 0 || i >= found.size() ? null : found.get(i).tip;
            if (other == null || other.distance(tip) > .01 * diagonal) return false; // The club turns.
        }
        for (int k = 1; k <= round(.6 * fps); k++) for (int i = index - k; i <= index + k; i += 2 * k) {
            Found d = i < 0 || i >= found.size() ? null : found.get(i);
            if (d == null || !d.strong() || d.tip == null || d.head.distance(d.tip) > .03 * diagonal) continue;
            return Math.hypot(head.x - tip.x - d.head.x + d.tip.x, head.y - tip.y - d.head.y + d.tip.y) > .025 * diagonal;
        }
        return false;
    }

    /**
     * While the head is out of the picture, the shaft still leads to it: the line leaves the picture along
     * the shaft and comes back with the head. Joined inside, it cut the corner (2578.mp4: 93-105).
     * For drawing only; the landmarks keep to what was seen.
     */
    static Spot[] outside(Spot[] path, List<Found> found, double fps, int width, int height) {
        double diagonal = Math.hypot(width, height), margin = .02 * diagonal;
        Spot[] result = path.clone();
        int left = -1;
        for (int right = 0; right < path.length; right++) {
            if (path[right].source == Source.EXCLUDED) { left = -1; continue; }
            // A tip at the border is where the shaft leaves the picture, not the head.
            if (!path[right].seen() || !path[right].direct() && atBorder(path[right].point, width, height, diagonal)) continue;
            if (path[right].source == Source.INTERPOLATED) continue;
            int from = left;
            left = right;
            if (from < 0 || right - from - 1 < Math.max(3, round(.15 * fps)) || right - from > round(fps)) continue;
            Pt a = path[from].point, b = path[right].point;
            if (nearest(a, width, height) > .1 * diagonal || nearest(b, width, height) > .1 * diagonal) continue;
            var points = alongShaft(found, from, right, a, .04 * diagonal, width, height);
            var back = alongShaft(found, right, from, b, .08 * diagonal, width, height);
            if (!points.isEmpty() && !back.isEmpty() && points.firstEntry().getValue().which != back.firstEntry().getValue().which) {
                // Over the head the shaft turns from one side to the other: there its box is the narrowest.
                int turn = -1, narrow = Integer.MAX_VALUE;
                for (var end : List.of(points, back)) for (var entry : end.entrySet()) {
                    if (entry.getValue().wide < narrow) { narrow = entry.getValue().wide; turn = entry.getKey(); }
                }
                points.tailMap(turn, false).clear();
                points.putAll(back.tailMap(turn, false));
            }
            if (points.size() < 3 || 2 * points.size() < right - from - 1) continue;
            for (int i = from + 1; i < right; i++) result[i] = MISSING;
            points.forEach((i, p) -> result[i] = new Spot(p.point, Source.INTERPOLATED, true));
        }
        return result;
    }

    /** Where a shaft leaves the picture, by which corner of its box, and how wide the box is. */
    private record Exit(Pt point, int which, int wide) {}

    /** From a head at the border on: the same club end of the box, and the grip moving on step by step. */
    private static java.util.TreeMap<Integer, Exit> alongShaft(List<Found> found, int from, int to, Pt head, double beside,
                                                               int width, int height) {
        double diagonal = Math.hypot(width, height), margin = .02 * diagonal;
        var points = new java.util.TreeMap<Integer, Exit>();
        int which = -1, last = from, step = to > from ? 1 : -1;
        Pt grip = null;
        for (Box box : found.get(from).shafts) for (int k = 0; k < 4; k++) {
            if (box.corner(k).distance(head) <= beside && box.length() > .12 * diagonal) {
                which = k;
                grip = box.corner(3 - k);
                beside = box.corner(k).distance(head);
            }
        }
        for (int i = from + step; which >= 0 && i != to; i += step) {
            Box best = null;
            for (Box box : found.get(i).shafts) {
                if (box.length() <= .05 * diagonal || nearest(box.corner(which), width, height) > .012 * diagonal) continue;
                if (box.corner(3 - which).distance(grip) > .05 * diagonal * Math.abs(i - last)) continue;
                if (best == null || box.corner(3 - which).distance(grip) < best.corner(3 - which).distance(grip)) best = box;
            }
            if (best == null) continue;
            Pt edge = best.corner(which);
            grip = best.corner(3 - which);
            last = i;
            double ratio = margin / best.length();
            points.put(i, new Exit(new Pt(round(edge.x + (edge.x - grip.x) * ratio), round(edge.y + (edge.y - grip.y) * ratio)),
                    which, best.x2 - best.x1));
        }
        return points;
    }

    /**
     * A flying divot looks like a head, .88 sure (2587.mp4: 145-151). Once the head went out of the picture
     * with the shaft still in it, nothing far from that shaft is the head until it comes back.
     */
    private List<Found> dropAwayFromClub(List<Found> found) {
        var result = new ArrayList<>(found);
        Pt grip = null, tip = null;
        int last = -1;
        for (int i = 0; i < found.size(); i++) {
            Found d = found.get(i);
            Box club = null;
            Pt end = null, out = null;
            if (grip != null) {
                for (Box box : d.shafts) for (int k = 0; k < 4; k++) {
                    Pt corner = box.corner(k);
                    if (box.length() <= .05 * diagonal || nearest(box.corner(3 - k), width, height) > .012 * diagonal
                            || corner.distance(grip) > .05 * diagonal * (i - last)
                            || box.corner(3 - k).distance(tip) > .1 * diagonal * (i - last)) continue;
                    if (end == null || corner.distance(grip) < end.distance(grip)) { club = box; end = corner; out = box.corner(3 - k); }
                }
            }
            if (club != null) {
                grip = end;
                tip = out;
                last = i;
                if (d.head != null && !onClub(d, club, d.head)) {
                    var heads = new ArrayList<Hit>();
                    for (Hit hit : d.heads) if (onClub(d, club, hit.point)) heads.add(hit);
                    result.set(i, new Found(null, 0, d.tip, heads, d.shafts));
                }
                continue;
            }
            if (i - last > 2) grip = null;
            if (d.head == null || d.confidence < .5 || nearest(d.head, width, height) > .1 * diagonal) continue;
            double nearest = .04 * diagonal;
            for (Box box : d.shafts) for (int k = 0; k < 4; k++) {
                if (box.length() > .12 * diagonal && box.corner(k).distance(d.head) <= nearest) {
                    nearest = box.corner(k).distance(d.head);
                    grip = box.corner(3 - k);
                    tip = box.corner(k);
                    last = i;
                }
            }
        }
        return result;
    }

    private boolean onClub(Found d, Box club, Pt head) {
        if (beside(club, head) <= .12 * diagonal) return true;
        for (Box box : d.shafts) for (int k = 0; k < 4; k++) if (box.corner(k).distance(head) <= .04 * diagonal) return true;
        return false;
    }

    private static double beside(Box box, Pt p) {
        return Math.hypot(Math.max(0, Math.max(box.x1 - p.x, p.x - box.x2)), Math.max(0, Math.max(box.y1 - p.y, p.y - box.y2)));
    }

    /** Distance to the nearest border of the picture. */
    private static double nearest(Pt p, int width, int height) {
        return Math.max(0, Math.min(Math.min(p.x, p.y), Math.min(width - p.x, height - p.y)));
    }

    private static boolean anchor(Spot spot) { return spot.point != null || spot.source == Source.EXCLUDED; }

    // ---- The shaft tip is the hosel: runs of tips are shifted onto the head center. ----

    private void moveTipsToHead(Spot[] path, List<Found> found, TreeSet<Integer> fromTip) {
        for (int[] run : runs(fromTip, 1)) {
            int first = run[0], last = run[run.length - 1];
            if (last - first + 1 < 3) continue;
            double[] before = tipOffset(path, found, first - 1, -1, null);
            double[] after = tipOffset(path, found, last + 1, 1, null);
            if (before == null && after == null) continue;
            if (after == null) after = tipOffset(path, found, last + 1, 1, before);
            else if (before == null) before = tipOffset(path, found, first - 1, -1, after);
            for (int i = first; i <= last; i++) {
                double ratio = (i - first + 1) / (double) (last - first + 2);
                shift(path, i, before == null ? after : after == null ? before : blend(before, after, ratio));
            }
        }
    }

    /**
     * One or two shaft tips alone at the end of a long gap, with the head itself seen right beside them:
     * the tip is the hosel, and the line over the whole gap went to it and bent there (phone data of
     * 1.0.50, 720x960: tip at 120, nothing at 111-119, head at 123). The head joins the gap better.
     * Only while the club rises: on the way down the tip tells where the club goes (Golf_FaceOn_RH: 193).
     */
    private void dropLoneTips(Spot[] path, TreeSet<Integer> fromTip) {
        int longGap = Math.max(3, round(.15 * fps)), beside = Math.max(2, round(.1 * fps));
        for (int[] run : runs(fromTip, 1)) {
            int first = run[0], last = run[run.length - 1];
            if (last - first + 1 >= 3) continue;
            int before = first - 1, after = last + 1;
            while (before >= 0 && path[before].source == Source.MISSING) before--;
            while (after < path.length && path[after].source == Source.MISSING) after++;
            if (before < 0 || after == path.length || !path[before].direct() || !path[after].direct()) continue;
            if (path[after].point.y >= path[before].point.y) continue;
            int left = first - before - 1, right = after - last - 1;
            if (left > longGap && right >= 1 && right < beside || right > longGap && left >= 1 && left < beside) {
                for (int i : run) path[i] = MISSING;
            }
        }
    }

    /**
     * One weak position far beside the way between its neighbors: the corner of the mat, .15 sure, or the
     * grip end of the shaft (2597.mp4: 111, 259). The strong heads were checked the same way before.
     */
    private void dropJumpsAside(Spot[] path) {
        Spot[] all = path.clone();
        for (int i = 1; i < path.length - 1; i++) {
            Pt before = all[i - 1].point, after = all[i + 1].point;
            if (!all[i].seen() || !all[i].suspect || all[i].source == Source.MANUAL || before == null || after == null) continue;
            if (all[i].point.distance(mix(before, after, .5)) > Math.max(.045 * diagonal, 1.15 * before.distance(after))) {
                path[i] = MISSING;
            }
        }
    }

    private void shift(Spot[] path, int i, double[] by) {
        Pt p = path[i].point;
        path[i] = new Spot(clip(new Pt(round(p.x + by[0]), round(p.y + by[1]))), Source.SHAFT, true);
    }

    private double[] tipOffset(Spot[] path, List<Found> found, int start, int step, double[] other) {
        var offsets = new ArrayList<double[]>();
        for (int i = start; i >= 0 && i < path.length && offsets.size() < 3; i += step) {
            Pt tip = found.get(i).tip;
            if (path[i].source != Source.HEAD || tip == null || atBorder(tip, width, height, diagonal)) break;
            offsets.add(new double[]{path[i].point.x - tip.x, path[i].point.y - tip.y});
        }
        if (offsets.size() == 1 && other != null && gap(offsets.get(0), other) <= .02 * diagonal) return offsets.get(0);
        if (offsets.size() < 2) return null;
        if (offsets.size() == 3 && gap(offsets.get(2), median(offsets)) > .01 * diagonal) offsets.remove(2);
        double[] middle = median(offsets);
        return Math.hypot(middle[0], middle[1]) > .04 * diagonal || spread(offsets, middle) > .01 * diagonal ? null : middle;
    }

    static double gap(double[] a, double[] b) { return Math.hypot(a[0] - b[0], a[1] - b[1]); }

    private static double[] blend(double[] a, double[] b, double ratio) {
        return new double[]{a[0] * (1 - ratio) + b[0] * ratio, a[1] * (1 - ratio) + b[1] * ratio};
    }

    private static double spread(List<double[]> values, double[] middle) {
        double most = 0;
        for (double[] value : values) most = Math.max(most, gap(value, middle));
        return most;
    }

    static double[] median(List<double[]> values) {
        double[] x = values.stream().mapToDouble(v -> v[0]).toArray(), y = values.stream().mapToDouble(v -> v[1]).toArray();
        return new double[]{median(x), median(y)};
    }

    static double median(double[] values) {
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        int n = sorted.length;
        return n % 2 == 1 ? sorted[n / 2] : (sorted[n / 2 - 1] + sorted[n / 2]) / 2;
    }

    /** Splits increasing frame numbers where they jump by more than {@code most}. */
    static List<int[]> runs(Collection<Integer> frames, int most) {
        var result = new ArrayList<int[]>();
        var current = new ArrayList<Integer>();
        for (int i : frames) {
            if (!current.isEmpty() && i - current.get(current.size() - 1) > most) {
                result.add(current.stream().mapToInt(Integer::intValue).toArray());
                current.clear();
            }
            current.add(i);
        }
        if (!current.isEmpty()) result.add(current.stream().mapToInt(Integer::intValue).toArray());
        return result;
    }

    // ---- The club end of the shaft box, followed where no tip was accepted. ----

    private void followShaftBoxes(Spot[] path, List<Found> found) {
        var followed = new TreeSet<Integer>();
        for (int step = 1; step >= -1; step -= 2) {
            for (int n = 0; n < path.length; n++) {
                int start = step == 1 ? n : path.length - 1 - n, index = start + step;
                if (path[start].source != Source.HEAD && path[start].source != Source.SHAFT) continue;
                if (index < 0 || index >= path.length || path[index].source != Source.MISSING) continue;
                double error = Double.POSITIVE_INFINITY;
                int which = -1;
                Box box = null;
                for (Box candidate : found.get(start).shafts) for (int k = 0; k < 4; k++) {
                    double value = path[start].point.distance(candidate.corner(k));
                    if (value < error || value == error && (k < which || k == which && compare(candidate, box) < 0)) {
                        error = value; which = k; box = candidate;
                    }
                }
                if (box == null || error > .02 * diagonal) continue;
                int last = start;
                while (index >= 0 && index < path.length && path[index].source == Source.MISSING && Math.abs(index - last) <= 2) {
                    Box nearest = null;
                    double moved = Double.POSITIVE_INFINITY;
                    for (Box other : found.get(index).shafts) {
                        if (other.length() < .6 * box.length() || other.length() > 1.3 * box.length()) continue;
                        double value = box.corner(which).distance(other.corner(which));
                        if (value < moved || value == moved && compare(other, nearest) < 0) { moved = value; nearest = other; }
                    }
                    if (nearest != null) {
                        if (moved > .06 * diagonal) break;
                        box = nearest;
                        last = index;
                        Pt p = box.corner(which);
                        if (Math.min(Math.min(p.x, p.y), Math.min(width - p.x, height - p.y)) >= .002 * diagonal) {
                            path[index] = new Spot(p, Source.SHAFT, true);
                            followed.add(index);
                        }
                    }
                    index += step;
                }
            }
        }
        moveFollowedToHead(path, found, followed);
    }

    private static int compare(Box a, Box b) {
        int c = Integer.compare(a.x1, b.x1);
        if (c == 0) c = Integer.compare(a.y1, b.y1);
        if (c == 0) c = Integer.compare(a.x2, b.x2);
        return c != 0 ? c : Integer.compare(a.y2, b.y2);
    }

    private void moveFollowedToHead(Spot[] path, List<Found> found, TreeSet<Integer> followed) {
        double[][] known = new double[path.length][];
        for (int i = 0; i < path.length; i++) {
            Pt tip = found.get(i).tip;
            if (path[i].source == Source.HEAD && tip != null && !atBorder(tip, width, height, diagonal)) {
                known[i] = new double[]{path[i].point.x - tip.x, path[i].point.y - tip.y};
            }
        }
        int reach = round(.55 * fps);
        for (int[] run : runs(followed, 2)) {
            int first = run[0], last = run[run.length - 1];
            double[] before = side(known, first - 1, Math.max(0, first - reach), -1);
            double[] after = side(known, last + 1, Math.min(path.length - 1, last + reach), 1);
            if (before == null || after == null) continue;
            double[] a = {before[1], before[2]}, b = {after[1], after[2]};
            if (gap(a, b) > .025 * diagonal) continue;
            for (int i : run) shift(path, i, blend(a, b, (i - before[0]) / (after[0] - before[0])));
        }
    }

    /** Mean frame and median offset of the three nearest frames that show head and tip. */
    private double[] side(double[][] known, int from, int to, int step) {
        var values = new ArrayList<double[]>();
        double frames = 0;
        for (int i = from; step > 0 ? i <= to : i >= to; i += step) {
            if (i < 0 || i >= known.length || known[i] == null) continue;
            values.add(known[i]);
            frames += i;
            if (values.size() == 3) break;
        }
        if (values.size() < 2) return null;
        double[] middle = median(values);
        if (Math.hypot(middle[0], middle[1]) > .04 * diagonal || spread(values, middle) > .01 * diagonal) return null;
        return new double[]{frames / values.size(), middle[0], middle[1]};
    }

    // ---- Shaft tips and boxes that are not the club. ----

    private static int tipCorner(Found d, Box box) {
        if (d.tip != null) for (int k = 0; k < 4; k++) if (box.corner(k).equals(d.tip)) return k;
        return -1;
    }

    private static Box tipBox(Found d) {
        for (Box box : d.shafts) if (tipCorner(d, box) >= 0) return box;
        return null;
    }

    /** One end of the shaft is used while its box stays in place. */
    static List<Found> fixSwappedTips(List<Found> found, double diagonal) {
        var result = new ArrayList<>(found);
        int start = -1;
        var track = new ArrayList<Box>();
        for (int i = 0; i < found.size(); i++) {
            Found d = found.get(i);
            if (!track.isEmpty()) {
                Box box = track.get(track.size() - 1), nearest = null;
                double best = Double.POSITIVE_INFINITY;
                for (Box other : d.shafts) {
                    double a = box.first().distance(other.first()), b = box.last().distance(other.last());
                    if (a > .03 * diagonal || b > .03 * diagonal) continue;
                    if (a + b < best || a + b == best && compare(other, nearest) < 0) { best = a + b; nearest = other; }
                }
                if (nearest != null) { track.add(nearest); continue; }
                settle(found, result, start, track, diagonal);
                track.clear();
            }
            Box box = tipBox(d);
            if (box != null) { track.add(box); start = i; }
        }
        if (!track.isEmpty()) settle(found, result, start, track, diagonal);

        for (int i = 0; i < found.size(); i++) {
            Found d = result.get(i);
            Box box = tipBox(found.get(i));
            if (box == null || d.head != null || !java.util.Objects.equals(d.tip, found.get(i).tip)) continue;
            Pt opposite = box.corner(3 - tipCorner(found.get(i), box));
            boolean any = false, all = true;
            for (int j = i - 1; j <= i + 1; j += 2) {
                if (j < 0 || j >= found.size() || found.get(j).confidence < STRONG_HEAD) continue;
                Pt head = found.get(j).head;
                any = true;
                all &= head.distance(opposite) <= .06 * diagonal && head.distance(d.tip) >= .12 * diagonal;
            }
            if (any && all) result.set(i, d.withTip(opposite));
        }
        return result;
    }

    private static void settle(List<Found> found, List<Found> result, int start, List<Box> track, double diagonal) {
        var tips = new java.util.TreeMap<Integer, Integer>();
        int[] votes = new int[4], ends = new int[4];
        int voted = 0;
        for (int k = 0; k < track.size(); k++) {
            Found d = found.get(start + k);
            Box own = tipBox(d);
            if (own != null) {
                int corner = tipCorner(d, own);
                tips.put(k, corner);
                ends[corner]++;
            }
        }
        if (tips.size() < 3) return;
        for (int k = 0; k < track.size(); k++) {
            Found d = found.get(start + k);
            if (!d.strong()) continue;
            int which = 0;
            for (int c = 1; c < 4; c++) {
                if (d.head.distance(track.get(k).corner(c)) < d.head.distance(track.get(k).corner(which))) which = c;
            }
            if (d.head.distance(track.get(k).corner(which)) <= .04 * diagonal) { votes[which]++; voted++; }
        }
        if (voted >= 2) {
            for (int end = 0; end < 4; end++) {
                if (votes[end] < .8 * voted) continue;
                useEnd(found, result, start, track, tips, end);
                return;
            }
        }
        int end = tips.firstEntry().getValue();
        if (tips.lastEntry().getValue() != end || ends[3 - end] == 0 || 3 * ends[end] < tips.size()) return;
        useEnd(found, result, start, track, tips, end);
    }

    private static void useEnd(List<Found> found, List<Found> result, int start, List<Box> track,
                               Map<Integer, Integer> tips, int end) {
        tips.forEach((k, which) -> {
            if (which == 3 - end) result.set(start + k, found.get(start + k).withTip(track.get(k).corner(end)));
        });
    }

    /** A shaft box suddenly much longer than next to it, where the head was seen. */
    static List<Found> dropMerged(List<Found> found, double diagonal) {
        var result = new ArrayList<>(found);
        for (int i = 0; i < found.size(); i++) {
            Found d = found.get(i);
            Box box = tipBox(d);
            if (box == null) continue;
            for (int j = i - 1; j <= i + 1; j += 2) {
                if (j < 0 || j >= found.size()) continue;
                Found beside = found.get(j);
                Box other = tipBox(beside);
                if (other == null || !beside.strong()) continue;
                if (beside.head.distance(beside.tip) <= .04 * diagonal && box.length() > 1.4 * other.length()
                        && d.tip.distance(beside.tip) > .05 * diagonal
                        && (d.head == null || d.head.distance(d.tip) > .04 * diagonal)) {
                    result.set(i, d.withShafts(null, d.shafts.stream().filter(b -> !b.equals(box)).toList()));
                }
            }
        }
        return result;
    }

    /** Of several heads in one frame, the one where the shaft says it is. */
    static List<Found> keepHeadAtShaft(List<Found> found, double fps, double diagonal) {
        var result = new ArrayList<>(found);
        int seen = -found.size();
        double dx = 0, dy = 0, near = .03 * diagonal;
        boolean known = false;
        for (int i = 0; i < found.size(); i++) {
            Found d = found.get(i);
            Pt head = d.head;
            if (d.tip == null || head == null) continue;
            if (known && i - seen <= Math.max(3, round(fps * .2)) && d.heads.size() > 1) {
                double ex = d.tip.x + dx, ey = d.tip.y + dy;
                Hit best = null;
                double gap = Double.POSITIVE_INFINITY;
                for (Hit hit : d.heads) {
                    double value = Math.hypot(hit.point.x - ex, hit.point.y - ey);
                    if (value < gap) { gap = value; best = hit; }
                }
                if (gap <= near && Math.hypot(head.x - ex, head.y - ey) > gap + .005 * diagonal
                        && best.point.distance(head) > .01 * diagonal) {
                    result.set(i, d.withHead(best.point, Math.max(best.score, STRONG_HEAD)));
                    head = best.point;
                }
            }
            if (head.distance(d.tip) <= near) {
                dx = head.x - d.tip.x;
                dy = head.y - d.tip.y;
                known = true;
                seen = i;
            }
        }
        return result;
    }

    /** Boxes that rest for some frames while the head passes by: the belt of the player. */
    static List<Found> dropResting(List<Found> found, double fps, double diagonal) {
        var result = new ArrayList<>(found);
        int longest = Math.max(4, round(.3 * fps)), left = -1;
        for (int right = 0; right < found.size(); right++) {
            if (!found.get(right).strong()) continue;
            int from = left;
            left = right;
            if (from < 0 || right - from < 4 || right - from > longest) continue;
            double speed = found.get(from).head.distance(found.get(right).head) / (right - from);
            if (speed * fps / 30 < .012 * diagonal) continue;
            var boxes = new ArrayList<>(found.get(from + 1).shafts);
            boxes.addAll(found.get(from + 2).shafts);
            for (Box box : boxes) {
                var resting = new java.util.TreeMap<Integer, List<Box>>();
                for (int i = from + 1; i < right; i++) {
                    var same = found.get(i).shafts.stream().filter(b -> alike(box, b, .012 * diagonal)).toList();
                    if (!same.isEmpty()) resting.put(i, same);
                }
                if (resting.size() < 3 || resting.lastKey() - resting.firstKey() < .024 * diagonal / speed) continue;
                resting.forEach((i, same) -> {
                    Found d = result.get(i);
                    boolean onBox = false;
                    for (Box b : same) for (int k = 0; d.tip != null && k < 4; k++) onBox |= d.tip.distance(b.corner(k)) <= 1;
                    result.set(i, d.withShafts(onBox ? null : d.tip, d.shafts.stream().filter(b -> !same.contains(b)).toList()));
                });
            }
        }
        return result;
    }

    private static boolean alike(Box a, Box b, double limit) {
        return a.first().distance(b.first()) <= limit && a.last().distance(b.last()) <= limit;
    }

    private static boolean headNear(Pt point, Box box, double limit) {
        for (int k = 0; k < 4; k++) if (point.distance(box.corner(k)) <= limit) return true;
        return false;
    }

    /**
     * A head that no club can reach from where it was just seen, whatever its score: in 2562.mp4 the
     * phone gave .55 to something at the lower left (147), half the picture away from the club one
     * frame before. The fastest heads measured move .19 of the diagonal per frame at 30 fps.
     */
    static List<Found> dropJumps(List<Found> found, double fps, double diagonal) {
        double fastest = .3 * diagonal * Math.min(1, 30 / fps);
        var result = new ArrayList<>(found);
        for (int step = 1; step >= -1; step -= 2) {
            // The last two heads that belong together; a single one could itself be the wrong one.
            int last = -1, earlier = -1;
            for (int n = 0; n < found.size(); n++) {
                int i = step > 0 ? n : found.size() - 1 - n;
                Found d = result.get(i);
                if (!d.strong()) continue;
                boolean established = last >= 0 && earlier >= 0 && Math.abs(i - last) <= 2 && Math.abs(last - earlier) <= 2
                        && result.get(last).head.distance(result.get(earlier).head) <= .5 * fastest * Math.abs(last - earlier);
                if (established && d.head.distance(result.get(last).head) > fastest * Math.abs(i - last)) {
                    Pt wrong = d.head;
                    var kept = d.heads.stream().filter(hit -> hit.point.distance(wrong) > .008 * diagonal).toList();
                    result.set(i, new Found(null, 0, d.tip, kept, d.shafts));
                    continue;
                }
                earlier = last;
                last = i;
            }
        }
        return result;
    }

    /**
     * Weak heads at a place where one is seen again and again while the head is clearly somewhere
     * else: a mark on the mat. The INT8 model gave it .29 once, just enough to be used, and the
     * line went down to it as if to the ball (MIYU_AID: 119). The Web version, with the larger
     * model, stays at .25 there and has no such rule.
     *
     * <p>Also one that the club would have to jump to: seen three times at the same place, once next
     * to a clear head more than a tenth of the picture per frame away (Video_2025-04-14: 147-149 on
     * the phone, at the lower left while the club comes down at the top).
     */
    static List<Found> dropMarks(List<Found> found, double fps, double diagonal) {
        double near = .06 * diagonal, same = .008 * diagonal;
        var marks = new ArrayList<Pt>();
        var seen = new ArrayList<TreeSet<Integer>>();
        for (int i = 0; i < found.size(); i++) {
            Found d = found.get(i);
            if (d.head == null || d.confidence < .5) continue;
            next:
            for (Hit hit : d.heads) {
                if (hit.point.distance(d.head) < near) continue;
                for (int k = 0; k < marks.size(); k++) {
                    if (marks.get(k).distance(hit.point) <= same) { seen.get(k).add(i); continue next; }
                }
                marks.add(hit.point);
                seen.add(new TreeSet<>(List.of(i)));
            }
        }
        for (int k = marks.size() - 1; k >= 0; k--) if (seen.get(k).size() < 4) marks.remove(k);
        int reach = Math.max(2, round(.2 * fps));
        double jump = .1 * diagonal * Math.min(1, 30 / fps);
        for (int i = 0; i < found.size(); i++) for (Hit hit : found.get(i).heads) {
            if (hit.score >= .5 || marks.stream().anyMatch(mark -> mark.distance(hit.point) <= same)) continue;
            boolean jumps = false;
            for (int j = Math.max(0, i - reach); j <= Math.min(found.size() - 1, i + reach) && !jumps; j++) {
                Found d = found.get(j);
                jumps = j != i && d.head != null && d.confidence >= .5 && d.head.distance(hit.point) > jump * Math.abs(i - j);
            }
            if (jumps && found.stream().filter(d -> d.heads.stream().anyMatch(
                    other -> other.point.distance(hit.point) <= same)).count() >= 3) marks.add(hit.point);
        }
        for (int k = marks.size() - 1; k >= 0; k--) {
            Pt mark = marks.get(k);
            // A place that also has a clear head at some time is on the way of the club.
            if (found.stream().anyMatch(d -> d.heads.stream().anyMatch(
                    hit -> hit.score >= .5 && hit.point.distance(mark) <= same))) marks.remove(k);
        }
        if (marks.isEmpty()) return found;
        var result = new ArrayList<Found>(found.size());
        for (Found d : found) {
            var kept = d.heads.stream().filter(hit -> marks.stream().noneMatch(mark -> mark.distance(hit.point) <= same)).toList();
            if (kept.size() == d.heads.size()) { result.add(d); continue; }
            boolean own = d.head != null && marks.stream().anyMatch(mark -> mark.distance(d.head) <= same);
            Hit first = kept.isEmpty() ? null : kept.get(0);
            result.add(!own ? new Found(d.head, d.confidence, d.tip, kept, d.shafts)
                    : new Found(first == null ? null : first.point, first == null ? 0 : first.score, d.tip, kept, d.shafts));
        }
        return result;
    }

    /**
     * A head where frames just before or after saw the same thing while they saw the head better elsewhere:
     * a white ring behind the player, .50 sure at 35 and weakly there at 32-33 too (2601.mp4).
     */
    private List<Found> dropScenery(List<Found> found) {
        var result = new ArrayList<>(found);
        int reach = Math.max(4, round(.3 * fps));
        for (int i = 0; i < found.size(); i++) {
            Found d = found.get(i);
            if (d.head == null) continue;
            var scenery = new ArrayList<Hit>();
            for (Hit hit : d.heads) {
                int seen = 0;
                for (int j = Math.max(0, i - reach); j <= Math.min(found.size() - 1, i + reach); j++) {
                    Found other = found.get(j);
                    if (j == i || other.head == null || other.confidence < .6 || other.confidence <= hit.score
                            || other.head.distance(hit.point) < .06 * diagonal) continue;
                    if (other.heads.stream().anyMatch(h -> h.point.distance(hit.point) <= .012 * diagonal)) seen++;
                }
                if (seen >= 2 && d.shafts.stream().noneMatch(box -> headNear(hit.point, box, .03 * diagonal))) scenery.add(hit);
            }
            if (scenery.stream().noneMatch(hit -> hit.point.equals(d.head))) continue;
            var heads = d.heads.stream().filter(hit -> !scenery.contains(hit)).toList();
            result.set(i, heads.isEmpty() ? new Found(null, 0, d.tip, heads, d.shafts)
                    : new Found(heads.get(0).point, heads.get(0).score, d.tip, heads, d.shafts));
        }
        return result;
    }

    /** Boxes that stay where they are while the head is somewhere else: pipes and net wires. */
    static List<Found> dropBackground(List<Found> found, double diagonal) {
        double near = .06 * diagonal, same = .015 * diagonal;
        var places = new ArrayList<Box>();
        var counts = new ArrayList<Integer>();
        for (Found d : found) {
            if (d.head == null || d.confidence < .5) continue;
            next:
            for (Box box : d.shafts) {
                if (headNear(d.head, box, near)) continue;
                for (int k = 0; k < places.size(); k++) {
                    if (alike(places.get(k), box, same)) { counts.set(k, counts.get(k) + 1); continue next; }
                }
                places.add(box);
                counts.add(1);
            }
        }
        var background = new ArrayList<Box>();
        for (int k = 0; k < places.size(); k++) {
            // The Web version asks for 10 frames. In the time-saving mode the frames between two
            // detections have no boxes, which left 9 of the 29 it has for the pipe of Video_2025-04-14.
            if (counts.get(k) >= 5 || counts.get(k) >= 2 && withoutHead(found, places.get(k), near, 1.5 * same) >= 7) {
                background.add(places.get(k));
            }
        }
        if (background.isEmpty()) return found;
        var result = new ArrayList<Found>(found.size());
        for (Found d : found) {
            var kept = d.shafts.stream().filter(box -> background.stream().noneMatch(
                    other -> alike(other, box, 1.5 * same) || covered(other, box, same))).toList();
            Pt tip = d.tip;
            if (tip != null && kept.size() < d.shafts.size()) {
                Pt own = tip;
                if (kept.stream().noneMatch(box -> headNear(own, box, 0))) tip = null;
            }
            result.add(d.withShafts(tip, kept));
        }
        return result;
    }

    private static int withoutHead(List<Found> found, Box place, double near, double limit) {
        int count = 0;
        for (Found d : found) {
            boolean any = false;
            for (Box box : d.shafts) {
                any |= alike(place, box, limit)
                        && d.heads.stream().noneMatch(h -> h.score >= STRONG_HEAD && headNear(h.point, box, near));
            }
            if (any) count++;
        }
        return count;
    }

    /** The same pipe, partly hidden behind the hands: one end stays, the other is on it. */
    private static boolean covered(Box pipe, Box box, double same) {
        double dx = pipe.x2 - pipe.x1, dy = pipe.y2 - pipe.y1, length = Math.hypot(dx, dy);
        for (int k = 0; k < 2; k++) {
            Pt fixed = k == 0 ? box.last() : box.first(), moved = k == 0 ? box.first() : box.last();
            Pt end = fixed.equals(box.last()) ? pipe.last() : pipe.first();
            double along = ((moved.x - pipe.x1) * dx + (moved.y - pipe.y1) * dy) / (length * length);
            double beside = Math.hypot(pipe.x1 + along * dx - moved.x, pipe.y1 + along * dy - moved.y);
            if (fixed.distance(end) <= same && along >= 0 && along <= 1 && beside <= .4 * same
                    && box.length() >= .6 * length) return true;
        }
        return false;
    }
}
