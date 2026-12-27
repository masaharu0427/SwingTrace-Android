package jp.golfswing.swingtrace;

final class ImpactTest {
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
        for (int i = 18; i <= 21; i++) {
            samples[i] = new Track.Sample(null, Track.Kind.MISSING, true);
        }
        if (Track.timing(samples, FPS).lowPoint() >= 0) throw new AssertionError("A missing impact appeared");
        System.out.println("Impact anchor and missing frames: OK");
    }
}
