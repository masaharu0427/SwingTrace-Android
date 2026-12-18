package jp.golfswing.swingtrace;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Cases from the Android trace data of 2497.mp4 and 2499.mp4 (1.0.41). */
class AndroidDataTest {
    public static void main(String[] args) {
        refocusDoesNotWin();
        offLineShaftTipIsDropped();
        System.out.println("android data (2497/2499): OK");
    }

    /**
     * 2499.mp4: about 4% of the grid changes per frame around impact (frame ~110),
     * and a refocus near the end changes 36% and 16% in two frames (238-239).
     */
    private static void refocusDoesNotWin() {
        double fps = 29.968;
        int frames = 287;
        double[] t = new double[frames];
        float[] motion = new float[frames];
        for (int i = 0; i < frames; i++) {
            t[i] = i / fps;
            motion[i] = .2f;
            if (i >= 20 && i < 200) motion[i] = 1.5f;
            if (i >= 95 && i < 125) motion[i] = 3.5f;
        }
        motion[237] = 4.6f;
        motion[238] = 35.8f;
        motion[239] = 15.8f;
        var found = SwingWindow.locate(t, motion, (frames - 1) / fps, fps, frames);
        check(found.range().first() == 0, "address kept: " + found.range());
        check(found.range().contains(113), "impact kept: " + found.range());
    }

    /** 2497.mp4 frames 70-74: frame 72 had only a shaft tip, 30 px off the line between its neighbors. */
    private static void offLineShaftTipIsDropped() {
        float[][] heads = {{.6824f, .7714f}, {.6678f, .7576f}, null, {.6353f, .7399f}, {.6141f, .7252f}};
        var detections = new ArrayList<Detector.Result>();
        for (float[] h : heads) {
            if (h == null) {
                detections.add(new Detector.Result(List.of(), new Track.Point(.6248f, .7669f)));
            } else {
                detections.add(new Detector.Result(List.of(new Detector.Hit(h[0], h[1], .02f, .02f, .6f, 1)),
                        new Track.Point(h[0], h[1])));
            }
        }
        var rows = Track.estimate(detections, Map.of(), Set.of(), 29.97, 720, 1280);
        check(rows[2].kind() == Track.Kind.ESTIMATE, "shaft tip replaced: " + rows[2]);
        var mid = new Track.Point((.6678f + .6353f) / 2, (.7576f + .7399f) / 2);
        check(Math.hypot((rows[2].point().x() - mid.x()) * 720, (rows[2].point().y() - mid.y()) * 1280) < 2,
                "interpolated between heads: " + rows[2]);

        // A tip on the line between the heads is kept.
        detections.set(2, new Detector.Result(List.of(), mid));
        rows = Track.estimate(detections, Map.of(), Set.of(), 29.97, 720, 1280);
        check(rows[2].kind() == Track.Kind.SHAFT, "aligned shaft tip kept: " + rows[2]);
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
