package io.github.codexlivemonitor;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.widget.RemoteViews;
import org.json.JSONArray;
import org.json.JSONObject;
import java.text.DateFormat;
import java.util.Date;

public class SessionWidget extends AppWidgetProvider {
    @Override public void onUpdate(Context context, AppWidgetManager manager, int[] ids) { refresh(context); }
    static void refresh(Context context) {
        AppWidgetManager manager = AppWidgetManager.getInstance(context);
        int[] ids = manager.getAppWidgetIds(new ComponentName(context, SessionWidget.class));
        if (ids.length == 0) return;
        JSONArray sessions = State.sessions(context);
        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.widget);
        int count = State.count(sessions);
        views.setTextViewText(R.id.header, "AGENT WATCH   ·   " + count + " working");
        long checked = State.prefs(context).getLong("checked", 0);
        String stamp = checked > 0 ? " · " + DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date(checked)) : "";
        views.setTextViewText(R.id.connection, State.prefs(context).getString("connection", "Open to connect") + stamp);
        views.setOnClickPendingIntent(R.id.header, PendingIntent.getActivity(context, 1,
                new Intent(context, MainActivity.class), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        RemoteViews.RemoteCollectionItems.Builder rows = new RemoteViews.RemoteCollectionItems.Builder()
                .setHasStableIds(false).setViewTypeCount(1);
        // Bound binder transaction size; never silently omit rows.
        int max = Math.min(100, sessions.length());
        for (int i = 0; i < max; i++) {
            JSONObject s = sessions.optJSONObject(i);
            if (s == null) continue;
            RemoteViews row = new RemoteViews(context.getPackageName(), R.layout.session_row);
            row.setTextViewText(R.id.title, s.optString("title", "Codex session"));
            String when = DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date(s.optLong("updated_at") * 1000));
            row.setTextViewText(R.id.status, State.status(s) + " · " + when);
            row.setTextColor(R.id.status, State.active(s) ? 0xff77e2bc : 0xffb5c6cf);
            row.setTextViewText(R.id.message, s.optString("message").trim().isEmpty() ? "No message preview" : s.optString("message"));
            rows.addItem(i, row);
        }
        if (sessions.length() > max) {
            RemoteViews row = new RemoteViews(context.getPackageName(), R.layout.session_row);
            row.setTextViewText(R.id.title, (sessions.length() - max) + " additional sessions");
            row.setTextViewText(R.id.status, "Open Agent Watch for the full list");
            row.setTextViewText(R.id.message, "");
            rows.addItem(max, row);
        }
        views.setRemoteAdapter(R.id.sessions, rows.build());
        views.setEmptyView(R.id.sessions, R.id.empty);
        views.setTextViewText(R.id.empty, "No recent local sessions");
        manager.updateAppWidget(ids, views);
    }
}
