package io.github.codexlivemonitor;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/** Present only in the isolated, non-distributable emulator benchmark variant. */
public class BenchmarkActivity extends Activity {
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        String endpoint=getIntent().getStringExtra("endpoint");
        String token=getIntent().getStringExtra("token");
        if ("https://127.0.0.1:18769".equals(endpoint) && token!=null && token.startsWith("benchmark-")) {
            State.prefs(this).edit().clear().putString("endpoint",endpoint).putString("token",token).apply();
            startForegroundService(new Intent(this,MonitorService.class));
        }
        finish();
    }
}
