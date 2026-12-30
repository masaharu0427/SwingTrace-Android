package jp.golfswing.swingtrace;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;

/**
 * 2601.mp4 (720x1280, 30 fps, phone data of 1.0.54): a white ring behind the player was the head at 35, .50 sure,
 * and the backswing went there and back in an S.
 */
class SceneryTest {
    public static void main(String[] args) throws Exception {
        int width = 720, height = 1280;
        var detections = new ArrayList<Detector.Result>();
        var lines = Files.readAllLines(Path.of("tests/host/data/2601.csv"));
        for (String line : lines.subList(1, lines.size())) {
            String[] f = line.split(",", -1);
            detections.add(new Detector.Result(LoneTipTest.hits(f[3], false),
                    f[1].isEmpty() ? null : new Track.Point(Float.parseFloat(f[1]), Float.parseFloat(f[2])), LoneTipTest.hits(f[4], true)));
        }
        var found = SwingLine.pixels(detections, width, height);
        double fps = SwingLine.swingFps(found, 30.003, width, height);
        var path = SwingPath.estimate(found, Map.of(), fps, width, height);
        var timing = SwingCurve.timing(path, fps, height, width);
        check(timing.top() == 50 && timing.split() == 71 && timing.impact() == 87, "" + timing);
        var drawn = SwingCurve.render(SwingPath.outside(path, found, fps, width, height), fps, width, height, 172, timing.end());
        // Read from the video by eye.
        int[][] seen = {{33, 407, 742}, {34, 386, 708}, {35, 363, 670}, {36, 339, 627}, {37, 316, 586}, {38, 287, 545}, {39, 264, 495}};
        for (int[] at : seen) {
            double off = drawn[at[0]].point().distance(new SwingPath.Pt(at[1], at[2]));
            check(off < 30, at[0] + " is " + off + " px off");
        }
        System.out.println("a ring behind the player is not the head (2601.mp4): OK");
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
