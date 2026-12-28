package jp.golfswing.swingtrace;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

/**
 * 2587.mp4 (720x1280, 30 fps, phone data of 1.0.53): in the follow-through the head is above the picture at
 * 142-159, and the flying divot was taken for it (.88 at 145), so the line ran down to the divot and back.
 */
class DivotTest {
    public static void main(String[] args) throws Exception {
        var detections = new ArrayList<Detector.Result>();
        var lines = Files.readAllLines(Path.of("tests/host/data/2587.csv"));
        for (String line : lines.subList(1, lines.size())) {
            String[] f = line.split(",", -1);
            detections.add(new Detector.Result(LoneTipTest.hits(f[3], false),
                    f[1].isEmpty() ? null : new Track.Point(Float.parseFloat(f[1]), Float.parseFloat(f[2])), LoneTipTest.hits(f[4], true)));
        }
        var traced = SwingLine.trace(detections, SwingLine.Edits.NONE, 30.001, 720, 1280, null, new Track.Style(1, 2, 3, 4, true));
        var timing = traced.timing();
        check(timing.top() == 76 && timing.split() == 96 && timing.impact() == 121, "" + timing);
        for (int i = 141; i <= 160; i++) {
            for (float[] piece : traced.drawing().lines().get(i)) {
                for (int k = 1; k < piece.length; k += 2) check(piece[k] < .05, i + " runs down to " + piece[k]);
            }
        }
        for (int i = 145; i <= 158; i++) {
            for (float[] piece : traced.drawing().lines().get(i)) {
                for (int k = 1; k < piece.length; k += 2) check(piece[k] < 0, i + " is drawn in the picture: " + piece[k]);
            }
        }
        check(traced.drawing().lines().get(133).size() > 1, "no dashes behind the player");
        System.out.println("a flying divot is not the head (2587.mp4): OK");
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
