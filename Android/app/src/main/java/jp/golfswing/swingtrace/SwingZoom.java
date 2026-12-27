package jp.golfswing.swingtrace;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;
import jp.golfswing.swingtrace.SwingPath.Found;
import jp.golfswing.swingtrace.SwingPath.Hit;
import jp.golfswing.swingtrace.SwingPath.Pt;

/**
 * Looks again for the head around the top with the picture enlarged and turned, where the club
 * lies across the picture and the detector misses it: zoom.py of SwingTrace Web.
 */
final class SwingZoom {
    /** Counterclockwise angle, and the part of the shorter side of the picture that is enlarged. */
    record View(int angle, double part) {}
    interface Eye {
        /** Head candidates in pixels of the frame, from {@link #MIN_SCORE} on. */
        List<Hit> look(int frame, double x, double y, View view) throws Exception;
    }

    static final double MIN_SCORE = .12;
    private static final View[] VIEWS = {new View(-45, .35), new View(135, .35), new View(-45, .593),
            new View(135, .593), new View(45, .35), new View(-135, .35)};
    private static final double SURE = .3, MAX_SPEED = .02;
    private static final int MAX_MISSES = 2;

    private final Eye eye;
    private final double diagonal;
    /** Inferences that are still allowed: on a phone each one takes time. */
    private int budget;
    private final List<View> order = new ArrayList<>(List.of(VIEWS));
    private final TreeMap<Integer, Hit> found = new TreeMap<>();

    private SwingZoom(Eye eye, double diagonal, int budget) {
        this.eye = eye;
        this.diagonal = diagonal;
        this.budget = budget;
    }

    /** Gaps between the top and impact in which the head is slow enough to be sharp. */
    static List<int[]> gaps(SwingMotion.Info info, List<Found> detections) {
        var path = SwingMotion.path(detections, info);
        var timing = SwingCurve.timing(path, info.fps(), info.height(), info.width());
        var result = new ArrayList<int[]>();
        if (timing.top() < 0) return result;
        for (int[] gap : SwingMotion.gaps(path, timing.top(), timing.end(), info.fps())) {
            int frames = gap[1] - gap[0];
            if (frames > 4 && path[gap[0]].point().distance(path[gap[1]].point()) * info.fps() / 30
                    <= MAX_SPEED * info.diagonal() * frames) result.add(gap);
        }
        return result;
    }

    static List<Found> find(SwingMotion.Info info, List<Found> detections, List<int[]> gaps, Eye eye, int budget) throws Exception {
        var path = SwingMotion.path(detections, info);
        var result = new ArrayList<>(detections);
        for (int[] gap : gaps) {
            var search = new SwingZoom(eye, info.diagonal(), budget);
            search.follow(path[gap[0]].point(), path[gap[1]].point(), gap[0], gap[1]).forEach((i, hit) ->
                    result.set(i, SwingMotion.withHead(detections.get(i), hit.point(),
                            Math.max(SwingMotion.CONFIDENCE, hit.score()), true)));
            budget = search.budget;
        }
        return result;
    }

    private List<Hit> look(int frame, double x, double y, View view) throws Exception {
        if (budget <= 0) return List.of();
        budget--;
        return eye.look(frame, x, y, view);
    }

    private static double distance(Pt p, double x, double y) { return Math.hypot(p.x() - x, p.y() - y); }

    private void walk(int from, Pt start, int last, int step) throws Exception {
        var frames = new ArrayList<Integer>(List.of(from));
        var points = new ArrayList<Pt>(List.of(start));
        int misses = 0;
        for (int index = from + step; index != last && !found.containsKey(index) && misses < MAX_MISSES; index += step) {
            int n = points.size(), seen = frames.get(n - 1);
            Pt position = points.get(n - 1);
            double x = position.x(), y = position.y();
            if (n > 1) {
                double ratio = Math.abs(index - seen) / (double) Math.abs(seen - frames.get(n - 2));
                x += (position.x() - points.get(n - 2).x()) * ratio;
                y += (position.y() - points.get(n - 2).y()) * ratio;
            }
            double reach = (.02 + .01 * Math.abs(index - seen)) * diagonal;
            // Every view once; later only the two that are most likely.
            var views = new ArrayList<>(index == from + step && n == 1 ? order : order.subList(0, 2));
            for (View view : views) {
                Hit best = null;
                for (Hit hit : look(index, x, y, view)) {
                    if (distance(hit.point(), x, y) <= reach && (best == null || hit.score() > best.score())) best = hit;
                }
                if (best == null) continue;
                found.put(index, best);
                frames.add(index);
                points.add(best.point());
                order.remove(view);
                order.add(0, view);
                break;
            }
            misses = found.containsKey(index) ? 0 : misses + 1;
        }
    }

    private TreeMap<Integer, Pt> points(Pt start, Pt stop, int left, int right) {
        var points = new TreeMap<Integer, Pt>();
        found.forEach((i, hit) -> points.put(i, hit.point()));
        points.put(left, start);
        points.put(right, stop);
        return points;
    }

    private TreeMap<Integer, Hit> follow(Pt start, Pt stop, int left, int right) throws Exception {
        walk(left, start, right, 1);
        walk(right, stop, left, -1);
        var points = points(start, stop, left, right);
        int a = left, b = left;
        for (int i : points.keySet()) {
            Integer before = points.lowerKey(i);
            if (before != null && i - before > b - a) { a = before; b = i; }
        }
        if (b - a > 6) {
            // The head is missed right beside the gap, but it is often clear where it turns back.
            double x = (points.get(a).x() + points.get(b).x()) / 2.0, y = (points.get(a).y() + points.get(b).y()) / 2.0;
            for (int index : new int[]{(a + b) / 2, (3 * a + b) / 4, (a + 3 * b) / 4}) {
                Hit best = null;
                for (View view : List.copyOf(order.subList(0, 4))) for (Hit hit : look(index, x, y, view)) {
                    if (hit.score() >= SURE && distance(hit.point(), x, y) <= .09 * diagonal
                            && (best == null || hit.score() > best.score())) best = hit;
                }
                if (best == null) continue;
                found.put(index, best);
                walk(index, best.point(), b, 1);
                walk(index, best.point(), a, -1);
                break;
            }
        }
        return withoutOutliers(points(start, stop, left, right));
    }

    private TreeMap<Integer, Hit> withoutOutliers(TreeMap<Integer, Pt> points) {
        var kept = new TreeMap<Integer, Hit>();
        for (int i : new TreeSet<>(found.keySet())) {
            var before = points.lowerEntry(i);
            var after = points.higherEntry(i);
            double ratio = (i - before.getKey()) / (double) (after.getKey() - before.getKey());
            Pt p = before.getValue(), q = after.getValue();
            double x = p.x() * (1 - ratio) + q.x() * ratio, y = p.y() * (1 - ratio) + q.y() * ratio;
            if (distance(points.get(i), x, y) <= .012 * diagonal + .25 * p.distance(q)) kept.put(i, found.get(i));
        }
        return kept;
    }
}
