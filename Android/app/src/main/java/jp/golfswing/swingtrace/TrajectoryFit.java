package jp.golfswing.swingtrace;

/** Confidence-weighted trajectory fit adapted from SwingTrace Streamlit trajectory.py. */
final class TrajectoryFit {
    private static final int[] DIFFERENCE = {-1, 3, -3, 1};
    private static final int BANDWIDTH = DIFFERENCE.length - 1;

    static Track.Point[] smooth(Track.Sample[] samples, boolean[] breaks, int split, int end, int lowPoint,
                                double fps, int width, int height) {
        Track.Point[] points = new Track.Point[samples.length];
        for (int i = 0; i < samples.length; i++) points[i] = samples[i].point();
        int last = Math.min(end, samples.length - 1);
        for (int start = 0; start <= last;) {
            if (points[start] == null || samples[start].kind() == Track.Kind.DOWNSWING_ESTIMATE) {
                start++;
                continue;
            }
            int stop = start;
            // Preserve the local arc and the two detected points that it joins.
            while (stop < last && !breaks[stop + 1] && points[stop + 1] != null
                    && samples[stop + 1].kind() != Track.Kind.DOWNSWING_ESTIMATE) stop++;
            if (stop - start >= BANDWIDTH) fit(samples, points, start, stop, split, lowPoint, fps, width, height);
            // Fit the part after the low point again on its own, through the low point. In the
            // one fit, the speed of the downswing carried the line on below the low point after
            // impact (2503.mp4: about 50 px at 165-166, though every detection there is higher).
            // The part before keeps the joint fit, which follows the downswing more closely.
            if (lowPoint > start && stop - lowPoint >= BANDWIDTH) {
                fit(samples, points, lowPoint, stop, split, lowPoint, fps, width, height);
            }
            start = stop + 1;
        }
        return points;
    }

    private static void fit(Track.Sample[] samples, Track.Point[] points, int start, int stop,
                            int split, int lowPoint, double fps, int width, int height) {
        int count = stop - start + 1;
        double diagonal = Math.hypot(width, height);
        double strength = 110 * Math.pow(Math.max(.65, Math.min(6, fps / 30)), 6);
        double[][] stiffness = new double[count][BANDWIDTH + 1];
        for (int row = 0; row + BANDWIDTH < count; row++) {
            for (int i = 0; i <= BANDWIDTH; i++) {
                for (int j = 0; j <= i; j++) {
                    stiffness[row + i][i - j] += strength * DIFFERENCE[i] * DIFFERENCE[j];
                }
            }
        }

        boolean[] fixed = new boolean[count];
        double[] x = new double[count], y = new double[count], weights = new double[count];
        for (int i = 0; i < count; i++) {
            Track.Sample sample = samples[start + i];
            x[i] = sample.point().x() * width;
            y[i] = sample.point().y() * height;
            // An end that is only a shaft tip is not fixed: the tip is the hosel, beside the head,
            // and pinning it pulled the line into a dent where the head was lost (as in
            // SwingTrace Web; Golf_FaceOn_RH 720p, frame 108).
            boolean end = (i == 0 || i == count - 1) && sample.kind() != Track.Kind.SHAFT;
            fixed[i] = end || start + i == split || start + i == lowPoint
                    || sample.kind() == Track.Kind.MANUAL;
            weights[i] = switch (sample.kind()) {
                case HEAD -> sample.review() ? .55 : 1;
                case SHAFT -> .25;
                default -> .08;
            };
            if (sample.kind() == Track.Kind.HEAD) {
                double speed = Math.max(
                        headStep(samples, start + i, start + i - 1, start, stop, width, height),
                        headStep(samples, start + i, start + i + 1, start, stop, width, height));
                double normalized = speed * fps / diagonal;
                weights[i] *= 1 + 8 * Math.min(1, normalized * normalized);
            }
        }

        double[] robust = weights.clone();
        double[] fittedX = x.clone(), fittedY = y.clone();
        for (int pass = 0; pass < 2; pass++) {
            double[][] band = new double[count][BANDWIDTH + 1];
            for (int i = 0; i < count; i++) {
                fittedX[i] = fixed[i] ? x[i] : robust[i] * x[i];
                fittedY[i] = fixed[i] ? y[i] : robust[i] * y[i];
                band[i][0] = fixed[i] ? 1 : stiffness[i][0] + robust[i];
            }
            // Eliminate each fixed sample while retaining its exact contribution
            // to its neighbors' right-hand sides.
            for (int i = 0; i < count; i++) {
                for (int j = Math.max(0, i - BANDWIDTH); j < i; j++) {
                    double term = stiffness[i][i - j];
                    if (fixed[i] && !fixed[j]) {
                        fittedX[j] -= term * x[i];
                        fittedY[j] -= term * y[i];
                    } else if (!fixed[i] && fixed[j]) {
                        fittedX[i] -= term * x[j];
                        fittedY[i] -= term * y[j];
                    } else if (!fixed[i]) {
                        band[i][i - j] = term;
                    }
                }
            }
            solve(band, fittedX, fittedY);
            for (int i = 0; i < count; i++) {
                double residual = Math.hypot(fittedX[i] - x[i], fittedY[i] - y[i]);
                robust[i] = weights[i] * Math.max(.60, Math.min(1, .012 * diagonal / Math.max(residual, 1e-6)));
            }
        }
        for (int i = 0; i < count; i++) {
            if (!fixed[i]) points[start + i] = new Track.Point((float) (fittedX[i] / width),
                    (float) (fittedY[i] / height)).loose();
        }
    }

    private static double headStep(Track.Sample[] samples, int index, int neighbor, int start, int stop,
                                   int width, int height) {
        if (neighbor < start || neighbor > stop || samples[neighbor].kind() == Track.Kind.ESTIMATE) return 0;
        var a = samples[index].point();
        var b = samples[neighbor].point();
        return Math.hypot((a.x() - b.x()) * width, (a.y() - b.y()) * height);
    }

    // Symmetric banded Cholesky followed by two triangular solves, in linear
    // time and space because the third-difference stencil has fixed width.
    private static void solve(double[][] band, double[] x, double[] y) {
        for (int i = 0; i < band.length; i++) {
            int first = Math.max(0, i - BANDWIDTH);
            for (int j = first; j <= i; j++) {
                double value = band[i][i - j];
                for (int k = first; k < j; k++) value -= band[i][i - k] * band[j][j - k];
                band[i][i - j] = i == j ? Math.sqrt(value) : value / band[j][0];
            }
            for (int j = first; j < i; j++) {
                x[i] -= band[i][i - j] * x[j];
                y[i] -= band[i][i - j] * y[j];
            }
            x[i] /= band[i][0];
            y[i] /= band[i][0];
        }
        for (int i = band.length - 1; i >= 0; i--) {
            for (int j = i + 1; j < Math.min(band.length, i + BANDWIDTH + 1); j++) {
                x[i] -= band[j][j - i] * x[j];
                y[i] -= band[j][j - i] * y[j];
            }
            x[i] /= band[i][0];
            y[i] /= band[i][0];
        }
    }
}
