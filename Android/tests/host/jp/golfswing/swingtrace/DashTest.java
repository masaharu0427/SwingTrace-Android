package jp.golfswing.swingtrace;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

/** 2582.mp4 (720x1280, 30 fps, phone data of 1.0.52): the player hides the club at 97-98 only, and no dashes were drawn. */
class DashTest {
    public static void main(String[] args) throws Exception {
        var detections = new ArrayList<Detector.Result>();
        var lines = Files.readAllLines(Path.of("tests/host/data/2582.csv"));
        for (String line : lines.subList(1, lines.size())) {
            String[] f = line.split(",", -1);
            detections.add(new Detector.Result(LoneTipTest.hits(f[3], false),
                    f[1].isEmpty() ? null : new Track.Point(Float.parseFloat(f[1]), Float.parseFloat(f[2])), LoneTipTest.hits(f[4], true)));
        }
        var drawn = SwingLine.trace(detections, SwingLine.Edits.NONE, 30.004, 720, 1280, null, new Track.Style(1, 2, 3, 4, true)).drawing().lines();
        int dashes = 0;
        for (int i : new int[]{97, 98, 99}) dashes += drawn.get(i).size();
        if (dashes < 6) throw new AssertionError("dashes " + dashes);
        // The two frames behind the hands on the way up (42-44) and everything else stay solid.
        drawn.forEach((i, pieces) -> {
            if ((i < 97 || i > 99) && pieces.size() != 1) throw new AssertionError("dashed at " + i);
        });
        if (args.length > 0) {
            var text = new StringBuilder();
            drawn.forEach((i, pieces) -> pieces.forEach(piece -> {
                text.append(i);
                for (float v : piece) text.append(' ').append(v);
                text.append('\n');
            }));
            Files.writeString(Path.of(args[0]), text);
        }
        System.out.println("dashes for a club hidden for two frames (2582.mp4): OK");
    }
}
