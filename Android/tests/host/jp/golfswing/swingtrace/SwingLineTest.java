package jp.golfswing.swingtrace;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import jp.golfswing.swingtrace.SwingPath.Found;
import jp.golfswing.swingtrace.SwingPath.Pt;
import jp.golfswing.swingtrace.SwingPath.Source;
import jp.golfswing.swingtrace.SwingPath.Spot;

/** Colors, dashes and hand-made changes, recorded tracks, and heads found from movement. */
class SwingLineTest {
    private static final Track.Style STYLE = new Track.Style(1, 2, 3, 4, true);

    public static void main(String[] args) throws Exception {
        colorsAndDashes();
        recorded2503();
        recordedGenki1();
        blurredHeads();
        int8Detections();
        System.out.println("three colors, dashes, 2503.mp4, げんき1.mp4, blurred heads: OK");
    }

    private static void colorsAndDashes() throws Exception {
        // Video_2025-04-14 with everything found by the Web version.
        var text = WebParityTest.read(Path.of("tests/host/data/web/pipe_0414_x.txt.gz"));
        int count = Integer.parseInt(text.get(0).split(" ")[3]), width = 1080, height = 1920;
        String[] web = text.get(count + 2).split(" ");
        int split = Integer.parseInt(web[1]), impact = Integer.parseInt(web[6]), first = Integer.parseInt(web[7]), last = Integer.parseInt(web[8]);
        var results = new ArrayList<Detector.Result>();
        for (Found f : WebParityTest.detections(text.subList(1, count + 1))) {
            var heads = new ArrayList<Detector.Hit>();
            if (f.head() != null) heads.add(hit(f.head(), f.confidence()));
            for (var h : f.heads()) if (heads.isEmpty() || !h.point().equals(f.head())) heads.add(hit(h.point(), h.score()));
            var shafts = new ArrayList<Detector.Hit>();
            for (var b : f.shafts()) shafts.add(new Detector.Hit((b.x1() + b.x2()) / 2f / width, (b.y1() + b.y2()) / 2f / height,
                    (b.x2() - b.x1()) / (float) width, (b.y2() - b.y1()) / (float) height, .5f, 0));
            Pt tip = f.tip();
            results.add(new Detector.Result(heads, tip == null ? null : new Track.Point(tip.x() / (float) width, tip.y() / (float) height), shafts));
        }
        var drawing = SwingLine.trace(results, SwingLine.Edits.NONE, 30, width, height, null, STYLE).drawing();
        check(drawing.split() == split && drawing.impact() == impact, "as on the Web: " + drawing.split() + " " + drawing.impact());
        check(drawing.phase(split) == 0 && drawing.phase(split + 1) == 1 && drawing.phase(impact) == 1 && drawing.phase(impact + 1) == 2, "colors");
        int dashes = 0;
        for (var line : drawing.lines().entrySet()) {
            if (line.getKey() < first || line.getKey() > last + 1) check(line.getValue().size() == 1, "solid at " + line.getKey());
            else dashes += line.getValue().size();
        }
        check(first > 0 && dashes > 10, "dashes " + dashes);
        for (int i = 0; i <= drawing.impact(); i++) check(drawing.lines().getOrDefault(i, List.of(new float[0])).size() == 1, "dashes before impact");
        var solid = SwingLine.trace(results, SwingLine.Edits.NONE, 30, width, height, null, STYLE.dashed(false)).drawing();
        check(solid.lines().values().stream().allMatch(l -> l.size() == 1), "dashes switched off");
        check(solid.lastTraceFrame() > last, "draws the follow-through");

        var edits = new SwingLine.Edits(Map.of(50, new Track.Point(.5f, .5f)), Set.of(60), split - 3, impact + 4, impact + 20);
        var changed = SwingLine.trace(results, edits, 30, width, height, null, STYLE);
        check(changed.drawing().split() == split - 3 && changed.drawing().impact() == impact + 4
                && changed.drawing().lastTraceFrame() <= impact + 20, "changes by hand");
        check(changed.samples()[50].kind() == Track.Kind.MANUAL && changed.samples()[60].kind() == Track.Kind.EXCLUDED
                && !changed.drawing().lines().containsKey(60), "corrected and excluded frames");
        check(SwingLine.trace(List.of(new Detector.Result(List.of(), null)), SwingLine.Edits.NONE, 30, width, height, null, STYLE)
                .drawing().lastTraceFrame() == -1, "nothing found");
    }

    /** What the INT8 model and the time-saving mode found on the phone's frame size. */
    private static void int8Detections() throws Exception {
        // A mark on the mat at (513, 877) was taken for the ball at 116-119.
        Spot[] path = int8("miyu_aid");
        for (int i = 111; i < 121; i++) check(path[i].point() == null || path[i].point().y() < 700, "mark on the mat " + i);
        check(SwingCurve.timing(path, 30, 960, 720).impact() > 205, "impact of MIYU_AID");
        // A pipe beside the player held the line down at 56-62.
        path = int8("pipe_0414");
        for (int i = 58; i < 63; i++) check(!path[i].seen(), "pipe " + i + " " + path[i]);
        // The phone gave the weak head at the lower left a little more than this file has, enough to use it.
        var text = new ArrayList<>(WebParityTest.read(Path.of("tests/host/data/int8/pipe_0414.txt.gz")));
        for (int i = 147; i < 150; i++) {
            var raised = new ArrayList<>(text);
            String[] f = raised.get(1 + i).split(",", -1);
            String[] hit = f[5].trim().split(":");
            f[0] = hit[0]; f[1] = hit[1]; f[2] = ".2945";
            f[5] = hit[0] + ":" + hit[1] + ":.2945";
            raised.set(1 + i, String.join(",", f));
            path = SwingPath.estimate(WebParityTest.detections(raised.subList(1, raised.size())), Map.of(), 30, 720, 1280);
            check(path[i].point() == null || path[i].point().y() < 600, "lower left " + i + " " + path[i]);
        }
        // What the phone itself found there: .55 in frame 147, in the middle of the downswing.
        path = int8("pipe_0414_phone");
        for (int i = 146; i < 154; i++) check(path[i].point() == null || path[i].point().y() < 850 && path[i].point().x() > 80, "phone " + i + " " + path[i]);
        check(SwingCurve.timing(path, 30, 1280, 720).impact() >= 151, "impact on the phone");
        // The only head at impact has .45 on the phone; the club is hidden after it all the same.
        var hidden = SwingCurve.timing(int8("miyu_aid_phone"), 30, 960, 720);
        check(hidden.occluded() && hidden.end() == 215, "2565.mp4 " + hidden);
        // A weak head on the shoulder while the club rests at the top.
        path = int8("faceon_rh");
        check(path[174].source() == Source.SHAFT, "shoulder " + path[174]);
    }

    private static Spot[] int8(String name) throws Exception {
        var text = WebParityTest.read(Path.of("tests/host/data/int8/" + name + ".txt.gz"));
        String[] head = text.get(0).split(" ");
        return SwingPath.estimate(WebParityTest.detections(text.subList(1, text.size())), Map.of(), 30,
                Integer.parseInt(head[0]), Integer.parseInt(head[1]));
    }

    private static Detector.Hit hit(Pt p, double score) {
        return new Detector.Hit(p.x() / 1080f, p.y() / 1920f, .02f, .02f, (float) score, 1);
    }

    private static Spot[] track(String file) throws Exception {
        var lines = Files.readAllLines(Path.of("tests/host/data/" + file));
        var rows = new ArrayList<Spot>();
        for (String line : lines.subList(2, lines.size())) {
            if (line.isBlank()) continue;
            String[] f = line.split(",", -1);
            Pt p = f[3].isEmpty() ? null : new Pt(Math.round(Float.parseFloat(f[3]) * 720), Math.round(Float.parseFloat(f[4]) * 1280));
            Source source = p == null ? Source.MISSING : switch (f[1].toLowerCase()) {
                case "head" -> Source.HEAD;
                case "shaft" -> Source.SHAFT;
                default -> Source.INTERPOLATED;
            };
            boolean edge = source == Source.SHAFT && SwingPath.atBorder(p, 720, 1280, Math.hypot(720, 1280));
            rows.add(p == null || edge ? SwingPath.MISSING : new Spot(p, source, f[2].equals("1")));
        }
        return rows.toArray(new Spot[0]);
    }

    /**
     * 2503.mp4 (behind view): the head leaves the top of the picture at the top, and then drops
     * far behind the player's head (129-142) before turning back.
     */
    private static void recorded2503() throws Exception {
        Spot[] path = track("2503.csv");
        var timing = SwingCurve.timing(path, 29.966, 1280, 720);
        check(timing.split() >= 128 && timing.split() <= 143, "2503 " + timing);
        int end = path.length - 1;
        while (!path[end].seen()) end--;
        Spot[] line = SwingCurve.render(path, 29.966, 720, 1280, end, timing.occluded() ? timing.end() : -1);
        // Filled points above the picture are not pressed onto its top edge.
        check(line[99].point().y() < 0, "2503 frame 99 " + line[99]);
    }

    /** げんき1.mp4: 208-212 were shaft boxes merged with a net wire running to the left edge. */
    private static void recordedGenki1() throws Exception {
        Spot[] path = track("genki1.csv");
        path[213] = SwingPath.MISSING;
        var timing = SwingCurve.timing(path, 30, 1280, 720);
        check(timing.split() >= 216 && timing.split() <= 221, "genki1 " + timing);
        Spot[] line = SwingCurve.render(path, 30, 720, 1280, path.length - 1, -1);
        Pt head = line[205].point();
        check(Math.abs(head.x() - 137) < 29 && Math.abs(head.y() - 333) < 39, "genki1 frame 205 " + head);
    }

    /** A swing in which the detector loses the head halfway down; it moves there as a pale streak. */
    private static void blurredHeads() throws Exception {
        int width = 360, height = 640, frames = 70;
        Pt[] head = new Pt[frames];
        for (int i = 0; i < frames; i++) {
            // Address, up to the top at 40, down to the ball at 52, and up on the other side.
            double t = i < 10 ? 0 : i <= 40 ? (i - 10) / 30.0 : i <= 52 ? 1 - Math.pow((i - 40) / 12.0, 1.6) : -Math.min(1, (i - 52) / 10.0);
            double angle = 2.4 * t;
            head[i] = new Pt((int) Math.round(180 + 150 * Math.sin(angle)), (int) Math.round(300 + 230 * Math.cos(angle)));
        }
        var found = new ArrayList<Found>();
        for (int i = 0; i < frames; i++) {
            boolean seen = !(i > 44 && i < 50) && !(i > 55 && i < 66);
            found.add(seen ? new Found(head[i], .8, null, List.of(new SwingPath.Hit(head[i], .8)), List.of())
                    : new Found(null, 0, null, List.of(), List.of()));
        }
        SwingMotion.Frames video = (wanted, sink) -> {
            for (int i : wanted) {
                int[] pixels = new int[width * height];
                for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
                    int gray = 90 + (x * 7 + y * 13) % 11;
                    if (Math.hypot(x - head[i].x(), y - head[i].y()) < 9) gray = 200;
                    pixels[y * width + x] = 0xff000000 | gray << 16 | gray << 8 | gray;
                }
                sink.frame(i, pixels);
            }
        };
        var info = new SwingMotion.Info(width, height, 30);
        var filled = SwingMotion.fillBlurredHeads(video, info, found);
        for (int i = 45; i < 50; i++) {
            check(filled.get(i).head() != null && filled.get(i).head().distance(head[i]) < 6, "blurred head " + i + " " + filled.get(i).head());
        }
        check(found.subList(0, 44).equals(filled.subList(0, 44)), "other frames stay");

        // From impact to where the club comes out: the ball flies away from the smooth way.
        Spot[] path = SwingMotion.path(filled, info);
        var candidates = new TreeMap<Integer, List<double[]>>();
        for (int i = 53; i < 60; i++) candidates.put(i, List.of(new double[]{180 - 40 * (i - 50), 500}, new double[]{180 - 15 * (i - 52), 530 - 6 * (i - 52)}));
        path[52] = new Spot(new Pt(180, 530), Source.HEAD, false);
        path[60] = new Spot(new Pt(60, 482), Source.HEAD, false);
        var way = SwingMotion.follow(path, candidates, 52, 60, info, false);
        check(way.size() == 7 && way.get(56).equals(new Pt(120, 506)), "follow-through " + way);
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
