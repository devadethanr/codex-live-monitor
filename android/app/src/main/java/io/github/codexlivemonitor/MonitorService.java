package io.github.codexlivemonitor;

import android.app.*;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URL;
import java.net.URLEncoder;
import java.util.*;
import javax.net.ssl.HttpsURLConnection;
import java.nio.charset.StandardCharsets;

public class MonitorService extends Service {
    static final String CHANNEL = "agent-watch-live";
    private volatile boolean running;
    private Thread worker;
    private volatile HttpsURLConnection connection;
    private String last = "";
    private String previousStatus = "";
    private String previousNotification = "";
    private long lastRender;
    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "stop".equals(intent.getAction())) { stopSelf(); return START_NOT_STICKY; }
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL, "Session monitoring", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Read-only remote session updates");
        nm.createNotificationChannel(channel);
        if (worker == null || !worker.isAlive()) {
            startForeground(1, notification("Connecting", State.sessions(this)));
            running = true;
            worker = new Thread(this::loop, "session-monitor");
            worker.start();
        } else {
            HttpsURLConnection inFlight = connection;
            if (inFlight != null) inFlight.disconnect();
        }
        return START_STICKY;
    }
    private Notification notification(String status, JSONArray sessions) {
        int count = State.count(sessions);
        StringBuilder details = new StringBuilder(status);
        JSONObject newest = State.newest(sessions);
        String preview = newest == null ? "" : newest.optString("message");
        if ("Connected".equals(status) && !preview.trim().isEmpty()) {
            details.append("\n\n").append(newest.optString("title")).append(": ").append(preview).append("\n");
        }
        // Explicitly provide a separate public version without session names or previews.
        for (int i = 0; i < Math.min(8, sessions.length()); i++) {
            JSONObject s = sessions.optJSONObject(i);
            if (s != null) details.append("\n").append(s.optString("title", "Codex session")).append(" · ").append(State.status(s));
        }
        if (sessions.length() > 8) details.append("\n+").append(sessions.length() - 8).append(" more sessions");
        PendingIntent open = PendingIntent.getActivity(this, 2, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 3, new Intent(this, MonitorService.class).setAction("stop"), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_monitor)
            .setContentTitle("Agent Watch · " + count + " working")
            .setContentText("Connected".equals(status) && !preview.trim().isEmpty() ? preview : status).setStyle(new Notification.BigTextStyle().bigText(details.toString()))
            .setContentIntent(open).addAction(new Notification.Action.Builder(null, "Stop monitor", stop).build())
            .setOnlyAlertOnce(true).setOngoing(true).setShowWhen(false)
            .setCategory(Notification.CATEGORY_PROGRESS).setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_monitor)
                .setContentTitle("Agent Watch").setContentText(count + " reported working").build());
        // Promotion is a request; Android/OEM settings decide whether a status chip appears.
        if (Build.VERSION.SDK_INT >= 36 && count > 0 && "Connected".equals(status)) {
            Bundle extra = new Bundle();
            extra.putBoolean("android.requestPromotedOngoing", true);
            b.addExtras(extra);
            b.setShortCriticalText(count > 999 ? "999+run" : count + " run");
        }
        return b.build();
    }
    private void loop() {
        long delay = 2000;
        String revision = "";
        String configuredEndpoint = "", configuredToken = "";
        JSONArray rows = State.sessions(this);
        while (running) {
            String state = "Disconnected";
            String requestEndpoint = State.prefs(this).getString("endpoint", "");
            String requestToken = State.prefs(this).getString("token", "");
            if (!requestEndpoint.equals(configuredEndpoint) || !requestToken.equals(configuredToken)) {
                revision = "";
                rows = new JSONArray();
                configuredEndpoint = requestEndpoint;
                configuredToken = requestToken;
            }
            try {
                String query = revision.isEmpty() ? "" : "?since=" +
                    URLEncoder.encode(revision, "UTF-8") + "&wait=25&delta=1";
                URL url = new URL(requestEndpoint + "/v1/sessions" + query);
                if (!"https".equals(url.getProtocol()) || requestToken.trim().isEmpty()) throw new IllegalArgumentException();
                HttpsURLConnection c = (HttpsURLConnection)url.openConnection();
                connection = c;
                c.setConnectTimeout(5000); c.setReadTimeout(32000);
                c.setInstanceFollowRedirects(false); c.setUseCaches(false);
                c.setRequestProperty("Authorization", "Bearer " + requestToken);
                try {
                    int code = c.getResponseCode();
                    if (code == 401) throw new SecurityException();
                    if (code != 200) throw new java.io.IOException();
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    try (InputStream in = c.getInputStream()) {
                        byte[] buf = new byte[4096]; int n;
                        while ((n = in.read(buf)) != -1) {
                            if (bytes.size() + n > 2_000_000) throw new java.io.IOException();
                            bytes.write(buf, 0, n);
                        }
                    }
                    JSONObject response = new JSONObject(bytes.toString(StandardCharsets.UTF_8.name()));
                    if (!response.optString("error").isEmpty()) throw new IllegalStateException();
                    rows = State.merge(rows, response);
                    revision = response.optString("revision", "");
                    state = "Connected";
                    // No timer-based 2s idle polling once server supports long poll.
                    delay = revision.isEmpty() ? 2000 : 100;
                } finally { c.disconnect(); connection = null; }
            } catch (SecurityException e) { state = "Pairing rejected"; revision = ""; delay = 10000; }
            catch (Exception e) { revision = ""; delay = Math.min(30000, Math.max(4000, delay * 2)); }
            if (!running) break;
            if (!requestEndpoint.equals(State.prefs(this).getString("endpoint", "")) ||
                !requestToken.equals(State.prefs(this).getString("token", ""))) continue;
            String encoded = rows.toString();
            long now = System.currentTimeMillis();
            boolean changed = !encoded.equals(last) || !state.equals(previousStatus);
            if (changed || now - lastRender >= 60000) {
                android.content.SharedPreferences.Editor editor = State.prefs(this).edit().putString("connection", state);
                if (!encoded.equals(last)) editor.putString("sessions", encoded);
                if ("Connected".equals(state)) editor.putLong("checked", now);
                editor.apply();
                SessionWidget.refresh(this);
                // Don't repost the status chip for changes that are not visible in the notification.
                String fingerprint = State.notificationFingerprint(state, rows);
                if (!fingerprint.equals(previousNotification) && (Build.VERSION.SDK_INT < 33 ||
                    checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED)) {
                    getSystemService(NotificationManager.class).notify(1, notification(state, rows));
                    previousNotification = fingerprint;
                }
                last = encoded; previousStatus = state; lastRender = now;
            }
            try { Thread.sleep(delay); } catch (InterruptedException ignored) { break; }
        }
    }
    @Override public void onDestroy() {
        running = false;
        HttpsURLConnection c = connection;
        if (c != null) c.disconnect();
        if (worker != null) worker.interrupt();
        State.prefs(this).edit().putString("connection", "Monitor stopped").apply();
        SessionWidget.refresh(this);
        super.onDestroy();
    }
}
