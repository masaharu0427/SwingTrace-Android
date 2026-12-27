package jp.golfswing.swingtrace;

import java.util.List;

/** The records of the real Detector, which needs Android and ONNX Runtime. */
class Detector {
    record Hit(float x, float y, float w, float h, float score, int label) {
        Track.Point center() { return new Track.Point(x, y); }
    }
    record Result(List<Hit> heads, Track.Point tip, List<Hit> shafts) {
        Result(List<Hit> heads, Track.Point tip) { this(heads, tip, List.of()); }
        float confidence() { return heads.isEmpty() ? 0 : heads.get(0).score(); }
    }
}
