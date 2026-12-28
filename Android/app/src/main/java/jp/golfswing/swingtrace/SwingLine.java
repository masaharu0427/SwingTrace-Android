package jp.golfswing.swingtrace;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import jp.golfswing.swingtrace.SwingPath.Box;
import jp.golfswing.swingtrace.SwingPath.Found;
import jp.golfswing.swingtrace.SwingPath.Hit;
import jp.golfswing.swingtrace.SwingPath.Pt;
import jp.golfswing.swingtrace.SwingPath.Spot;

/**
 * From the detections (0..1 of the picture) to the drawn line, by way of the pixel-based classes
 * shared in substance with SwingTrace Web: {@link SwingPath} and {@link SwingCurve}.
 */
final class SwingLine {
    /** Dash and gap in line widths. The round ends make a dash one width longer. */
    private static final double DASH = 2.8, GAP = 2.4;

    /** Changes made by hand; -1 where the automatic value is used. Colors change after the frame. */
    record Edits(Map<Integer, Track.Point> corrections, Set<Integer> excluded, int split, int impact, int end) {
        static final Edits NONE = new Edits(Map.of(), Set.of(), -1, -1, -1);
    }
    record Traced(Track.Sample[] samples, Track.Drawing drawing, SwingCurve.Timing timing) {}

    private SwingLine() {}

    static List<Found> pixels(List<Detector.Result> results, int width, int height) {
        var found = new ArrayList<Found>(results.size());
        for (Detector.Result result : results) {
            var heads = new ArrayList<Hit>();
            for (Detector.Hit hit : result.heads()) heads.add(new Hit(pixel(hit.x(), hit.y(), width, height), hit.score()));
            var shafts = new ArrayList<Box>();
            for (Detector.Hit hit : result.shafts()) {
                // The same sums as in the detector, so the tip stays an exact corner of its box.
                Pt a = pixel(inside(hit.x() - hit.w() / 2), inside(hit.y() - hit.h() / 2), width, height);
                Pt b = pixel(inside(hit.x() + hit.w() / 2), inside(hit.y() + hit.h() / 2), width, height);
                shafts.add(new Box(a.x(), a.y(), b.x(), b.y()));
            }
            Track.Point tip = result.tip();
            found.add(new Found(heads.isEmpty() ? null : heads.get(0).point(), result.confidence(),
                    tip == null ? null : pixel(inside(tip.x()), inside(tip.y()), width, height), heads, shafts));
        }
        return found;
    }

    private static float inside(float value) { return Math.max(0, Math.min(1, value)); }

    private static Pt pixel(float x, float y, int width, int height) {
        return new Pt(SwingPath.round(x * (double) width), SwingPath.round(y * (double) height));
    }

    static double swingFps(List<Found> found, double fps, int width, int height) {
        return SwingCurve.swingFps(rate -> SwingPath.estimate(found, Map.of(), rate, width, height), fps, height, width);
    }

    static Traced trace(List<Detector.Result> results, Edits edits, double videoFps, int width, int height,
                        Track.Shaft shaft, Track.Style style) {
        var found = pixels(results, width, height);
        double fps = swingFps(found, videoFps, width, height);
        var corrections = new HashMap<Integer, Pt>();
        edits.corrections.forEach((i, p) -> corrections.put(i, pixel(p.x(), p.y(), width, height)));
        for (int i : edits.excluded) corrections.put(i, null);
        Spot[] path = SwingPath.estimate(found, corrections, fps, width, height);
        var timing = SwingCurve.timing(path, fps, height, width);
        int end = path.length - 1;
        while (end > 0 && !path[end].seen()) end--;
        if (edits.end >= 0) end = Math.min(path.length - 1, edits.end);
        Spot[] rendered = SwingCurve.render(SwingPath.outside(path, found, fps, width, height), fps, width, height, end, timing.occluded() ? timing.end() : -1);
        int split = edits.split >= 0 ? edits.split : timing.split();
        if (split > end) split = -1;
        int impact = edits.impact >= 0 ? edits.impact : SwingCurve.lowestFrame(rendered, timing.impact(), split, fps);
        if (split < 0 || impact <= split || impact > end) impact = -1;

        var curves = SwingCurve.segments(rendered, end, width, height);
        var lines = new TreeMap<Integer, List<float[]>>();
        curves.forEach((i, line) -> lines.put(i, List.of(line)));
        // With the head found from its movement for long after impact, the club goes out of sight too
        // high to end the downswing there (miyu.mp4: 220-224), but it is hidden all the same.
        int downswingEnd = timing.occluded() ? timing.end() : timing.impact();
        var hidden = downswingEnd < 0 ? null : SwingCurve.hidden(path, downswingEnd, fps, width, height);
        // Dashes are for the follow-through: at the ball the head is only blurred (2554.mp4).
        if (hidden != null && impact >= hidden.first()) {
            hidden = impact < hidden.last() ? new SwingCurve.Range(impact + 1, hidden.last()) : null;
        }
        if (style.dashed() && hidden != null && hidden.last() < end) {
            double stroke = Track.Renderer.stroke(style, width, height);
            lines.putAll(SwingCurve.dashes(curves, hidden, DASH * stroke, GAP * stroke));
        }
        for (var pieces : lines.values()) for (float[] line : pieces) {
            for (int k = 0; k < line.length; k += 2) {
                line[k] /= width;
                line[k + 1] /= height;
            }
        }
        Track.Sample[] samples = samples(path, width, height), shown = samples(rendered, width, height);
        // The mark shows the position that was found; the line itself is a little smoother.
        for (int i = 0; i < shown.length; i++) {
            if (samples[i].point() != null || samples[i].kind() == Track.Kind.EXCLUDED) shown[i] = samples[i];
        }
        return new Traced(samples, new Track.Drawing(shown, lines, split, impact, end, shaft, style), timing);
    }

    private static Track.Sample[] samples(Spot[] path, int width, int height) {
        var samples = new Track.Sample[path.length];
        for (int i = 0; i < path.length; i++) {
            Pt p = path[i].point();
            Track.Kind kind = switch (path[i].source()) {
                case HEAD -> Track.Kind.HEAD;
                case SHAFT -> Track.Kind.SHAFT;
                case INTERPOLATED -> Track.Kind.ESTIMATE;
                case MISSING -> Track.Kind.MISSING;
                case MANUAL -> Track.Kind.MANUAL;
                case EXCLUDED -> Track.Kind.EXCLUDED;
            };
            samples[i] = new Track.Sample(p == null ? null : new Track.Point(p.x() / (float) width, p.y() / (float) height),
                    kind, path[i].suspect());
        }
        return samples;
    }
}
