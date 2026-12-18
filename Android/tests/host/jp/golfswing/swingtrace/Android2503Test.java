package jp.golfswing.swingtrace;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

/**
 * 2503.mp4 (behind view, 1.0.42 export): the head leaves the top of the picture at the top
 * and in the finish, and after the top it drops far behind the player's head (129-142)
 * before turning back.
 */
class Android2503Test {
    public static void main(String[] args) throws Exception {
        int width = 720, height = 1280;
        double fps = 29.966;
        var lines = Files.readAllLines(Path.of("tests/host/data/2503.csv"));
        var rows = new ArrayList<Track.Sample>();
        for (String line : lines.subList(2, lines.size())) {
            if (line.isBlank()) continue;
            String[] f = line.split(",", -1);
            rows.add(f[3].isEmpty() ? new Track.Sample(null, Track.Kind.MISSING, true)
                    : new Track.Sample(new Track.Point(Float.parseFloat(f[3]), Float.parseFloat(f[4])),
                            Track.Kind.valueOf(f[1]), f[2].equals("1")));
        }
        Track.Sample[] samples = rows.toArray(new Track.Sample[0]);
        var timing = Track.timing(samples, fps);
        int end = samples.length - 1;
        var shown = Track.completeDownswing(samples, timing, timing.split(), end, fps, width, height);
        shown = Track.follow(shown, fps, width, height);
        int split = Math.max(timing.split(), Track.turnaround(shown, timing.top(), timing.impact(), fps));
        // 1.0.42 changed color at 117, on the way to the turnaround; it was set to 141 by hand.
        if (split < 128 || split > 143) throw new AssertionError(timing + " split " + split);
        // Filled points above the picture are no longer pressed onto the top edge.
        var trace = TrajectoryFit.smooth(shown, Track.segmentBreaks(shown, fps, width, height),
                split, end, timing.lowPoint(), fps, width, height);
        if (shown[99].point().y() >= 0 || trace[99].y() >= 0) throw new AssertionError(shown[99] + " " + trace[99]);
        // After impact the line no longer runs on below the low point: 1.0.44 reached 984 px at
        // 165, though every detection there is at or above the low point (935 px).
        float low = trace[timing.lowPoint()].y() * height;
        for (int i = timing.lowPoint() + 1; i <= timing.lowPoint() + 6; i++) {
            if (trace[i].y() * height > low + 5) throw new AssertionError(i + " below the low point: " + trace[i]);
        }
        System.out.println("2503.mp4: top " + timing.top() + ", color change " + split
                + ", frame 99 at " + trace[99] + ": OK");
    }
}
