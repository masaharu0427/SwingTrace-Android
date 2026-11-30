package jp.golfswing.swingtrace;

final class ImpactTest {
    private static final int WIDTH = 720, HEIGHT = 1280;
    private static final double FPS = 30;

    public static void main(String[] args) {
        float[] heights = {
                .85f, .85f, .85f, .85f, .85f, .80f, .72f, .58f, .40f, .29f,
                .18f, .16f, .17f, .20f, .27f, .42f, .57f, .69f, .78f, .85f,
                .81f, .70f, .56f, .39f, .29f, .31f, .38f
        };
        Track.Sample[] samples = new Track.Sample[heights.length];
        for (int i = 0; i < heights.length; i++) {
            samples[i] = new Track.Sample(new Track.Point(.7f, heights[i]), Track.Kind.HEAD, false);
        }
        Track.Timing found = Track.timing(samples, FPS);
        if (found.lowPoint() != 19 || found.end() < 19) throw new AssertionError(found);
        var breaks = Track.segmentBreaks(samples, FPS, WIDTH, HEIGHT);
        var path = TrajectoryFit.smooth(samples, breaks, found.split(), found.end(), found.lowPoint(), FPS, WIDTH, HEIGHT);
        if (!samples[19].point().equals(path[19])) throw new AssertionError("Impact point moved during fitting");

        for (int i = 18; i <= 21; i++) {
            samples[i] = new Track.Sample(null, Track.Kind.MISSING, true);
        }
        if (Track.timing(samples, FPS).lowPoint() >= 0) throw new AssertionError("A missing impact appeared");
        samples[19] = new Track.Sample(null, Track.Kind.EXCLUDED, false);
        if (Track.follow(samples, FPS, WIDTH, HEIGHT)[19].point() != null)
            throw new AssertionError("An excluded frame was filled");
        verifyCurvedGap(1);
        verifyCurvedGap(-1);
        System.out.println("Impact anchor, draw end, missing and excluded frames: OK");
    }

    private static void verifyCurvedGap(int direction) {
        Track.Sample[] rows = {
                head(.19f, .31f, direction), head(.22f, .38f, direction),
                new Track.Sample(null, Track.Kind.MISSING, true),
                head(.63f, .76f, direction), head(.80f, .88f, direction), head(.86f, .89f, direction)
        };
        var timing = new Track.Timing(0, 5, 5, rows[5].point(), 5);
        var display = Track.completeDownswing(rows, timing, 0, 5, FPS, WIDTH, HEIGHT);
        var breaks = Track.segmentBreaks(display, FPS, WIDTH, HEIGHT);
        var trace = TrajectoryFit.smooth(display, breaks, 0, 5, 5, FPS, WIDTH, HEIGHT);
        if (display[2].kind() != Track.Kind.DOWNSWING_ESTIMATE || breaks[2] || breaks[3])
            throw new AssertionError("Fast downswing gap was not connected");
        var a = trace[1];
        var p = trace[2];
        var b = trace[3];
        float turn = (b.x() - a.x()) * (p.y() - a.y()) - (b.y() - a.y()) * (p.x() - a.x());
        if (turn * direction <= .005f || !a.equals(rows[1].point()) || !b.equals(rows[3].point())
                || !trace[5].equals(rows[5].point()))
            throw new AssertionError("Curve or detected endpoints moved incorrectly");
        if (Track.completeDownswing(rows, timing, 0, 2, FPS, WIDTH, HEIGHT)[2].point() != null)
            throw new AssertionError("Filled beyond draw end");
        rows[2] = new Track.Sample(null, Track.Kind.EXCLUDED, false);
        if (Track.completeDownswing(rows, timing, 0, 5, FPS, WIDTH, HEIGHT)[2].point() != null)
            throw new AssertionError("Filled an excluded frame");
    }

    private static Track.Sample head(float x, float y, int direction) {
        return new Track.Sample(new Track.Point(direction > 0 ? x : 1 - x, y), Track.Kind.HEAD, false);
    }
}
