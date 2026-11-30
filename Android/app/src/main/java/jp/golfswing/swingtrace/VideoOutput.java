package jp.golfswing.swingtrace;

import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.provider.MediaStore;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.function.BiConsumer;

final class VideoOutput {
    record Preview(File file, int width, int height) {}
    private static final String AVC = "video/avc";
    private static final long CODEC_TIMEOUT_NS = 10_000_000_000L;

    static Preview render(Clip clip, Track.Drawing drawing, boolean original, boolean compatibility,
                          BiConsumer<String, Integer> progress) throws Exception {
        int width = original ? clip.originalWidth : clip.width;
        int height = original ? clip.originalHeight : clip.height;
        if ((width & 1) != 0 || (height & 1) != 0)
            throw new IOException("この解像度では書き出せません。「縮小」でお試しください。");
        MediaFormat format = MediaFormat.createVideoFormat(AVC, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        format.setInteger(MediaFormat.KEY_BIT_RATE, (int) Math.max(1_000_000L, width * (long) height * clip.fps / 8));
        format.setInteger(MediaFormat.KEY_FRAME_RATE, Math.max(1, (int) Math.round(clip.fps)));
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        var codecs = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
        String preferred = codecs.findEncoderForFormat(format);
        var encoders = new ArrayList<String>();
        if (preferred != null && !compatibility) encoders.add(preferred);
        // A device's default encoder may reject flexible YUV input at runtime.
        for (MediaCodecInfo info : codecs.getCodecInfos()) {
            if (!info.isEncoder() || !info.isSoftwareOnly() || info.isAlias() || encoders.contains(info.getName())) continue;
            try {
                if (info.getCapabilitiesForType(AVC).isFormatSupported(format)) encoders.add(info.getName());
            } catch (IllegalArgumentException unsupported) {
                // This encoder supports another MIME type.
            }
        }
        if (preferred != null && !encoders.contains(preferred)) encoders.add(preferred);
        if (encoders.isEmpty()) throw new IOException(original
                ? "この端末では元の解像度で書き出せません。「縮小」でお試しください。"
                : "この端末のH.264エンコーダーで動画を作成できません。");
        File file = File.createTempFile("swingtrace-preview-", ".mp4", clip.context.getCacheDir());
        boolean success = false;
        try {
            Exception failure = null;
            boolean sequential = !compatibility;
            for (int i = 0; i < encoders.size(); i++) {
                checkCancelled();
                progress.accept(i > 0 ? "別のエンコーダーで再試行しています…"
                        : compatibility ? "互換モードで動画を読み込んでいます…" : "動画を読み込んでいます…", 0);
                String name = encoders.get(i);
                try {
                    try {
                        encode(file, clip, drawing, width, height, format, name, original, sequential, progress);
                    } catch (Clip.SequentialReadFailure readFailure) {
                        checkCancelled();
                        progress.accept("互換モードで動画を読み直しています…", 0);
                        Files.deleteIfExists(file.toPath());
                        sequential = false;
                        encode(file, clip, drawing, width, height, format, name, original, false, progress);
                    }
                    checkCancelled();
                    success = true;
                    return new Preview(file, width, height);
                } catch (IOException | IllegalStateException | IllegalArgumentException attemptFailure) {
                    failure = attemptFailure;
                    Files.deleteIfExists(file.toPath());
                }
            }
            checkCancelled();
            String message = failure == null ? "" : failure.getLocalizedMessage();
            throw new IOException("MP4を作成できませんでした。"
                    + (message == null || message.trim().isEmpty() ? "" : " " + message)
                    + (original ? " 「縮小」を選んで再試行できます。" : ""), failure);
        } finally {
            if (!success) Files.deleteIfExists(file.toPath());
        }
    }

    private static void encode(File file, Clip clip, Track.Drawing drawing, int width, int height,
                               MediaFormat format, String name, boolean original, boolean sequential,
                               BiConsumer<String, Integer> progress) throws Exception {
        MediaExtractor audio = new MediaExtractor();
        Bitmap backing = null;
        try {
            int audioTrack = openAac(clip, audio);
            backing = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            try (Clip.FrameReader reader = clip.openFrames(0, sequential, original);
                 Encoder encoder = new Encoder(name, format, file, width, height, audio, audioTrack,
                         clip.time(clip.frameCount))) {
                Canvas canvas = new Canvas(backing);
                Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
                RectF rect = new RectF(0, 0, width, height);
                Track.Renderer overlay = new Track.Renderer(drawing);
                int[] pixels = new int[width * height];
                for (int i = 0; i < clip.frameCount; i++) {
                    checkCancelled();
                    Bitmap frame = clip.readSample(reader, clip.time(i), sequential).bitmap();
                    try {
                        canvas.drawBitmap(frame, null, rect, paint);
                    } finally {
                        frame.recycle();
                    }
                    overlay.draw(canvas, rect, i);
                    backing.getPixels(pixels, 0, width, 0, 0, width, height);
                    encoder.convert(pixels);
                    encoder.write(clip.time(i), false);
                    if (i % 4 == 0 || i + 1 == clip.frameCount) {
                        int percent = (i + 1) * 98 / clip.frameCount;
                        progress.accept("軌道付きMP4を作成中  " + percent + "%", percent);
                    }
                }
                progress.accept("音声と動画を仕上げています…", 99);
                encoder.write(clip.time(clip.frameCount), true);
            }
        } finally {
            if (backing != null) backing.recycle();
            audio.release();
        }
    }

    private static int openAac(Clip clip, MediaExtractor extractor) throws IOException {
        extractor.setDataSource(clip.context, clip.uri, null);
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            if ("audio/mp4a-latm".equals(extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME))) {
                extractor.selectTrack(i);
                return i;
            }
        }
        return -1;
    }

    static void save(Context context, Preview preview) throws Exception {
        var resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, "SwingTrace_" + System.currentTimeMillis() + ".mp4");
        values.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/SwingTrace");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
        if (uri == null) throw new IOException("保存先を開けませんでした。");
        boolean complete = false;
        try {
            try (var out = resolver.openOutputStream(uri);
                 var in = Files.newInputStream(preview.file().toPath())) {
                if (out == null) throw new IOException("保存先を書き込めませんでした。");
                byte[] buffer = new byte[128 * 1024];
                for (int n; (n = in.read(buffer)) != -1;) {
                    checkCancelled();
                    out.write(buffer, 0, n);
                }
            }
            values.clear();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(uri, values, null, null) != 1) throw new IOException("保存を確定できませんでした。");
            complete = true;
        } finally {
            if (!complete) resolver.delete(uri, null, null);
        }
    }

    static void checkCancelled() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }

    private static final class Encoder implements AutoCloseable {
        private final MediaCodec codec;
        private final MediaMuxer muxer;
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private final int width, height;
        private final byte[] y, u, v;
        private int track = -1, audioOut = -1;
        private final MediaExtractor audio;
        private final int audioTrack;
        private final long durationUs;
        private final MediaCodec.BufferInfo audioPacket = new MediaCodec.BufferInfo();
        private ByteBuffer audioBuffer;
        private boolean muxerStarted, videoWritten;

        Encoder(String name, MediaFormat format, File file, int width, int height, MediaExtractor audio, int audioTrack,
                long durationUs) throws IOException {
            this.audio = audio;
            this.audioTrack = audioTrack;
            this.durationUs = durationUs;
            this.width = width;
            this.height = height;
            y = new byte[width * height]; u = new byte[y.length / 4]; v = new byte[u.length];
            codec = MediaCodec.createByCodecName(name);
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                codec.start();
                muxer = new MediaMuxer(file.toString(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            } catch (Exception failure) {
                codec.release();
                throw failure;
            }
        }

        void convert(int[] rgb) throws InterruptedException {
            for (int row = 0, i = 0, c = 0; row < height; row++) {
                if ((row & 31) == 0) checkCancelled();
                for (int col = 0; col < width; col++, i++) {
                    int pixel = rgb[i], r = Color.red(pixel), g = Color.green(pixel), b = Color.blue(pixel);
                    y[i] = (byte) (((66 * r + 129 * g + 25 * b + 128) >> 8) + 16);
                    if ((row & 1) == 0 && (col & 1) == 0) {
                        int p1 = rgb[i + 1], p2 = rgb[i + width], p3 = rgb[i + width + 1];
                        r = (r + Color.red(p1) + Color.red(p2) + Color.red(p3)) / 4;
                        g = (g + Color.green(p1) + Color.green(p2) + Color.green(p3)) / 4;
                        b = (b + Color.blue(p1) + Color.blue(p2) + Color.blue(p3)) / 4;
                        u[c] = (byte) (((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128);
                        v[c++] = (byte) (((112 * r - 94 * g - 18 * b + 128) >> 8) + 128);
                    }
                }
            }
        }

        void write(long pts, boolean eos) throws Exception {
            int input = -1;
            long deadline = System.nanoTime() + CODEC_TIMEOUT_NS;
            while (input < 0 && System.nanoTime() < deadline) {
                checkCancelled();
                input = codec.dequeueInputBuffer(10_000);
                if (input < 0) drain(0);
            }
            if (input < 0) throw new IOException("動画の書き出しがタイムアウトしました。");
            if (eos) {
                codec.queueInputBuffer(input, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                deadline = System.nanoTime() + CODEC_TIMEOUT_NS;
                while (System.nanoTime() < deadline) {
                    checkCancelled();
                    if (drain(10_000)) {
                        if (!videoWritten) throw new IOException("映像データが書き出されませんでした。");
                        return;
                    }
                }
                throw new IOException("動画の終了を書き込めませんでした。");
            }
            Image image = codec.getInputImage(input);
            if (image == null) throw new IOException("この端末で動画エンコーダーの入力画像を取得できませんでした。");
            Image.Plane[] planes = image.getPlanes();
            copy(planes[0], y, width, height);
            copy(planes[1], u, width / 2, height / 2);
            copy(planes[2], v, width / 2, height / 2);
            codec.queueInputBuffer(input, 0, y.length + u.length + v.length, pts, 0);
            drain(0);
        }

        private static void copy(Image.Plane plane, byte[] data, int width, int height) {
            ByteBuffer buffer = plane.getBuffer();
            int start = buffer.position(), row = plane.getRowStride(), stride = plane.getPixelStride();
            for (int i = 0; i < height; i++) {
                if (stride == 1) {
                    buffer.position(start + i * row);
                    buffer.put(data, i * width, width);
                } else {
                    for (int j = 0; j < width; j++) buffer.put(start + i * row + j * stride, data[i * width + j]);
                }
            }
        }

        private boolean drain(long timeout) throws Exception {
            for (;;) {
                checkCancelled();
                int index = codec.dequeueOutputBuffer(info, timeout);
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return false;
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(codec.getOutputFormat());
                    audioOut = audioTrack < 0 ? -1 : muxer.addTrack(audio.getTrackFormat(audioTrack));
                    muxer.start();
                    muxerStarted = true;
                    continue;
                }
                if (index < 0) continue;
                boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                try {
                    ByteBuffer buffer = codec.getOutputBuffer(index);
                    if (buffer != null && info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        buffer.position(info.offset);
                        buffer.limit(info.offset + info.size);
                        muxer.writeSampleData(track, buffer, info);
                        videoWritten = true;
                        copyAudioThrough(info.presentationTimeUs);
                    }
                } finally {
                    codec.releaseOutputBuffer(index, false);
                }
                if (eos) {
                    copyAudioThrough(durationUs);
                    return true;
                }
            }
        }

        private void copyAudioThrough(long stopUs) throws InterruptedException {
            if (audioOut < 0) return;
            for (long timeUs = audio.getSampleTime(); timeUs >= 0 && timeUs <= stopUs && timeUs < durationUs;
                 timeUs = audio.getSampleTime()) {
                checkCancelled();
                int needed = (int) audio.getSampleSize();
                if (audioBuffer == null || audioBuffer.capacity() < needed) {
                    audioBuffer = ByteBuffer.allocate(Math.max(64 * 1024, needed));
                }
                audioBuffer.clear();
                int size = audio.readSampleData(audioBuffer, 0);
                if (size < 0) break;
                audioPacket.set(0, size, timeUs, 0);
                muxer.writeSampleData(audioOut, audioBuffer, audioPacket);
                if (!audio.advance()) break;
            }
        }

        @Override public void close() {
            try {
                codec.release();
            } finally {
                try {
                    if (muxerStarted) muxer.stop();
                } finally {
                    muxer.release();
                }
            }
        }
    }
}
