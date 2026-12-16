package io.github.codexlivemonitor;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONException;
import java.util.*;

final class State {
    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("monitor", Context.MODE_PRIVATE); }
    static JSONArray sessions(Context c) {
        try { return new JSONArray(prefs(c).getString("sessions", "[]")); }
        catch (Exception e) { return new JSONArray(); }
    }
    static JSONArray merge(JSONArray existing, JSONObject response) throws JSONException {
        if (response.has("sessions")) return response.getJSONArray("sessions");
        if (response.optBoolean("unchanged")) return existing;
        if (!response.optBoolean("delta")) throw new JSONException("Unknown snapshot format");
        Map<String,JSONObject> rows = new HashMap<>();
        for (int i=0;i<existing.length();i++) {
            JSONObject row=existing.getJSONObject(i); rows.put(row.getString("id"),row);
        }
        JSONArray remove=response.getJSONArray("remove"), add=response.getJSONArray("upsert");
        for (int i=0;i<remove.length();i++) rows.remove(remove.getString(i));
        for (int i=0;i<add.length();i++) {
            JSONObject row=add.getJSONObject(i); rows.put(row.getString("id"),row);
        }
        List<JSONObject> sorted = new ArrayList<>(rows.values());
        sorted.sort(Comparator.comparingInt((JSONObject row) ->
            active(row) || "unknown".equals(row.optString("status")) ? 0 : 1)
            .thenComparing(Comparator.comparingLong((JSONObject row) -> row.optLong("updated_at")).reversed())
            .thenComparing(row -> row.optString("id")));
        return new JSONArray(sorted);
    }
    static JSONObject newest(JSONArray rows) {
        JSONObject latest=null;
        for (int i=0;i<rows.length();i++) {
            JSONObject row=rows.optJSONObject(i);
            if (row!=null && (latest==null || row.optLong("updated_at")>latest.optLong("updated_at"))) latest=row;
        }
        return latest;
    }
    static String notificationFingerprint(String connection, JSONArray rows) {
        StringBuilder key=new StringBuilder(connection).append('|').append(count(rows)).append('|').append(rows.length());
        JSONObject latest=newest(rows);
        if (latest!=null) key.append('|').append(latest.optString("title")).append('|').append(latest.optString("message"));
        for (int i=0;i<Math.min(8,rows.length());i++) {
            JSONObject row=rows.optJSONObject(i);
            if (row!=null) key.append('|').append(row.optString("title")).append('|').append(row.optString("status"));
        }
        return key.toString();
    }
    static boolean active(JSONObject s) { return "working".equals(s.optString("status")); }
    static int count(JSONArray a) {
        int n = 0;
        for (int i = 0; i < a.length(); i++) { JSONObject s = a.optJSONObject(i); if (s != null && active(s)) n++; }
        return n;
    }
    static String status(JSONObject s) {
        return switch(s.optString("status")) {
            case "working" -> "Reported working";
            case "completed" -> "Completed";
            case "failed" -> "Failed";
            case "interrupted" -> "Interrupted";
            case "stale" -> "No recent activity";
            default -> "Status unknown";
        };
    }
}
