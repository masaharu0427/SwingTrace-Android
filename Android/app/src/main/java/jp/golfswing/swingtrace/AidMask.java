package jp.golfswing.swingtrace;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Area covered by a training aid (alignment sticks, a plane board, ...), painted by the user as
 * thick strokes over the frame. Head candidates inside it are ignored, and while the head passes
 * the aid the line is bridged smoothly from the good positions on both sides.
 * Coordinates are normalized to the frame (0..1); the brush radius is a fraction of the diagonal.
 */
final class AidMask {
    /** Longest passage behind or in front of the aid that is bridged, in seconds of video. */
    static final double BRIDGE_SECONDS = .6;
    static final float[] BRUSHES = {.012f, .022f, .036f};
    static final String[] BRUSH_LABELS = {"細", "中", "太"};

    record Stroke(List<Track.Point> points, float radius) {}

    final List<Stroke> strokes = new ArrayList<>();

    boolean isEmpty() { return strokes.isEmpty(); }

    AidMask copy() {
        AidMask copy = new AidMask();
        for (Stroke stroke : strokes) copy.strokes.add(new Stroke(new ArrayList<>(stroke.points()), stroke.radius()));
        return copy;
    }

    /** Whether a frame point lies on the painted area. */
    boolean contains(Track.Point point, int width, int height) {
        if (point == null) return false;
        double diagonal = Math.hypot(width, height);
        double px = point.x() * width, py = point.y() * height;
        for (Stroke stroke : strokes) {
            double r = stroke.radius() * diagonal;
            List<Track.Point> pts = stroke.points();
            for (int i = 0; i < pts.size(); i++) {
                Track.Point a = pts.get(i), b = pts.get(Math.min(i + 1, pts.size() - 1));
                if (segmentDistance(px, py, a.x() * width, a.y() * height, b.x() * width, b.y() * height) <= r) return true;
            }
        }
        return false;
    }

    private static double segmentDistance(double px, double py, double ax, double ay, double bx, double by) {
        double dx = bx - ax, dy = by - ay, length = dx * dx + dy * dy;
        double t = length == 0 ? 0 : Math.max(0, Math.min(1, ((px - ax) * dx + (py - ay) * dy) / length));
        return Math.hypot(px - ax - t * dx, py - ay - t * dy);
    }

    /** Detections with every head candidate and shaft tip on the aid removed. */
    List<Detector.Result> apply(List<Detector.Result> detections, int width, int height) {
        if (isEmpty()) return detections;
        var out = new ArrayList<Detector.Result>(detections.size());
        for (Detector.Result result : detections) {
            var heads = new ArrayList<Detector.Hit>(result.heads().size());
            for (Detector.Hit hit : result.heads()) if (!contains(hit.center(), width, height)) heads.add(hit);
            Track.Point tip = contains(result.tip(), width, height) ? null : result.tip();
            out.add(heads.size() == result.heads().size() && tip == result.tip() ? result : new Detector.Result(heads, tip));
        }
        return out;
    }

    /**
     * Fills runs of frames without a position where the head was passing the aid: a run of at
     * most BRIDGE_SECONDS between two known positions, where the AI saw a candidate on the aid
     * or the straight way between the two positions crosses the aid.
     */
    Track.Sample[] bridge(Track.Sample[] samples, List<Detector.Result> original, double fps, int width, int height) {
        if (isEmpty()) return samples;
        Track.Sample[] out = samples.clone();
        int limit = Math.max(2, (int) Math.round(BRIDGE_SECONDS * fps));
        for (int i = 0; i < samples.length; i++) {
            if (samples[i].point() != null || samples[i].kind() == Track.Kind.EXCLUDED) continue;
            int start = i;
            while (i + 1 < samples.length && samples[i + 1].point() == null
                    && samples[i + 1].kind() != Track.Kind.EXCLUDED) i++;
            int left = start - 1, right = i + 1;
            if (left < 0 || right >= samples.length || samples[left].point() == null
                    || samples[right].point() == null || right - left - 1 > limit) continue;
            if (!behindAid(samples, original, left, right, width, height)) continue;
            Track.Point p1 = samples[left].point(), p2 = samples[right].point();
            Track.Point p0 = outer(samples, left, -1), p3 = outer(samples, right, 1);
            if (p0 == null) p0 = new Track.Point(2 * p1.x() - p2.x(), 2 * p1.y() - p2.y());
            if (p3 == null) p3 = new Track.Point(2 * p2.x() - p1.x(), 2 * p2.y() - p1.y());
            for (int f = left + 1; f < right; f++) {
                Track.Point point = centripetal(p0, p1, p2, p3, (double) (f - left) / (right - left));
                out[f] = new Track.Sample(point.clip(), Track.Kind.ESTIMATE, true);
            }
        }
        return out;
    }

    /**
     * Frames the user excluded (for example where the head was hidden behind the hands and the AI
     * jumped to the gloves) are not left as a break: a run of excluded or missing frames of at most
     * BRIDGE_SECONDS that contains an excluded frame is bridged smoothly from both sides.
     */
    static Track.Sample[] bridgeExcluded(Track.Sample[] samples, double fps) {
        Track.Sample[] out = samples.clone();
        int limit = Math.max(2, (int) Math.round(BRIDGE_SECONDS * fps));
        for (int i = 0; i < samples.length; i++) {
            if (samples[i].point() != null) continue;
            int start = i;
            boolean excluded = samples[i].kind() == Track.Kind.EXCLUDED;
            while (i + 1 < samples.length && samples[i + 1].point() == null) {
                i++;
                excluded |= samples[i].kind() == Track.Kind.EXCLUDED;
            }
            int left = start - 1, right = i + 1;
            if (!excluded || left < 0 || right >= samples.length || right - left - 1 > limit) continue;
            Track.Point p1 = samples[left].point(), p2 = samples[right].point();
            Track.Point p0 = outer(samples, left, -1), p3 = outer(samples, right, 1);
            if (p0 == null) p0 = new Track.Point(2 * p1.x() - p2.x(), 2 * p1.y() - p2.y());
            if (p3 == null) p3 = new Track.Point(2 * p2.x() - p1.x(), 2 * p2.y() - p1.y());
            for (int f = left + 1; f < right; f++) {
                out[f] = new Track.Sample(centripetal(p0, p1, p2, p3, (double) (f - left) / (right - left)).clip(),
                        Track.Kind.ESTIMATE, true);
            }
        }
        return out;
    }

    private boolean behindAid(Track.Sample[] samples, List<Detector.Result> original, int left, int right,
                              int width, int height) {
        for (int f = left + 1; f < right && f < original.size(); f++) {
            for (Detector.Hit hit : original.get(f).heads()) if (contains(hit.center(), width, height)) return true;
        }
        Track.Point a = samples[left].point(), b = samples[right].point();
        for (int k = 1; k < 10; k++) {
            float t = k / 10f;
            if (contains(new Track.Point(a.x() + (b.x() - a.x()) * t, a.y() + (b.y() - a.y()) * t), width, height)) return true;
        }
        return false;
    }

    /** A known position two or three frames further out, for the direction of the bridge. */
    private static Track.Point outer(Track.Sample[] samples, int index, int step) {
        for (int n = 2; n <= 3; n++) {
            int j = index + step * n;
            if (j < 0 || j >= samples.length) return null;
            if (samples[j].point() != null) return samples[j].point();
        }
        return null;
    }

    /** Point on the centripetal Catmull-Rom segment from p1 (u = 0) to p2 (u = 1); no loops or overshoot. */
    static Track.Point centripetal(Track.Point p0, Track.Point p1, Track.Point p2, Track.Point p3, double u) {
        double t1 = knot(p0, p1), t2 = t1 + knot(p1, p2), t3 = t2 + knot(p2, p3);
        double t = t1 + (t2 - t1) * u;
        double[] a1 = lerp(xy(p0), xy(p1), 0, t1, t), a2 = lerp(xy(p1), xy(p2), t1, t2, t), a3 = lerp(xy(p2), xy(p3), t2, t3, t);
        double[] b1 = lerp(a1, a2, 0, t2, t), b2 = lerp(a2, a3, t1, t3, t);
        double[] c = lerp(b1, b2, t1, t2, t);
        return new Track.Point((float) c[0], (float) c[1]);
    }

    private static double knot(Track.Point a, Track.Point b) {
        return Math.max(1e-4, Math.sqrt(Math.hypot(b.x() - a.x(), b.y() - a.y())));
    }

    private static double[] xy(Track.Point p) { return new double[]{p.x(), p.y()}; }

    private static double[] lerp(double[] a, double[] b, double ta, double tb, double t) {
        double w = (t - ta) / (tb - ta);
        return new double[]{a[0] + (b[0] - a[0]) * w, a[1] + (b[1] - a[1]) * w};
    }

    /** "r,x,y,x,y;r,x,y,..." — one stroke per ';'. */
    String encode() {
        var text = new StringBuilder();
        for (Stroke stroke : strokes) {
            if (text.length() > 0) text.append(';');
            text.append(String.format(Locale.US, "%.4f", stroke.radius()));
            for (Track.Point p : stroke.points()) text.append(String.format(Locale.US, ",%.4f,%.4f", p.x(), p.y()));
        }
        return text.toString();
    }

    static AidMask decode(String text) {
        AidMask mask = new AidMask();
        if (text == null || text.isBlank()) return mask;
        try {
            for (String part : text.split(";")) {
                String[] v = part.split(",");
                if (v.length < 3) continue;
                var points = new ArrayList<Track.Point>();
                for (int i = 1; i + 1 < v.length; i += 2) points.add(new Track.Point(Float.parseFloat(v[i]), Float.parseFloat(v[i + 1])));
                mask.strokes.add(new Stroke(points, Float.parseFloat(v[0])));
            }
        } catch (NumberFormatException broken) {
            mask.strokes.clear();
        }
        return mask;
    }
}
