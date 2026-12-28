package jp.golfswing.swingtrace;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 2578.mp4 (720x1280, 30 fps, phone data of 1.0.51). The blurred head at 77-91 was not detected and the
 * line ran 100 px behind it; at 94-105 the head is out of the picture at the upper left.
 */
class BackswingTest {
    public static void main(String[] args) throws Exception {
        int width = 720, height = 1280;
        var detections = new ArrayList<Detector.Result>();
        var lines = Files.readAllLines(Path.of("tests/host/data/2578.csv"));
        for (String line : lines.subList(1, lines.size())) {
            String[] f = line.split(",", -1);
            detections.add(new Detector.Result(LoneTipTest.hits(f[3], false),
                    f[1].isEmpty() ? null : new Track.Point(Float.parseFloat(f[1]), Float.parseFloat(f[2])), LoneTipTest.hits(f[4], true)));
        }
        List<SwingPath.Found> found = SwingLine.pixels(detections, width, height);
        double fps = SwingLine.swingFps(found, 29.966, width, height);
        var info = new SwingMotion.Info(width, height, fps);
        // What moves in the video, some of it the arms and the hands.
        var candidates = new TreeMap<Integer, List<double[]>>();
        candidates.put(77, List.of(new double[]{423, 801}, new double[]{415, 794}));
        candidates.put(78, List.of(new double[]{401, 772}, new double[]{400, 771}));
        candidates.put(79, List.of(new double[]{372, 733}, new double[]{379, 746}));
        candidates.put(80, List.of(new double[]{344, 713}));
        candidates.put(81, List.of(new double[]{318, 638}, new double[]{275, 464}, new double[]{312, 675}));
        candidates.put(82, List.of(new double[]{273, 464}, new double[]{316, 615}));
        candidates.put(83, List.of(new double[]{272, 475}, new double[]{314, 606}));
        candidates.put(84, List.of(new double[]{268, 461}, new double[]{310, 601}));
        candidates.put(85, List.of(new double[]{195, 491}, new double[]{190, 420}, new double[]{190, 419}, new double[]{265, 456}, new double[]{307, 593}));
        candidates.put(86, List.of(new double[]{189, 465}, new double[]{160, 362}, new double[]{159, 361}, new double[]{359, 538}));
        candidates.put(87, List.of(new double[]{130, 303}, new double[]{357, 534}));
        candidates.put(88, List.of(new double[]{98, 250}, new double[]{350, 532}));
        candidates.put(89, List.of(new double[]{74, 197}, new double[]{73, 197}, new double[]{314, 544}));
        candidates.put(90, List.of(new double[]{59, 147}, new double[]{53, 148}, new double[]{346, 523}));
        candidates.put(91, List.of(new double[]{43, 102}, new double[]{40, 102}));
        var way = SwingMotion.follow(SwingMotion.path(found, info), candidates, 76, 92, info, true);
        check(way.size() >= 9, "blurred heads: " + way);
        for (var entry : way.entrySet()) {
            found.set(entry.getKey(), SwingMotion.withHead(found.get(entry.getKey()), entry.getValue(), SwingMotion.CONFIDENCE, true));
        }
        var path = SwingPath.estimate(found, Map.of(), fps, width, height);
        var timing = SwingCurve.timing(path, fps, height, width);
        check(timing.top() == 106 && timing.split() == 139 && timing.impact() == 162, "" + timing);
        var drawn = SwingCurve.render(SwingPath.outside(path, found, fps, width, height), fps, width, height, 234, timing.end());
        // Read from the video by eye.
        int[][] seen = {{80, 357, 689}, {81, 338, 655}, {82, 306, 596}, {83, 275, 543}, {85, 193, 444}, {86, 163, 381},
                {87, 133, 333}, {88, 106, 270}, {89, 81, 208}, {90, 60, 164}, {91, 43, 114}, {92, 29, 79}, {93, 23, 39}};
        for (int[] at : seen) {
            double off = drawn[at[0]].point().distance(new SwingPath.Pt(at[1], at[2]));
            check(off < 45, at[0] + " is " + off + " px off");
        }
        for (int i = 98; i <= 104; i++) check(drawn[i].point().y() < 0, i + " is drawn in the picture: " + drawn[i].point());
        System.out.println("blurred head on the way up and head out of the picture (2578.mp4): OK");
        hosel();
    }

    /**
     * 2488.mp4 (phone data of 1.0.52, detections before the blurred heads were filled): the head at 110 was
     * found but dropped as a single one, and the line went down to the hosel at 108-109 beside the hip.
     */
    private static void hosel() throws Exception {
        int width = 720, height = 1280;
        var detections = new ArrayList<Detector.Result>();
        var lines = Files.readAllLines(Path.of("tests/host/data/2488.csv"));
        for (String line : lines.subList(1, lines.size())) {
            String[] f = line.split(",", -1);
            detections.add(new Detector.Result(LoneTipTest.hits(f[3], false),
                    f[1].isEmpty() ? null : new Track.Point(Float.parseFloat(f[1]), Float.parseFloat(f[2])), LoneTipTest.hits(f[4], true)));
        }
        List<SwingPath.Found> found = SwingLine.pixels(detections, width, height);
        double fps = SwingLine.swingFps(found, 29.965, width, height);
        var info = new SwingMotion.Info(width, height, fps);
        var candidates = new TreeMap<Integer, List<double[]>>();
        candidates.put(108, List.of(new double[]{392, 718}, new double[]{389, 718}));
        candidates.put(110, List.of(new double[]{356, 644}));
        candidates.put(111, List.of(new double[]{275, 486}));
        candidates.put(112, List.of(new double[]{273, 473}, new double[]{366, 547}, new double[]{306, 603}));
        candidates.put(113, List.of(new double[]{241, 510}, new double[]{315, 599}));
        candidates.put(114, List.of(new double[]{360, 543}));
        candidates.put(115, List.of(new double[]{198, 364}, new double[]{198, 363}, new double[]{304, 585}));
        candidates.put(116, List.of(new double[]{187, 415}, new double[]{171, 310}, new double[]{170, 310}, new double[]{359, 535}));
        candidates.put(117, List.of(new double[]{199, 410}, new double[]{141, 259}, new double[]{140, 258}, new double[]{359, 531}));
        candidates.put(118, List.of(new double[]{121, 206}, new double[]{168, 341}, new double[]{203, 418}, new double[]{174, 359}, new double[]{117, 207}, new double[]{355, 527}));
        candidates.put(119, List.of(new double[]{101, 159}, new double[]{160, 338}, new double[]{153, 305}, new double[]{95, 162}, new double[]{356, 523}));
        candidates.put(120, List.of(new double[]{83, 115}, new double[]{83, 114}, new double[]{253, 480}));

        SwingMotion.blurred(SwingMotion.path(found, info), List.copyOf(found), candidates, 107, 121, info).forEach(found::set);
        var path = SwingPath.estimate(found, Map.of(), fps, width, height);
        var timing = SwingCurve.timing(path, fps, height, width);
        check(timing.top() == 136 && timing.split() == 173 && timing.impact() == 193, "" + timing);
        var drawn = SwingCurve.render(SwingPath.outside(path, found, fps, width, height), fps, width, height, 267, timing.end());
        int[][] seen = {{107, 420, 750}, {108, 395, 716}, {109, 370, 678}, {110, 350, 630}, {111, 332, 585}, {112, 305, 550},
                {113, 265, 470}, {114, 225, 440}, {115, 200, 390}};
        for (int[] at : seen) {
            double off = drawn[at[0]].point().distance(new SwingPath.Pt(at[1], at[2]));
            check(off < 30, at[0] + " is " + off + " px off");
        }
        System.out.println("no bend to the hosel beside the hip (2488.mp4): OK");
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
