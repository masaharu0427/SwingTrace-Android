package jp.golfswing.swingtrace;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.providers.NNAPIFlags;
import java.util.EnumSet;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

final class Detector implements AutoCloseable {
    record Hit(float x, float y, float w, float h, float score, int label) {
        Track.Point center() { return new Track.Point(x, y); }
    }
    /** {@code shafts}: boxes with a score from .30 on; a tip is always a corner of one of them. */
    record Result(List<Hit> heads, Track.Point tip, List<Hit> shafts) {
        Result(List<Hit> heads, Track.Point tip) { this(heads, tip, List.of()); }
        float confidence() { return heads.isEmpty() ? 0 : heads.get(0).score; }
    }

    private final OrtEnvironment env = OrtEnvironment.getEnvironment();
    private OrtSession session;
    private final File modelFile;
    private final String input;
    private FloatBuffer tensor;
    private int[] pixels = new int[0];
    private Paint filter;

    /** CPU threads used by one inference. Compare the timings shown after analysis before changing it. */
    static final int THREADS = 4;
    /** Try the phone's AI accelerator (NNAPI) first. Set to false to always use the CPU. */
    static final boolean TRY_ACCELERATOR = false;
    /**
     * Use ONNX Runtime's XNNPACK kernels for convolutions on the CPU. Chosen in the app
     * ("計算方式") so both settings can be timed on the same phone.
     */
    static volatile boolean useXnnpack = false;
    /**
     * Use the INT8 (QDQ) model: about a quarter of the size and roughly twice as fast on a CPU.
     * Made with Android/tools/quantize. Box positions match the float model closely; scores
     * can differ by a few hundredths; the float model stays available ("AIモデル").
     */
    static volatile boolean useInt8 = true;
    /** Which backend the last session used, shown after analysis. */
    static String backend = "CPU";
    static final Result NONE = new Result(List.of(), null);
    // Counters for one analysis. The analysis runs on a single worker thread.
    static int inferences;
    static long prepNanos, runNanos;
    private boolean accelerated;

    static void resetStats() {
        inferences = 0;
        prepNanos = 0;
        runNanos = 0;
    }

    Detector(Context context) throws Exception {
        this(installModel(context));
    }

    private static File installModel(Context context) throws Exception {
        // An APK asset may be compressed. Stream it once to an atomically created file.
        boolean int8 = useInt8;
        File model = new File(context.getFilesDir(), int8 ? "swingtrace-int8-v1.onnx" : "swingtrace-v1.onnx");
        if (!model.isFile()) {
            File partial = File.createTempFile("swingtrace-model-", ".part", context.getFilesDir());
            try {
                try (var source = context.getAssets().open(int8 ? "swingtrace-int8.onnx" : "swingtrace.onnx");
                     var target = new java.io.FileOutputStream(partial)) {
                    byte[] buffer = new byte[128 * 1024];
                    for (int n; (n = source.read(buffer)) != -1;) target.write(buffer, 0, n);
                }
                if (!partial.renameTo(model)) throw new java.io.IOException("モデルを展開できませんでした。");
            } finally {
                partial.delete();
            }
        }
        return model;
    }

    Detector(File model) throws Exception {
        modelFile = model;
        OrtSession created = null;
        backend = "CPU";
        if (TRY_ACCELERATOR) {
            try (var options = new OrtSession.SessionOptions()) {
                options.setIntraOpNumThreads(THREADS);
                options.setInterOpNumThreads(1);
                options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
                options.addNnapi(EnumSet.of(NNAPIFlags.USE_FP16));
                created = env.createSession(model.toString(), options);
                backend = "NNAPI";
                accelerated = true;
            } catch (Throwable unavailable) {
                // Not supported on this phone: fall back to the CPU below.
                created = null;
                backend = "CPU（高速回路は使えませんでした）";
            }
        }
        if (created == null && useXnnpack) {
            try (var options = new OrtSession.SessionOptions()) {
                // ONNX Runtime's XNNPACK guidance: XNNPACK owns the worker threads,
                // ORT's own pool stays at one thread without spinning.
                options.setIntraOpNumThreads(1);
                options.setInterOpNumThreads(1);
                options.addConfigEntry("session.intra_op.allow_spinning", "0");
                options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
                options.addXnnpack(java.util.Map.of("intra_op_num_threads", String.valueOf(THREADS)));
                created = env.createSession(model.toString(), options);
                backend = "XNNPACK";
                accelerated = true;
            } catch (Throwable unavailable) {
                created = null;
                backend = "CPU（XNNPACKは使えませんでした）";
            }
        }
        if (created == null) created = cpuSession(model);
        session = created;
        input = session.getInputNames().iterator().next();
    }

    private OrtSession cpuSession(File model) throws Exception {
        try (var options = new OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(THREADS);
            options.setInterOpNumThreads(1);
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
            return env.createSession(model.toString(), options);
        }
    }

    Result detect(Bitmap frame, int mode) throws Exception {
        return detect(frame, mode, false);
    }

    Result detect(Bitmap frame, int mode, boolean adaptive) throws Exception {
        return detect(frame, mode, adaptive, false);
    }

    Result retryStandard(Bitmap frame) throws Exception {
        return detect(frame, 640, true, true);
    }

    Result detectNearAddress(Bitmap frame, Track.Point address) throws Exception {
        int w = frame.getWidth(), h = frame.getHeight();
        int cw = Math.max(1, Math.round(.48f * w)), ch = Math.max(1, Math.round(.36f * h));
        int x = Math.max(0, Math.min(w - cw, Math.round(address.x() * w) - cw / 2));
        int y = Math.max(0, Math.min(h - ch, Math.round(address.y() * h) - ch / 2));
        return infer(frame, 640, new Rect(x, y, x + cw, y + ch));
    }

    private Result detect(Bitmap frame, int mode, boolean adaptive, boolean alreadyScannedQuickly) throws Exception {
        int w = frame.getWidth(), h = frame.getHeight();
        Rect full = new Rect(0, 0, w, h);
        if (adaptive && mode == 640 && !alreadyScannedQuickly) {
            Result quick = infer(frame, 480, full);
            if (reliable(quick, w, h)) return quick;
        }
        Result base = infer(frame, Math.min(640, mode), full);
        if (mode < 640) return base;
        if (adaptive && mode == 640 && reliable(base, w, h)) return base;
        var heads = new ArrayList<>(base.heads);
        var shafts = new ArrayList<>(base.shafts);
        Track.Point tip = base.tip;
        // Small heads in the upper swing arc can vanish at full-frame scale.
        boolean upper = tip != null && tip.y() < .55f
                || !heads.isEmpty() && heads.get(0).y() < .55f;
        if (base.confidence() < .50f || upper) {
            if (mode > 640 && base.confidence() < .28f) {
                Result secondary = infer(frame, mode, full);
                heads.addAll(secondary.heads);
                shafts.addAll(secondary.shafts);
                if (secondary.tip != null) tip = secondary.tip;
            }
            // Keep the whole horizontal range: works with either swing direction.
            int bottom = Math.max(1, Math.round(h * .65f));
            Result zoom = infer(frame, 640, new Rect(0, 0, w, bottom));
            for (Hit hit : zoom.heads) {
                // Avoid candidates touching the artificial crop boundary.
                if (hit.y() + hit.h() / 2 < .64f) heads.add(hit);
            }
            if (tip == null && zoom.tip != null && zoom.tip.y() < .60f) {
                tip = zoom.tip;
                shafts.addAll(zoom.shafts);
            }
        }
        if (tip != null && base.confidence() < .28f) {
            int cw = Math.max(1, Math.round(.52f * w)), ch = Math.max(1, Math.round(.52f * h));
            int x = Math.max(0, Math.min(w - cw, Math.round(tip.x() * w) - cw / 2));
            int y = Math.max(0, Math.min(h - ch, Math.round(tip.y() * h) - ch / 2));
            for (Hit hit : infer(frame, 640, new Rect(x, y, x + cw, y + ch)).heads) {
                if (hit.center().distance(tip) <= .10f) heads.add(hit);
            }
        }
        heads.sort(Comparator.comparingDouble(Hit::score).reversed());
        var unique = new ArrayList<Hit>();
        for (Hit hit : heads) {
            if (unique.stream().noneMatch(other -> iou(other, hit) > .5f || other.center().distance(hit.center()) < .012f)) unique.add(hit);
            if (unique.size() == 12) break;
        }
        return new Result(unique, tip, List.copyOf(shafts));
    }

    private static boolean reliable(Result result, int width, int height) {
        if (result.confidence() < .54f) return false;
        Track.Point tip = result.tip;
        if (tip == null) return result.confidence() >= .74f;
        Track.Point head = result.heads.get(0).center();
        return Math.hypot((head.x() - tip.x()) * width, (head.y() - tip.y()) * height)
                <= .042 * Math.hypot(width, height);
    }

    /** Heads (centers in pixels) with the picture enlarged and turned around a point: {@link SwingZoom}. */
    List<SwingPath.Hit> look(Bitmap frame, double x, double y, SwingZoom.View view) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        long started = System.nanoTime();
        int side = 640, width = frame.getWidth(), height = frame.getHeight();
        double scale = side / (view.part() * Math.min(width, height)), angle = Math.toRadians(view.angle());
        double a = scale * Math.cos(angle), b = scale * Math.sin(angle);
        var turn = new android.graphics.Matrix();
        turn.setValues(new float[]{(float) a, (float) b, (float) (side / 2.0 - a * x - b * y),
                (float) -b, (float) a, (float) (side / 2.0 + b * x - a * y), 0, 0, 1});
        if (filter == null) filter = new Paint(Paint.FILTER_BITMAP_FLAG);
        if (pixels.length < side * side) pixels = new int[side * side];
        Bitmap prepared = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(prepared);
            canvas.drawColor(Color.rgb(114, 114, 114));
            canvas.drawBitmap(frame, turn, filter);
            prepared.getPixels(pixels, 0, side, 0, 0, side, side);
        } finally {
            prepared.recycle();
        }
        long afterPrep = System.nanoTime();
        prepNanos += afterPrep - started;
        Result result = inferPixels(pixels, side, side, 1, 0, 0, 0, 0, side, side);
        runNanos += System.nanoTime() - afterPrep;
        inferences++;
        var hits = new ArrayList<SwingPath.Hit>();
        for (Hit hit : result.heads) {
            double u = (hit.x * side - side / 2.0) / (scale * scale), v = (hit.y * side - side / 2.0) / (scale * scale);
            double px = x + a * u - b * v, py = y + b * u + a * v;
            if (hit.score < SwingZoom.MIN_SCORE || px < 0 || px >= width || py < 0 || py >= height) continue;
            hits.add(new SwingPath.Hit(new SwingPath.Pt(SwingPath.round(px), SwingPath.round(py)), hit.score));
        }
        return hits;
    }

    private Result infer(Bitmap frame, int side, Rect source) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        long started = System.nanoTime();
        float scale = Math.min((float) side / source.width(), (float) side / source.height());
        int w = Math.max(1, Math.round(source.width() * scale));
        int h = Math.max(1, Math.round(source.height() * scale));
        // Match Ultralytics' stride-aligned letterbox. A portrait input has no need for a square tensor.
        int modelWidth = (w + 31) / 32 * 32, modelHeight = (h + 31) / 32 * 32;
        int px = (modelWidth - w) / 2, py = (modelHeight - h) / 2;
        if (filter == null) filter = new Paint(Paint.FILTER_BITMAP_FLAG);
        Bitmap prepared = Bitmap.createBitmap(modelWidth, modelHeight, Bitmap.Config.ARGB_8888);
        int plane = modelWidth * modelHeight;
        if (pixels.length < plane) pixels = new int[plane];
        try {
            Canvas canvas = new Canvas(prepared);
            canvas.drawColor(Color.rgb(114, 114, 114));
            canvas.drawBitmap(frame, source, new RectF(px, py, px + w, py + h), filter);
            prepared.getPixels(pixels, 0, modelWidth, 0, 0, modelWidth, modelHeight);
        } finally {
            prepared.recycle();
        }
        long afterPrep = System.nanoTime();
        prepNanos += afterPrep - started;
        try {
            return inferPixels(pixels, modelWidth, modelHeight, scale, px, py, source.left, source.top,
                    frame.getWidth(), frame.getHeight());
        } finally {
            runNanos += System.nanoTime() - afterPrep;
            inferences++;
        }
    }

    Result inferPixels(int[] rgbPixels, int modelWidth, int modelHeight, float scale, int px, int py,
                       int cropLeft, int cropTop, int frameWidth, int frameHeight) throws Exception {
        int plane = modelWidth * modelHeight;
        if (tensor == null || tensor.capacity() < plane * 3) {
            tensor = ByteBuffer.allocateDirect(plane * 3 * Float.BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer();
        }
        tensor.clear();
        for (int i = 0; i < plane; i++) {
            int rgb = rgbPixels[i];
            tensor.put(i, ((rgb >>> 16) & 0xff) / 255f);
            tensor.put(i + plane, ((rgb >>> 8) & 0xff) / 255f);
            tensor.put(i + 2 * plane, (rgb & 0xff) / 255f);
        }
        tensor.limit(plane * 3);
        try {
            return runModel(modelWidth, modelHeight, scale, px, py, cropLeft, cropTop, frameWidth, frameHeight);
        } catch (Exception failure) {
            if (!accelerated) throw failure;
            // The accelerated session failed while running: switch to the CPU once and retry this frame.
            String failed = backend;
            session.close();
            session = cpuSession(modelFile);
            accelerated = false;
            backend = "CPU（" + failed + "が途中で失敗したため切替）";
            return runModel(modelWidth, modelHeight, scale, px, py, cropLeft, cropTop, frameWidth, frameHeight);
        }
    }

    private Result runModel(int modelWidth, int modelHeight, float scale, int px, int py,
                            int cropLeft, int cropTop, int frameWidth, int frameHeight) throws Exception {
        try (var value = OnnxTensor.createTensor(env, tensor, new long[]{1, 3, modelHeight, modelWidth});
             var output = session.run(java.util.Collections.singletonMap(input, value))) {
            float[][] rows = ((float[][][]) output.get(0).getValue())[0];
            return decode(rows, scale, px, py, cropLeft, cropTop, frameWidth, frameHeight);
        }
    }

    static Result decode(float[][] rows, float scale, int px, int py, int cropLeft, int cropTop, int width, int height) {
        if (rows.length != 7) throw new IllegalStateException("SwingTraceモデルの出力形式が異なります。");
        var candidates = new ArrayList<Hit>();
        for (int i = 0; i < rows[0].length; i++) {
            int label = 0;
            for (int k = 1; k < 3; k++) if (rows[4 + k][i] > rows[4 + label][i]) label = k;
            float score = rows[4 + label][i];
            if (!(score >= .09f)) continue;
            float x = ((rows[0][i] - px) / scale + cropLeft) / width;
            float y = ((rows[1][i] - py) / scale + cropTop) / height;
            // Ignore saturated edge detections. Clamping them to the image creates long false jumps.
            if (label == 1 && (x <= .003f || x >= .997f || y <= .003f || y >= .997f)) continue;
            candidates.add(new Hit(x, y, rows[2][i] / scale / width, rows[3][i] / scale / height, score, label));
        }
        candidates.sort(Comparator.comparingDouble(Hit::score).reversed());
        var accepted = new ArrayList<Hit>();
        var heads = new ArrayList<Hit>();
        var shafts = new ArrayList<Hit>();
        var hands = new ArrayList<Hit>();
        for (Hit candidate : candidates) {
            if (accepted.size() >= 24) break;
            if (accepted.stream().anyMatch(hit -> hit.label == candidate.label && iou(hit, candidate) > .7f)) continue;
            accepted.add(candidate);
            if (candidate.label == 1 && heads.size() < 8) heads.add(candidate);
            if (candidate.label == 0 && candidate.score >= .30f) shafts.add(candidate);
            if (candidate.label == 2 && candidate.score >= .28f) hands.add(candidate);
        }
        return new Result(heads, shaftTip(shafts, hands, width, height), shafts);
    }

    private static float iou(Hit a, Hit b) {
        float overlap = Math.max(0, Math.min(a.x + a.w / 2, b.x + b.w / 2) - Math.max(a.x - a.w / 2, b.x - b.w / 2))
                * Math.max(0, Math.min(a.y + a.h / 2, b.y + b.h / 2) - Math.max(a.y - a.h / 2, b.y - b.h / 2));
        return overlap / Math.max(1e-8f, a.w * a.h + b.w * b.h - overlap);
    }

    private static Track.Point shaftTip(List<Hit> shafts, List<Hit> hands, int w, int h) {
        double diagonal = Math.hypot(w, h), bestCost = Double.POSITIVE_INFINITY;
        Track.Point best = null;
        for (Hit shaft : shafts) {
            double length = Math.hypot(shaft.w * w, shaft.h * h);
            if (length < .045 * diagonal || length > .48 * diagonal) continue;
            Track.Point[] corners = {
                new Track.Point(shaft.x - shaft.w / 2, shaft.y - shaft.h / 2),
                new Track.Point(shaft.x - shaft.w / 2, shaft.y + shaft.h / 2),
                new Track.Point(shaft.x + shaft.w / 2, shaft.y - shaft.h / 2),
                new Track.Point(shaft.x + shaft.w / 2, shaft.y + shaft.h / 2)
            };
            for (Hit hand : hands) {
                int nearest = -1, second = -1;
                double error = Double.POSITIVE_INFINITY, alternate = Double.POSITIVE_INFINITY;
                for (int k = 0; k < corners.length; k++) {
                    double value = pixelDistance(corners[k], hand.center(), w, h);
                    if (value < error) {
                        second = nearest; alternate = error;
                        nearest = k; error = value;
                    } else if (value < alternate) {
                        second = k; alternate = value;
                    }
                }
                if (error > Math.min(.055 * diagonal, Math.max(.018 * diagonal, .24 * length))) continue;
                if (alternate - error < .008 * diagonal
                        && pixelDistance(corners[nearest], corners[second], w, h) > .045 * diagonal) continue;
                double cost = error / length - .2 * (shaft.score + hand.score);
                if (Track.atEdge(corners[3 - nearest], w, h)) continue;
                if (cost < bestCost) { bestCost = cost; best = corners[3 - nearest]; }
            }
        }
        return best;
    }

    private static double pixelDistance(Track.Point a, Track.Point b, int w, int h) {
        return Math.hypot((a.x() - b.x()) * w, (a.y() - b.y()) * h);
    }

    @Override public void close() throws Exception { session.close(); }
}
