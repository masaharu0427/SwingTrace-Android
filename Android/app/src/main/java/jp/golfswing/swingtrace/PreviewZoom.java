package jp.golfswing.swingtrace;

/** Positions the video in the preview, keeping inspection gestures in image coordinates. */
final class PreviewZoom {
    record Bounds(float left, float top, float width, float height) {
        Track.Point imagePoint(float x, float y) {
            return new Track.Point((x - left) / width, (y - top) / height);
        }
    }

    private float scale = 1, centerX = .5f, centerY = .5f;
    private int viewWidth, viewHeight, imageWidth, imageHeight;

    boolean enlarged() { return scale > 1.001f; }

    void size(int viewWidth, int viewHeight, int imageWidth, int imageHeight) {
        this.viewWidth = viewWidth;
        this.viewHeight = viewHeight;
        this.imageWidth = imageWidth;
        this.imageHeight = imageHeight;
        constrain();
    }

    void reset() {
        scale = 1;
        centerX = centerY = .5f;
    }

    Bounds bounds() {
        if (viewWidth <= 0 || viewHeight <= 0 || imageWidth <= 0 || imageHeight <= 0)
            return new Bounds(0, 0, 0, 0);
        float fit = Math.min((float) viewWidth / imageWidth, (float) viewHeight / imageHeight);
        float w = imageWidth * fit * scale, h = imageHeight * fit * scale;
        return new Bounds(viewWidth / 2f - w * centerX, viewHeight / 2f - h * centerY, w, h);
    }

    void zoom(float factor, float previousX, float previousY, float focusX, float focusY) {
        Bounds before = bounds();
        if (before.width == 0 || !Float.isFinite(factor) || factor <= 0) return;
        Track.Point fixed = before.imagePoint(previousX, previousY);
        scale = Math.max(1, Math.min(5, scale * factor));
        Bounds after = bounds();
        centerX = fixed.x() - (focusX - viewWidth / 2f) / after.width;
        centerY = fixed.y() - (focusY - viewHeight / 2f) / after.height;
        constrain();
    }

    void pan(float dx, float dy) {
        Bounds visible = bounds();
        if (visible.width == 0) return;
        centerX -= dx / visible.width;
        centerY -= dy / visible.height;
        constrain();
    }

    private void constrain() {
        Bounds area = bounds();
        if (area.width == 0) return;
        centerX = clampCenter(centerX, area.width, viewWidth);
        centerY = clampCenter(centerY, area.height, viewHeight);
    }

    private static float clampCenter(float center, float image, float view) {
        float margin = Math.min(.5f, view / (2 * image));
        return Math.max(margin, Math.min(1 - margin, center));
    }
}
