package jp.golfswing.swingtrace;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.TreeSet;
import java.util.function.Consumer;
import jp.golfswing.swingtrace.SwingPath.Found;

/**
 * Second look at the frames where the detector found no head, as SwingTrace Web does: enlarged
 * and turned around the top, and from the movement of the blurred head around impact.
 */
final class HeadSupplement {
    /** Shown in the editor for a head that was found from its movement. */
    static final int MOTION_LABEL = 4;
    /** Inferences at 640 px; the recorded videos needed 20 to 45. */
    static final int MOST_LOOKS = 60;

    // Shown after the analysis. Written by the worker thread only.
    static int looks, turned, moving;
    static long nanos;
    /** Why a step was left out, for the editor; empty if all went well. */
    static String skipped = "";

    static void resetStats() {
        looks = turned = moving = 0;
        nanos = 0;
        skipped = "";
    }

    private HeadSupplement() {}

    static List<Detector.Result> run(Context context, Clip clip, List<Detector.Result> results,
                                     Consumer<String> progress) throws Exception {
        long started = System.nanoTime();
        int width = clip.width, height = clip.height;
        var found = SwingLine.pixels(results, width, height);
        var info = new SwingMotion.Info(width, height, SwingLine.swingFps(found, clip.fps, width, height));
        try {
            var gaps = SwingZoom.gaps(info, found);
            if (!gaps.isEmpty()) {
                progress.accept("トップ付近のヘッドを拡大して探しています…");
                var more = lookAgain(context, clip, info, found, gaps);
                turned = changed(found, more);
                results = apply(results, found, more, 1, width, height);
                found = more;
            }
        } catch (InterruptedException cancelled) {
            throw cancelled;
        } catch (Exception failure) {
            android.util.Log.w("SwingTrace", "Second look at the top skipped", failure);
            skipped += "\n※トップ付近の再検出はできませんでした（" + failure.getClass().getSimpleName() + "）";
        }
        try {
            // Up to twice this many frames before and after each one are compared at a time.
            long window = (2L * Math.max(1, SwingPath.round(info.fps() / 15)) + 1) * width * height * 4;
            if (window <= Runtime.getRuntime().maxMemory() / 2) {
                progress.accept("ぶれたヘッドの位置を映像の動きから探しています…");
                SwingMotion.Frames frames = (wanted, sink) -> read(clip, wanted, sink);
                var more = SwingMotion.findBackswingHeads(frames, info,
                        SwingMotion.findFollowHeads(frames, info, SwingMotion.fillBlurredHeads(frames, info, found)));
                moving = changed(found, more);
                results = apply(results, found, more, MOTION_LABEL, width, height);
            } else {
                skipped += "\n※動きからの検出は、メモリが足りないため省きました。";
            }
        } catch (InterruptedException cancelled) {
            throw cancelled;
        } catch (Exception failure) {
            android.util.Log.w("SwingTrace", "Blurred heads were not filled", failure);
            skipped += "\n※動きからの検出はできませんでした（" + failure.getClass().getSimpleName() + "）";
        }
        nanos = System.nanoTime() - started;
        return results;
    }

    private static List<Found> lookAgain(Context context, Clip clip, SwingMotion.Info info, List<Found> found,
                                         List<int[]> gaps) throws Exception {
        var wanted = new TreeSet<Integer>();
        for (int[] gap : gaps) for (int i = gap[0] + 1; i < gap[1]; i++) wanted.add(i);
        // Compressed: a long gap in a large video would fill the memory.
        var stored = new HashMap<Integer, byte[]>();
        try (var reader = new HybridFrames(clip, wanted.first())) {
            for (int i : wanted) {
                VideoOutput.checkCancelled();
                Bitmap bitmap = reader.frame(i);
                try {
                    var bytes = new ByteArrayOutputStream(256 * 1024);
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 95, bytes);
                    stored.put(i, bytes.toByteArray());
                } finally {
                    bitmap.recycle();
                }
            }
        }
        Bitmap[] open = {null};
        int[] openIndex = {-1};
        try (Detector detector = new Detector(context)) {
            return SwingZoom.find(info, found, gaps, (index, x, y, view) -> {
                VideoOutput.checkCancelled();
                if (openIndex[0] != index) {
                    if (open[0] != null) open[0].recycle();
                    byte[] bytes = stored.get(index);
                    open[0] = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                    openIndex[0] = index;
                }
                looks++;
                return detector.look(open[0], x, y, view);
            }, MOST_LOOKS);
        } finally {
            if (open[0] != null) open[0].recycle();
        }
    }

    private static void read(Clip clip, TreeSet<Integer> wanted, SwingMotion.Sink sink) throws Exception {
        int[] pixels = new int[clip.width * clip.height];
        try (var reader = new HybridFrames(clip, wanted.first())) {
            for (int i : wanted) {
                VideoOutput.checkCancelled();
                Bitmap bitmap = reader.frame(i);
                try {
                    bitmap.getPixels(pixels, 0, clip.width, 0, 0, clip.width, clip.height);
                } finally {
                    bitmap.recycle();
                }
                sink.frame(i, pixels);
            }
        }
    }

    private static int changed(List<Found> before, List<Found> after) {
        int count = 0;
        for (int i = 0; i < before.size(); i++) if (!java.util.Objects.equals(before.get(i).head(), after.get(i).head())) count++;
        return count;
    }

    private static List<Detector.Result> apply(List<Detector.Result> results, List<Found> before, List<Found> after,
                                               int label, int width, int height) {
        var updated = new ArrayList<>(results);
        for (int i = 0; i < before.size(); i++) {
            Found found = after.get(i);
            if (before.get(i).equals(found)) continue;
            if (found.shafts().isEmpty() && !before.get(i).shafts().isEmpty()) { // Only the hosel was seen.
                updated.set(i, new Detector.Result(results.get(i).heads(), null, List.of()));
                continue;
            }
            var heads = new ArrayList<Detector.Hit>();
            heads.add(new Detector.Hit(found.head().x() / (float) width, found.head().y() / (float) height,
                    .02f, .02f, (float) found.confidence(), label));
            heads.addAll(results.get(i).heads());
            updated.set(i, new Detector.Result(heads, results.get(i).tip(), results.get(i).shafts()));
        }
        return updated;
    }
}
