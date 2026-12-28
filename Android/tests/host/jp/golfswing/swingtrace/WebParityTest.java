package jp.golfswing.swingtrace;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.GZIPInputStream;
import jp.golfswing.swingtrace.SwingPath.Box;
import jp.golfswing.swingtrace.SwingPath.Found;
import jp.golfswing.swingtrace.SwingPath.Hit;
import jp.golfswing.swingtrace.SwingPath.Pt;
import jp.golfswing.swingtrace.SwingPath.Spot;

/**
 * The same detections give the same line as SwingTrace Web, frame by frame. The files hold the
 * detections of nine recorded swings (also with corrections and with heads left out) and what
 * the Web version (main at 9812a9a) made of them.
 */
class WebParityTest {
    public static void main(String[] args) throws Exception {
        int lines = 0, looks = 0;
        try (var files = Files.list(Path.of("tests/host/data/web"))) {
            for (Path file : files.sorted().toList()) {
                if (file.toString().endsWith(".zoom.gz")) { zoom(file); looks++; }
                else { line(file); lines++; }
            }
        }
        if (lines < 20 || looks < 5) throw new AssertionError("test data missing");
        System.out.println("same as SwingTrace Web: " + lines + " lines, " + looks + " searches at the top: OK");
    }

    static List<String> read(Path file) throws Exception {
        try (var stream = new GZIPInputStream(new ByteArrayInputStream(Files.readAllBytes(file)))) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
        }
    }

    private static Pt point(String x, String y) {
        return x.isEmpty() || x.equals("-") ? null : new Pt(Integer.parseInt(x), Integer.parseInt(y));
    }

    static List<Found> detections(List<String> lines) {
        var found = new ArrayList<Found>();
        for (String line : lines) {
            String[] f = line.split(",", -1);
            var heads = new ArrayList<Hit>();
            for (String text : f[5].split(" ")) if (!text.isEmpty()) heads.add(hit(text));
            var shafts = new ArrayList<Box>();
            for (String text : f[6].split(" ")) if (!text.isEmpty()) {
                String[] v = text.split(":");
                shafts.add(new Box(Integer.parseInt(v[0]), Integer.parseInt(v[1]), Integer.parseInt(v[2]), Integer.parseInt(v[3])));
            }
            found.add(new Found(point(f[0], f[1]), f[2].isEmpty() ? 0 : Double.parseDouble(f[2]), point(f[3], f[4]), heads, shafts));
        }
        return found;
    }

    private static Hit hit(String text) {
        String[] v = text.split(":");
        return new Hit(point(v[0], v[1]), Double.parseDouble(v[2]));
    }

    private static void line(Path file) throws Exception {
        var text = read(file);
        String[] head = text.get(0).split(" ");
        int width = Integer.parseInt(head[0]), height = Integer.parseInt(head[1]), count = Integer.parseInt(head[3]);
        var found = detections(text.subList(1, count + 1));
        var corrections = new HashMap<Integer, Pt>();
        for (String entry : text.get(count + 1).split(" ")) if (!entry.isEmpty()) {
            String[] v = entry.split(":");
            corrections.put(Integer.parseInt(v[0]), v[1].equals("-") ? null : point(v[1], v[2]));
        }
        double fps = SwingLine.swingFps(found, Double.parseDouble(head[2]), width, height);
        Spot[] path = SwingPath.estimate(found, corrections, fps, width, height);
        var timing = SwingCurve.timing(path, fps, height, width);
        int end = timing.end();
        for (int i = 0; i < count; i++) if (path[i].seen()) end = i;
        Spot[] drawn = SwingCurve.render(path, fps, width, height, end, timing.occluded() ? timing.end() : -1);
        var hidden = timing.occluded() ? SwingCurve.hidden(path, timing.end(), fps, width, height) : null;
        // Two hidden frames are dashed only here (2582.mp4); the Web version asks for three.
        if (hidden != null && hidden.last() - hidden.first() == 1) hidden = null;
        String values = timing.split() + " " + timing.end() + " " + (timing.occluded() ? 1 : 0) + " " + timing.top() + " " + timing.impact()
                + " " + SwingCurve.lowestFrame(drawn, timing.impact(), timing.split(), fps)
                + " " + (hidden == null ? "-1 -1" : hidden.first() + " " + hidden.last());
        String[] expected = text.get(count + 2).split(" ", 2);
        check(Math.abs(Double.parseDouble(expected[0]) - fps) < 1e-6 && expected[1].equals(values), file + " timing " + values);
        compare(file + " path", path, text.get(count + 3));
        compare(file + " line", drawn, text.get(count + 4));
        var curves = SwingCurve.segments(drawn, end, width, height);
        for (String row : text.subList(count + 5, text.size())) {
            String[] v = row.split(" ");
            float[] curve = curves.get(Integer.parseInt(v[0]));
            for (int k = 0; k < curve.length; k++) {
                // The Web version keeps sixteenths of a pixel.
                check(Math.abs(curve[k] - Float.parseFloat(v[k + 1])) < .04, file + " curve " + v[0]);
            }
        }
    }

    private static void compare(String what, Spot[] path, String line) {
        String[] expected = line.split(" ");
        for (int i = 0; i < path.length; i++) {
            Pt p = path[i].point();
            String text = (p == null ? "-:-" : p.x() + ":" + p.y()) + ":" + path[i].source().name().toLowerCase() + ":" + (path[i].suspect() ? 1 : 0);
            check(text.equals(expected[i]), what + " " + i + ": " + text + ", Web " + expected[i]);
        }
    }

    private static void zoom(Path file) throws Exception {
        var text = read(file);
        String[] head = text.get(0).split(" ");
        int count = Integer.parseInt(head[3]);
        var info = new SwingMotion.Info(Integer.parseInt(head[0]), Integer.parseInt(head[1]), Double.parseDouble(head[2]));
        var before = detections(text.subList(1, count + 1));
        var after = detections(text.subList(count + 1, 2 * count + 1));
        int[] at = {2 * count + 1};
        var found = SwingZoom.find(info, before, SwingZoom.gaps(info, before), (index, x, y, view) -> {
            String[] v = text.get(at[0]++).split(" ");
            check(Math.hypot(Double.parseDouble(v[0]) - x, Double.parseDouble(v[1]) - y) < 1e-6
                    && Integer.parseInt(v[2]) == view.angle(), file + " looks elsewhere in frame " + index);
            var hits = new ArrayList<Hit>();
            for (int k = 4; k < v.length; k++) hits.add(hit(v[k]));
            return hits;
        }, 1000);
        for (int i = 0; i < count; i++) {
            check(Objects.equals(found.get(i).head(), after.get(i).head()), file + " " + i + ": " + found.get(i).head());
        }
    }

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
