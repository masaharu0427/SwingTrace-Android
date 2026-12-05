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
    private static final String PREF_BACKGROUND = "background_filter";
    private static final int BACKGROUND = 0xff101c21, PANEL = 0xff20363e;
    private static final int TEXT = 0xffeff7f6, MUTED = 0xffbfd2d4, ACCENT = 0xff68e5bd;
    private static final int BLUE = 0xff127eff, RED = 0xffff3024;
    private static final int[] MODES = {480, 640, 896, 640, 480};
    private static final int COMPATIBLE_MODE = 3;
    private static final int HYBRID_MODE = 4;
    private static final String[] MODE_LABELS = {"高速", "標準", "高精度（未検出を再解析）",
            "標準（互換読み込み）", "時短（AI＋コマ間追跡）"};
    private static final int[] COLORS = {BLUE, RED, 0xff23de65, 0xffffdf3e, 0xffffffff, 0xffff63c7};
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
    /** AI result with manual taps, before the taps are joined into curves. */
    private Track.Sample[] estimated;
    private Track.Drawing drawing;
    private Track.Shaft shaft;
    private final ShaftPlacement shaftPlacement = new ShaftPlacement();
    private Track.Style style = new Track.Style(BLUE, RED, 4);
    private int mode = HYBRID_MODE, frame, splitOverride = -1, endOverride = -1;
    private boolean busy;
    private volatile boolean cancelling;
    private volatile boolean destroyed;
    private volatile Thread activeJobThread;
    // Timing details shown after analysis. They are written by the worker thread only.
    private volatile boolean secondPass;
    private long readNanos;
    // Hybrid mode: AI calls at segment ends versus AI calls that fill in a failed segment.
    private int segments, failedSegments, anchorCalls, anchorInferences, middleCalls, middleInferences;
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
        getWindow().setStatusBarColor(BACKGROUND);
        getWindow().setNavigationBarColor(BACKGROUND);
        Detector.backgroundEnabled = getPreferences(MODE_PRIVATE).getBoolean(PREF_BACKGROUND, true);
        ManualCurve.smoothing = Math.max(0, Math.min(3, getPreferences(MODE_PRIVATE).getInt(PREF_SMOOTHING, 2)));
        ManualCurve.maxGapSeconds = ManualCurve.GAP_CHOICES[
                Math.max(0, Math.min(3, getPreferences(MODE_PRIVATE).getInt(PREF_GAP, 1)))];
        showEditor();
        // Only a fresh launch opens a shared video; a recreated activity keeps its session.
        Uri incoming = state == null ? incomingVideo(getIntent()) : null;
        if (incoming != null) openSharedVideo(incoming);
        else restoreSession();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        Uri incoming = incomingVideo(intent);
        if (incoming == null) return;
        if (busy) {
            if (status != null) status.setText("処理中のため受け取った動画を開けません。終了後に共有し直してください。");
            return;
        }
        openSharedVideo(incoming);
    }

    /** Video sent by GolfAutoCapture (ACTION_VIEW) or shared from Photos (ACTION_SEND). */
    @SuppressWarnings("deprecation") // The typed getParcelableExtra needs API 33; minSdk is 29.
    private static Uri incomingVideo(Intent intent) {
        if (intent == null) return null;
        if (Intent.ACTION_VIEW.equals(intent.getAction())) return intent.getData();
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            return intent.getParcelableExtra(Intent.EXTRA_STREAM);
        }
        return null;
    }

    /** Opens a shared video the same way as a picked one, discarding a stored session that was not loaded. */
    private void openSharedVideo(Uri uri) {
        clearPreview(); // Leave the MP4 check screen; an unsaved check video is discarded.
        DetectionCache staleCache = null;
        Uri staleUri = null;
        if (clip == null) {
            String encoded = getPreferences(MODE_PRIVATE).getString(PREF_SESSION, "");
            if (!encoded.isEmpty()) {
                try {
                    SessionState stored = SessionState.parse(encoded);
                    staleCache = new DetectionCache(getFilesDir(), stored.id());
                    staleUri = Uri.parse(stored.uri());
                } catch (org.json.JSONException | IllegalArgumentException ignored) {}
            }
        }
        openVideo(uri, staleCache, staleUri);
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
            int limit = clip.frameCount - 1;
            frame = Math.min(limit, Math.max(0, saved.frame()));
            if (restored.results.size() == clip.frameCount) {
                detections = restored.results;
                shaft = saved.shaft();
                splitOverride = Math.max(-1, Math.min(limit, saved.split()));
                endOverride = Math.max(-1, Math.min(limit, saved.end()));
                corrections.putAll(saved.corrections());
                excluded.addAll(saved.excluded());
                refreshCorrections();
                operation = "前回の解析結果を復元しました。";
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
                    splitOverride, endOverride, style, shaft, corrections, excluded);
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
        stopPlayback();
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
            add(content, button("動かない背景の除外  " + (Detector.backgroundEnabled ? "オン" : "オフ"),
                    false, this::toggleBackground), 4);
            if (samples == null) {
                String action = canResumeAnalysis() ? "解析を再開する" : "自動追跡する";
                add(content, button("手動で点を打つ（自動追跡なし）", true, this::startManual), 5);
                add(content, button(action, false, this::analyze), 5);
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
                if (fromUser && !changingSlider) { stopPlayback(); showFrame(value); }
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        add(content, slider, 4);
        timeline = new TimelineView();
        content.addView(timeline, new LinearLayout.LayoutParams(-1, dp(16)));
        add(content, label("帯の色　水色：手動（打った点を結ぶ線）　灰：自動（AI）　白い印：打った点　赤：除外　橙：描画終了",
                12, MUTED), 2);
        add(content, button("プレビューの拡大を戻す", false, () -> {
            previewZoom.reset();
            if (frameView != null) frameView.zoomChanged();
        }), 4);
        playButton = button("▶ 再生", false, this::togglePlayback);
        Button speedButton = button("速さ  " + PLAY_LABELS[playSpeed], false, null);
        speedButton.setOnClickListener(v -> {
            playSpeed = (playSpeed + 1) % PLAY_RATES.length;
            speedButton.setText("速さ  " + PLAY_LABELS[playSpeed]);
        });
        actions(content, playButton, speedButton);
        actions(content, button("◀ 1コマ", false, () -> { stopPlayback(); showFrame(frame - 1); }),
                button("1コマ ▶", false, () -> { stopPlayback(); showFrame(frame + 1); }));
        undoButton = button("↶ 元に戻す", false, () -> undo(true));
        redoButton = button("↷ やり直す", false, () -> undo(false));
        actions(content, undoButton, redoButton);
        refreshUndo();
        actions(content, button("前の要確認", false, () -> skipReview(-1)),
                button("次の要確認", false, () -> skipReview(1)));
        TextView hint = label("一時停止中にヘッドをタップすると点が入ります。点どうしの間が「点をつなぐ間隔」（初期1秒）以内なら、"
                + "その区間はAIを使わず点を結ぶ線になり（帯が水色）、両端はAIの線につながります。"
                + "点はドラッグで動かせます。2本指で拡大・縮小。", 13, MUTED);
        add(content, hint, 5);
        buildPointEditor(content);
        actions(content, button("このコマを除外", false, () -> {
            remember();
            corrections.remove(frame);
            excluded.add(frame);
            refreshCorrections();
        }), button("このコマの修正を戻す", false, () -> {
            remember();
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
        return mode == HYBRID_MODE ? cache.hasHybridCheckpoint(clip.frameCount)
                : cache.hasCheckpoint(MODES[mode], mode != COMPATIBLE_MODE, clip.frameCount);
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
        endOverride = -1;
        undoStack.clear();
        redoStack.clear();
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
        openVideo(data.getData(), null, null);
    }

    private void openVideo(Uri uri, DetectionCache staleCache, Uri staleUri) {
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException unsupported) {
            android.util.Log.w("SwingTrace", "This provider could not persist access to the video", unsupported);
        }
        runJob("動画を読み込んでいます…", () -> new Clip(this, uri), selected -> {
            Uri previous = clip == null ? staleUri : clip.uri;
            DetectionCache oldCache = clip == null ? staleCache : cache;
            sessionId = java.util.UUID.randomUUID().toString();
            cache = new DetectionCache(getFilesDir(), sessionId);
            clip = selected;
            clipName = displayName(uri);
            resetVideoEdits();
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

    /** Nets, power lines and poles never move; on by default, off for plain backgrounds. */
    private void toggleBackground() {
        if (busy) return;
        Detector.backgroundEnabled = !Detector.backgroundEnabled;
        getPreferences(MODE_PRIVATE).edit().putBoolean(PREF_BACKGROUND, Detector.backgroundEnabled).apply();
        operation = samples == null
                ? "動かない背景の除外を" + (Detector.backgroundEnabled ? "オン" : "オフ") + "にしました。次の解析から反映します。"
                : "次に解析する動画から反映します（この動画に反映するには動画を選び直してください）。";
        showEditor();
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

    // Undo / redo of every change to taps, exclusions and the colour switch / draw end.
    private record Edit(java.util.Map<Integer, Track.Point> corrections, java.util.Set<Integer> excluded,
                        int split, int end) {}
    private final java.util.ArrayDeque<Edit> undoStack = new java.util.ArrayDeque<>();
    private final java.util.ArrayDeque<Edit> redoStack = new java.util.ArrayDeque<>();
    private Button undoButton, redoButton;

    private Edit snapshot() {
        return new Edit(new java.util.HashMap<>(corrections), new java.util.HashSet<>(excluded), splitOverride, endOverride);
    }

    /** Call before changing taps, exclusions or overrides. */
    private void remember() {
        undoStack.push(snapshot());
        while (undoStack.size() > 100) undoStack.removeLast();
        redoStack.clear();
        refreshUndo();
    }

    private void undo(boolean back) {
        var from = back ? undoStack : redoStack;
        var to = back ? redoStack : undoStack;
        if (from.isEmpty()) return;
        stopPlayback();
        to.push(snapshot());
        Edit edit = from.pop();
        corrections.clear();
        corrections.putAll(edit.corrections());
        excluded.clear();
        excluded.addAll(edit.excluded());
        splitOverride = edit.split();
        endOverride = edit.end();
        if (!corrections.containsKey(selectedPoint)) selectedPoint = -1;
        refreshCorrections();
        refreshRangeLimit();
        if (!editingPoints) setEditingPoints(false);
        status.setText(back ? "1つ前の状態に戻しました。" : "やり直しました。");
        refreshUndo();
    }

    private void refreshUndo() {
        if (undoButton != null) undoButton.setEnabled(!undoStack.isEmpty());
        if (redoButton != null) redoButton.setEnabled(!redoStack.isEmpty());
        if (undoButton != null) undoButton.setAlpha(undoStack.isEmpty() ? .4f : 1);
        if (redoButton != null) redoButton.setAlpha(redoStack.isEmpty() ? .4f : 1);
    }

    // Point editing: all manual taps are shown on the preview together with the whole line, and
    // each can be dragged like an anchor in a drawing program.
    private boolean editingPoints;
    private int selectedPoint = -1;
    private Button editPointsButton;
    private LinearLayout pointPanel;

    private void buildPointEditor(LinearLayout content) {
        editPointsButton = button("", false, () -> setEditingPoints(!editingPoints));
        add(content, editPointsButton, 5);
        pointPanel = column(0);
        pointPanel.addView(label("点をドラッグして位置を調整。点をタップするとそのコマへ移動して選択。"
                + "編集中はタップで新しい点は打てません。", 13, MUTED));
        actions(pointPanel, button("◀ 前の点", false, () -> stepPoint(-1)),
                button("次の点 ▶", false, () -> stepPoint(1)));
        actions(pointPanel, button("選んだ点を削除", false, this::deleteSelectedPoint),
                button("すべての点を消す", false, this::deleteAllPoints));
        add(content, pointPanel, 4);
        setEditingPoints(editingPoints);
    }

    private void setEditingPoints(boolean on) {
        stopPlayback();
        editingPoints = on;
        if (!on) selectedPoint = -1;
        if (editPointsButton != null) editPointsButton.setText(on ? "点の編集を終える"
                : "打った点をまとめて表示・調整（" + corrections.size() + "点）");
        if (pointPanel != null) pointPanel.setVisibility(on ? View.VISIBLE : View.GONE);
        if (frameView != null) frameView.invalidate();
    }

    private void selectPoint(int pointFrame) {
        selectedPoint = pointFrame;
        showFrame(pointFrame);
        if (frameView != null) frameView.invalidate();
    }

    private void stepPoint(int step) {
        if (corrections.isEmpty()) { status.setText("打った点がありません。"); return; }
        var frames = new java.util.TreeSet<>(corrections.keySet());
        int from = selectedPoint >= 0 ? selectedPoint : frame;
        Integer target = step > 0 ? frames.higher(from) : frames.lower(from);
        if (target == null) target = step > 0 ? frames.first() : frames.last();
        selectPoint(target);
    }

    private void deleteSelectedPoint() {
        if (selectedPoint < 0 || !corrections.containsKey(selectedPoint)) {
            status.setText("点をタップして選んでから削除してください。");
            return;
        }
        remember();
        corrections.remove(selectedPoint);
        selectedPoint = -1;
        pointsChanged();
    }

    private void deleteAllPoints() {
        if (corrections.isEmpty()) return;
        new AlertDialog.Builder(this).setMessage("打った点 " + corrections.size() + " 点をすべて消しますか？")
                .setNegativeButton("戻る", null).setPositiveButton("消す", (d, w) -> {
                    remember();
                    corrections.clear();
                    selectedPoint = -1;
                    pointsChanged();
                }).show();
    }

    private void pointsChanged() {
        refreshCorrections();
        if (editPointsButton != null && !editingPoints) setEditingPoints(false);
    }

    /** Opens the frame editor without AI: every head position comes from the user's taps. */
    private void startManual() {
        Clip input = clip;
        DetectionCache storage = cache;
        runJob("手動モードを準備しています…", () -> {
            var empty = new ArrayList<Detector.Result>(input.frameCount);
            for (int i = 0; i < input.frameCount; i++) empty.add(new Detector.Result(List.of(), null));
            saveResults(storage, "result", input.frameCount, empty);
            return empty;
        }, empty -> {
            detections = empty;
            undoStack.clear();
            redoStack.clear();
            corrections.clear();
            excluded.clear();
            splitOverride = -1;
            endOverride = -1;
            shaftPlacement.cancel();
            refreshCorrections();
            frame = 0;
            saveSession();
            operation = "手動モード：再生・コマ送りでヘッドの位置を確認し、タップして点を打ってください。";
            showEditor();
        });
    }

    private void analyze() {
        Clip input = clip;
        DetectionCache storage = cache;
        int size = MODES[mode];
        boolean hybrid = mode == HYBRID_MODE;
        boolean resumeCompatible = storage != null && storage.hasCheckpoint(size, false, input.frameCount);
        boolean useSequentialReader = mode != COMPATIBLE_MODE && !resumeCompatible;
        long started = android.os.SystemClock.elapsedRealtime();
        runJob("SwingTraceモデルを読み込んでいます…", () -> {
            Detector.resetStats();
            readNanos = 0;
            secondPass = false;
            segments = failedSegments = anchorCalls = anchorInferences = middleCalls = middleInferences = 0;
            framePairs = identicalPairs = 0;
            FrameTracking.resetStats();
            Analysis analysis = hybrid ? analyzeHybrid(input, storage)
                    : new Analysis(analyzeClip(input, storage, size, useSequentialReader), false);
            VideoOutput.checkCancelled();
            if (saveResults(storage, "result", input.frameCount, analysis.results)) storage.clear(true);
            return analysis;
        }, found -> {
            detections = found.results;
            undoStack.clear();
            redoStack.clear();
            corrections.clear();
            excluded.clear();
            splitOverride = -1;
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
            if (Detector.backgroundRejected > 0) operation += String.format(Locale.JAPAN,
                    "\n電線など動かない背景をヘッド候補から除外 %d件", Detector.backgroundRejected);
            showEditor();
        });
    }

    private List<Detector.Result> analyzeClip(Clip input, DetectionCache storage, int size,
                                              boolean useSequentialReader) throws Exception {
        try (Detector detector = new Detector(this)) {
            List<Detector.Result> detected;
            boolean sequential = useSequentialReader;
            try {
                prepareBackground(input, detector, sequential, false);
                detected = scan(input, storage, detector, size, sequential, true, null);
            } catch (Clip.SequentialReadFailure retry) {
                VideoOutput.checkCancelled();
                updateProgress("互換モードでコマを読み込んでいます…", 0);
                prepareBackground(input, detector, false, false);
                detected = scan(input, storage, detector, size, false, true, null);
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
                    List<Detector.Result> repaired = scan(input, storage, detector, retrySize, false, false, repair);
                    Track.Quality repairedQuality = traceQuality(input, repaired);
                    if (repairedQuality.usable(input.width, input.height)) return repaired;
                    if (repairedQuality.betterThan(quality)) {
                        detected = repaired;
                        quality = repairedQuality;
                    }
                }
                List<Detector.Result> retried = scan(input, storage, detector, retrySize, false, false, null);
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

    private record Analysis(List<Detector.Result> results, boolean standardFallback) {}

    /**
     * Gives the detector the clip's first frame, read the same way as the scan that follows,
     * so wires and poles that never move can be told apart from the head. Optional: if the
     * frame cannot be read, analysis continues without this check.
     */
    private void prepareBackground(Clip input, Detector detector, boolean sequential, boolean batched)
            throws InterruptedException {
        if (!Detector.backgroundEnabled || !detector.needsBackground()) return;
        Bitmap first = null;
        try {
            if (batched) {
                try (var reader = new BatchedFrames(input, true)) { first = reader.frame(0); }
            } else {
                try (Clip.FrameReader reader = input.openFrames(input.time(0), sequential, false)) {
                    first = input.readSample(reader, input.time(0), sequential).bitmap();
                }
            }
            detector.useBackground(first);
        } catch (InterruptedException cancelled) {
            throw cancelled;
        } catch (Exception unavailable) {
            android.util.Log.w("SwingTrace", "First frame for the background check was not available", unavailable);
        } finally {
            if (first != null) first.recycle();
        }
    }

    private volatile String lastHybridLoading = "不明";

    private int framePairs, identicalPairs;
    private String lastGraySize = "-";
    private int lastGrayMean = -1;

    private Analysis analyzeHybrid(Clip input, DetectionCache storage) throws Exception {
        List<Detector.Result> quick;
        try (Detector detector = new Detector(this)) {
            prepareBackground(input, detector, false, true);
            quick = scanHybrid(input, storage, detector);
            Track.Quality quality = traceQuality(input, quick);
            if (quality.hasTrace(input.width, input.height)) {
                return new Analysis(recoverImpact(input, detector, quick), false);
            }
            // No automatic standard re-analysis: it took 8 to 13 minutes and rarely helped.
            // Say what the scan saw so a failing video can be diagnosed.
            int found = 0;
            for (Detector.Result result : quick) if (result.confidence() >= .28f) found++;
            if (storage != null) storage.clear(true);
            throw new java.io.IOException(String.format(Locale.JAPAN,
                    "時短追跡でクラブヘッドの連続した軌道を検出できませんでした。%n"
                            + "（診断: ヘッド候補のあるコマ %d / %d、軌道上のヘッド %d、広がり %.0fpx、"
                            + "AI推論 %d回、背景除外 %s・%d件、読み込み %s、"
                            + "コマ間追跡 成功%d/%d（AI弱%d・距離%d・途切れ%d・不一致%d）、同じ画像の連続 %d/%d、"
                            + "パッチ照合 %d回（画面端%d・コントラスト不足%d・類似度不足%d）、画像サイズ %s、平均の明るさ %d）",
                    found, quick.size(), quality.heads(), quality.span(), Detector.inferences,
                    Detector.backgroundEnabled ? (detector.needsBackground() ? "未設定" : "オン") : "オフ",
                    Detector.backgroundRejected, lastHybridLoading,
                    FrameTracking.fillOk, FrameTracking.fillCalls, FrameTracking.failAnchor, FrameTracking.failDistance,
                    FrameTracking.failFollow, FrameTracking.failMismatch, identicalPairs, framePairs,
                    FrameTracking.matchCalls, FrameTracking.nullEdge, FrameTracking.nullContrast, FrameTracking.nullCost,
                    lastGraySize, lastGrayMean)
                    + (Detector.impossibleOutputs > 0
                        ? String.format(Locale.JAPAN, "%nAIの出力異常 %d回", Detector.impossibleOutputs) : ""));
        }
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

    private List<Detector.Result> scanHybrid(Clip input, DetectionCache storage, Detector detector) throws Exception {
        String key = FrameTracking.cacheKey();
        int total = input.frameCount;
        var results = storage == null ? new ArrayList<Detector.Result>(total) : storage.load(key, total);
        if (results.size() == total) return results;
        int first = Math.max(0, results.size() - 1);
        int stride = Math.max(3, Math.min(10, (int) Math.round(input.fps / 6)));
        long savedAt = android.os.SystemClock.elapsedRealtime();
        try (var reader = new BatchedFrames(input, true)) {
            long firstReadStart = System.nanoTime();
            Bitmap initial = reader.frame(first);
            readNanos += System.nanoTime() - firstReadStart;
            FrameTracking.Gray previous;
            try {
                if (results.isEmpty()) results.add(FrameTracking.anchor(detector, initial, false));
                previous = FrameTracking.Gray.from(initial);
            } finally {
                initial.recycle();
            }
            for (int left = first; left < total - 1;) {
                int right = Math.min(left + stride, total - 1);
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
                        // Diagnostic: a reader that hands out the same picture twice breaks frame-to-frame tracking.
                        framePairs++;
                        if (FrameTracking.sameImage(gray[offset - 1], gray[offset])) identicalPairs++;
                        lastGraySize = gray[offset].width() + "×" + gray[offset].height();
                        lastGrayMean = FrameTracking.mean(gray[offset]);
                    }
                    int inferencesBefore = Detector.inferences;
                    Detector.Result end = FrameTracking.anchor(detector, images[images.length - 1], false);
                    anchorCalls++;
                    anchorInferences += Detector.inferences - inferencesBefore;
                    int middleBefore = middleCalls;
                    Detector.Result[] tracked = FrameTracking.between(gray, results.get(left), end, index -> {
                        int before = Detector.inferences;
                        Detector.Result found = FrameTracking.anchor(detector, images[index], true);
                        middleCalls++;
                        middleInferences += Detector.inferences - before;
                        return found;
                    });
                    segments++;
                    if (middleCalls > middleBefore) failedSegments++;
                    // Frame-to-frame tracking does not go through the detector; check it the same way.
                    for (int i = 1; i < tracked.length; i++) results.add(detector.withoutBackground(images[i], tracked[i]));
                } finally {
                    for (Bitmap bitmap : images) if (bitmap != null) bitmap.recycle();
                }
                previous = gray[gray.length - 1];
                left = right;
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - savedAt >= 7_000 || right + 1 == total) {
                    saveResults(storage, key, total, results);
                    savedAt = now;
                }
                String loading = reader.usingBatches() ? "一括読み込み" : "互換読み込み";
                lastHybridLoading = loading;
                updateProgress("時短追跡中（" + loading + "）  " + results.size() + " / " + total + " コマ",
                        results.size() * 99 / total);
            }
        }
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
                                       boolean sequential, boolean adaptive, Repair repair) throws Exception {
        String key = repair == null ? DetectionCache.scanKey(size, sequential, adaptive)
                : "scan-v2-" + size + "-compat-repair-" + repair.source;
        var results = storage == null ? new ArrayList<Detector.Result>(input.frameCount) : storage.load(key, input.frameCount);
        int start = results.size();
        if (start == input.frameCount) return results;
        if (start > 0) updateProgress("前回の " + start + " コマから解析を再開しています…", start * 99 / input.frameCount);
        long lastSaved = android.os.SystemClock.elapsedRealtime();
        int firstRead = repair == null ? start : repair.targets.nextSetBit(start);
        try (Clip.FrameReader reader = firstRead < 0 ? null : input.openFrames(input.time(firstRead), sequential, false)) {
            for (int i = start; i < input.frameCount; i++) {
                VideoOutput.checkCancelled();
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
                if ((i + 1) % 12 == 0 || i + 1 == input.frameCount || now - lastSaved >= 8_000) {
                    saveResults(storage, key, input.frameCount, results);
                    lastSaved = now;
                }
                if (i % 3 == 0 || i + 1 == input.frameCount)
                    updateProgress((secondPass ? "【2回目の解析】" : "")
                                    + (repair == null ? "クラブヘッドを追跡中  " : "不確かな区間を再確認中  ")
                                    + (i + 1) + " / " + input.frameCount + " コマ",
                            (i + 1) * 99 / input.frameCount);
            }
        }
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
        estimated = Track.estimate(detections, corrections, excluded, clip.fps, clip.width, clip.height);
        samples = ManualCurve.fill(estimated, estimated, corrections, excluded, clip.fps);
        updateDrawing();
        refreshReview();
    }

    private void updateDrawing() {
        Track.Timing timing = Track.timing(samples, clip.fps);
        int split = splitOverride >= 0 ? splitOverride : timing.split();
        int end = endOverride >= 0 ? endOverride : samples.length - 1;
        Track.Sample[] displayed = Track.completeDownswing(samples, timing, split, end, clip.fps, clip.width, clip.height);
        displayed = Track.follow(displayed, clip.fps, clip.width, clip.height);
        // Between manual taps close in time, draw the curve through the taps instead of the AI result.
        displayed = ManualCurve.fill(displayed, estimated, corrections, excluded, clip.fps);
        boolean[] breaks = Track.segmentBreaks(displayed, clip.fps, clip.width, clip.height);
        Track.Point[] manualCurve = ManualCurve.curve(displayed.length, corrections, excluded, clip.fps, estimated);
        for (int i = 1; i < breaks.length; i++) {
            if (manualCurve[i - 1] != null && manualCurve[i] != null) breaks[i] = false;
        }
        Track.Point[] trace = TrajectoryFit.smooth(displayed, breaks, split, end, timing.lowPoint(),
                clip.fps, clip.width, clip.height);
        for (int i = 0; i < trace.length; i++) if (manualCurve[i] != null) trace[i] = manualCurve[i];
        drawing = new Track.Drawing(displayed, trace, breaks, split, end, shaft, style);
        saveSession();
    }

    private void refreshReview() {
        if (timeline != null) timeline.invalidate();
        if (counter == null || samples == null) return;
        String state = switch (drawing.samples()[frame].kind()) {
            case HEAD -> !detections.get(frame).heads().isEmpty()
                    && detections.get(frame).heads().get(0).label() == FrameTracking.TRACKED_LABEL
                    ? "コマ間追跡・要確認" : samples[frame].review() ? "AI検出・要確認" : "AI検出";
            case SHAFT -> "シャフトから推定";
            case ESTIMATE, DOWNSWING_ESTIMATE -> "補間";
            case CURVE -> "手動の点を結んだ曲線";
            case MISSING -> "未検出";
            case MANUAL -> "手動修正済み";
            case EXCLUDED -> "除外";
        };
        String note = "";
        if (drawing.end() < frame) note = "\n描画終了（" + (drawing.end() + 1) + "コマ目）より後なので線は描かれません。"
                + "「軌道の設定」→「切り替え・終了を自動に戻す」で解除できます。";
        else if (corrections.containsKey(frame) && drawing.samples()[frame].kind() == Track.Kind.MANUAL
                && ManualCurve.curve(samples.length, corrections, excluded, clip.fps, estimated)[frame] == null)
            note = "\nこの点は前後の点から離れているため、線でつながっていません。間に点を足すか、"
                    + "「軌道の設定」→「点をつなぐ間隔」を広げてください。";
        counter.setText((frame + 1) + " / " + samples.length + " コマ  ·  " + state + note);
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

    // Preview playback in the frame editor. Frames are decoded in order on their own thread and
    // shown at a fixed number of frames per second, independent of the video's frame rate:
    // a 240 fps slow-motion file at 30 frames/s plays like the slow motion in the Photos app.
    private static final double[] PLAY_RATES = {30, 15, 8, 4};
    private static final String[] PLAY_LABELS = {"30コマ/秒", "15コマ/秒", "8コマ/秒", "4コマ/秒"};
    private int playSpeed = 0;
    private volatile boolean playing;
    private Thread playThread;
    private Button playButton;

    private void togglePlayback() {
        if (playing) { stopPlayback(); return; }
        if (frameView == null || samples == null || clip == null) return;
        int last = samples.length - 1;
        int start = frame >= last ? 0 : frame + 1;
        Clip source = clip;
        double rate = PLAY_RATES[playSpeed];
        playing = true;
        if (playButton != null) playButton.setText("‖ 一時停止");
        Thread thread = new Thread(() -> playFrom(source, start, last, rate), "preview-playback");
        playThread = thread;
        thread.start();
    }

    private void playFrom(Clip source, int start, int last, double rate) {
        Clip.FrameReader reader = null;
        boolean sequential = true;
        try {
            try {
                reader = source.openFrames(source.time(start), true, false);
            } catch (Clip.SequentialReadFailure failure) {
                sequential = false;
                reader = source.openFrames(0, false, false);
            }
            long due = android.os.SystemClock.uptimeMillis();
            for (int f = start; f <= last && playing; f++) {
                Clip.Sample sample = source.readSample(reader, source.time(f), sequential);
                due += Math.round(1000 / rate);
                long wait = due - android.os.SystemClock.uptimeMillis();
                if (wait > 0) Thread.sleep(wait);
                else due = android.os.SystemClock.uptimeMillis(); // decoding is slower: do not rush later
                int shown = f;
                Bitmap bitmap = sample.bitmap();
                runOnUiThread(() -> {
                    if (!playing || frameView == null || destroyed) { bitmap.recycle(); return; }
                    showPlayedFrame(shown, bitmap);
                });
            }
        } catch (InterruptedException ignored) {
        } catch (Exception error) {
            runOnUiThread(() -> { if (!destroyed) status.setText("再生できませんでした。コマ送りで確認してください。"); });
        } finally {
            if (reader != null) try { reader.close(); } catch (Exception ignored) {}
            Thread self = Thread.currentThread();
            runOnUiThread(() -> { if (playThread == self) stopPlayback(); });
        }
    }

    private void showPlayedFrame(int shown, Bitmap bitmap) {
        frameRequest.incrementAndGet();
        frame = shown;
        shaftPlacement.onFrameChanged(shown);
        changingSlider = true;
        slider.setProgress(shown);
        changingSlider = false;
        frameView.setBitmap(bitmap, shown);
        refreshReview();
    }

    private void stopPlayback() {
        playing = false;
        Thread thread = playThread;
        playThread = null;
        if (thread != null) thread.interrupt();
        if (playButton != null) playButton.setText("▶ 再生");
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
        stopPlayback();
        if (shaftPlacement.active()) {
            Track.Shaft placed = shaftPlacement.tap(frame, point);
            if (placed != null) {
                setShaft(shaftPlacement.change(shaft, placed));
                shaftPlacement.adjust(placed);
            }
        } else {
            Track.Point existing = corrections.get(frame);
            var area = previewZoom.bounds();
            if (existing != null && Math.hypot((point.x() - existing.x()) * area.width(),
                    (point.y() - existing.y()) * area.height()) > dp(40)) {
                // A stray touch must not throw an existing point across the screen.
                status.setText("このコマには点があります。点をドラッグして動かすか、"
                        + "「このコマの修正を戻す」で消してから打ち直してください。");
                return;
            }
            remember();
            excluded.remove(frame);
            corrections.put(frame, point);
            refreshCorrections();
            if (!editingPoints) setEditingPoints(false);
        }
        refreshReview();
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
        drawing = new Track.Drawing(drawing.samples(), drawing.trace(), drawing.breaks(),
                drawing.split(), drawing.end(), shaft, drawing.style());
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

    private static final String PREF_SMOOTHING = "manual_smoothing";

    private static final String PREF_GAP = "manual_gap";

    private int gapChoice() {
        for (int i = 0; i < ManualCurve.GAP_CHOICES.length; i++)
            if (ManualCurve.GAP_CHOICES[i] == ManualCurve.maxGapSeconds) return i;
        return 1;
    }

    private void chooseGap() {
        new AlertDialog.Builder(this).setTitle("点をつなぐ間隔（動画の時間）")
                .setSingleChoiceItems(ManualCurve.GAP_LABELS, gapChoice(), (dialog, choice) -> {
                    remember();
                    ManualCurve.maxGapSeconds = ManualCurve.GAP_CHOICES[choice];
                    getPreferences(MODE_PRIVATE).edit().putInt(PREF_GAP, choice).apply();
                    dialog.dismiss();
                    refreshCorrections();
                }).setNegativeButton("閉じる", null).show();
    }

    private void chooseSmoothing() {
        new AlertDialog.Builder(this).setTitle("手動の線のなめらかさ")
                .setSingleChoiceItems(ManualCurve.SMOOTHING_LABELS, ManualCurve.smoothing, (dialog, choice) -> {
                    ManualCurve.smoothing = choice;
                    getPreferences(MODE_PRIVATE).edit().putInt(PREF_SMOOTHING, choice).apply();
                    dialog.dismiss();
                    updateDrawing();
                    refreshReview();
                }).setNegativeButton("閉じる", null).show();
    }

    private void trackSettings() {
        String[] settings = {"色切り替えをこのコマに設定", "描画終了をこのコマに設定", "切り替え・終了を自動に戻す",
                "切り替え前の色", "切り替え後の色", "線の太さ",
                "手動の線のなめらかさ  " + ManualCurve.SMOOTHING_LABELS[ManualCurve.smoothing],
                "点をつなぐ間隔  " + ManualCurve.GAP_LABELS[gapChoice()]};
        new AlertDialog.Builder(this).setTitle("軌道の設定").setItems(settings, (dialog, choice) -> {
            if (choice <= 2) remember();
            switch (choice) {
                case 0 -> splitOverride = frame;
                case 1 -> endOverride = frame;
                case 2 -> { splitOverride = -1; endOverride = -1; }
                case 3, 4 -> chooseColor(choice == 3);
                case 5 -> chooseWidth();
                case 6 -> chooseSmoothing();
                case 7 -> chooseGap();
                default -> throw new IllegalStateException();
            }
            updateDrawing();
            refreshRangeLimit();
            refreshReview();
        }).setNegativeButton("閉じる", null).show();
    }

    private void chooseColor(boolean before) {
        new AlertDialog.Builder(this).setTitle(before ? "切り替え前の色" : "切り替え後の色")
                .setItems(COLOR_LABELS, (dialog, choice) -> {
                    style = before ? new Track.Style(COLORS[choice], style.after(), style.width())
                            : new Track.Style(style.before(), COLORS[choice], style.width());
                    updateDrawing();
                    refreshReview();
                }).show();
    }

    private void chooseWidth() {
        int[] widths = {2, 4, 6, 8, 12, 16};
        String[] names = {"2 px", "4 px", "6 px", "8 px", "12 px", "16 px"};
        new AlertDialog.Builder(this).setTitle("線の太さ（短辺1,080 px換算）")
                .setItems(names, (dialog, choice) -> {
                    style = new Track.Style(style.before(), style.after(), widths[choice]);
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
        stopPlayback();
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

    private TimelineView timeline;

    /** Strip under the slider showing, frame by frame, where the line is manual or AI. */
    private final class TimelineView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        TimelineView() {
            super(MainActivity.this);
            setContentDescription("手動と自動の区間");
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (drawing == null || slider == null) return;
            Track.Sample[] rows = drawing.samples();
            int count = rows.length;
            if (count < 2) return;
            float left = slider.getPaddingLeft(), right = getWidth() - slider.getPaddingRight();
            float step = (right - left) / (count - 1), top = dp(4), bottom = getHeight() - dp(4);
            for (int i = 0; i < count; i++) {
                int color = switch (rows[i].kind()) {
                    case MANUAL, CURVE -> 0xff52e3ff;
                    case HEAD -> rows[i].review() ? 0xff4f666c : 0xff8aa3a9;
                    case SHAFT, ESTIMATE, DOWNSWING_ESTIMATE -> 0xff4f666c;
                    case EXCLUDED -> 0xffe05a5a;
                    case MISSING -> 0xff22343a;
                };
                if (excluded.contains(i)) color = 0xffe05a5a;
                paint.setColor(color);
                float x = left + step * i;
                canvas.drawRect(x - step / 2, top, x + step / 2 + .5f, bottom, paint);
            }
            if (drawing.end() < count - 1) {
                float endX = left + step * drawing.end();
                paint.setColor(0xb0101c20);
                canvas.drawRect(endX + step / 2, 0, getWidth(), getHeight(), paint);
                paint.setColor(0xffffa53e);
                canvas.drawRect(endX - dp(1.5f), 0, endX + dp(1.5f), getHeight(), paint);
            }
            paint.setColor(Color.WHITE);
            for (int key : corrections.keySet()) {
                if (key < 0 || key >= count) continue;
                float x = left + step * key;
                canvas.drawRect(x - dp(1), 0, x + dp(1), getHeight(), paint);
            }
            paint.setColor(ACCENT);
            float x = left + step * frame;
            canvas.drawRect(x - dp(1.5f), 0, x + dp(1.5f), getHeight(), paint);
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
        private boolean multiTouch, dragged, shaftGesture, pointGesture;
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
            if (editingPoints) {
                renderer.draw(canvas, rect, drawing.samples().length - 1, shaft);
                drawPoints(canvas);
                return;
            }
            renderer.draw(canvas, rect, bitmapIndex, adjusted == null ? shaft : adjusted);
            if (adjusted != null && bitmapIndex == adjusted.start()) {
                markShaftPoint(canvas, adjusted.first(), 0xff52e3ff);
                markShaftPoint(canvas, adjusted.second(), 0xffffdf3e);
            } else {
                Track.Point head = drawing.samples()[bitmapIndex].point();
                if (head != null) mark(canvas, head, drawing.samples()[bitmapIndex].kind() == Track.Kind.MANUAL
                        ? 0xff52e3ff : ACCENT);
            }
            if (shaftPlacement.active() && bitmapIndex == frame) {
                Track.Point first = shaftPlacement.first();
                if (first != null) markShaftPoint(canvas, first, 0xff52e3ff);
            }
        }

        private void drawPoints(Canvas canvas) {
            for (var entry : corrections.entrySet()) {
                int key = entry.getKey();
                Track.Point point = entry.getValue();
                float x = rect.left + point.x() * rect.width(), y = rect.top + point.y() * rect.height();
                boolean selected = key == selectedPoint, here = key == bitmapIndex;
                float radius = dp(selected ? 10 : 7);
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Color.BLACK);
                canvas.drawCircle(x, y, radius + dp(2), paint);
                paint.setColor(selected ? ACCENT : here ? 0xff52e3ff : Color.WHITE);
                canvas.drawCircle(x, y, radius, paint);
                if (!selected) {
                    paint.setColor(Color.BLACK);
                    canvas.drawCircle(x, y, radius * .45f, paint);
                }
            }
        }

        private int nearestPoint(float x, float y) {
            int best = -1;
            double bestDistance = dp(26);
            for (var entry : corrections.entrySet()) {
                if (!editingPoints && entry.getKey() != bitmapIndex) continue;
                double distance = pixelDistance(x, y, entry.getValue());
                if (distance <= bestDistance) { best = entry.getKey(); bestDistance = distance; }
            }
            return best;
        }

        private int draggingPoint = -1;
        private Track.Point dragOrigin;

        private boolean editPointTouch(MotionEvent event) {
            float x = event.getX(), y = event.getY();
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    draggingPoint = nearestPoint(x, y);
                    if (draggingPoint < 0) return false;
                    dragOrigin = corrections.get(draggingPoint);
                    getParent().requestDisallowInterceptTouchEvent(true);
                    return true;
                }
                case MotionEvent.ACTION_MOVE -> {
                    if (draggingPoint < 0) return false;
                    if (!dragged && Math.hypot(x - downX, y - downY) > touchSlop) {
                        dragged = true;
                        remember();
                    }
                    if (dragged && rect.width() > 0) {
                        corrections.put(draggingPoint, new Track.Point(
                                dragOrigin.x() + (x - downX) / rect.width(),
                                dragOrigin.y() + (y - downY) / rect.height()).clip());
                        selectedPoint = draggingPoint;
                        refreshCorrections();
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (draggingPoint < 0) return false;
                    int released = draggingPoint;
                    draggingPoint = -1;
                    if (event.getActionMasked() == MotionEvent.ACTION_UP && !dragged) {
                        performClick();
                        if (editingPoints) selectPoint(released);
                    } else saveSession();
                    return true;
                }
                default -> { return draggingPoint >= 0; }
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
                else pointGesture = editPointTouch(event);
            } else if (event.getPointerCount() > 1 && !multiTouch) {
                multiTouch = true;
                getParent().requestDisallowInterceptTouchEvent(true);
                if (pointGesture) {
                    draggingPoint = -1;
                    pointGesture = false;
                    saveSession();
                }
                if (shaftGesture) {
                    shaftPlacement.endDrag(shaft, false);
                    draggingShaft = placingShaft = shaftGesture = false;
                }
            }

            pinch.onTouchEvent(event);
            if (multiTouch) return true;
            if (shaftGesture && action != MotionEvent.ACTION_DOWN) return adjustShaftTouch(event);
            if (pointGesture) {
                if (action != MotionEvent.ACTION_DOWN) editPointTouch(event);
                return true;
            }
            if (action == MotionEvent.ACTION_MOVE) {
                if (Math.hypot(x - downX, y - downY) > touchSlop) dragged = true;
                if (dragged && previewZoom.enlarged()) {
                    previewZoom.pan(x - previousX, y - previousY);
                    zoomChanged();
                }
                previousX = x;
                previousY = y;
            } else if (action == MotionEvent.ACTION_UP && !dragged && bitmapIndex == frame && rect.contains(x, y)
                    && !shaftPlacement.active() && !shaftPlacement.adjusting() && !editingPoints) {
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
