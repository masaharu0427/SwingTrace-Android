package jp.golfswing.swingtrace;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

/** The head passes a training-aid bar; the AI sticks to the bar. Painting the bar fixes it. */
final class AidMaskTest {
    public static void main(String[] args) {
        int count = 40, width = 720, height = 1280;
        double fps = 30;
        Track.Point[] truth = new Track.Point[count];
        var detections = new ArrayList<Detector.Result>();
        for (int i = 0; i < count; i++) {
            double angle = Math.PI * i / (count - 1);
            truth[i] = new Track.Point((float) (.5 + .3 * Math.cos(angle)), (float) (.6 - .35 * Math.sin(angle)));
            boolean atBar = i >= 15 && i <= 22;
            // Behind the bar the AI finds the bar itself, a stationary bright object at x = 0.45.
            Track.Point seen = atBar ? new Track.Point(.45f, .30f + .01f * (i - 15)) : truth[i];
            detections.add(new Detector.Result(List.of(new Detector.Hit(seen.x(), seen.y(), .03f, .03f, .7f, 0)), null));
        }
        AidMask mask = new AidMask();
        var stroke = new ArrayList<Track.Point>();
        stroke.add(new Track.Point(.45f, .05f));
        stroke.add(new Track.Point(.45f, .95f));
        mask.strokes.add(new AidMask.Stroke(stroke, AidMask.BRUSHES[1]));
        if (!mask.contains(new Track.Point(.46f, .5f), width, height) || mask.contains(new Track.Point(.6f, .5f), width, height))
            throw new AssertionError("contains");
        AidMask decoded = AidMask.decode(mask.encode());
        if (decoded.strokes.size() != 1 || !decoded.contains(new Track.Point(.45f, .4f), width, height))
            throw new AssertionError("encode/decode");

        double before = worst(Track.estimate(detections, new HashMap<>(), new HashSet<>(), fps, width, height), truth, 15, 22);
        Track.Sample[] masked = mask.bridge(Track.estimate(mask.apply(detections, width, height), new HashMap<>(),
                new HashSet<>(), fps, width, height), detections, fps, width, height);
        double after = worst(masked, truth, 15, 22);
        for (int i = 0; i < count; i++) if (masked[i].point() == null) throw new AssertionError("gap at " + i);
        if (!(after < .02 && after < before / 3)) throw new AssertionError("before " + before + " after " + after);
        // Head hidden behind the hands: the AI jumps to the gloves; excluding those frames bridges them.
        var gloves = new ArrayList<Detector.Result>(detections.size());
        for (int i = 0; i < count; i++) {
            Track.Point seen = i >= 25 && i <= 29 ? new Track.Point(.55f, .55f) : truth[i];
            gloves.add(new Detector.Result(List.of(new Detector.Hit(seen.x(), seen.y(), .03f, .03f, .7f, 0)), null));
        }
        var hidden = new HashSet<Integer>(List.of(25, 26, 27, 28, 29));
        Track.Sample[] bridged = AidMask.bridgeExcluded(
                Track.estimate(gloves, new HashMap<>(), hidden, fps, width, height), fps);
        double hiddenError = worst(bridged, truth, 25, 29);
        if (!(hiddenError < .01)) throw new AssertionError("excluded frames not bridged: " + hiddenError);
        System.out.printf("Excluded frames bridged: OK (worst error %.4f)%n", hiddenError);
        System.out.printf("Aid mask bridges the bar: OK (worst error %.3f -> %.3f)%n", before, after);
    }

    static double worst(Track.Sample[] rows, Track.Point[] truth, int from, int to) {
        double worst = 0;
        for (int i = from; i <= to; i++) {
            if (rows[i].point() == null) return 1;
            worst = Math.max(worst, Math.hypot(rows[i].point().x() - truth[i].x(), rows[i].point().y() - truth[i].y()));
        }
        return worst;
    }
}
