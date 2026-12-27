package jp.golfswing.swingtrace;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

record SessionState(String id, String uri, String name, int mode, int frame, int split, int impact, int end,
                    Track.Style style, Track.Shaft shaft, Map<Integer, Track.Point> corrections, Set<Integer> excluded,
                    int rangeMode, int rangeStartMs, int rangeEndMs, int analyzedFirst, int analyzedLast) {

    static SessionState parse(String saved) throws JSONException {
        JSONObject data = new JSONObject(saved);
        String id = UUID.fromString(data.getString("id")).toString();
        var points = new java.util.HashMap<Integer, Track.Point>();
        JSONArray entries = data.getJSONArray("corrections");
        for (int i = 0; i < entries.length(); i++) {
            JSONArray entry = entries.getJSONArray(i);
            points.put(entry.getInt(0), readPoint(entry, 1));
        }
        var excluded = new java.util.HashSet<Integer>();
        JSONArray omissions = data.getJSONArray("excluded");
        for (int i = 0; i < omissions.length(); i++) excluded.add(omissions.getInt(i));
        JSONArray line = data.optJSONArray("shaft");
        Track.Shaft shaft = line == null ? null : new Track.Shaft(line.getInt(0), readPoint(line, 1), readPoint(line, 3));
        return new SessionState(id, data.getString("uri"), data.getString("name"), data.getInt("mode"),
                data.getInt("frame"), data.getInt("split"), data.optInt("impact", -1), data.getInt("end"),
                // The follow-through color, its first frame and the dashes were added in 1.0.46.
                new Track.Style(data.getInt("before"), data.getInt("after"), data.optInt("follow", MainActivity.YELLOW),
                        data.getInt("width"), data.optBoolean("dashed", true)),
                shaft, points, excluded,
                // Added in 1.0.28. Older saved sessions fall back to the automatic swing range.
                data.optInt("rangeMode", 0), data.optInt("rangeStartMs", -1), data.optInt("rangeEndMs", -1),
                data.optInt("analyzedFirst", -1), data.optInt("analyzedLast", -1));
    }

    String encode() throws JSONException {
        var entries = new JSONArray();
        for (var correction : corrections.entrySet()) {
            entries.put(writePoint(new JSONArray().put(correction.getKey()), correction.getValue()));
        }
        JSONObject data = new JSONObject().put("id", id).put("uri", uri).put("name", name).put("mode", mode)
                .put("frame", frame).put("split", split).put("impact", impact).put("end", end)
                .put("before", style.before()).put("after", style.after()).put("follow", style.follow())
                .put("width", style.width()).put("dashed", style.dashed())
                .put("corrections", entries).put("excluded", new JSONArray(excluded))
                .put("rangeMode", rangeMode).put("rangeStartMs", rangeStartMs).put("rangeEndMs", rangeEndMs)
                .put("analyzedFirst", analyzedFirst).put("analyzedLast", analyzedLast);
        if (shaft != null) data.put("shaft", writePoint(writePoint(new JSONArray().put(shaft.start()), shaft.first()), shaft.second()));
        return data.toString();
    }

    private static JSONArray writePoint(JSONArray array, Track.Point point) throws JSONException {
        return array.put((double) point.x()).put((double) point.y());
    }

    private static Track.Point readPoint(JSONArray array, int offset) throws JSONException {
        return new Track.Point((float) array.getDouble(offset), (float) array.getDouble(offset + 1));
    }
}
