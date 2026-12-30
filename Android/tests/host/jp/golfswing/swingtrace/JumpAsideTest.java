package jp.golfswing.swingtrace;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;

/**
 * 2597.mp4 (720x1280, 30.65 fps, phone data of 1.0.54): one frame each on the corner of the mat (111) and on
 * the grip end of the shaft (259) bent the takeaway down and the finish in.
 */
class JumpAsideTest {
    public static void main(String[] args) throws Exception {
        int width = 720, height = 1280;
        var detections = new ArrayList<Detector.Result>();
        var lines = Files.readAllLines(Path.of("tests/host/data/2597.csv"));
        for (String line : lines.subList(1, lines.size())) {
            String[] f = line.split(",", -1);
            detections.add(new Detector.Result(LoneTipTest.hits(f[3], false),
                    f[1].isEmpty() ? null : new Track.Point(Float.parseFloat(f[1]), Float.parseFloat(f[2])), LoneTipTest.hits(f[4], true)));
        }
        var found = SwingLine.pixels(detections, width, height);
        double fps = SwingLine.swingFps(found, 30.652, width, height);
        var path = SwingPath.estimate(found, Map.of(), fps, width, height);
        var timing = SwingCurve.timing(path, fps, height, width);
        check(timing.top() == 145 && timing.split() == 187 && timing.impact() == 215, "" + timing);
        var drawn = SwingCurve.render(SwingPath.outside(path, found, fps, width, height), fps, width, height, 286, timing.end());
        // Read from the video by eye.
        int[][] seen = {{110, 405, 960}, {111, 396, 947}, {112, 384, 930}, {113, 370, 910}, {114, 356, 888},
                {257, 344, 430}, {258, 353, 443}, {259, 361, 452}, {260, 369, 463}, {261, 374, 473}};
        for (int[] at : seen) {
            double off = drawn[at[0]].point().distance(new SwingPath.Pt(at[1], at[2]));
            check(off < 15, at[0] + " is " + off + " px off");
        }
        System.out.println("one frame on the mat or on the grip (2597.mp4): OK");
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
