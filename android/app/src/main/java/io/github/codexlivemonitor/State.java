package io.github.codexlivemonitor;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import java.text.DateFormat;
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
    static JSONObject selected(Context c, JSONArray rows) {
        String id=prefs(c).getString("selected","");
        for(int i=0;i<rows.length();i++) {
            JSONObject r=rows.optJSONObject(i);
            if(r!=null && id.equals(r.optString("id"))) return r;
        }
        for(int i=0;i<rows.length();i++) {
            JSONObject r=rows.optJSONObject(i);
            if(r!=null && active(r)) return r;
        }
        return rows.optJSONObject(0);
    }
    static void select(Context c, String id) {
        prefs(c).edit().putString("selected",id).remove("history").remove("history_session")
            .putLong("history_before",-1).putLong("history_next",-1).remove("history_key").apply();
        kick(c);
    }
    static void cycle(Context c, int step) {
        JSONArray rows=sessions(c);
        if(rows.length()<2) return;
        JSONObject current=selected(c,rows);
        int at=0;
        for(int i=0;i<rows.length();i++) if(rows.optJSONObject(i)==current) at=i;
        JSONObject next=rows.optJSONObject(Math.floorMod(at+step,rows.length()));
        if(next!=null) select(c,next.optString("id"));
    }
    static void page(Context c, boolean older) {
        long before=older?prefs(c).getLong("history_next",-1):-1;
        if(older && before<0) return;
        prefs(c).edit().putLong("history_before",before).remove("history_key")
            .remove("history").putLong("history_next",-1).apply();
        kick(c);
    }
    static void kick(Context c) {
        SessionWidget.refresh(c);
        if(prefs(c).getBoolean("monitor_running",false)) {
            try { c.startForegroundService(new Intent(c,MonitorService.class)); }
            catch (IllegalStateException ignored) {}
        }
    }
    static JSONArray history(Context c, JSONObject row) {
        if(row==null || !row.optString("id").equals(prefs(c).getString("history_session",""))) return new JSONArray();
        try { return new JSONArray(prefs(c).getString("history","[]")); }
        catch (Exception e) { return new JSONArray(); }
    }
    static int bg(Context c) { return prefs(c).getInt("background",0xff101010); }
    static int accent(Context c) { return prefs(c).getInt("accent",0xffdedede); }
    static String stamp(long seconds) {
        return seconds>0?DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date(seconds*1000)):"";
    }
    static String metrics(JSONObject row) {
        if(row==null) return "";
        int n=row.optInt("commands");
        String result=n+" observed "+(n==1?"command":"commands");
        long started=row.optLong("turn_started_at");
        if(active(row)&&started>0) {
            long secs=Math.max(0,System.currentTimeMillis()/1000-started);
            result+=" · "+(secs>=3600?secs/3600+"h "+(secs%3600)/60+"m":secs/60+"m");
        }
        return result;
    }
    static String activity(JSONObject row) {
        if(row==null) return "No recent sessions";
        String txt=row.optString("activity");
        return txt.isEmpty()?status(row):txt;
    }
    static boolean validChatLink(String value) {
        try {
            java.net.URI u=new java.net.URI(value);
            String path=u.getPath();
            return "https".equals(u.getScheme()) && "chatgpt.com".equals(u.getHost())
                && u.getPort()==-1 && u.getUserInfo()==null && u.getQuery()==null && u.getFragment()==null
                && path!=null && (path.matches("/c/[A-Za-z0-9_-]+/?") || path.matches("/codex/[A-Za-z0-9_/-]+"));
        } catch(Exception e) { return false; }
    }
    static Intent chatIntent(Context c, JSONObject row) {
        String link=row==null?"":prefs(c).getString("chat_link_"+row.optString("id"),"");
        if(validChatLink(link)) return new Intent(Intent.ACTION_VIEW,Uri.parse(link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Intent app=c.getPackageManager().getLaunchIntentForPackage("com.openai.chatgpt");
        if(app!=null) return app.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return new Intent(Intent.ACTION_VIEW,Uri.parse("https://chatgpt.com/")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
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
        for(int i=0;i<rows.length();i++) {
            JSONObject r=rows.optJSONObject(i);
            if(r!=null) key.append('|').append(r.optString("id")).append('|').append(r.optString("activity"))
                .append('|').append(r.optInt("commands")).append('|').append(r.optLong("turn_started_at"))
                .append('|').append(r.optString("message"));
        }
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
            case "working" -> "Working";
            case "completed" -> "Completed";
            case "failed" -> "Failed";
            case "interrupted" -> "Interrupted";
            case "stale" -> "No recent activity";
            default -> "Status unknown";
        };
    }
}
