package jp.golfswing.swingtrace;

import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.SystemClock;

import java.io.IOException;
import java.nio.ByteBuffer;

final class SequentialFrames implements Clip.FrameReader {
    private static final long CODEC_TIMEOUT_NS = 3_000_000_000L;
    private final MediaExtractor extractor;
    private final MediaCodec codec;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private final int width, height, rotation;
    private MediaFormat outputFormat;
    private boolean inputEnded, outputEnded;
    // Decoded frames are kept as raw YUV copies. Only the frame that is returned is converted to RGB,
    // so frames that are skipped (120/240 fps footage, ranges) cost a memory copy instead of a conversion.
    private Raw previous = new Raw(), current = new Raw();
    private final int[] pixels;
    private long previousUs = Long.MIN_VALUE, currentUs = Long.MIN_VALUE;
    private long lastRequestUs = Long.MIN_VALUE;
    private PixelMap pixelMap;

    SequentialFrames(Clip clip, long startUs, int width, int height) throws IOException {
        this.width = width;
        this.height = height;
        rotation = clip.rotation;
        if (rotation % 90 != 0) throw new IOException("Unsupported rotation: " + rotation);
        pixels = new int[width * height];

        extractor = new MediaExtractor();
        MediaCodec decoder = null;
        boolean ready = false;
        try {
            extractor.setDataSource(clip.context, clip.uri, null);
            int track = firstVideoTrack(extractor);
            MediaFormat format = extractor.getTrackFormat(track);
            rejectHdr(format);
            // ByteBuffer output stays in the source orientation. Apply rotation in the RGB conversion.
            format.setInteger(MediaFormat.KEY_ROTATION, 0);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            extractor.selectTrack(track);
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
            decoder.configure(format, null, null, 0);
            decoder.start();
            outputFormat = format;
            ready = true;
        } finally {
            if (!ready) {
                try {
                    if (decoder != null) decoder.release();
                } finally {
                    extractor.release();
                }
            }
        }
        codec = decoder;
    }

    private static int firstVideoTrack(MediaExtractor extractor) throws IOException {
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("video/")) return i;
        }
        throw new IOException("Missing video track");
    }

    private static void rejectHdr(MediaFormat format) throws IOException {
        int transfer = format.getInteger(MediaFormat.KEY_COLOR_TRANSFER, 0);
        if (transfer == MediaFormat.COLOR_TRANSFER_HLG || transfer == MediaFormat.COLOR_TRANSFER_ST2084) {
            throw new IOException("HDR video is handled by the compatibility reader");
        }
    }

    @Override public Clip.Sample frame(long targetUs) throws IOException, InterruptedException {
        if (targetUs < lastRequestUs) throw new IllegalArgumentException("Video timestamps must increase");
        lastRequestUs = targetUs;
        while (currentUs < targetUs && decodeNext()) {
            // Decode as far as the first frame at or after the requested time.
        }
        if (currentUs == Long.MIN_VALUE) throw new IOException("No decoded video frames");
        boolean usePrevious = preferPrevious(previousUs, currentUs, targetUs);
        convert(usePrevious ? previous : current, pixels);
        Bitmap bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888);
        return new Clip.Sample(bitmap, Math.max(0, usePrevious ? previousUs : currentUs));
    }

    static boolean preferPrevious(long previousUs, long currentUs, long targetUs) {
        return previousUs != Long.MIN_VALUE && targetUs - previousUs <= currentUs - targetUs;
    }

    private boolean decodeNext() throws IOException, InterruptedException {
        long lastProgress = SystemClock.elapsedRealtimeNanos();
        while (!outputEnded) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            if (feedInput()) lastProgress = SystemClock.elapsedRealtimeNanos();
            int index = codec.dequeueOutputBuffer(info, 5_000);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                outputFormat = codec.getOutputFormat();
                rejectHdr(outputFormat);
                lastProgress = SystemClock.elapsedRealtimeNanos();
                continue;
            }
            if (index >= 0) {
                lastProgress = SystemClock.elapsedRealtimeNanos();
                outputEnded = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                try {
                    if (info.size == 0 || (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) continue;
                    if (info.presentationTimeUs < currentUs) {
                        throw new IOException("Decoder returned nonmonotonic video timestamps");
                    }
                    if (info.presentationTimeUs == currentUs) continue;
                    try (Image image = codec.getOutputImage(index)) {
                        if (image == null || image.getFormat() != ImageFormat.YUV_420_888) {
                            throw new IOException("Decoder did not provide a flexible YUV image");
                        }
                        previous.copy(image);
                    }
                    Raw spare = current;
                    current = previous;
                    previous = spare;
                    previousUs = currentUs;
                    currentUs = info.presentationTimeUs;
                    return true;
                } finally {
                    codec.releaseOutputBuffer(index, false);
                }
            }
            if (SystemClock.elapsedRealtimeNanos() - lastProgress > CODEC_TIMEOUT_NS) {
                throw new IOException("Sequential video decoder timed out");
            }
        }
        return false;
    }

    private boolean feedInput() throws IOException {
        if (inputEnded) return false;
        int index = codec.dequeueInputBuffer(0);
        if (index < 0) return false;
        ByteBuffer buffer = codec.getInputBuffer(index);
        if (buffer == null) throw new IOException("No video input buffer");
        buffer.clear();
        int size = extractor.readSampleData(buffer, 0);
        if (size < 0) {
            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            inputEnded = true;
            return true;
        }
        int flags = extractor.getSampleFlags();
        if ((flags & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) throw new IOException("Encrypted video");
        int codecFlags = (flags & MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0
                ? MediaCodec.BUFFER_FLAG_PARTIAL_FRAME : 0;
        codec.queueInputBuffer(index, 0, size, extractor.getSampleTime(), codecFlags);
        extractor.advance();
        return true;
    }

    private void convert(Raw frame, int[] target) {
        Rect crop = frame.crop;
        if (pixelMap == null || !pixelMap.crop.equals(crop)) pixelMap = new PixelMap(crop, width, height, rotation);
        Raw.Plane y = frame.y, u = frame.u, v = frame.v;
        byte[] yb = y.bytes, ub = u.bytes, vb = v.bytes;
        int standard = outputFormat.getInteger(MediaFormat.KEY_COLOR_STANDARD, 0);
        boolean full = outputFormat.getInteger(MediaFormat.KEY_COLOR_RANGE, 0) == MediaFormat.COLOR_RANGE_FULL;
        boolean hd = standard == MediaFormat.COLOR_STANDARD_BT709
                || (standard == 0 && Math.max(crop.width(), crop.height()) >= 1280);
        boolean wide = standard == MediaFormat.COLOR_STANDARD_BT2020;
        int yWeight = full ? 256 : 298;
        int offset = full ? 0 : 16;
        int red = full ? (wide ? 377 : hd ? 403 : 359) : (wide ? 430 : hd ? 459 : 409);
        int greenU = full ? (wide ? 42 : hd ? 48 : 88) : (wide ? 48 : hd ? 55 : 100);
        int greenV = full ? (wide ? 146 : hd ? 120 : 183) : (wide ? 167 : hd ? 136 : 208);
        int blue = full ? (wide ? 482 : hd ? 475 : 454) : (wide ? 548 : hd ? 541 : 516);
        PixelMap m = pixelMap;
        boolean swapped = m.swapped;
        int yr = y.row, yp = y.pixel, ur = u.row, up = u.pixel, vr = v.row, vp = v.pixel;
        // Bilinear sampling of the source, as Bitmap.createScaledBitmap(..., true) did for the old
        // reader. Plain point sampling made the frame-to-frame patch tracking drift.
        for (int row = 0, i = 0; row < height; row++) {
            for (int column = 0; column < width; column++, i++) {
                int xa = swapped ? row : column, ya = swapped ? column : row;
                int x0 = m.x0[xa], x1 = m.x1[xa], wx = m.wx[xa];
                int y0 = m.y0[ya], y1 = m.y1[ya], wy = m.wy[ya];
                int lumaValue = mix(yb[y0 * yr + x0 * yp] & 255, yb[y0 * yr + x1 * yp] & 255,
                        yb[y1 * yr + x0 * yp] & 255, yb[y1 * yr + x1 * yp] & 255, wx, wy);
                int cx0 = x0 >> 1, cx1 = x1 >> 1, cy0 = y0 >> 1, cy1 = y1 >> 1;
                int cb = mix(ub[cy0 * ur + cx0 * up] & 255, ub[cy0 * ur + cx1 * up] & 255,
                        ub[cy1 * ur + cx0 * up] & 255, ub[cy1 * ur + cx1 * up] & 255, wx, wy) - 128;
                int cr = mix(vb[cy0 * vr + cx0 * vp] & 255, vb[cy0 * vr + cx1 * vp] & 255,
                        vb[cy1 * vr + cx0 * vp] & 255, vb[cy1 * vr + cx1 * vp] & 255, wx, wy) - 128;
                int luma = Math.max(0, lumaValue - offset) * yWeight + 128;
                int r = clamp((luma + red * cr) >> 8);
                int g = clamp((luma - greenU * cb - greenV * cr) >> 8);
                int b = clamp((luma + blue * cb) >> 8);
                target[i] = 0xff000000 | (r << 16) | (g << 8) | b;
            }
        }
    }

    /** Bilinear mix with weights in 1/256 steps. */
    static int mix(int a, int b, int c, int d, int wx, int wy) {
        int top = a * (256 - wx) + b * wx, bottom = c * (256 - wx) + d * wx;
        return (top * (256 - wy) + bottom * wy + 32768) >> 16;
    }

    private static int clamp(int value) { return value < 0 ? 0 : value > 255 ? 255 : value; }

    /** A decoded frame copied out of the codec buffer, so the buffer can be returned at once. */
    private static final class Raw {
        Rect crop = new Rect();
        final Plane y = new Plane(), u = new Plane(), v = new Plane();

        void copy(Image image) {
            crop = new Rect(image.getCropRect());
            Image.Plane[] planes = image.getPlanes();
            y.copy(planes[0]);
            u.copy(planes[1]);
            v.copy(planes[2]);
        }

        static final class Plane {
            byte[] bytes = new byte[0];
            int row, pixel;

            void copy(Image.Plane plane) {
                ByteBuffer buffer = plane.getBuffer().duplicate();
                int size = buffer.remaining();
                if (bytes.length < size) bytes = new byte[size];
                buffer.get(bytes, 0, size);
                row = plane.getRowStride();
                pixel = plane.getPixelStride();
            }
        }
    }

    static final class PixelMap {
        final Rect crop;
        final boolean swapped;
        /** Per source axis: the two neighbouring source pixels and the weight of the second (0..256). */
        final int[] x0, x1, wx, y0, y1, wy;

        PixelMap(Rect crop, int width, int height, int rotation) {
            this.crop = new Rect(crop);
            swapped = rotation == 90 || rotation == 270;
            int xs = swapped ? height : width, ys = swapped ? width : height;
            x0 = new int[xs]; x1 = new int[xs]; wx = new int[xs];
            y0 = new int[ys]; y1 = new int[ys]; wy = new int[ys];
            axis(crop.left, crop.width(), xs, rotation == 180 || rotation == 270, x0, x1, wx);
            axis(crop.top, crop.height(), ys, rotation == 90 || rotation == 180, y0, y1, wy);
        }

        static void axis(int start, int source, int target, boolean reversed, int[] first, int[] second, int[] weight) {
            for (int i = 0; i < target; i++) {
                // Pixel centres, as in Skia's bilinear filter.
                double position = (i + .5) * source / target - .5;
                if (reversed) position = source - 1 - position;
                position = Math.max(0, Math.min(source - 1, position));
                int low = (int) Math.floor(position);
                int high = Math.min(source - 1, low + 1);
                first[i] = start + low;
                second[i] = start + high;
                weight[i] = (int) Math.round((position - low) * 256);
            }
        }
    }

    @Override public void close() {
        try {
            codec.release();
        } finally {
            extractor.release();
        }
    }
}
