package io.github.codexlivemonitor;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.widget.*;
import org.json.JSONArray;
import org.json.JSONObject;
import java.net.URI;

public class MainActivity extends Activity {
    private EditText endpoint, token;
    private TextView status, list, liveStatus;
    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener updates = (preferences,key) -> {
        if ("sessions".equals(key) || "connection".equals(key)) refresh();
    };
    private void refresh() {
        if (status != null) {
            JSONArray a = State.sessions(MainActivity.this);
            status.setText(State.prefs(MainActivity.this).getString("connection", "Not connected") + " · " + State.count(a) + " reported working");
            StringBuilder b = new StringBuilder();
            for (int i=0;i<a.length();i++) {
                JSONObject s = a.optJSONObject(i);
                if (s != null) b.append(s.optString("title")).append("  ·  ").append(State.status(s)).append("\n")
                    .append(s.optString("message")).append("\n\n");
            }
            list.setText(b.length() == 0 ? "No recent sessions" : b.toString());
            if (liveStatus != null) {
                String result = "Live Alert permission: not reported by this OS";
                try {
                    NotificationManager nm = getSystemService(NotificationManager.class);
                    boolean allowed = (Boolean)NotificationManager.class.getMethod("canPostPromotedNotifications").invoke(nm);
                    result = allowed ? "Live Alert permission: allowed (appearance is launcher-dependent)" :
                        "Live Alert permission: not enabled";
                } catch (Exception ignored) {}
                liveStatus.setText(result);
            }
        }
    }
    private TextView text(String value, int size) {
        TextView t = new TextView(this); t.setText(value); t.setTextSize(size); t.setTextColor(Color.WHITE); return t;
    }
    private Button button(String label, Runnable action) {
        Button b = new Button(this); b.setText(label); b.setOnClickListener(v -> action.run()); return b;
    }
    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        ScrollView scroll = new ScrollView(this);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int p = (int)(20 * getResources().getDisplayMetrics().density);
        layout.setPadding(p,p,p,p); scroll.addView(layout);
        TextView heading = text("Agent Watch", 32); heading.setTextColor(0xff77e2bc); layout.addView(heading);
        layout.addView(text("Read-only Codex session monitor", 15));
        layout.addView(text("\nPrivate HTTPS host", 14));
        endpoint = new EditText(this); endpoint.setSingleLine(true); endpoint.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI);
        endpoint.setHint("https://your-pc.example.ts.net"); endpoint.setText(State.prefs(this).getString("endpoint","")); layout.addView(endpoint);
        layout.addView(text("Pairing token", 14));
        token = new EditText(this); token.setSingleLine(true); token.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
        token.setText(State.prefs(this).getString("token","")); layout.addView(token);
        layout.addView(button("Start monitoring", this::startMonitor));
        layout.addView(button("Stop monitoring", () -> stopService(new Intent(this,MonitorService.class))));
        if (Build.VERSION.SDK_INT >= 36) {
            layout.addView(button("Enable Live Alerts / status chip", this::promotionSettings));
            liveStatus = text("Checking Live Alert permission…", 13);
            layout.addView(liveStatus);
        }
        layout.addView(text("\nAdd the Agent Watch widget from your launcher. Keep the monitoring notification enabled.\n",14));
        status = text("Not connected",16); status.setTextColor(0xff77e2bc); layout.addView(status);
        list = text("",15); layout.addView(list);
        setContentView(scroll);
        layout.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars = insets.getInsets(android.view.WindowInsets.Type.systemBars());
            view.setPadding(p + bars.left, p + bars.top, p + bars.right, p + bars.bottom);
            return insets;
        });
        layout.requestApplyInsets();
    }
    private void promotionSettings() {
        try { startActivity(new Intent("android.settings.APP_NOTIFICATION_PROMOTION_SETTINGS")
            .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName())); }
        catch (Exception unavailable) {
            try { startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName())); }
            catch (Exception ignored) { Toast.makeText(this,"Open app notification settings on your phone",Toast.LENGTH_LONG).show(); }
        }
    }
    private void startMonitor() {
        String host = endpoint.getText().toString().trim().replaceAll("/+$","");
        String secret = token.getText().toString().trim();
        try {
            URI uri = new URI(host);
            if (!"https".equals(uri.getScheme()) || uri.getHost()==null || uri.getUserInfo()!=null ||
                uri.getQuery()!=null || uri.getFragment()!=null || (uri.getPath()!=null && !uri.getPath().isEmpty()) || secret.length()<32) throw new Exception();
        } catch(Exception e) {
            Toast.makeText(this,"Enter a valid HTTPS origin and pairing token",Toast.LENGTH_LONG).show(); return;
        }
        boolean changed = !host.equals(State.prefs(this).getString("endpoint","")) || !secret.equals(State.prefs(this).getString("token",""));
        android.content.SharedPreferences.Editor editor = State.prefs(this).edit().putString("endpoint",host).putString("token",secret);
        if (changed) editor.remove("sessions").remove("checked").putString("connection","Connecting");
        editor.apply();
        SessionWidget.refresh(this);
        if (Build.VERSION.SDK_INT>=33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},10);
        else launch();
    }
    private void launch() { startForegroundService(new Intent(this,MonitorService.class)); }
    @Override public void onRequestPermissionsResult(int request, String[] perms, int[] grants) {
        super.onRequestPermissionsResult(request,perms,grants);
        if (request==10 && grants.length>0 && grants[0]==PackageManager.PERMISSION_GRANTED) launch();
        else Toast.makeText(this,"Notifications are required for background monitoring",Toast.LENGTH_LONG).show();
    }
    @Override protected void onResume() { super.onResume(); State.prefs(this).registerOnSharedPreferenceChangeListener(updates); refresh(); }
    @Override protected void onPause() { State.prefs(this).unregisterOnSharedPreferenceChangeListener(updates); super.onPause(); }
}
