package io.github.codexlivemonitor;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;

final class State {
    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("monitor", Context.MODE_PRIVATE); }
    static JSONArray sessions(Context c) {
        try { return new JSONArray(prefs(c).getString("sessions", "[]")); }
        catch (Exception e) { return new JSONArray(); }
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
