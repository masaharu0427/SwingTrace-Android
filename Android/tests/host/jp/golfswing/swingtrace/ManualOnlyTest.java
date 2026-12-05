package jp.golfswing.swingtrace;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

/** Manual mode: no AI detections at all, only tapped points, must still draw a full line. */
final class ManualOnlyTest {
    public static void main(String[] args) {
        int count = 60, width = 720, height = 1280;
        double fps = 30;
        var detections = new ArrayList<Detector.Result>();
        for (int i = 0; i < count; i++) detections.add(new Detector.Result(List.of(), null));
        var manual = new HashMap<Integer, Track.Point>();
        // Address -> top -> impact -> finish, every 3 frames.
        float[][] taps = {{.60f,.85f},{.55f,.70f},{.45f,.45f},{.40f,.20f},{.38f,.06f},{.42f,.10f},
                          {.50f,.40f},{.58f,.75f},{.62f,.86f},{.70f,.70f},{.72f,.40f},{.65f,.15f}};
        for (int k = 0; k < taps.length; k++) manual.put(5 + 3 * k, new Track.Point(taps[k][0], taps[k][1]));
        var excluded = new HashSet<Integer>();
        Track.Sample[] samples = ManualCurve.fill(Track.estimate(detections, manual, excluded, fps, width, height),
                manual, excluded, fps);
        Track.Timing timing = Track.timing(samples, fps);
        int split = timing.split(), end = count - 1;
        Track.Sample[] shown = Track.completeDownswing(samples, timing, split, end, fps, width, height);
        shown = Track.follow(shown, fps, width, height);
        shown = ManualCurve.fill(shown, manual, excluded, fps);
        boolean[] breaks = Track.segmentBreaks(shown, fps, width, height);
        Track.Point[] curve = ManualCurve.curve(count, manual, excluded, fps);
        for (int i = 1; i < count; i++) if (curve[i - 1] != null && curve[i] != null) breaks[i] = false;
        Track.Point[] trace = TrajectoryFit.smooth(shown, breaks, split, end, timing.lowPoint(), fps, width, height);
        for (int i = 0; i < count; i++) if (curve[i] != null) trace[i] = curve[i];
        int first = 5, last = 5 + 3 * (taps.length - 1);
        for (int i = first; i <= last; i++) {
            if (trace[i] == null) throw new AssertionError("no line at frame " + i);
            if (i > first && breaks[i]) throw new AssertionError("line broken at frame " + i);
        }
        System.out.println("Manual-only drawing (split " + split + "): OK");
    }
}
