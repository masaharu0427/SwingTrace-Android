package jp.golfswing.swingtrace;

import android.graphics.Bitmap;
import java.util.Arrays;
import java.util.List;

/** Tracks small grayscale patches between periodic model detections. */
final class FrameTracking {
    private static final int MAX_SIDE = 480;
    private static final int PATCH = 4;
    private static final int MIN_CONTRAST = 3;
    private static final Detector.Result MISSING = new Detector.Result(List.of(), null);
    static final int TRACKED_LABEL = 3;

    static final String CACHE_KEY = "scan-v8-hybrid-light";

    // Why frame-to-frame tracking succeeds or fails. Counted per analysis on the worker thread.
    static int fillCalls, fillOk, failAnchor, failDistance, failFollow, failMismatch;
    static int matchCalls, nullEdge, nullContrast, nullCost, contrastMax;
    static long contrastTotal;

    static void resetStats() {
        fillCalls = fillOk = failAnchor = failDistance = failFollow = failMismatch = 0;
        matchCalls = nullEdge = nullContrast = nullCost = contrastMax = 0;
        contrastTotal = 0;
    }

    record Gray(int width, int height, byte[] pixels) {
        static Gray from(Bitmap frame) {
            int sourceWidth = frame.getWidth(), sourceHeight = frame.getHeight();
            double scale = Math.min(1, (double) MAX_SIDE / Math.max(sourceWidth, sourceHeight));
            int w = Math.max(1, (int) Math.round(sourceWidth * scale));
            int h = Math.max(1, (int) Math.round(sourceHeight * scale));
            Bitmap scaled = w == sourceWidth && h == sourceHeight ? frame : Bitmap.createScaledBitmap(frame, w, h, true);
            try {
                int[] pixels = new int[w * h];
                scaled.getPixels(pixels, 0, w, 0, 0, w, h);
                byte[] gray = new byte[pixels.length];
                for (int i = 0; i < pixels.length; i++) {
                    int pixel = pixels[i];
                    gray[i] = (byte) ((77 * ((pixel >> 16) & 255) + 150 * ((pixel >> 8) & 255) + 29 * (pixel & 255)) >> 8);
                }
                return new Gray(w, h, gray);
            } finally {
                if (scaled != frame) scaled.recycle();
            }
        }

        /** The same picture again, as in videos whose frame rate was raised by repeating frames. */
        boolean same(Gray other) {
            if (other.pixels.length != pixels.length) return false;
            int looked = 0, different = 0;
            for (int i = 0; i < pixels.length; i += 7) {
                int change = Math.abs((pixels[i] & 255) - (other.pixels[i] & 255));
                if (change > 20) return false;
                if (change > 3) different++;
                looked++;
            }
            return different * 200 <= looked;
        }

        int at(int x, int y) { return pixels[y * width + x] & 255; }
        boolean fits(int x, int y) { return x >= PATCH && y >= PATCH && x < width - PATCH && y < height - PATCH; }
    }

    @FunctionalInterface
    interface Detect { Detector.Result at(int index) throws Exception; }

    /** Middle frames use one quick pass instead of up to four. Set false to restore the full retry. */
    static final boolean LIGHT_MIDDLE = true;

    static Detector.Result anchor(Detector detector, Bitmap frame, boolean retry) throws Exception {
        if (retry) return LIGHT_MIDDLE ? detector.detect(frame, 480, false) : detector.detect(frame, 640, true);
        Detector.Result fast = detector.detect(frame, 480, false);
        return fast.confidence() < .36f ? detector.retryStandard(frame) : fast;
    }

    /**
     * True when a segment should use the detector on every frame instead of patch tracking:
     * an end without a usable head, or a head moving more than about 12 px per frame at 720x1280.
     * On 2272.mp4 this brought the downswing from 13.9 px to 9.2 px average distance from a
     * hand-corrected trace (every-frame detection: 8.6 px).
     */
    static boolean needsDetector(Detector.Result first, Detector.Result last, int span, int width, int height) {
        if (first.confidence() < .28f || last.confidence() < .28f) return true;
        Track.Point a = first.heads().get(0).center(), b = last.heads().get(0).center();
        double moved = Math.hypot((a.x() - b.x()) * width, (a.y() - b.y()) * height);
        return moved > .0082 * Math.hypot(width, height) * span;
    }

    static Detector.Result[] between(Gray[] frames, Detector.Result first, Detector.Result last, Detect detector) throws Exception {
        var results = new Detector.Result[frames.length];
        Arrays.fill(results, MISSING);
        results[0] = first;
        results[results.length - 1] = last;
        int middle = results.length / 2;
        if (results.length > 2 && !fill(frames, results, 0, results.length - 1)) {
            results[middle] = detector.at(middle);
            if (!fill(frames, results, 0, middle) && middle > 2
                    && first.confidence() < .28f && results[middle].confidence() < .28f) {
                // A fast downswing can pass between two missed anchors.
                // Look inside the gap before using a long interpolated curve.
                int inside = middle - 1;
                results[inside] = detector.at(inside);
                fill(frames, results, 0, inside);
            }
            fill(frames, results, middle, results.length - 1);
        }
        return results;
    }

    private static boolean fill(Gray[] frames, Detector.Result[] results, int left, int right) {
        if (right - left < 2) return true;
        fillCalls++;
        Detector.Result a = results[left], b = results[right];
        if (a.confidence() < .28f || b.confidence() < .28f) {
            failAnchor++;
            return false;
        }
        Track.Point start = a.heads().get(0).center(), end = b.heads().get(0).center();
        int span = right - left;
        Gray size = frames[left];
        if (distance(size, start, end) > Math.hypot(size.width, size.height) * .12 * span) {
            failDistance++;
            return false;
        }
        Track.Point[] forward = follow(frames, left, right, start, end);
        Track.Point[] backward = follow(frames, right, left, end, start);
        boolean complete = true, lostTrack = false;
        for (int offset = 1; offset < span; offset++) {
            Track.Point f = forward[offset], r = backward[span - offset];
            if (f == null || r == null || distance(size, f, r) > 11) {
                if (f == null || r == null) lostTrack = true;
                complete = false;
                continue;
            }
            float t = (float) offset / span;
            Track.Point point = f.times(1 - t).plus(r.times(t));
            results[left + offset] = new Detector.Result(List.of(
                    new Detector.Hit(point.x(), point.y(), .02f, .02f, .40f, TRACKED_LABEL)), null);
        }
        if (complete) fillOk++;
        else if (lostTrack) failFollow++;
        else failMismatch++;
        return complete;
    }

    private static Track.Point[] follow(Gray[] frames, int from, int to, Track.Point start, Track.Point end) {
        int span = Math.abs(to - from), direction = Integer.signum(to - from);
        var tracked = new Track.Point[span];
        tracked[0] = start;
        Track.Point velocity = end.minus(start).times(1f / span);
        for (int offset = 1; offset < span && tracked[offset - 1] != null; offset++) {
            int next = from + direction * offset;
            Track.Point expected = start.plus(velocity.times(offset));
            Track.Point predicted = tracked[offset - 1].plus(velocity).times(.6f).plus(expected.times(.4f));
            tracked[offset] = match(frames[next - direction], frames[next], tracked[offset - 1], predicted);
        }
        return tracked;
    }

    private static double distance(Gray frame, Track.Point a, Track.Point b) {
        return Math.hypot((a.x() - b.x()) * frame.width, (a.y() - b.y()) * frame.height);
    }

    private static Track.Point match(Gray before, Gray after, Track.Point point, Track.Point predicted) {
        int x = Math.round(point.x() * before.width), y = Math.round(point.y() * before.height);
        matchCalls++;
        if (!before.fits(x, y)) {
            nullEdge++;
            return null;
        }
        int px = Math.round(predicted.x() * after.width), py = Math.round(predicted.y() * after.height);
        var patch = new int[25];
        int index = 0, mean = 0;
        for (int dy = -PATCH; dy <= PATCH; dy += 2) {
            for (int dx = -PATCH; dx <= PATCH; dx += 2) {
                int value = before.at(x + dx, y + dy);
                patch[index++] = value;
                mean += value;
            }
        }
        mean /= patch.length;
        int contrast = 0;
        for (int value : patch) contrast += Math.abs(value - mean);
        // Night footage has little contrast around the head; the forward/backward check still guards results.
        if (contrast < patch.length * MIN_CONTRAST) {
            nullContrast++;
            contrastTotal += contrast / patch.length;
            contrastMax = Math.max(contrastMax, contrast / patch.length);
            return null;
        }
        double best = Double.POSITIVE_INFINITY;
        int bestX = px, bestY = py;
        for (int cy = py - 14; cy <= py + 14; cy += 2) {
            for (int cx = px - 14; cx <= px + 14; cx += 2) {
                if (!after.fits(cx, cy)) continue;
                int difference = after.at(cx, cy) - before.at(x, y);
                int error = 0, k = 0;
                for (int dy = -PATCH; dy <= PATCH; dy += 2) {
                    for (int dx = -PATCH; dx <= PATCH; dx += 2) {
                        int delta = after.at(cx + dx, cy + dy) - patch[k++];
                        error += Math.abs(delta * 2 - difference);
                    }
                }
                double cost = error / 50.0 + .12 * Math.hypot(cx - px, cy - py);
                if (cost < best) { best = cost; bestX = cx; bestY = cy; }
            }
        }
        if (best > 29) {
            nullCost++;
            return null;
        }
        return new Track.Point((float) bestX / after.width, (float) bestY / after.height);
    }
}
