package jp.golfswing.swingtrace;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Phone data of 1.0.50 (720x960, 30 fps), frames 60-286: nothing found at 111-119, only the shaft
 * tip at 120, the head again at 123. The backswing bent by 21 px toward the player.
 */
class LoneTipTest {
    public static void main(String[] args) throws Exception {
        int width = 720, height = 960, first = 60;
        var detections = new ArrayList<Detector.Result>();
        var lines = Files.readAllLines(Path.of("tests/host/data/lone_tip.csv"));
        for (String line : lines.subList(1, lines.size())) {
            String[] f = line.split(",", -1);
            detections.add(new Detector.Result(hits(f[3], false),
                    f[1].isEmpty() ? null : new Track.Point(Float.parseFloat(f[1]), Float.parseFloat(f[2])), hits(f[4], true)));
        }
        var found = SwingLine.pixels(detections, width, height);
        double fps = SwingLine.swingFps(found, 30.001, width, height);
        var path = SwingPath.estimate(found, java.util.Map.of(), fps, width, height);
        var timing = SwingCurve.timing(path, fps, height, width);
        check(timing.top() + first == 145 && timing.split() + first == 191 && timing.impact() + first == 213, "" + timing);
        var drawn = SwingCurve.render(path, fps, width, height, path.length - 1, timing.occluded() ? timing.end() : -1);
        var a = drawn[110 - first].point();
        var b = drawn[125 - first].point();
        for (int i = 111; i < 125; i++) {
            var p = drawn[i - first].point();
            double off = Math.abs((p.x() - a.x()) * (b.y() - a.y()) - (p.y() - a.y()) * (b.x() - a.x())) / a.distance(b);
            check(off < 8, i + " is " + off + " px off the line");
        }
        System.out.println("lone shaft tip after a gap in the backswing: OK");
    }

    private static List<Detector.Hit> hits(String text, boolean box) {
        var result = new ArrayList<Detector.Hit>();
        for (String hit : text.split(" ")) if (!hit.isEmpty()) {
            String[] v = hit.split(":");
            float x = Float.parseFloat(v[0]), y = Float.parseFloat(v[1]), c = Float.parseFloat(v[2]), d = Float.parseFloat(v[3]);
            result.add(box ? new Detector.Hit(x, y, c, d, .5f, 0) : new Detector.Hit(x, y, .02f, .02f, c, (int) d));
        }
        return result;
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
