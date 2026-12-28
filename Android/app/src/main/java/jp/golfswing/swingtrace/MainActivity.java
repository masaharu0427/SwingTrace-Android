package jp.golfswing.swingtrace;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.ViewConfiguration;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.MediaController;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.VideoView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

public final class MainActivity extends Activity {
    private static final int PICK = 23;
    private static final String PREF_SESSION = "saved_session";
    private static final int BACKGROUND = 0xff101c21, PANEL = 0xff20363e;
    private static final int TEXT = 0xffeff7f6, MUTED = 0xffbfd2d4, ACCENT = 0xff68e5bd;
    private static final int BLUE = 0xff127eff, RED = 0xffff3024;
    static final int YELLOW = 0xffffe31a;
    private static final int[] MODES = {480, 640, 896, 640, 480};
    private static final int COMPATIBLE_MODE = 3;
    private static final int HYBRID_MODE = 4;
    private static final String[] MODE_LABELS = {"高速", "標準", "高精度（未検出を再解析）",
            "標準（互換読み込み）", "時短（AI＋コマ間追跡）"};
    private static final int[] COLORS = {BLUE, RED, 0xff23de65, YELLOW, 0xffffffff, 0xffff63c7};
    private static final String[] COLOR_LABELS = {"青", "赤", "緑", "黄", "白", "ピンク"};

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService frameWorker = Executors.newSingleThreadExecutor();
    private final AtomicInteger frameRequest = new AtomicInteger();
    private final HashMap<Integer, Track.Point> corrections = new HashMap<>();
    private final HashSet<Integer> excluded = new HashSet<>();
    private Clip clip;
    private String sessionId;
    private DetectionCache cache;
    private List<Detector.Result> detections;
    private Track.Sample[] samples;
    private Track.Drawing drawing;
    private Track.Shaft shaft;
    private final ShaftPlacement shaftPlacement = new ShaftPlacement();
    private Track.Style style = new Track.Style(BLUE, RED, YELLOW, 4, true);
    private int mode = HYBRID_MODE, frame, splitOverride = -1, impactOverride = -1, endOverride = -1;
    private SwingCurve.Timing timing;
    // Analysis range. RANGE_AUTO finds the swing from motion; the result is kept in analyzedRange.
    private static final int RANGE_AUTO = 0, RANGE_WHOLE = 1, RANGE_MANUAL = 2;
    private static final String[] RANGE_LABELS = {"自動（スイング部分のみ）", "動画全体", "時間を指定"};
    private int rangeMode = RANGE_AUTO, rangeStartMs = -1, rangeEndMs = -1;
    private SwingWindow.Range analyzedRange;
    private String rangeNote = "";
    // v2: the 1.0.28 default (XNNPACK) was slower on Pixel, so the saved choice starts over at the CPU.
    private static final String PREF_XNNPACK_V2 = "use_xnnpack_v2";
    private static final String PREF_INT8 = "use_int8";
    private boolean busy;
    private volatile boolean cancelling;
    private volatile boolean destroyed;
    private volatile Thread activeJobThread;
    // Timing details shown after analysis. They are written by the worker thread only.
    private volatile boolean secondPass;
    private long readNanos;
    private int repeatedFrames;
    // Hybrid mode: AI calls at segment ends versus AI calls that fill in a failed segment.
    private int segments, failedSegments, anchorCalls, anchorInferences, middleCalls, middleInferences, denseSegments;
    private String clipName = "";
    private String operation = "";
    private VideoOutput.Preview preview;
    private VideoView player;
    private boolean fullscreen, changingSlider;
    private TextView status, counter, rangeLimit, shaftHint;
    private Button shaftButton, shaftUndo;
    private ProgressBar progress;
    private SeekBar slider;
    private FrameView frameView;
    private final PreviewZoom previewZoom = new PreviewZoom();

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        Detector.useXnnpack = getSharedPreferences("settings", MODE_PRIVATE).getBoolean(PREF_XNNPACK_V2, false);
        Detector.useInt8 = getSharedPreferences("settings", MODE_PRIVATE).getBoolean(PREF_INT8, true);
        getWindow().setStatusBarColor(BACKGROUND);
        getWindow().setNavigationBarColor(BACKGROUND);
        showEditor();
        restoreSession();
    }

    private void restoreSession() {
        String encoded = getPreferences(MODE_PRIVATE).getString(PREF_SESSION, "");
        if (encoded.isEmpty()) return;
        final SessionState saved;
        try {
            saved = SessionState.parse(encoded);
        } catch (org.json.JSONException | IllegalArgumentException failure) {
            operation = "前回の編集状態を読み込めませんでした。";
            showEditor();
            return;
        }
        DetectionCache stored = new DetectionCache(getFilesDir(), saved.id());
        runJob("前回の動画を開いています…", () -> {
            Clip reopened = new Clip(this, Uri.parse(saved.uri()));
            return new Restored(reopened, stored.load("result", reopened.frameCount));
        }, restored -> {
            clip = restored.clip;
            cache = stored;
            sessionId = saved.id();
            clipName = saved.name();
            mode = Math.max(0, Math.min(MODES.length - 1, saved.mode()));
            style = saved.style();
            rangeMode = Math.max(0, Math.min(RANGE_LABELS.length - 1, saved.rangeMode()));
            rangeStartMs = saved.rangeStartMs();
            rangeEndMs = saved.rangeEndMs();
            analyzedRange = saved.analyzedFirst() >= 0 && saved.analyzedLast() >= saved.analyzedFirst()
                    ? SwingWindow.Range.clamp(saved.analyzedFirst(), saved.analyzedLast(), clip.frameCount) : null;
            int limit = clip.frameCount - 1;
            frame = Math.min(limit, Math.max(0, saved.frame()));
            if (restored.results.size() == clip.frameCount) {
                detections = restored.results;
                shaft = saved.shaft();
                splitOverride = Math.max(-1, Math.min(limit, saved.split()));
                impactOverride = Math.max(-1, Math.min(limit, saved.impact()));
                endOverride = Math.max(-1, Math.min(limit, saved.end()));
                corrections.putAll(saved.corrections());
                excluded.addAll(saved.excluded());
                refreshCorrections();
                operation = "前回の解析結果を復元しました。";
                if (!corrections.isEmpty() || !excluded.isEmpty()) {
                    operation += "\n手動で修正・除外したコマが " + (corrections.size() + excluded.size()) + "個あります。";
                }
                // Results from before 1.0.46 hold no shaft boxes, and no second look was taken.
                if (detections.stream().allMatch(result -> result.shafts().isEmpty())) {
                    operation += "\n以前のバージョンの解析結果です。「もう一度自動追跡」で新しい検出が使われます。";
                }
            } else {
                operation = canResumeAnalysis() ? "前回の続きから解析できます。" : "前回選んだ動画を復元しました。";
            }
            showEditor();
        });
    }

    private record Restored(Clip clip, List<Detector.Result> results) {}

    private void saveSession() {
        saveSession(false);
    }

    private boolean saveSession(boolean immediately) {
        if (clip == null || sessionId == null) return false;
        try {
            var saved = new SessionState(sessionId, clip.uri.toString(), clipName, mode, frame,
                    splitOverride, impactOverride, endOverride, style, shaft, corrections, excluded,
                    rangeMode, rangeStartMs, rangeEndMs,
                    analyzedRange == null ? -1 : analyzedRange.first(), analyzedRange == null ? -1 : analyzedRange.last());
            var editor = getPreferences(MODE_PRIVATE).edit().putString(PREF_SESSION, saved.encode());
            if (immediately) return editor.commit();
            editor.apply();
            return true;
        } catch (org.json.JSONException failure) {
            android.util.Log.w("SwingTrace", "Session settings could not be saved", failure);
            return false;
        }
    }

    private void showEditor() {
        releaseFrameView();
        counter = null;
        shaftHint = null;
        shaftButton = null;
        shaftUndo = null;
        rangeLimit = null;
        slider = null;
        restoreBars();
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BACKGROUND);
        LinearLayout content = column(16);
        scroll.addView(content);
        TextView title = label("SwingTrace", 28, TEXT);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        content.addView(title);
        content.addView(label("クラブヘッド追跡", 16, MUTED));
        if (clip == null || busy) add(content, button("動画を選ぶ", clip == null, this::pickVideo), 8);
        else actions(content, button("別の動画を選ぶ", false, this::pickVideo),
                button("終了", false, this::confirmEndSession));
        if (clip != null) {
            add(content, label(clipName, 15, TEXT), 8);
            add(content, label(String.format(Locale.JAPAN, "%.1f秒  /  %.1f fps  /  解析 %d × %d",
                    clip.durationMs / 1000.0, clip.fps, clip.width, clip.height), 13, MUTED), 2);
            if (!busy) buildRangeLimit(content);
            add(content, button("追跡モード  " + MODE_LABELS[mode], false, this::chooseMode), 6);
            add(content, button("解析範囲  " + rangeSummary(), false, this::chooseRange), 5);
            add(content, button("AIモデル  " + (Detector.useInt8 ? "軽量（INT8）" : "標準"), false, this::chooseModel), 5);
            add(content, button("計算方式  " + (Detector.useXnnpack ? "XNNPACK（試験）" : "標準CPU"),
                    false, this::chooseCompute), 5);
            if (samples == null) {
                String action = canResumeAnalysis() ? "解析を再開する" : "自動追跡する";
                add(content, button(action, true, this::analyze), 5);
            }
        } else {
            add(content, label("60秒以内のスイング動画を選んでください。解析と書き出しは端末内で行います。", 14, MUTED), 6);
        }
        status = label(operation, 14, ACCENT);
        add(content, status, 8);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setProgressTintList(ColorStateList.valueOf(ACCENT));
        progress.setVisibility(busy ? View.VISIBLE : View.GONE);
        add(content, progress, 3);
        if (busy) {
            add(content, button("中止", false, this::cancelJob), 5);
        } else if (samples != null) {
            buildReview(content);
        }
        setContentView(scroll);
        if (frameView != null) showFrame(frame);
    }

    private void buildRangeLimit(LinearLayout content) {
        rangeLimit = label("", 13, MUTED);
        add(content, rangeLimit, 0);
        refreshRangeLimit();
    }

    private void refreshRangeLimit() {
        if (rangeLimit == null) return;
        rangeLimit.setVisibility(endOverride >= 0 ? View.VISIBLE : View.GONE);
        if (endOverride >= 0) rangeLimit.setText("描画終了を " + (endOverride + 1) + " コマ目に手動設定中");
    }

    private void buildReview(LinearLayout content) {
        counter = label("", 14, TEXT);
        add(content, counter, 2);
        shaftButton = button("シャフトプレーンを入れる", false, this::shaftSettings);
        shaftUndo = button("元に戻す（Undo）", false, this::undoShaft);
        shaftUndo.setContentDescription("シャフトプレーンの操作を元に戻す");
        actions(content, shaftButton, shaftUndo);
        shaftHint = label("", 14, ACCENT);
        shaftHint.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(content, shaftHint, 3);
        frameView = new FrameView();
        int screen = getResources().getDisplayMetrics().heightPixels;
        int width = getResources().getDisplayMetrics().widthPixels - dp(32);
        int height = Math.min((int) (screen * .53), (int) (width * (double) clip.height / clip.width));
        LinearLayout.LayoutParams image = new LinearLayout.LayoutParams(-1, Math.max(dp(170), height));
        image.topMargin = dp(5);
        content.addView(frameView, image);
        slider = new SeekBar(this);
        slider.setContentDescription("コマの移動");
        slider.setMax(samples.length - 1);
        slider.setProgress(frame);
        slider.setProgressTintList(ColorStateList.valueOf(ACCENT));
        slider.setThumbTintList(ColorStateList.valueOf(ACCENT));
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                if (fromUser && !changingSlider) showFrame(value);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        add(content, slider, 4);
        add(content, button("プレビューの拡大を戻す", false, () -> {
            previewZoom.reset();
            if (frameView != null) frameView.zoomChanged();
        }), 4);
        actions(content, button("◀ 1コマ", false, () -> showFrame(frame - 1)),
                button("1コマ ▶", false, () -> showFrame(frame + 1)));
        actions(content, button("前の要確認", false, () -> skipReview(-1)),
                button("次の要確認", false, () -> skipReview(1)));
        TextView hint = label("2本指で拡大・縮小。タップでヘッド位置を修正できます。", 13, MUTED);
        add(content, hint, 5);
        actions(content, button("このコマを除外", false, () -> {
            corrections.remove(frame);
            excluded.add(frame);
            refreshCorrections();
        }), button("このコマの修正を戻す", false, () -> {
            corrections.remove(frame);
            excluded.remove(frame);
            refreshCorrections();
        }));
        add(content, button("軌道の設定", false, this::trackSettings), 5);
        add(content, button("軌道付きMP4を作成", true, this::chooseOutput), 10);
        add(content, button("もう一度自動追跡", false, () -> {
            if (corrections.isEmpty() && excluded.isEmpty()) analyze();
            else new AlertDialog.Builder(this).setMessage("手動で修正した位置をリセットして解析し直しますか？")
                    .setNegativeButton("戻る", null).setPositiveButton("解析する", (d, w) -> analyze()).show();
        }), 5);
        refreshReview();
    }

    private void pickVideo() {
        if (busy) return;
        new AlertDialog.Builder(this).setTitle("動画の取り込み元")
                .setItems(new String[]{"フォトから動画を選ぶ", "ファイルから動画を選ぶ"}, (dialog, choice) -> {
                    if (choice == 0) pickPhotoVideo();
                    else pickFileVideo();
                }).setNegativeButton("キャンセル", null).show();
    }

    private void pickPhotoVideo() {
        Intent pick = new Intent("android.provider.action.PICK_IMAGES");
        pick.setType("video/*");
        pick.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(pick, PICK);
        } catch (android.content.ActivityNotFoundException unavailable) {
            // Older devices can use their installed gallery or document provider.
            pick = new Intent(Intent.ACTION_GET_CONTENT);
            pick.setType("video/*");
            pick.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try {
                startActivityForResult(Intent.createChooser(pick, "フォト・ギャラリー"), PICK);
            } catch (android.content.ActivityNotFoundException noGallery) {
                pickFileVideo();
            }
        }
    }

    private void pickFileVideo() {
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        pick.addCategory(Intent.CATEGORY_OPENABLE);
        pick.setType("video/*");
        pick.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(pick, PICK);
    }

    private boolean canResumeAnalysis() {
        if (clip == null || cache == null) return false;
        SwingWindow.Range range = knownRange();
        if (range == null) return false;
        String key = cacheSuffix(range, clip.frameCount);
        return mode == HYBRID_MODE ? cache.hasHybridCheckpoint(clip.frameCount, key)
                : cache.hasCheckpoint(MODES[mode], mode != COMPATIBLE_MODE, clip.frameCount, key);
    }

    private void confirmEndSession() {
        if (clip == null || busy) return;
        if (samples == null && (cache == null || !cache.hasSavedWork())) {
            endSession();
            return;
        }
        new AlertDialog.Builder(this).setTitle("この動画の解析を終了しますか？")
                .setMessage("この動画の解析結果・編集内容は消去されます。元動画と保存済みのMP4は残ります。")
                .setNegativeButton("戻る", null)
                .setPositiveButton("終了", (dialog, choice) -> endSession()).show();
    }

    private void endSession() {
        if (busy || clip == null) return;
        if (!getPreferences(MODE_PRIVATE).edit().remove(PREF_SESSION).commit()) {
            status.setText("終了を記録できませんでした。もう一度お試しください。");
            return;
        }
        Uri previous = clip.uri;
        DetectionCache previousCache = cache;
        clearPreview();
        resetVideoEdits();
        clip = null;
        cache = null;
        sessionId = null;
        analyzedRange = null;
        rangeNote = "";
        clipName = "";
        operation = "動画を選ぶと新しい解析を始められます。";
        showEditor();
        discardPrevious(previousCache, previous);
    }

    private void resetVideoEdits() {
        previewZoom.reset();
        detections = null;
        samples = null;
        drawing = null;
        shaft = null;
        shaftPlacement.reset();
        splitOverride = -1;
        impactOverride = -1;
        endOverride = -1;
        corrections.clear();
        excluded.clear();
        frame = 0;
    }

    private void discardPrevious(DetectionCache previousCache, Uri previousUri) {
        if (previousCache != null) worker.submit(() -> previousCache.clear(false));
        if (previousUri != null) {
            try {
                getContentResolver().releasePersistableUriPermission(previousUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {}
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException unsupported) {
            android.util.Log.w("SwingTrace", "This provider could not persist access to the video", unsupported);
        }
        runJob("動画を読み込んでいます…", () -> new Clip(this, uri), selected -> {
            Uri previous = clip == null ? null : clip.uri;
            DetectionCache oldCache = cache;
            sessionId = java.util.UUID.randomUUID().toString();
            cache = new DetectionCache(getFilesDir(), sessionId);
            clip = selected;
            clipName = displayName(uri);
            resetVideoEdits();
            analyzedRange = null;
            rangeNote = "";
            rangeStartMs = rangeEndMs = -1;
            if (rangeMode == RANGE_MANUAL) rangeMode = RANGE_AUTO;
            operation = "";
            boolean saved = saveSession(true);
            if (saved) discardPrevious(oldCache, uri.equals(previous) ? null : previous);
            showEditor();
        });
    }

    private String displayName(Uri uri) {
        try (var cursor = getContentResolver().query(uri, new String[]{android.provider.OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) return cursor.getString(0);
        } catch (RuntimeException ignored) {}
        return "選択した動画";
    }

    /** The range to analyze when it is already known; null when the automatic search still has to run. */
    private SwingWindow.Range knownRange() {
        if (clip == null) return null;
        int total = clip.frameCount;
        if (rangeMode == RANGE_WHOLE) return SwingWindow.Range.all(total);
        if (rangeMode == RANGE_MANUAL && rangeStartMs >= 0 && rangeEndMs > rangeStartMs) {
            return SwingWindow.Range.clamp((int) Math.floor(rangeStartMs * clip.fps / 1000.0),
                    (int) Math.ceil(rangeEndMs * clip.fps / 1000.0), total);
        }
        if (rangeMode == RANGE_MANUAL) return SwingWindow.Range.all(total);
        return analyzedRange;
    }

    private SwingWindow.Found findSwing(Clip input) throws Exception {
        try {
            return MotionScan.find(input, percent -> updateProgress("スイングの位置を探しています…", percent));
        } catch (InterruptedException cancelled) {
            throw cancelled;
        } catch (Exception failure) {
            android.util.Log.w("SwingTrace", "Motion scan failed", failure);
            return new SwingWindow.Found(SwingWindow.Range.all(input.frameCount), false,
                    "スイング位置を判定できなかったため全体を解析");
        }
    }

    private String rangeSummary() {
        if (rangeMode == RANGE_MANUAL && rangeStartMs >= 0 && rangeEndMs > rangeStartMs) {
            return String.format(Locale.JAPAN, "%.1f〜%.1f秒", rangeStartMs / 1000.0, rangeEndMs / 1000.0);
        }
        if (rangeMode == RANGE_AUTO && analyzedRange != null && clip != null) {
            return String.format(Locale.JAPAN, "自動 %.1f〜%.1f秒", clip.time(analyzedRange.first()) / 1e6,
                    clip.time(analyzedRange.last()) / 1e6);
        }
        return RANGE_LABELS[rangeMode];
    }

    private void chooseRange() {
        if (clip == null) return;
        new AlertDialog.Builder(this).setTitle("解析範囲")
                .setSingleChoiceItems(RANGE_LABELS, rangeMode, (dialog, choice) -> {
                    dialog.dismiss();
                    if (choice == RANGE_MANUAL) {
                        editManualRange();
                        return;
                    }
                    if (choice != rangeMode || choice == RANGE_AUTO) analyzedRange = null;
                    rangeMode = choice;
                    saveSession();
                    showEditor();
                }).setNegativeButton("閉じる", null).show();
    }

    private void editManualRange() {
        int steps = (int) Math.max(1, clip.durationMs / 100);
        int startStep = rangeStartMs >= 0 ? rangeStartMs / 100
                : analyzedRange != null ? (int) (clip.time(analyzedRange.first()) / 100_000) : 0;
        int endStep = rangeEndMs > 0 ? rangeEndMs / 100
                : analyzedRange != null ? (int) (clip.time(analyzedRange.last()) / 100_000) : steps;
        LinearLayout panel = column(12);
        android.widget.ImageView thumb = new android.widget.ImageView(this);
        thumb.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        thumb.setBackgroundColor(Color.BLACK);
        panel.addView(thumb, new LinearLayout.LayoutParams(-1, dp(200)));
        TextView startLabel = label("", 14, TEXT), endLabel = label("", 14, TEXT);
        SeekBar startBar = new SeekBar(this), endBar = new SeekBar(this);
        startBar.setMax(steps);
        endBar.setMax(steps);
        startBar.setProgress(Math.min(steps, Math.max(0, startStep)));
        endBar.setProgress(Math.min(steps, Math.max(0, endStep)));
        add(panel, startLabel, 8);
        add(panel, startBar, 2);
        add(panel, endLabel, 8);
        add(panel, endBar, 2);
        add(panel, label("アドレスの少し前から、フィニッシュまでを入れてください。", 13, MUTED), 8);
        var retriever = new java.util.concurrent.atomic.AtomicReference<android.media.MediaMetadataRetriever>();
        var request = new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.IntConsumer preview = step -> {
            int id = request.incrementAndGet();
            frameWorker.submit(() -> {
                if (id != request.get()) return;
                try {
                    if (retriever.get() == null) retriever.set(clip.open());
                    Bitmap image = retriever.get().getScaledFrameAtTime(Math.min(step * 100_000L, clip.durationMs * 1000 - 1),
                            android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 360, 360);
                    runOnUiThread(() -> { if (id == request.get() && image != null) thumb.setImageBitmap(image); });
                } catch (RuntimeException ignored) {
                    // The preview is only a guide; the range still works without it.
                }
            });
        };
        Runnable labels = () -> {
            startLabel.setText(String.format(Locale.JAPAN, "開始  %.1f秒", startBar.getProgress() / 10.0));
            endLabel.setText(String.format(Locale.JAPAN, "終了  %.1f秒", endBar.getProgress() / 10.0));
        };
        SeekBar.OnSeekBarChangeListener listener = new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) { labels.run(); }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) { preview.accept(bar.getProgress()); }
        };
        startBar.setOnSeekBarChangeListener(listener);
        endBar.setOnSeekBarChangeListener(listener);
        labels.run();
        preview.accept(startBar.getProgress());
        ScrollView scroll = new ScrollView(this);
        scroll.addView(panel);
        new AlertDialog.Builder(this).setTitle("解析する時間を指定").setView(scroll)
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("決定", (dialog, which) -> {
                    int a = Math.min(startBar.getProgress(), endBar.getProgress());
                    int b = Math.max(startBar.getProgress(), endBar.getProgress());
                    if (b - a < 10) b = Math.min(steps, a + 10);
                    rangeMode = RANGE_MANUAL;
                    rangeStartMs = a * 100;
                    rangeEndMs = b * 100;
                    analyzedRange = null;
                    saveSession();
                    showEditor();
                })
                .setOnDismissListener(dialog -> {
                    request.incrementAndGet();
                    frameWorker.submit(() -> {
                        var open = retriever.getAndSet(null);
                        if (open != null) try { open.close(); } catch (Exception ignored) {}
                    });
                }).show();
    }

    /** Cache names: the range, and the model, so saved detections of the two models never mix. */
    private static String cacheSuffix(SwingWindow.Range range, int frameCount) {
        return range.key(frameCount) + (Detector.useInt8 ? "-int8" : "");
    }

    private void chooseModel() {
        String[] labels = {"標準（従来のモデル）", "軽量（INT8・おすすめ）"};
        new AlertDialog.Builder(this).setTitle("AIモデル")
                .setSingleChoiceItems(labels, Detector.useInt8 ? 1 : 0, (dialog, choice) -> {
                    Detector.useInt8 = choice == 1;
                    getSharedPreferences("settings", MODE_PRIVATE).edit()
                            .putBoolean(PREF_INT8, Detector.useInt8).apply();
                    dialog.dismiss();
                    showEditor();
                }).setNegativeButton("閉じる", null).show();
    }

    private void chooseCompute() {
        String[] labels = {"XNNPACK（試験）", "標準CPU（おすすめ）"};
        new AlertDialog.Builder(this).setTitle("計算方式")
                .setSingleChoiceItems(labels, Detector.useXnnpack ? 0 : 1, (dialog, choice) -> {
                    Detector.useXnnpack = choice == 0;
                    getSharedPreferences("settings", MODE_PRIVATE).edit()
                            .putBoolean(PREF_XNNPACK_V2, Detector.useXnnpack).apply();
                    dialog.dismiss();
                    showEditor();
                }).setNegativeButton("閉じる", null).show();
    }

    private void chooseMode() {
        new AlertDialog.Builder(this).setTitle("追跡モード")
                .setSingleChoiceItems(MODE_LABELS, mode, (dialog, choice) -> {
                    mode = choice;
                    saveSession();
                    dialog.dismiss();
                    showEditor();
                }).setNegativeButton("閉じる", null).show();
    }

    private void analyze() {
        Clip input = clip;
        DetectionCache storage = cache;
        int size = MODES[mode];
        boolean hybrid = mode == HYBRID_MODE;
        SwingWindow.Range known = knownRange();
        boolean resumeCompatible = storage != null && known != null
                && storage.hasCheckpoint(size, false, input.frameCount, cacheSuffix(known, input.frameCount));
        boolean useSequentialReader = mode != COMPATIBLE_MODE && !resumeCompatible;
        String knownNote = known == null ? "" : rangeMode != RANGE_AUTO ? RANGE_LABELS[rangeMode]
                : rangeNote.isEmpty() ? "前回判定したスイング部分" : rangeNote;
        long started = android.os.SystemClock.elapsedRealtime();
        runJob(known == null ? "スイングの位置を探しています…" : "SwingTraceモデルを読み込んでいます…", () -> {
            Detector.resetStats();
            HeadSupplement.resetStats();
            repeatedFrames = 0;
            readNanos = 0;
            secondPass = false;
            segments = failedSegments = anchorCalls = anchorInferences = middleCalls = middleInferences = denseSegments = 0;
            FrameTracking.resetStats();
            SwingWindow.Found window = known != null ? new SwingWindow.Found(known, false, knownNote)
                    : findSwing(input);
            VideoOutput.checkCancelled();
            SwingWindow.Range range = window.range();
            updateProgress("SwingTraceモデルを読み込んでいます…", 0);
            Analysis analysis = hybrid ? analyzeHybrid(input, storage, range)
                    : new Analysis(analyzeClip(input, storage, size, useSequentialReader, range), false);
            VideoOutput.checkCancelled();
            List<Detector.Result> results = HeadSupplement.run(this, input, analysis.results, text -> updateProgress(text, 99));
            VideoOutput.checkCancelled();
            if (saveResults(storage, "result", input.frameCount, results)) storage.clear(true);
            return new Analysis(results, analysis.standardFallback, window);
        }, found -> {
            detections = found.results;
            analyzedRange = found.window.range();
            rangeNote = found.window.note();
            corrections.clear();
            excluded.clear();
            splitOverride = -1;
            impactOverride = -1;
            endOverride = -1;
            shaftPlacement.cancel();
            refreshCorrections();
            int lastTraceFrame = drawing.lastTraceFrame();
            frame = Math.max(0, lastTraceFrame);
            saveSession();
            Track.Quality quality = Track.quality(samples, input.fps, input.width, input.height);
            int direct = quality.heads();
            if (lastTraceFrame < 0) {
                operation = String.format(Locale.JAPAN, "ヘッド検出 %d / %d コマ。軌道を描ける連続した位置が見つかりませんでした。",
                        direct, samples.length);
            } else if (!quality.usable(input.width, input.height)) {
                operation = String.format(Locale.JAPAN, "軌道に要確認の箇所があります。書き出す前にコマを確認してください。 ヘッド検出 %d / %d コマ",
                        direct, samples.length);
            } else {
                operation = String.format(Locale.JAPAN, "追跡完了  ·  軌道の終了コマを表示  ·  ヘッド検出 %d / %d コマ",
                        direct, samples.length);
            }
            if (found.standardFallback) operation = "標準追跡（互換読み込み）に切替  ·  " + operation;
            long seconds = Math.round((android.os.SystemClock.elapsedRealtime() - started) / 1000.0);
            operation += String.format(Locale.JAPAN, "  ·  今回の処理 %d分%02d秒", seconds / 60, seconds % 60);
            SwingWindow.Range used = found.window.range();
            operation += String.format(Locale.JAPAN, "\n解析範囲 %.1f〜%.1f秒（%d / %d コマ）  ·  %s",
                    input.time(used.first()) / 1e6, input.time(used.last()) / 1e6,
                    used.length(), input.frameCount, found.window.note());
            operation += String.format(Locale.JAPAN,
                    "\nAI推論 %d回 %.1f秒（前処理 %.1f秒） / 動画の読み込み %.1f秒 / スレッド数 %d / 計算方式 %s%s",
                    Detector.inferences, Detector.runNanos / 1e9, Detector.prepNanos / 1e9,
                    readNanos / 1e9, Detector.THREADS,
                    Detector.backend + (Detector.useInt8 ? " / AIモデル 軽量INT8" : " / AIモデル 標準"), secondPass ? " / 標準追跡へ切替あり" : "");
            operation += String.format(Locale.JAPAN, "\nヘッドの補完 %.1f秒: トップ付近を拡大 %dコマ（AI %d回） / 動きから %dコマ",
                    HeadSupplement.nanos / 1e9, HeadSupplement.turned, HeadSupplement.looks, HeadSupplement.moving) + HeadSupplement.skipped;
            if (repeatedFrames > 0) operation += "\n同じ絵のコマ: " + repeatedFrames + "コマの推論を省略";
            if (segments > 0) operation += String.format(Locale.JAPAN,
                    "\n時短の内訳: 区間 %d / 区間末のAI %d回（推論 %d回） / 速い区間を全コマAI %d / 中間コマをAIで補った区間 %d（AI %d回・推論 %d回）",
                    segments, anchorCalls, anchorInferences, denseSegments, failedSegments, middleCalls, middleInferences);
            if (FrameTracking.fillCalls > 0) operation += String.format(Locale.JAPAN,
                    "\nコマ間追跡の判定 %d回（成功 %d / 区間端のAIが弱い %d / 移動が大きすぎる %d / 追跡が途切れた %d / 前後で不一致 %d）"
                            + "\nパッチ照合 %d回（画面端 %d / コントラスト不足 %d / 類似度不足 %d / 不足時の平均差 %d・最大 %d）",
                    FrameTracking.fillCalls, FrameTracking.fillOk, FrameTracking.failAnchor,
                    FrameTracking.failDistance, FrameTracking.failFollow, FrameTracking.failMismatch,
                    FrameTracking.matchCalls, FrameTracking.nullEdge, FrameTracking.nullContrast,
                    FrameTracking.nullCost,
                    FrameTracking.nullContrast > 0 ? FrameTracking.contrastTotal / FrameTracking.nullContrast : 0,
                    FrameTracking.contrastMax);
            showEditor();
        });
    }

    private List<Detector.Result> analyzeClip(Clip input, DetectionCache storage, int size,
                                              boolean useSequentialReader, SwingWindow.Range range) throws Exception {
        try (Detector detector = new Detector(this)) {
            List<Detector.Result> detected;
            boolean sequential = useSequentialReader;
            try {
                detected = scan(input, storage, detector, size, sequential, true, null, range);
            } catch (Clip.SequentialReadFailure retry) {
                VideoOutput.checkCancelled();
                updateProgress("互換モードでコマを読み込んでいます…", 0);
                detected = scan(input, storage, detector, size, false, true, null, range);
                sequential = false;
            }
            Track.Quality quality = traceQuality(input, detected);
            if (quality.usable(input.width, input.height) || (!sequential && size >= 896)) return detected;
            VideoOutput.checkCancelled();
            updateProgress("軌道のずれを確認し、ヘッドを再検出しています…", 0);
            try {
                int retrySize = sequential ? Math.max(size, 640) : size < 640 ? 640 : 896;
                Repair repair = planRepair(input, detected, size, sequential);
                if (repair != null) {
                    List<Detector.Result> repaired = scan(input, storage, detector, retrySize, false, false, repair, range);
                    Track.Quality repairedQuality = traceQuality(input, repaired);
                    if (repairedQuality.usable(input.width, input.height)) return repaired;
                    if (repairedQuality.betterThan(quality)) {
                        detected = repaired;
                        quality = repairedQuality;
                    }
                }
                List<Detector.Result> retried = scan(input, storage, detector, retrySize, false, false, null, range);
                Track.Quality retryQuality = traceQuality(input, retried);
                return retryQuality.betterThan(quality) ? retried : detected;
            } catch (InterruptedException cancelled) {
                throw cancelled;
            } catch (Exception retryFailure) {
                android.util.Log.w("SwingTrace", "Compatibility reanalysis failed", retryFailure);
                return detected;
            }
        }
    }

    private record Analysis(List<Detector.Result> results, boolean standardFallback, SwingWindow.Found window) {
        Analysis(List<Detector.Result> results, boolean standardFallback) { this(results, standardFallback, null); }
    }

    private Analysis analyzeHybrid(Clip input, DetectionCache storage, SwingWindow.Range range) throws Exception {
        List<Detector.Result> quick;
        try (Detector detector = new Detector(this)) {
            quick = scanHybrid(input, storage, detector, range);
            if (traceQuality(input, quick).hasTrace(input.width, input.height)) {
                return new Analysis(recoverImpact(input, detector, quick), false);
            }
        }

        VideoOutput.checkCancelled();
        secondPass = true;
        updateProgress("時短追跡で線が見つからなかったため、標準追跡で再確認しています…", 0);
        List<Detector.Result> standard = analyzeClip(input, storage, 640, false, range);
        if (!traceQuality(input, standard).hasTrace(input.width, input.height)) {
            if (storage != null) storage.clear(true);
            throw new java.io.IOException("クラブヘッドの連続した軌道を検出できませんでした。");
        }
        return new Analysis(standard, true);
    }

    private List<Detector.Result> recoverImpact(Clip input, Detector detector, List<Detector.Result> results)
            throws Exception {
        Track.Sample[] original = autoPath(input, results);
        Track.Timing timing = Track.timing(original, input.fps);
        if (timing.address() == null) return results;
        float previousLow = timing.lowPoint() < 0 ? 0 : original[timing.lowPoint()].point().y();
        if (previousLow >= timing.address().y() - .035f) return results;
        int first = Track.impactStart(timing.split(), timing.impact(), input.fps);
        int last = Track.impactStop(timing.impact(), input.fps, results.size());
        var repaired = new ArrayList<>(results);
        updateProgress("インパクト前後のヘッド位置を再確認しています…", 99);
        try (var reader = new BatchedFrames(input, true)) {
            for (int i = first; i <= last; i++) {
                VideoOutput.checkCancelled();
                Bitmap frame = reader.frame(i);
                try {
                    Detector.Result crop = detector.detectNearAddress(frame, timing.address());
                    if (crop.confidence() >= .50f && Track.nearAddress(crop.heads().get(0).center(), timing.address())) {
                        repaired.set(i, crop);
                    }
                } finally {
                    frame.recycle();
                }
            }
        }
        Track.Sample[] candidate = autoPath(input, repaired);
        Track.Timing revised = Track.timing(candidate, input.fps);
        return revised.lowPoint() >= first && revised.lowPoint() <= last
                && candidate[revised.lowPoint()].point().y() > previousLow ? repaired : results;
    }

    private List<Detector.Result> scanHybrid(Clip input, DetectionCache storage, Detector detector,
                                             SwingWindow.Range range) throws Exception {
        int total = input.frameCount;
        String key = FrameTracking.CACHE_KEY + cacheSuffix(range, total);
        var results = storage == null ? new ArrayList<Detector.Result>(total) : storage.load(key, total);
        if (results.size() == total) return results;
        // Frames before the swing range are skipped: the detector never sees them.
        while (results.size() < range.first()) results.add(Detector.NONE);
        int first = Math.max(range.first(), results.size() - 1);
        int stride = Math.max(3, Math.min(10, (int) Math.round(input.fps / 6)));
        long savedAt = android.os.SystemClock.elapsedRealtime();
        if (first < range.last() || results.size() <= range.last()) {
            try (var reader = new HybridFrames(input, first)) {
                long firstReadStart = System.nanoTime();
                Bitmap initial = reader.frame(first);
                readNanos += System.nanoTime() - firstReadStart;
                FrameTracking.Gray previous;
                try {
                    if (results.size() == first) results.add(FrameTracking.anchor(detector, initial, false));
                    previous = FrameTracking.Gray.from(initial);
                } finally {
                    initial.recycle();
                }
                for (int left = first; left < range.last();) {
                    int right = Math.min(left + stride, range.last());
                    var images = new Bitmap[right - left + 1];
                    var gray = new FrameTracking.Gray[images.length];
                    gray[0] = previous;
                    try {
                        for (int offset = 1; offset < images.length; offset++) {
                            VideoOutput.checkCancelled();
                            long frameReadStart = System.nanoTime();
                            Bitmap frame = reader.frame(left + offset);
                            readNanos += System.nanoTime() - frameReadStart;
                            images[offset] = frame;
                            gray[offset] = FrameTracking.Gray.from(frame);
                        }
                        int inferencesBefore = Detector.inferences;
                        Detector.Result end = FrameTracking.anchor(detector, images[images.length - 1], false);
                        anchorCalls++;
                        anchorInferences += Detector.inferences - inferencesBefore;
                        int middleBefore = middleCalls;
                        Detector.Result[] tracked;
                        if (FrameTracking.needsDetector(results.get(left), end, images.length - 1, input.width, input.height)) {
                            // Fast or unseen head (mostly the downswing): patch tracking drifts on the
                            // blurred head there, so every frame gets the detector. One quick look each:
                            // up to three more took half of all the time, and HeadSupplement now finds
                            // what they found (eight videos: 2.33 and 2.41 px from the Web version).
                            tracked = new Detector.Result[images.length];
                            tracked[0] = results.get(left);
                            tracked[images.length - 1] = end;
                            for (int k = 1; k < images.length - 1; k++) {
                                VideoOutput.checkCancelled();
                                int before = Detector.inferences;
                                if (gray[k].same(gray[k - 1])) {
                                    tracked[k] = tracked[k - 1];
                                    repeatedFrames++;
                                    continue;
                                }
                                tracked[k] = FrameTracking.anchor(detector, images[k], true);
                                middleCalls++;
                                middleInferences += Detector.inferences - before;
                            }
                            denseSegments++;
                        } else {
                            tracked = FrameTracking.between(gray, results.get(left), end, index -> {
                                int before = Detector.inferences;
                                Detector.Result found = FrameTracking.anchor(detector, images[index], true);
                                middleCalls++;
                                middleInferences += Detector.inferences - before;
                                return found;
                            });
                            if (middleCalls > middleBefore) failedSegments++;
                        }
                        segments++;
                        for (int i = 1; i < tracked.length; i++) results.add(tracked[i]);
                    } finally {
                        for (Bitmap bitmap : images) if (bitmap != null) bitmap.recycle();
                    }
                    previous = gray[gray.length - 1];
                    left = right;
                    long now = android.os.SystemClock.elapsedRealtime();
                    if (now - savedAt >= 7_000 || right == range.last()) {
                        saveResults(storage, key, total, results);
                        savedAt = now;
                    }
                    String loading = reader.label();
                    int done = results.size() - range.first();
                    updateProgress("時短追跡中（" + loading + "）  " + done + " / " + range.length() + " コマ",
                            done * 99 / range.length());
                }
            }
        }
        // Frames after the swing range are skipped as well.
        while (results.size() < total) results.add(Detector.NONE);
        saveResults(storage, key, total, results);
        return results;
    }

    private static Track.Quality traceQuality(Clip clip, List<Detector.Result> detected) {
        return Track.quality(autoPath(clip, detected), clip.fps, clip.width, clip.height);
    }

    private static Track.Sample[] autoPath(Clip clip, List<Detector.Result> detected) {
        return Track.estimate(detected, java.util.Collections.emptyMap(),
                java.util.Collections.emptySet(), clip.fps, clip.width, clip.height);
    }

    private record Repair(List<Detector.Result> base, java.util.BitSet targets, String source) {}

    private static Repair planRepair(Clip clip, List<Detector.Result> detected, int size, boolean sequential) {
        Track.Sample[] path = autoPath(clip, detected);
        var targets = Track.repairTargets(path, clip.fps, clip.width, clip.height);
        // Dense uncertainty is better handled by a single full retry.
        if (targets.isEmpty() || targets.cardinality() > path.length * .55) return null;
        return new Repair(detected, targets, size + (sequential ? "-seq" : "-compat"));
    }

    private List<Detector.Result> scan(Clip input, DetectionCache storage, Detector detector, int size,
                                       boolean sequential, boolean adaptive, Repair repair,
                                       SwingWindow.Range range) throws Exception {
        String key = (repair == null ? DetectionCache.scanKey(size, sequential, adaptive)
                : "scan-v3-" + size + "-compat-repair-" + repair.source) + cacheSuffix(range, input.frameCount);
        var results = storage == null ? new ArrayList<Detector.Result>(input.frameCount) : storage.load(key, input.frameCount);
        int start = results.size();
        if (start == input.frameCount) return results;
        if (start > range.first()) updateProgress("前回の " + start + " コマから解析を再開しています…",
                Math.min(start - range.first(), range.length()) * 99 / range.length());
        long lastSaved = android.os.SystemClock.elapsedRealtime();
        int firstRead = -1;
        for (int i = Math.max(start, range.first()); i <= range.last(); i++) {
            if (repair == null || repair.targets.get(i)) { firstRead = i; break; }
        }
        try (Clip.FrameReader reader = firstRead < 0 ? null : input.openFrames(input.time(firstRead), sequential, false)) {
            for (int i = start; i < input.frameCount; i++) {
                VideoOutput.checkCancelled();
                if (!range.contains(i)) {
                    // Outside the swing range: no detection, the frame counts as not found.
                    results.add(Detector.NONE);
                    continue;
                }
                if (repair != null && !repair.targets.get(i)) {
                    results.add(repair.base.get(i));
                } else {
                    long readStart = System.nanoTime();
                    Bitmap bitmap = input.readSample(reader, input.time(i), sequential).bitmap();
                    readNanos += System.nanoTime() - readStart;
                    try { results.add(detector.detect(bitmap, size, adaptive)); }
                    finally { bitmap.recycle(); }
                }
                long now = android.os.SystemClock.elapsedRealtime();
                int done = i - range.first() + 1;
                if (done % 12 == 0 || i == range.last() || now - lastSaved >= 8_000) {
                    saveResults(storage, key, input.frameCount, results);
                    lastSaved = now;
                }
                if (done % 3 == 0 || i == range.last())
                    updateProgress((secondPass ? "【2回目の解析】" : "")
                                    + (repair == null ? "クラブヘッドを追跡中  " : "不確かな区間を再確認中  ")
                                    + done + " / " + range.length() + " コマ",
                            done * 99 / range.length());
            }
        }
        saveResults(storage, key, input.frameCount, results);
        return results;
    }

    private static boolean saveResults(DetectionCache storage, String key, int frames, List<Detector.Result> results) {
        if (storage == null) return false;
        try {
            storage.save(key, frames, results);
            return true;
        } catch (java.io.IOException failure) {
            android.util.Log.w("SwingTrace", "Analysis checkpoint could not be saved", failure);
            return false;
        }
    }

    private void refreshCorrections() {
        updateDrawing();
        refreshReview();
    }

    private void updateDrawing() {
        var edits = new SwingLine.Edits(corrections, excluded, splitOverride, impactOverride, endOverride);
        var traced = SwingLine.trace(detections, edits, clip.fps, clip.width, clip.height, shaft, style);
        samples = traced.samples();
        drawing = traced.drawing();
        timing = traced.timing();
        saveSession();
    }

    private void refreshReview() {
        if (counter == null || samples == null) return;
        String state = switch (drawing.samples()[frame].kind()) {
            case HEAD -> {
                var heads = detections.get(frame).heads();
                int label = heads.isEmpty() ? 1 : heads.get(0).label();
                yield label == FrameTracking.TRACKED_LABEL ? "コマ間追跡・要確認"
                        : label == HeadSupplement.MOTION_LABEL ? "映像の動きから検出・要確認"
                        : samples[frame].review() ? "AI検出・要確認" : "AI検出";
            }
            case SHAFT -> "シャフトから推定";
            case ESTIMATE -> "補間";
            case MISSING -> "未検出";
            case MANUAL -> "手動修正済み";
            case EXCLUDED -> "除外";
        };
        String split = drawing.split() < 0 ? "" : splitOverride >= 0
                ? "  ·  色切替 " + (drawing.split() + 1) + "（手動）"
                : "  ·  色切替 " + (drawing.split() + 1) + "（自動・最高点 " + (timing.top() + 1) + "）";
        if (drawing.impact() >= 0) split += "  ·  フォロー " + (drawing.impact() + 1)
                + (impactOverride >= 0 ? "（手動）" : "（自動）");
        counter.setText((frame + 1) + " / " + samples.length + " コマ  ·  " + state + split);
        updateShaftPrompt();
        if (frameView != null) frameView.invalidate();
    }

    private void updateShaftPrompt() {
        if (shaftHint == null) return;
        boolean editing = shaftPlacement.active();
        boolean adjusting = shaftPlacement.adjusting();
        shaftButton.setText(adjusting ? "調整を終了" : editing ? "設定を中止"
                : shaft == null ? "シャフトプレーンを入れる" : "シャフトプレーンを調整");
        shaftUndo.setVisibility(shaftPlacement.canUndo() ? View.VISIBLE : View.GONE);
        shaftHint.setVisibility(editing || adjusting || shaft != null ? View.VISIBLE : View.GONE);
        if (adjusting) {
            shaftHint.setText("丸い目印をドラッグしてヘッド側・グリップ側を調整");
        } else if (editing) {
            String hint = frameView == null || frameView.bitmapIndex != frame ? "コマを読み込んでいます…"
                    : shaftPlacement.first() == null ? "① 映像のシャフトのヘッド側をタップ"
                    : shaftPlacement.pointsTooClose() ? "1点目をドラッグするか、少し離れた位置をタップ"
                    : "1点目はドラッグで調整  ·  グリップ側をタップして2点目";
            shaftHint.setText(hint);
        } else if (shaft != null) {
            shaftHint.setText((shaft.start() + 1) + "コマ目からシャフトプレーンを表示");
        }
    }

    private void showFrame(int requested) {
        if (frameView == null) return;
        int target = Math.min(samples.length - 1, Math.max(0, requested));
        shaftPlacement.onFrameChanged(target);
        frame = target;
        changingSlider = true;
        slider.setProgress(frame);
        changingSlider = false;
        refreshReview();
        FrameView view = frameView;
        int request = frameRequest.incrementAndGet();
        if (view.bitmap != null && view.bitmapIndex == target) return;
        Clip source = clip;
        frameWorker.submit(() -> {
            if (request != frameRequest.get()) return;
            try (var reader = source.open()) {
                Bitmap bitmap = source.frame(reader, source.time(target));
                runOnUiThread(() -> {
                    if (request == frameRequest.get() && frameView == view && !destroyed) {
                        view.setBitmap(bitmap, target);
                        updateShaftPrompt();
                    } else bitmap.recycle();
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (request == frameRequest.get() && !destroyed) status.setText("映像のコマを表示できませんでした。");
                });
            }
        });
    }

    private void skipReview(int step) {
        for (int i = frame + step; i >= 0 && i < samples.length; i += step) {
            if (samples[i].review()) { showFrame(i); return; }
        }
        status.setText("この方向に要確認のコマはありません。");
    }

    private void onFramePoint(Track.Point point) {
        if (shaftPlacement.active()) {
            Track.Shaft placed = shaftPlacement.tap(frame, point);
            if (placed != null) {
                setShaft(shaftPlacement.change(shaft, placed));
                shaftPlacement.adjust(placed);
            }
        } else if (farFromLine(point)) {
            // A finger resting on the picture put a head at the feet and pulled the line down (2554.mp4).
            int index = frame;
            new AlertDialog.Builder(this).setTitle("ヘッド位置の修正")
                    .setMessage((index + 1) + "コマ目のヘッドを、今の位置から大きく離れたところへ動かします。よろしいですか？")
                    .setNegativeButton("やめる", null)
                    .setPositiveButton("動かす", (dialog, which) -> correct(index, point)).show();
        } else {
            correct(frame, point);
        }
        refreshReview();
    }

    private void correct(int index, Track.Point point) {
        if (samples == null || index >= samples.length) return;
        excluded.remove(index);
        corrections.put(index, point);
        refreshCorrections();
    }

    private boolean farFromLine(Track.Point point) {
        Track.Point current = drawing.samples()[frame].point();
        return current != null && Math.hypot((point.x() - current.x()) * clip.width, (point.y() - current.y()) * clip.height)
                > .08 * Math.hypot(clip.width, clip.height);
    }

    private void clearCorrections() {
        if (corrections.isEmpty() && excluded.isEmpty()) {
            status.setText("手動で修正・除外したコマはありません。");
            return;
        }
        var frames = new java.util.TreeSet<>(corrections.keySet());
        frames.addAll(excluded);
        var numbers = new StringBuilder();
        for (int i : frames) numbers.append(numbers.length() == 0 ? "" : "、").append(i + 1);
        new AlertDialog.Builder(this).setTitle("手動の修正をすべて消す")
                .setMessage("修正・除外したコマ: " + numbers + "\n自動の軌道に戻しますか？")
                .setNegativeButton("やめる", null)
                .setPositiveButton("戻す", (dialog, which) -> {
                    corrections.clear();
                    excluded.clear();
                    refreshCorrections();
                }).show();
    }

    private void shaftSettings() {
        if (shaftPlacement.active() || shaftPlacement.adjusting()) {
            shaftPlacement.cancel();
            refreshReview();
        } else if (shaft == null) {
            beginShaftPlacement();
        } else {
            new AlertDialog.Builder(this).setTitle("シャフトプレーン")
                    .setItems(new String[]{"2点をドラッグして調整", "このコマから設定し直す", "シャフトプレーンを消す"},
                            (dialog, choice) -> {
                        switch (choice) {
                            case 0 -> {
                                shaftPlacement.adjust(shaft);
                                showFrame(shaft.start());
                            }
                            case 1 -> beginShaftPlacement();
                            case 2 -> {
                                setShaft(shaftPlacement.change(shaft, null));
                                refreshReview();
                            }
                        }
                    }).setNegativeButton("戻る", null).show();
        }
    }

    private void setShaft(Track.Shaft value) {
        shaft = value;
        drawing = drawing.with(shaft);
        saveSession();
    }

    private void undoShaft() {
        boolean adjust = shaftPlacement.adjusting();
        Track.Shaft previous = shaftPlacement.undo(shaft);
        if (!java.util.Objects.equals(shaft, previous)) {
            setShaft(previous);
            if (shaft != null && (adjust || frame < shaft.start())) {
                if (adjust) shaftPlacement.adjust(shaft);
                showFrame(shaft.start());
            }
        }
        refreshReview();
    }

    private void beginShaftPlacement() {
        shaftPlacement.start(frame);
        refreshReview();
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception failure) {
            return "?";
        }
    }

    /** Copies the per-frame head positions so that the timing can be reproduced off the device. */
    private void copyTrackData() {
        if (samples == null || drawing == null) return;
        var text = new StringBuilder();
        text.append("SwingTrace ").append(versionName())
                .append(String.format(Locale.US, " fps=%.3f size=%dx%d", clip.fps, clip.width, clip.height))
                .append(" top=").append(timing.top()).append(" split=").append(timing.split())
                .append(" drawnSplit=").append(drawing.split()).append(" override=").append(splitOverride)
                .append(" follow=").append(drawing.impact()).append(" followOverride=").append(impactOverride)
                .append(" impact=").append(timing.impact()).append(" hidden=").append(timing.occluded() ? timing.end() : -1)
                .append(" end=").append(drawing.end()).append('\n');
        text.append("frame,kind,review,x,y,drawnKind,drawnX,drawnY,tipX,tipY,heads,shafts\n");
        Track.Sample[] drawn = drawing.samples();
        for (int i = 0; i < samples.length; i++) {
            Track.Sample a = samples[i], b = drawn[i];
            text.append(i).append(',').append(a.kind()).append(',').append(a.review() ? 1 : 0).append(',')
                    .append(a.point() == null ? "" : String.format(Locale.US, "%.4f,%.4f", a.point().x(), a.point().y()))
                    .append(a.point() == null ? "," : "").append(',').append(b.kind()).append(',')
                    .append(b.point() == null ? "," : String.format(Locale.US, "%.4f,%.4f", b.point().x(), b.point().y()));
            // Everything the detector saw, so that the line can be drawn again off the device.
            Detector.Result seen = detections.get(i);
            text.append(',').append(seen.tip() == null ? "," : String.format(Locale.US, "%.4f,%.4f", seen.tip().x(), seen.tip().y()));
            text.append(',');
            for (Detector.Hit hit : seen.heads()) {
                text.append(String.format(Locale.US, "%.4f:%.4f:%.2f:%d ", hit.x(), hit.y(), hit.score(), hit.label()));
            }
            text.append(',');
            for (Detector.Hit hit : seen.shafts()) {
                text.append(String.format(Locale.US, "%.4f:%.4f:%.4f:%.4f ", hit.x(), hit.y(), hit.w(), hit.h()));
            }
            text.append('\n');
        }
        var clipboard = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("SwingTrace軌道データ", text));
        android.widget.Toast.makeText(this, "軌道データをコピーしました（" + samples.length + "コマ）",
                android.widget.Toast.LENGTH_LONG).show();
    }

    private void trackSettings() {
        String[] settings = {"このコマからダウンスイングの色にする", "このコマからフォローの色にする",
                "描画終了をこのコマに設定", "切り替え・終了を自動に戻す",
                "バックスイングの色", "ダウンスイングの色", "フォローの色", "線の太さ",
                "フォローで体に隠れた部分の点線  " + (style.dashed() ? "オン" : "オフ"), "手動の修正をすべて消す（" + (corrections.size() + excluded.size()) + "コマ）", "軌道データをコピー（確認用）"};
        new AlertDialog.Builder(this).setTitle("軌道の設定（" + versionName() + "）").setItems(settings, (dialog, choice) -> {
            switch (choice) {
                case 0 -> splitOverride = Math.max(0, frame - 1);
                case 1 -> {
                    if (drawing.split() < 0 || frame - 1 <= drawing.split()) {
                        status.setText("フォローの色は、ダウンスイングの色に変わったあとのコマで設定してください。");
                        return;
                    }
                    impactOverride = frame - 1;
                }
                case 2 -> endOverride = frame;
                case 3 -> { splitOverride = -1; impactOverride = -1; endOverride = -1; }
                case 4, 5, 6 -> { chooseColor(choice - 4); return; }
                case 7 -> { chooseWidth(); return; }
                case 8 -> style = style.dashed(!style.dashed());
                case 9 -> { clearCorrections(); return; }
                case 10 -> { copyTrackData(); return; }
                default -> throw new IllegalStateException();
            }
            updateDrawing();
            refreshRangeLimit();
            refreshReview();
        }).setNegativeButton("閉じる", null).show();
    }

    private void chooseColor(int phase) {
        String[] titles = {"バックスイングの色", "ダウンスイングの色", "フォローの色"};
        new AlertDialog.Builder(this).setTitle(titles[phase])
                .setItems(COLOR_LABELS, (dialog, choice) -> {
                    style = style.color(phase, COLORS[choice]);
                    updateDrawing();
                    refreshReview();
                }).show();
    }

    private void chooseWidth() {
        int[] widths = {2, 4, 6, 8, 12, 16};
        String[] names = {"2 px", "4 px", "6 px", "8 px", "12 px", "16 px"};
        new AlertDialog.Builder(this).setTitle("線の太さ（短辺1,080 px換算）")
                .setItems(names, (dialog, choice) -> {
                    style = style.width(widths[choice]);
                    updateDrawing();
                    refreshReview();
                }).show();
    }

    private void chooseOutput() {
        if (drawing.lastTraceFrame() < 0 && shaft == null) {
            status.setText("軌道の描画範囲に線がありません。ヘッド位置か、軌道の描画終了コマを調整してください。");
            return;
        }
        String[] items = {"縮小（" + clip.width + " × " + clip.height + "）",
                "元の解像度（" + clip.originalWidth + " × " + clip.originalHeight + "）", "縮小（互換モード）"};
        new AlertDialog.Builder(this).setTitle("書き出す解像度").setItems(items, (d, index) -> {
            Clip input = clip;
            Track.Drawing overlay = drawing;
            runJob("軌道付きMP4を作成しています…", () ->
                    VideoOutput.render(input, overlay, index == 1, index == 2, this::updateProgress), result -> {
                preview = result;
                operation = "";
                showVideo();
            });
        }).setNegativeButton("戻る", null).show();
    }

    private void showVideo() {
        if (preview == null) return;
        releaseFrameView();
        LinearLayout layout = column(0);
        layout.setBackgroundColor(Color.BLACK);
        var area = new FrameLayout(this);
        player = new VideoView(this);
        player.setContentDescription("軌道付きMP4の確認動画");
        area.addView(player, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        layout.addView(area, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout panel = column(10);
        panel.setBackgroundColor(BACKGROUND);
        var title = label("確認動画   " + preview.width() + " × " + preview.height(), 15, TEXT);
        panel.addView(title);
        Button save = button("MP4を保存", true, () -> saveVideo());
        actions(panel, button("編集へ戻る", false, this::closeVideo), save);
        Button exit = button("全画面を解除", false, () -> {
            restoreBars();
            panel.setVisibility(View.VISIBLE);
            area.findViewWithTag("exit-fullscreen").setVisibility(View.GONE);
        });
        exit.setTag("exit-fullscreen");
        var exitPosition = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        exitPosition.setMargins(dp(12), dp(12), dp(12), dp(12));
        area.addView(exit, exitPosition);
        exit.setVisibility(View.GONE);
        actions(panel, button("全画面", false, () -> {
            fullscreen = true;
            panel.setVisibility(View.GONE);
            exit.setVisibility(View.VISIBLE);
            if (android.os.Build.VERSION.SDK_INT >= 30 && getWindow().getInsetsController() != null) {
                WindowInsetsController controller = getWindow().getInsetsController();
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                controller.hide(WindowInsets.Type.systemBars());
            } else {
                getWindow().getDecorView().setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION);
            }
        }), button("終了", false, this::confirmEndSession));
        status = label("", 14, ACCENT);
        add(panel, status, 3);
        layout.addView(panel);
        setContentView(layout);
        MediaController controller = new MediaController(this);
        player.setMediaController(controller);
        player.setVideoURI(Uri.fromFile(preview.file()));
        player.setOnErrorListener((media, what, extra) -> {
            status.setText("この端末で確認動画を再生できませんでした。");
            return true;
        });
        player.start();
    }

    private void saveVideo() {
        if (busy || preview == null) return;
        VideoOutput.Preview result = preview;
        busy = true;
        status.setText("保存しています…");
        worker.submit(() -> {
            try {
                VideoOutput.save(this, result);
                runOnUiThread(() -> { if (!destroyed) status.setText("保存しました  ·  Movies/SwingTrace"); });
            } catch (Exception error) {
                runOnUiThread(() -> { if (!destroyed) status.setText("保存できませんでした。 " + describe(error)); });
            } finally {
                runOnUiThread(() -> busy = false);
            }
        });
    }

    private void closeVideo() {
        if (busy) return;
        clearPreview();
        showEditor();
    }

    private void clearPreview() {
        if (player != null) {
            player.stopPlayback();
            player = null;
        }
        if (preview != null) {
            preview.file().delete();
            preview = null;
        }
        restoreBars();
    }

    private void restoreBars() {
        if (!fullscreen) return;
        fullscreen = false;
        View decor = getWindow().getDecorView();
        WindowInsetsController controller = android.os.Build.VERSION.SDK_INT >= 30
                ? decor.getWindowInsetsController() : null;
        if (controller != null) controller.show(WindowInsets.Type.systemBars());
        else decor.setSystemUiVisibility(0);
    }

    @Override public void onBackPressed() {
        if (preview != null && fullscreen && player != null) {
            View exit = ((FrameLayout) player.getParent()).findViewWithTag("exit-fullscreen");
            exit.performClick();
        } else if (preview != null) closeVideo();
        else if (busy) new AlertDialog.Builder(this).setMessage("処理を中止しますか？")
                .setNegativeButton("続ける", null).setPositiveButton("中止", (dialog, choice) -> cancelJob()).show();
        else if (shaftPlacement.active() || shaftPlacement.adjusting()) {
            shaftPlacement.cancel();
            refreshReview();
        } else super.onBackPressed();
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration configuration) {
        super.onConfigurationChanged(configuration);
        if (!busy && preview == null) showEditor();
    }

    @Override protected void onPause() {
        super.onPause();
        if (player != null && player.isPlaying()) player.pause();
    }

    @Override protected void onStop() {
        saveSession();
        super.onStop();
    }

    @Override protected void onDestroy() {
        destroyed = true;
        worker.shutdownNow();
        frameWorker.shutdownNow();
        clearPreview();
        releaseFrameView();
        super.onDestroy();
    }

    private interface Work<T> { T run() throws Exception; }
    private interface Done<T> { void run(T result); }

    private <T> void runJob(String message, Work<T> work, Done<T> done) {
        if (busy) return;
        busy = true;
        cancelling = false;
        operation = message;
        showEditor();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        worker.submit(() -> {
            activeJobThread = Thread.currentThread();
            T result = null;
            String problem = "";
            try {
                if (cancelling || destroyed) throw new InterruptedException();
                result = work.run();
                VideoOutput.checkCancelled();
            } catch (InterruptedException cancelled) {
                problem = "処理を中止しました。";
            } catch (Exception | LinkageError | OutOfMemoryError error) {
                problem = "処理できませんでした。 " + describe(error);
            } finally {
                activeJobThread = null;
                Thread.interrupted();
            }
            T value = result;
            String failure = problem;
            runOnUiThread(() -> {
                busy = false;
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                if (destroyed || cancelling || !failure.isEmpty()) {
                    if (value instanceof VideoOutput.Preview discarded) discarded.file().delete();
                    if (!destroyed) {
                        operation = cancelling ? "処理を中止しました。" : failure;
                        showEditor();
                    }
                    return;
                }
                done.run(value);
            });
        });
    }

    private void cancelJob() {
        if (!busy) return;
        cancelling = true;
        status.setText("中止しています…");
        Thread active = activeJobThread;
        if (active != null) active.interrupt();
    }

    private void updateProgress(String message, int percent) {
        runOnUiThread(() -> {
            if (destroyed || !busy || cancelling) return;
            status.setText(message);
            progress.setProgress(percent);
        });
    }

    private static String describe(Throwable error) {
        String message = error.getLocalizedMessage();
        return error instanceof OutOfMemoryError ? "メモリ不足です。短い動画で高速モードをお試しください。"
                : message == null || message.trim().isEmpty() ? error.getClass().getSimpleName() : message;
    }

    private void releaseFrameView() {
        frameRequest.incrementAndGet();
        if (frameView != null) {
            frameView.setBitmap(null, -1);
            frameView = null;
        }
    }

    private final class FrameView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final RectF rect = new RectF();
        private Bitmap bitmap;
        private int bitmapIndex = -1;
        private Track.Drawing lastDrawing;
        private Track.Renderer renderer;
        private boolean draggingShaft;
        private boolean placingShaft, movedShaft;
        private float shaftDownX, shaftDownY;
        private Track.Point shaftAnchor;
        private final ScaleGestureDetector pinch;
        private final int touchSlop;
        private boolean multiTouch, dragged, shaftGesture;
        private float downX, downY, previousX, previousY, scaleFocusX, scaleFocusY;

        FrameView() {
            super(MainActivity.this);
            setBackgroundColor(Color.BLACK);
            setContentDescription("確認コマ。ピンチで拡大し、タップでクラブヘッド位置を修正");
            touchSlop = ViewConfiguration.get(MainActivity.this).getScaledTouchSlop();
            pinch = new ScaleGestureDetector(MainActivity.this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScaleBegin(ScaleGestureDetector detector) {
                    scaleFocusX = detector.getFocusX();
                    scaleFocusY = detector.getFocusY();
                    return true;
                }

                @Override public boolean onScale(ScaleGestureDetector detector) {
                    float x = detector.getFocusX(), y = detector.getFocusY();
                    previewZoom.zoom(detector.getScaleFactor(), scaleFocusX, scaleFocusY, x, y);
                    scaleFocusX = x;
                    scaleFocusY = y;
                    zoomChanged();
                    return true;
                }
            });
            pinch.setQuickScaleEnabled(false);
        }

        void setBitmap(Bitmap replacement, int index) {
            Bitmap old = bitmap;
            bitmap = replacement;
            bitmapIndex = index;
            if (old != null && old != replacement) old.recycle();
            updateZoomSize();
        }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            updateZoomSize();
        }

        private void updateZoomSize() {
            if (bitmap == null) {
                rect.setEmpty();
                invalidate();
                return;
            }
            previewZoom.size(getWidth(), getHeight(), bitmap.getWidth(), bitmap.getHeight());
            zoomChanged();
        }

        private void zoomChanged() {
            var area = previewZoom.bounds();
            rect.set(area.left(), area.top(), area.left() + area.width(), area.top() + area.height());
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (bitmap == null) return;
            paint.setAlpha(255);
            canvas.drawBitmap(bitmap, null, rect, paint);
            if (lastDrawing != drawing) {
                renderer = new Track.Renderer(drawing);
                lastDrawing = drawing;
            }
            Track.Shaft adjusted = shaftPlacement.draft();
            renderer.draw(canvas, rect, bitmapIndex, adjusted == null ? shaft : adjusted);
            if (adjusted != null && bitmapIndex == adjusted.start()) {
                markShaftPoint(canvas, adjusted.first(), 0xff52e3ff);
                markShaftPoint(canvas, adjusted.second(), 0xffffdf3e);
            } else {
                Track.Point head = drawing.samples()[bitmapIndex].point();
                if (head != null && head.inside()) mark(canvas, head, drawing.samples()[bitmapIndex].kind() == Track.Kind.MANUAL
                        ? 0xff52e3ff : ACCENT);
            }
            if (shaftPlacement.active() && bitmapIndex == frame) {
                Track.Point first = shaftPlacement.first();
                if (first != null) markShaftPoint(canvas, first, 0xff52e3ff);
            }
        }

        private void markShaftPoint(Canvas canvas, Track.Point point, int color) {
            float x = rect.left + point.x() * rect.width(), y = rect.top + point.y() * rect.height();
            paint.setColor(Color.BLACK);
            canvas.drawCircle(x, y, dp(9), paint);
            paint.setColor(color);
            canvas.drawCircle(x, y, dp(7), paint);
        }

        private void mark(Canvas canvas, Track.Point point, int color) {
            paint.setColor(Color.BLACK);
            float x = rect.left + point.x() * rect.width(), y = rect.top + point.y() * rect.height();
            canvas.drawCircle(x, y, dp(5), paint);
            paint.setColor(color);
            canvas.drawCircle(x, y, dp(3), paint);
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            float x = event.getX(), y = event.getY();
            if (action == MotionEvent.ACTION_DOWN) {
                if (bitmapIndex != frame || !rect.contains(x, y)) return false;
                multiTouch = dragged = shaftGesture = false;
                downX = previousX = x;
                downY = previousY = y;
                if (previewZoom.enlarged()) getParent().requestDisallowInterceptTouchEvent(true);
                if (shaftPlacement.active() || shaftPlacement.adjusting()) shaftGesture = adjustShaftTouch(event);
            } else if (event.getPointerCount() > 1 && !multiTouch) {
                multiTouch = true;
                getParent().requestDisallowInterceptTouchEvent(true);
                if (shaftGesture) {
                    shaftPlacement.endDrag(shaft, false);
                    draggingShaft = placingShaft = shaftGesture = false;
                }
            }

            pinch.onTouchEvent(event);
            if (multiTouch) return true;
            if (shaftGesture && action != MotionEvent.ACTION_DOWN) return adjustShaftTouch(event);
            if (action == MotionEvent.ACTION_MOVE) {
                if (Math.hypot(x - downX, y - downY) > touchSlop) dragged = true;
                if (dragged && previewZoom.enlarged()) {
                    previewZoom.pan(x - previousX, y - previousY);
                    zoomChanged();
                }
                previousX = x;
                previousY = y;
            } else if (action == MotionEvent.ACTION_UP && !dragged && bitmapIndex == frame && rect.contains(x, y)
                    && !shaftPlacement.active() && !shaftPlacement.adjusting()) {
                performClick();
                onFramePoint(previewZoom.bounds().imagePoint(x, y));
            }
            return true;
        }

        private boolean adjustShaftTouch(MotionEvent event) {
            float x = event.getX(), y = event.getY();
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    if (bitmapIndex != frame || rect.isEmpty() || !rect.contains(x, y)) return false;
                    Track.Shaft adjusted = shaftPlacement.draft();
                    Track.Point first = adjusted == null ? shaftPlacement.first() : adjusted.first();
                    Track.Point second = adjusted == null ? null : adjusted.second();
                    double head = first == null ? Double.POSITIVE_INFINITY : pixelDistance(x, y, first);
                    double grip = second == null ? Double.POSITIVE_INFINITY : pixelDistance(x, y, second);
                    draggingShaft = Math.min(head, grip) <= dp(28) && shaftPlacement.beginDrag(bitmapIndex, head <= grip);
                    placingShaft = shaftPlacement.active();
                    shaftAnchor = head <= grip ? first : second;
                    shaftDownX = x;
                    shaftDownY = y;
                    movedShaft = false;
                    if (draggingShaft || placingShaft) getParent().requestDisallowInterceptTouchEvent(true);
                    return draggingShaft || placingShaft;
                }
                case MotionEvent.ACTION_MOVE -> {
                    moveShaftGesture(x, y);
                    return draggingShaft || placingShaft;
                }
                case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!draggingShaft && !placingShaft) return false;
                    boolean released = event.getActionMasked() == MotionEvent.ACTION_UP;
                    if (released) moveShaftGesture(x, y);
                    if (draggingShaft) {
                        Track.Shaft adjusted = shaftPlacement.endDrag(shaft, released && movedShaft);
                        if (!java.util.Objects.equals(shaft, adjusted)) setShaft(adjusted);
                    }
                    draggingShaft = false;
                    boolean tap = placingShaft && released && !movedShaft && rect.contains(x, y) && bitmapIndex == frame;
                    placingShaft = false;
                    if (tap) {
                        performClick();
                        onFramePoint(new Track.Point((x - rect.left) / rect.width(), (y - rect.top) / rect.height()));
                    } else refreshReview();
                    return true;
                }
                default -> { return draggingShaft || placingShaft; }
            }
        }

        private void moveShaftGesture(float x, float y) {
            float dx = x - shaftDownX, dy = y - shaftDownY;
            if (Math.hypot(dx, dy) > dp(5)) movedShaft = true;
            if (draggingShaft && movedShaft) {
                shaftPlacement.drag(shaftAnchor.plus(new Track.Point(dx / rect.width(), dy / rect.height())).clip());
                invalidate();
            }
        }

        private double pixelDistance(float x, float y, Track.Point point) {
            return Math.hypot(x - rect.left - point.x() * rect.width(), y - rect.top - point.y() * rect.height());
        }

        @Override public boolean performClick() { super.performClick(); return true; }
    }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private LinearLayout column(int padding) {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int space = dp(padding);
        layout.setPadding(space, space, space, space);
        return layout;
    }

    private void add(LinearLayout layout, View view, int gap) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(gap);
        layout.addView(view, params);
    }

    private void actions(LinearLayout layout, Button a, Button b) {
        LinearLayout row = new LinearLayout(this);
        LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, -2, 1);
        left.rightMargin = dp(4);
        row.addView(a, left);
        row.addView(b, new LinearLayout.LayoutParams(0, -2, 1));
        add(layout, row, 5);
    }

    private TextView label(String text, int size, int color) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private Button button(String text, boolean primary, Runnable action) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(text);
        button.setTextSize(14);
        button.setTextColor(primary ? 0xff102821 : TEXT);
        button.setMinHeight(dp(48));
        button.setPadding(dp(8), dp(8), dp(8), dp(8));
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(primary ? ACCENT : PANEL);
        shape.setCornerRadius(dp(8));
        if (!primary) shape.setStroke(dp(1), 0xff41616a);
        button.setBackground(new android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(primary ? 0x27000000 : 0x30ffffff), shape, null));
        button.setOnClickListener(view -> { if (!busy || "中止".equals(text)) action.run(); });
        return button;
    }
}
