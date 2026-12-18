package jp.golfswing.swingtrace;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

/** げんき1.mp4 (behind view, 30 fps): the top must not follow a net wire to the image edge. */
class Genki1Test {
    public static void main(String[] args) throws Exception {
        int width = 720, height = 1280;
        double fps = 30;
        if (!Track.atEdge(new Track.Point(.0042f, .2359f), width, height)
                || Track.atEdge(new Track.Point(.10f, .24f), width, height)) throw new AssertionError("edge");
        // Track exported by SwingTrace Web. 208-212 came from a shaft box merged with a net
        // wire running to the left edge; such tips are no longer used, nor 213 filled from them.
        var lines = Files.readAllLines(Path.of("tests/host/data/genki1.csv"));
        var rows = new ArrayList<Track.Sample>();
        for (String line : lines.subList(2, lines.size())) {
            if (line.isBlank()) continue;
            String[] f = line.split(",", -1);
            Track.Point point = f[3].isEmpty() ? null : new Track.Point(Float.parseFloat(f[3]), Float.parseFloat(f[4]));
            Track.Kind kind = point == null ? Track.Kind.MISSING : switch (f[1]) {
                case "head" -> Track.Kind.HEAD;
                case "shaft" -> Track.Kind.SHAFT;
                default -> Track.Kind.ESTIMATE;
            };
            boolean edge = kind == Track.Kind.SHAFT && Track.atEdge(point, width, height);
            rows.add(edge ? new Track.Sample(null, Track.Kind.MISSING, true) : new Track.Sample(point, kind, f[2].equals("1")));
        }
        Track.Sample[] samples = rows.toArray(new Track.Sample[0]);
        samples[213] = new Track.Sample(null, Track.Kind.MISSING, true);
        var timing = Track.timing(samples, fps);
        int split = timing.split(), end = samples.length - 1;
        var shown = Track.completeDownswing(samples, timing, split, end, fps, width, height);
        shown = Track.follow(shown, fps, width, height);
        split = Math.max(split, Track.turnaround(shown, timing.top(), timing.impact(), fps));
        var trace = TrajectoryFit.smooth(shown, Track.segmentBreaks(shown, fps, width, height),
                split, end, timing.lowPoint(), fps, width, height);
        // The head was near (0.19, 0.26) at 205, not at the left edge.
        Track.Point head = trace[205];
        if (Math.abs(head.x() - .19f) > .04f || Math.abs(head.y() - .26f) > .03f) throw new AssertionError(head);
        // The color changes where the head turns back from farthest behind the player (219).
        if (split < 216 || split > 221) throw new AssertionError(timing + " split " + split);
        System.out.println("げんき1.mp4: top " + timing.top() + ", color change " + split + ", head at 205 " + head + ": OK");
    }
}
