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
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

final class Detector implements AutoCloseable {
    record Hit(float x, float y, float w, float h, float score, int label) {
        Track.Point center() { return new Track.Point(x, y); }
    }
    record Result(List<Hit> heads, Track.Point tip) {
        float confidence() { return heads.isEmpty() ? 0 : heads.get(0).score; }
    }

    private final OrtEnvironment env = OrtEnvironment.getEnvironment();
    private OrtSession session;
    private final File modelFile;
    private final String input;
    // Model input as a plain array; ONNX Runtime copies it into its own memory for each run.
    // (A reused direct buffer was read directly by the runtime; some analyses got impossible outputs.)
    private float[] tensor = new float[0];
    private int tensorLength;
    private int[] pixels = new int[0];
    private Paint filter;

    /** CPU threads used by one inference. Compare the timings shown after analysis before changing it. */
    static final int THREADS = 4;
    /** Try the phone's AI accelerator (NNAPI) first. Set to false to always use the CPU. */
    static final boolean TRY_ACCELERATOR = false;
    /** Which backend the last session used, shown after analysis. */
    static String backend = "CPU";
    // Counters for one analysis. The analysis runs on a single worker thread.
    static int inferences;
    static long prepNanos, runNanos;
    /** Head or shaft-tip candidates dropped because the spot looked as it did in the first frame. */
    static int backgroundRejected;

    // What the model received and returned on the first inference of an analysis (diagnostics).
    static Bitmap firstInput;
    static String firstInputColor = "-";
    static float firstShaft = -1, firstHead = -1, firstHand = -1;
    private boolean recordOutput;

    static void resetStats() {
        sessionRebuilds = selfChecks = impossibleOutputs = 0;
        selfCheck = "-";
        if (firstInput != null) firstInput.recycle();
        firstInput = null;
        firstInputColor = "-";
        firstShaft = firstHead = firstHand = -1;
        inferences = 0;
        backgroundRejected = 0;
        prepNanos = 0;
        runNanos = 0;
    }

    Detector(Context context) throws Exception {
        this(installModel(context));
    }

    private static File installModel(Context context) throws Exception {
        // An APK asset may be compressed. Stream it once to an atomically created file.
        File model = new File(context.getFilesDir(), "swingtrace-v1.onnx");
        if (!model.isFile()) {
            File partial = File.createTempFile("swingtrace-model-", ".part", context.getFilesDir());
            try {
                try (var source = context.getAssets().open("swingtrace.onnx");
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
            } catch (Throwable unavailable) {
                // Not supported on this phone: fall back to the CPU below.
                created = null;
                backend = "CPU（高速回路は使えませんでした）";
            }
        }
        if (created == null) created = cpuSession(THREADS, OrtSession.SessionOptions.OptLevel.ALL_OPT);
        session = created;
        input = session.getInputNames().iterator().next();
    }

    Result detect(Bitmap frame, int mode) throws Exception {
        return detect(frame, mode, false);
    }

    Result detect(Bitmap frame, int mode, boolean adaptive) throws Exception {
        return withoutBackground(frame, detect(frame, mode, adaptive, false));
    }

    Result retryStandard(Bitmap frame) throws Exception {
        return withoutBackground(frame, detect(frame, 640, true, true));
    }

    // Fixed objects such as power lines, guy wires and poles can look like a head or a shaft,
    // most often in the sky where the head is small at the top of the swing. They stay exactly
    // where they were in the first frame; a moving club head does not. In sample videos the
    // mean gray difference was 2 to 4 for wires and at least 11 for real heads away from address.
    static final float BACKGROUND_DIFFERENCE = 6f;
    /** User setting (on by default): useful indoors with nets and outdoors with power lines. */
    static volatile boolean backgroundEnabled = true;
    /** The head rests here at address, so it naturally matches the first frame. */
    static final float ADDRESS_RADIUS = .08f;
    private Bitmap background;
    private Track.Point address;
    private boolean backgroundChecked;

    boolean needsBackground() { return !backgroundChecked; }

    /** Remembers the clip's first frame. Without a confident head there, the check stays off. */
    void useBackground(Bitmap first) throws Exception {
        backgroundChecked = true;
        Result start = detect(first, 640, true, false);
        if (start.confidence() < .28f) return;
        address = start.heads().get(0).center();
        background = first.copy(Bitmap.Config.ARGB_8888, false);
    }

    Result withoutBackground(Bitmap frame, Result result) {
        if (background == null || frame.getWidth() != background.getWidth()
                || frame.getHeight() != background.getHeight()) return result;
        List<Hit> heads = null;
        for (int i = 0; i < result.heads().size(); i++) {
            Hit hit = result.heads().get(i);
            if (!unchanged(frame, hit.x(), hit.y())) {
                if (heads != null) heads.add(hit);
                continue;
            }
            if (heads == null) heads = new ArrayList<>(result.heads().subList(0, i));
            backgroundRejected++;
        }
        Track.Point tip = result.tip();
        if (tip != null && unchanged(frame, tip.x(), tip.y())) {
            tip = null;
            backgroundRejected++;
        }
        if (heads == null && tip == result.tip()) return result;
        return new Result(heads == null ? result.heads() : heads, tip);
    }

    private boolean unchanged(Bitmap frame, float x, float y) {
        if (Math.hypot(x - address.x(), y - address.y()) <= ADDRESS_RADIUS) return false;
        int w = frame.getWidth(), h = frame.getHeight();
        int radius = Math.max(4, Math.round(12f * Math.max(w, h) / 1280f));
        int cx = Math.round(x * w), cy = Math.round(y * h);
        int left = Math.max(0, cx - radius), top = Math.max(0, cy - radius);
        int right = Math.min(w, cx + radius + 1), bottom = Math.min(h, cy + radius + 1);
        if (right <= left || bottom <= top) return false;
        int pw = right - left, ph = bottom - top;
        int[] now = new int[pw * ph], first = new int[pw * ph];
        frame.getPixels(now, 0, pw, left, top, pw, ph);
        background.getPixels(first, 0, pw, left, top, pw, ph);
        long total = 0;
        for (int i = 0; i < now.length; i++) total += Math.abs(luma(now[i]) - luma(first[i]));
        return total / 1000f / now.length < BACKGROUND_DIFFERENCE;
    }

    /** Gray level times 1000 (BT.601 weights). */
    private static int luma(int color) {
        return 299 * Color.red(color) + 587 * Color.green(color) + 114 * Color.blue(color);
    }

    Result detectNearAddress(Bitmap frame, Track.Point address) throws Exception {
        int w = frame.getWidth(), h = frame.getHeight();
        int cw = Math.max(1, Math.round(.48f * w)), ch = Math.max(1, Math.round(.36f * h));
        int x = Math.max(0, Math.min(w - cw, Math.round(address.x() * w) - cw / 2));
        int y = Math.max(0, Math.min(h - ch, Math.round(address.y() * h) - ch / 2));
        return withoutBackground(frame, infer(frame, 640, new Rect(x, y, x + cw, y + ch)));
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
        Track.Point tip = base.tip;
        // Small heads in the upper swing arc can vanish at full-frame scale.
        boolean upper = tip != null && tip.y() < .55f
                || !heads.isEmpty() && heads.get(0).y() < .55f;
        if (base.confidence() < .50f || upper) {
            if (mode > 640 && base.confidence() < .28f) {
                Result secondary = infer(frame, mode, full);
                heads.addAll(secondary.heads);
                if (secondary.tip != null) tip = secondary.tip;
            }
            // Keep the whole horizontal range: works with either swing direction.
            int bottom = Math.max(1, Math.round(h * .65f));
            Result zoom = infer(frame, 640, new Rect(0, 0, w, bottom));
            for (Hit hit : zoom.heads) {
                // Avoid candidates touching the artificial crop boundary.
                if (hit.y() + hit.h() / 2 < .64f) heads.add(hit);
            }
            if (tip == null && zoom.tip != null && zoom.tip.y() < .60f) tip = zoom.tip;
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
        return new Result(unique, tip);
    }

    private static boolean reliable(Result result, int width, int height) {
        if (result.confidence() < .54f) return false;
        Track.Point tip = result.tip;
        if (tip == null) return result.confidence() >= .74f;
        Track.Point head = result.heads.get(0).center();
        return Math.hypot((head.x() - tip.x()) * width, (head.y() - tip.y()) * height)
                <= .042 * Math.hypot(width, height);
    }

    private OrtSession cpuSession(int threads, OrtSession.SessionOptions.OptLevel level) throws Exception {
        try (var options = new OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(threads);
            options.setInterOpNumThreads(1);
            options.setOptimizationLevel(level);
            return env.createSession(modelFile.toString(), options);
        }
    }

    // Self-check. On one phone the multi-threaded CPU session sometimes started broken and returned
    // nonsense for a whole analysis (head 0.00, shaft 0.00, hand exactly 1.00 on a normal frame).
    // A single-threaded session with basic optimizations is slow but dependable, so it checks the
    // fast session on the first inference and then every CHECK_EVERY inferences.
    static final int CHECK_EVERY = 25;
    static int sessionRebuilds, selfChecks;
    static String selfCheck = "-";
    private OrtSession reference;
    private int sinceCheck = CHECK_EVERY;

    private OrtSession referenceSession() throws Exception {
        if (reference == null) reference = cpuSession(1, OrtSession.SessionOptions.OptLevel.BASIC_OPT);
        return reference;
    }

    /** Same scores within .03 everywhere, and no NaN. Healthy sessions differ by about 1e-5. */
    private static boolean agrees(float[][] a, float[][] b) {
        if (a.length != b.length || a[0].length != b[0].length) return false;
        for (int row = 4; row < 7; row++) {
            for (int i = 0; i < a[row].length; i++) {
                float x = a[row][i], y = b[row][i];
                if (Float.isNaN(x) || Float.isNaN(y) || Math.abs(x - y) > .03f) return false;
            }
        }
        return true;
    }

    private float[][] checked(float[][] rows, int modelWidth, int modelHeight) throws Exception {
        if (++sinceCheck < CHECK_EVERY) return rows;
        sinceCheck = 0;
        selfChecks++;
        float[][] expected = runRaw(referenceSession(), modelWidth, modelHeight);
        if (agrees(rows, expected)) {
            if ("-".equals(selfCheck)) selfCheck = "正常";
            return rows;
        }
        for (int attempt = 0; attempt < 3; attempt++) {
            session.close();
            session = cpuSession(THREADS, OrtSession.SessionOptions.OptLevel.ALL_OPT);
            sessionRebuilds++;
            rows = runRaw(session, modelWidth, modelHeight);
            if (agrees(rows, expected)) {
                selfCheck = "異常を検出し作り直して正常化（" + sessionRebuilds + "回）";
                return rows;
            }
        }
        // Rebuilding did not help: run this analysis on the dependable session.
        session.close();
        session = cpuSession(THREADS, OrtSession.SessionOptions.OptLevel.BASIC_OPT);
        rows = runRaw(session, modelWidth, modelHeight);
        if (!agrees(rows, expected)) {
            session.close();
            session = cpuSession(1, OrtSession.SessionOptions.OptLevel.BASIC_OPT);
            rows = expected;
            selfCheck = "異常が続くため1スレッドの安全な設定に切替（遅くなります）";
        } else {
            selfCheck = "異常が続くため最適化を控えめな設定に切替";
        }
        sinceCheck = 0;
        return rows;
    }

    static int impossibleOutputs;

    /**
     * Scores no real frame produces: NaN, or every class pinned at 1.00, or the head and shaft
     * at 0.00 while hands sit at 1.00. Seen on the phone in analyses that then drew nonsense.
     */
    static boolean impossible(float[][] rows) {
        if (rows.length != 7) return true;
        float shaft = 0, head = 0, hand = 0;
        for (int i = 0; i < rows[0].length; i++) {
            float a = rows[4][i], b = rows[5][i], c = rows[6][i];
            if (Float.isNaN(a) || Float.isNaN(b) || Float.isNaN(c)) return true;
            shaft = Math.max(shaft, a);
            head = Math.max(head, b);
            hand = Math.max(hand, c);
        }
        boolean pinned = shaft >= .999f && head >= .999f && hand >= .999f;
        boolean handsOnly = hand >= .999f && head <= .001f && shaft <= .001f;
        return pinned || handsOnly;
    }

    /** Rebuilds both sessions and recomputes; stops the analysis if the output is still impossible. */
    private float[][] recover(int modelWidth, int modelHeight) throws Exception {
        impossibleOutputs++;
        for (int attempt = 0; attempt < 2; attempt++) {
            session.close();
            session = cpuSession(THREADS, OrtSession.SessionOptions.OptLevel.ALL_OPT);
            if (reference != null) reference.close();
            reference = null;
            sessionRebuilds++;
            float[][] rows = runRaw(session, modelWidth, modelHeight);
            if (!impossible(rows)) {
                selfCheck = "AIの出力異常を検出し作り直して正常化";
                return rows;
            }
        }
        throw new java.io.IOException("AIが正しく計算できない状態です（ありえない出力を検出）。"
                + "アプリを完全に終了してから、もう一度解析してください。");
    }

    private float[][] runRaw(OrtSession runner, int modelWidth, int modelHeight) throws Exception {
        try (var value = OnnxTensor.createTensor(env, FloatBuffer.wrap(tensor, 0, tensorLength),
                new long[]{1, 3, modelHeight, modelWidth});
             var output = runner.run(java.util.Collections.singletonMap(input, value))) {
            return ((float[][][]) output.get(0).getValue())[0];
        }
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
            if (inferences == 0 && firstInput == null) {
                firstInput = prepared.copy(Bitmap.Config.ARGB_8888, false);
                long r = 0, g = 0, b = 0;
                for (int i = 0; i < plane; i++) {
                    r += (pixels[i] >>> 16) & 255;
                    g += (pixels[i] >>> 8) & 255;
                    b += pixels[i] & 255;
                }
                firstInputColor = modelWidth + "×" + modelHeight + " 平均色 " + r / plane + "/" + g / plane + "/" + b / plane;
                recordOutput = true;
            }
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
        if (tensor.length < plane * 3) tensor = new float[plane * 3];
        tensorLength = plane * 3;
        for (int i = 0; i < plane; i++) {
            int rgb = rgbPixels[i];
            tensor[i] = ((rgb >>> 16) & 0xff) / 255f;
            tensor[i + plane] = ((rgb >>> 8) & 0xff) / 255f;
            tensor[i + 2 * plane] = (rgb & 0xff) / 255f;
        }
        try {
            return runModel(modelWidth, modelHeight, scale, px, py, cropLeft, cropTop, frameWidth, frameHeight);
        } catch (Exception failure) {
            if (!"NNAPI".equals(backend)) throw failure;
            // The accelerator failed while running: switch to the CPU once and retry this frame.
            session.close();
            try (var options = new OrtSession.SessionOptions()) {
                options.setIntraOpNumThreads(THREADS);
                options.setInterOpNumThreads(1);
                options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
                session = env.createSession(modelFile.toString(), options);
            }
            backend = "CPU（高速回路が途中で失敗したため切替）";
            return runModel(modelWidth, modelHeight, scale, px, py, cropLeft, cropTop, frameWidth, frameHeight);
        }
    }

    private Result runModel(int modelWidth, int modelHeight, float scale, int px, int py,
                            int cropLeft, int cropTop, int frameWidth, int frameHeight) throws Exception {
        {
            float[][] rows = checked(runRaw(session, modelWidth, modelHeight), modelWidth, modelHeight);
            if (impossible(rows)) rows = recover(modelWidth, modelHeight);
            if (recordOutput && rows.length == 7) {
                recordOutput = false;
                firstShaft = firstHead = firstHand = 0;
                for (int i = 0; i < rows[0].length; i++) {
                    firstShaft = Math.max(firstShaft, rows[4][i]);
                    firstHead = Math.max(firstHead, rows[5][i]);
                    firstHand = Math.max(firstHand, rows[6][i]);
                }
            }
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
        return new Result(heads, shaftTip(shafts, hands, width, height));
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
                if (cost < bestCost) { bestCost = cost; best = corners[3 - nearest]; }
            }
        }
        return best;
    }

    private static double pixelDistance(Track.Point a, Track.Point b, int w, int h) {
        return Math.hypot((a.x() - b.x()) * w, (a.y() - b.y()) * h);
    }

    @Override public void close() throws Exception {
        if (background != null) background.recycle();
        if (reference != null) reference.close();
        session.close();
    }
}
