package jp.golfswing.swingtrace;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/** Saves complete batches atomically so an interrupted write keeps the last usable batch. */
final class DetectionCache {
    /** Format 1 (until 1.0.45) had no shaft boxes. Its finished results can still be opened. */
    private static final int FORMAT = 2, WITHOUT_SHAFTS = 1;
    private static final int MOST_HITS = 64;
    private final File directory;

    DetectionCache(File root, String session) {
        directory = new File(root, "analysis-" + session);
    }

    /** {@code range} is {@link SwingWindow.Range#key}: empty for the whole video. */
    boolean hasCheckpoint(int size, boolean sequential, int frameCount, String range) {
        if (sequential && hasFrames(scanKey(size, true, true) + range, frameCount)) return true;
        return hasFrames(scanKey(size, false, true) + range, frameCount);
    }

    boolean hasSavedWork() {
        String[] entries = directory.list((dir, name) -> name.endsWith(".bin"));
        return entries != null && entries.length > 0;
    }

    static String scanKey(int size, boolean sequential, boolean adaptive) {
        return "scan-v3-" + size + (sequential ? "-seq" : "-compat")
                + (adaptive ? "-adaptive" : "-full");
    }

    boolean hasHybridCheckpoint(int frameCount, String range) {
        return hasFrames(FrameTracking.CACHE_KEY + range, frameCount) || hasCheckpoint(640, false, frameCount, range);
    }

    private boolean hasFrames(String name, int total) {
        File file = new File(directory, name + ".bin");
        if (!file.isFile()) return false;
        try (var stream = new DataInputStream(new BufferedInputStream(Files.newInputStream(file.toPath())))) {
            if (stream.readInt() != FORMAT || stream.readInt() != total) return false;
            int count = stream.readInt();
            return count > 0 && count <= total && file.length() >= 12L + count * 2L;
        } catch (IOException failure) {
            return false;
        }
    }

    ArrayList<Detector.Result> load(String name, int frameCount) {
        synchronized (DetectionCache.class) {
            var frames = new ArrayList<Detector.Result>(frameCount);
            File file = new File(directory, name + ".bin");
            if (!file.isFile()) return frames;
            try (var stream = new DataInputStream(new BufferedInputStream(Files.newInputStream(file.toPath())))) {
                int format = stream.readInt();
                if (format != FORMAT && format != WITHOUT_SHAFTS || stream.readInt() != frameCount) return frames;
                int count = stream.readInt();
                if (count < 0 || count > frameCount) return frames;
                for (int i = 0; i < count; i++) {
                    Track.Point tip = stream.readBoolean() ? new Track.Point(stream.readFloat(), stream.readFloat()) : null;
                    var hits = readHits(stream);
                    frames.add(new Detector.Result(hits, tip, format == FORMAT ? readHits(stream) : List.of()));
                }
                if (stream.read() != -1) frames.clear();
            } catch (IOException failure) {
                frames.clear();
            }
            return frames;
        }
    }

    private static List<Detector.Hit> readHits(DataInputStream stream) throws IOException {
        int count = stream.readUnsignedByte();
        if (count > MOST_HITS) throw new IOException("Invalid detector result");
        var hits = new ArrayList<Detector.Hit>(count);
        for (int i = 0; i < count; i++) {
            hits.add(new Detector.Hit(stream.readFloat(), stream.readFloat(), stream.readFloat(),
                    stream.readFloat(), stream.readFloat(), stream.readInt()));
        }
        return hits;
    }

    private static void writeHits(DataOutputStream stream, List<Detector.Hit> hits) throws IOException {
        if (hits.size() > MOST_HITS) hits = hits.subList(0, MOST_HITS);
        stream.writeByte(hits.size());
        for (Detector.Hit hit : hits) {
            stream.writeFloat(hit.x());
            stream.writeFloat(hit.y());
            stream.writeFloat(hit.w());
            stream.writeFloat(hit.h());
            stream.writeFloat(hit.score());
            stream.writeInt(hit.label());
        }
    }

    void save(String name, int frameCount, List<Detector.Result> frames) throws IOException {
        synchronized (DetectionCache.class) {
            Files.createDirectories(directory.toPath());
            var target = new File(directory, name + ".bin").toPath();
            var temporary = Files.createTempFile(directory.toPath(), name, ".tmp");
            try {
                try (var stream = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(temporary)))) {
                    stream.writeInt(FORMAT);
                    stream.writeInt(frameCount);
                    stream.writeInt(frames.size());
                    for (Detector.Result result : frames) {
                        Track.Point tip = result.tip();
                        stream.writeBoolean(tip != null);
                        if (tip != null) {
                            stream.writeFloat(tip.x());
                            stream.writeFloat(tip.y());
                        }
                        writeHits(stream, result.heads());
                        writeHits(stream, result.shafts());
                    }
                }
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
    }

    void clear(boolean keepResult) {
        synchronized (DetectionCache.class) {
            File[] files = directory.listFiles();
            if (files == null) return;
            for (File file : files) {
                if (!keepResult || !file.getName().equals("result.bin")) file.delete();
            }
            if (!keepResult) directory.delete();
        }
    }
}
