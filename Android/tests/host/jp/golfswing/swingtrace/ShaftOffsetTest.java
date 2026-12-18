package jp.golfswing.swingtrace;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Golf_FaceOn_RH (1080x1920, 29.97 fps), frames 60-94 as detected by SwingTrace Web. The head
 * blurs at 71-78 and only the shaft tip (the hosel) is found, 30-40 px inside the head; the
 * line ran along the hosel and bent back at 70 and 80 (an S in the backswing).
 */
class ShaftOffsetTest {
    public static void main(String[] args) throws Exception {
        int width = 1080, height = 1920, first = 60;
        double fps = 29.97;
        List<Detector.Result> detections = new ArrayList<>();
        var lines = Files.readAllLines(Path.of("tests/host/data/faceon_rh_detections.csv"));
        for (String line : lines.subList(1, lines.size())) {
            if (line.isBlank()) continue;
            String[] f = line.split(",", -1);
            List<Detector.Hit> heads = f[1].isEmpty() ? List.of() : List.of(new Detector.Hit(
                    Float.parseFloat(f[1]) / width, Float.parseFloat(f[2]) / height, .02f, .02f,
                    Float.parseFloat(f[3]), 1));
            Track.Point tip = f[4].isEmpty() ? null
                    : new Track.Point(Float.parseFloat(f[4]) / width, Float.parseFloat(f[5]) / height);
            detections.add(new Detector.Result(heads, tip));
        }
        var rows = Track.estimate(detections, Map.of(), Set.of(), fps, width, height);
        for (int i = 71; i <= 78; i++) {
            if (rows[i - first].kind() != Track.Kind.SHAFT) throw new AssertionError(i + " " + rows[i - first]);
        }
        // The head is about 30 px right of and 25 px above the tip here (tip at 610,1367).
        var p = rows[75 - first].point();
        double dx = p.x() * width - 610 - 31, dy = p.y() * height - 1367 + 26;
        if (Math.hypot(dx, dy) > 8) throw new AssertionError("75 at " + p);
        // 71-78 stay near the line between the heads seen at 70 and 80 (before: 34-49 px inside).
        var a = rows[70 - first].point();
        var b = rows[80 - first].point();
        double ax = a.x() * width, ay = a.y() * height, bx = b.x() * width, by = b.y() * height;
        double length = Math.hypot(bx - ax, by - ay);
        for (int i = 71; i <= 78; i++) {
            var q = rows[i - first].point();
            double off = Math.abs(((q.x() * width - ax) * (ay - by) + (q.y() * height - ay) * (bx - ax)) / length);
            if (off > 15) throw new AssertionError(i + " is " + off + " px off");
        }
        System.out.println("shaft tips moved onto the head (Golf_FaceOn_RH 71-78): OK");
    }
}
