package jp.golfswing.swingtrace;

/** Synthetic motion curves for the swing range search. */
class SwingWindowTest {
    public static void main(String[] args) {
        int n = 15 * 30;
        double[] t = new double[n];
        float[] still = new float[n], swing = new float[n], walk = new float[n];
        java.util.Random random = new java.util.Random(7);
        for (int i = 0; i < n; i++) {
            t[i] = i / 30.0;
            still[i] = 1 + random.nextFloat();
            // Takeaway from 8.0 s, impact near 9.0 s, finish by 10.0 s.
            double d = t[i] - 9.0;
            swing[i] = still[i] + (float) (t[i] > 8.0 && t[i] < 10.0 ? 25 * Math.exp(-d * d / 0.08) + 3 : 0);
            // Phone touched at the start and end: big but excluded edges.
            if (t[i] < 0.3 || t[i] > 14.7) swing[i] += 60;
            walk[i] = still[i] + 2 * random.nextFloat();
        }
        int frames = 15 * 60;
        var found = SwingWindow.locate(t, swing, 15, 60, frames);
        check(found.automatic(), "swing found");
        check(Math.abs(found.range().first() - 4 * 60) <= 12, "start near 4 s: " + found.range());
        check(Math.abs(found.range().last() - (int) (11.5 * 60)) <= 12, "end near 11.5 s: " + found.range());
        check(!SwingWindow.locate(t, walk, 15, 60, frames).automatic(), "no clear swing keeps the whole video");
        check(!SwingWindow.locate(t, swing, 7.5, 60, 450).automatic(), "short video is analyzed whole");
        var range = SwingWindow.Range.clamp(-5, 2000, frames);
        check(range.whole(frames) && range.key(frames).isEmpty(), "whole range keeps old cache names");
        check(new SwingWindow.Range(10, 20).key(frames).equals("-range10-20"), "range cache name");
        System.out.println("swing window: OK " + found.range());
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
