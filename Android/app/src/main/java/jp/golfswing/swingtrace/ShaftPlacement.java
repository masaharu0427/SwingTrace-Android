package jp.golfswing.swingtrace;

import java.util.ArrayList;
import java.util.Objects;

/** Keeps shaft edits and undo history for the current video. */
final class ShaftPlacement {
    private static final float MIN_LENGTH = .004f;
    private int frame = -1;
    private Track.Point first;
    private boolean pointsTooClose;
    private final ArrayList<Track.Shaft> history = new ArrayList<>();
    private final ArrayList<Track.Point> firstHistory = new ArrayList<>();
    private Track.Shaft draft;
    private Track.Point firstBeforeDrag;
    private int draggedEndpoint;

    boolean active() { return frame >= 0; }
    Track.Point first() { return first; }
    boolean pointsTooClose() { return pointsTooClose; }
    boolean adjusting() { return draft != null; }
    Track.Shaft draft() { return draft; }
    boolean canUndo() { return first != null || !history.isEmpty(); }

    void start(int index) {
        frame = index;
        first = null;
        firstBeforeDrag = null;
        firstHistory.clear();
        draggedEndpoint = 0;
        pointsTooClose = false;
    }

    void onFrameChanged(int index) {
        if (active() && index != frame) start(index);
        if (draft != null && index != draft.start()) finishAdjustment();
    }

    void cancel() {
        start(-1);
        finishAdjustment();
    }

    void reset() {
        cancel();
        history.clear();
    }

    Track.Shaft change(Track.Shaft previous, Track.Shaft next) {
        if (!Objects.equals(previous, next)) history.add(previous);
        return next;
    }

    Track.Shaft undo(Track.Shaft current) {
        if (first != null) {
            first = firstHistory.isEmpty() ? null : firstHistory.remove(firstHistory.size() - 1);
            pointsTooClose = false;
            return current;
        }
        if (history.isEmpty()) return current;
        cancel();
        return history.remove(history.size() - 1);
    }

    void adjust(Track.Shaft shaft) {
        cancel();
        draft = shaft;
    }

    boolean beginDrag(int index, boolean head) {
        if (head && active() && index == frame && first != null) {
            firstBeforeDrag = first;
            draggedEndpoint = 3;
            return true;
        }
        if (draft == null || draft.start() != index) return false;
        draggedEndpoint = head ? 1 : 2;
        return true;
    }

    void drag(Track.Point point) {
        if (draggedEndpoint == 0) return;
        if (draggedEndpoint == 3) {
            first = point;
            pointsTooClose = false;
            return;
        }
        Track.Point head = draggedEndpoint == 1 ? point : draft.first();
        Track.Point grip = draggedEndpoint == 2 ? point : draft.second();
        if (head.distance(grip) >= MIN_LENGTH) draft = new Track.Shaft(draft.start(), head, grip);
    }

    Track.Shaft endDrag(Track.Shaft current, boolean commit) {
        if (draggedEndpoint == 3) {
            if (!commit) first = firstBeforeDrag;
            else if (!Objects.equals(first, firstBeforeDrag)) firstHistory.add(firstBeforeDrag);
            firstBeforeDrag = null;
        } else if (draggedEndpoint != 0 && commit) {
            current = change(current, draft);
        }
        draggedEndpoint = 0;
        if (draft != null) draft = current;
        return current;
    }

    void finishAdjustment() {
        draft = null;
        draggedEndpoint = 0;
    }

    Track.Shaft tap(int index, Track.Point point) {
        if (!active() || index != frame) return null;
        if (first == null) {
            first = point;
            return null;
        }
        pointsTooClose = first.distance(point) < MIN_LENGTH;
        if (pointsTooClose) return null;
        Track.Shaft shaft = new Track.Shaft(frame, first, point);
        cancel();
        return shaft;
    }
}
