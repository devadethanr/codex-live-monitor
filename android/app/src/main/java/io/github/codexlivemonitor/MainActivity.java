package io.github.codexlivemonitor;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.widget.*;
import org.json.JSONArray;
import org.json.JSONObject;
import java.net.URI;

public class MainActivity extends Activity {
    private EditText endpoint,token;
    private TextView title,status,activity,metrics,list,liveStatus;
    private LinearLayout root,settings;
    private Button older;
    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener updates=(p,key)->{
        if(key.startsWith("history")||key.equals("sessions")||key.equals("connection")||key.equals("selected"))refresh();
    };
    private void refresh() {
        if(status==null)return;
        JSONArray rows=State.sessions(this);
        JSONObject selected=State.selected(this,rows);
        title.setText(selected==null?"Agent Watch":selected.optString("title","Codex session"));
        status.setText(State.prefs(this).getString("connection","Not connected")+" · "+State.count(rows)+" working · "+rows.length()+" sessions");
        activity.setText(selected==null?"No recent sessions":State.status(selected)+" · "+State.activity(selected));
        metrics.setText(State.metrics(selected));
        JSONArray entries=State.history(this,selected);
        StringBuilder b=new StringBuilder();
        for(int i=0;i<entries.length();i++){
            JSONObject e=entries.optJSONObject(i);
            if(e==null)continue;
            String time=State.stamp(e.optLong("at"));
            b.append(e.optString("kind").toUpperCase(java.util.Locale.ROOT));
            if(!time.isEmpty())b.append(" · ").append(time);
            b.append("\n").append(e.optString("text")).append("\n\n");
        }
        if(b.length()==0&&selected!=null&&State.prefs(this).getLong("history_before",-1)<0)b.append(selected.optString("message"));
        list.setText(b.length()>0?b.toString():State.prefs(this).getString("history_error","No public updates yet"));
        older.setEnabled(State.prefs(this).getLong("history_next",-1)>=0);
        if(liveStatus!=null&&Build.VERSION.SDK_INT>=36){
            try{
                NotificationManager nm=getSystemService(NotificationManager.class);
                boolean promoted=false;
                for(android.service.notification.StatusBarNotification n:nm.getActiveNotifications())
                    if((n.getNotification().flags&Notification.FLAG_PROMOTED_ONGOING)!=0)promoted=true;
                liveStatus.setText(promoted?"Live Alert: promoted by Android":
                    nm.canPostPromotedNotifications()?"Live Alert: allowed; system chooses presentation":"Live Alert: not enabled");
            }catch(Exception e){liveStatus.setText("Live Alert status unavailable");}
        }
    }
    private TextView text(String value,int size){
        TextView t=new TextView(this);t.setText(value);t.setTextSize(size);t.setTextColor(Color.WHITE);return t;
    }
    private Button button(String label,Runnable action){
        Button b=new Button(this);b.setText(label);b.setAllCaps(false);
        b.setTextColor(Color.WHITE);b.setBackgroundTintList(ColorStateList.valueOf(0xff353535));
        b.setOnClickListener(v->action.run());return b;
    }
    private void pairRow(LinearLayout parent,Button a,Button b){
        LinearLayout row=new LinearLayout(this);row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(a,new LinearLayout.LayoutParams(0,-2,1));row.addView(b,new LinearLayout.LayoutParams(0,-2,1));parent.addView(row);
    }
    private void openChat(){
        try{startActivity(State.chatIntent(this,State.selected(this,State.sessions(this))));}
        catch(Exception e){Toast.makeText(this,"Open ChatGPT manually",Toast.LENGTH_SHORT).show();}
    }
    private void chatLink(){
        JSONObject row=State.selected(this,State.sessions(this));
        if(row==null){Toast.makeText(this,"Connect a conversation first",Toast.LENGTH_SHORT).show();return;}
        String key="chat_link_"+row.optString("id");
        EditText value=new EditText(this);value.setSingleLine(true);value.setHint("https://chatgpt.com/c/…");
        value.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI);
        value.setText(State.prefs(this).getString(key,""));
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Conversation link")
            .setMessage("Paste an existing private ChatGPT conversation URL if available. For local remote chats without a link, Open ChatGPT launches the app; choose the thread in Remote.")
            .setView(value).setNegativeButton("Cancel",null).setPositiveButton("Save",null).create();
        dialog.setOnShowListener(d->dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            String link=value.getText().toString().trim();
            if(!link.isEmpty()&&!State.validChatLink(link)){
                value.setError("Use a private https://chatgpt.com/c/ or /codex/ link");return;
            }
            State.prefs(this).edit().putString(key,link).apply();State.kick(this);dialog.dismiss();
        }));dialog.show();
    }
    private void applyTheme(int bg,int accent){
        // Maintain readability: dark background and clearly contrasting foreground accent.
        if(Color.luminance(bg)>0.12 || Color.luminance(accent)<0.35 ||
            (Color.luminance(accent)+0.05)/(Color.luminance(bg)+0.05)<4.5) {
            Toast.makeText(this,"Choose a darker background and a lighter accent",Toast.LENGTH_LONG).show();return;
        }
        State.prefs(this).edit().putInt("background",bg).putInt("accent",accent).apply();
        root.setBackgroundColor(bg);activity.setTextColor(accent);title.setTextColor(accent);
        State.kick(this);
    }
    private void chooseTheme(){
        String[] names={"Obsidian / silver","Graphite / white","Midnight / ice blue","Charcoal / mint","Obsidian / amber","Custom hex colors"};
        int[] bgs={0xff101010,0xff262626,0xff121a25,0xff1c1c1c,0xff101010};
        int[] accents={0xffdedede,0xffffffff,0xff9dd5ff,0xff77e2bc,0xffffcf80};
        new AlertDialog.Builder(this).setTitle("Widget colors").setItems(names,(d,n)->{
            if(n<bgs.length)applyTheme(bgs[n],accents[n]);else{
                LinearLayout fields=new LinearLayout(this);fields.setOrientation(LinearLayout.VERTICAL);
                EditText bg=new EditText(this),ac=new EditText(this);
                bg.setHint("Background #RRGGBB");ac.setHint("Accent #RRGGBB");
                bg.setText(String.format("#%06X",State.bg(this)&0xffffff));ac.setText(String.format("#%06X",State.accent(this)&0xffffff));
                fields.addView(bg);fields.addView(ac);
                new AlertDialog.Builder(this).setTitle("Custom colors").setView(fields).setNegativeButton("Cancel",null)
                    .setPositiveButton("Apply",(q,k)->{
                        try{
                            String x=bg.getText().toString().trim(),y=ac.getText().toString().trim();
                            if(!x.matches("#[0-9a-fA-F]{6}")||!y.matches("#[0-9a-fA-F]{6}"))throw new IllegalArgumentException();
                            applyTheme(Color.parseColor(x),Color.parseColor(y));
                        }catch(Exception e){Toast.makeText(this,"Use #RRGGBB colors",Toast.LENGTH_SHORT).show();}
                    }).show();
            }
        }).show();
    }
    @Override public void onCreate(Bundle b){
        super.onCreate(b);
        ScrollView scroll=new ScrollView(this);root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(State.bg(this));int p=(int)(18*getResources().getDisplayMetrics().density);
        root.setPadding(p,p,p,p);scroll.addView(root);
        title=text("Agent Watch",26);title.setTextColor(State.accent(this));root.addView(title);
        status=text("Not connected",13);status.setTextColor(0xffaaaaaa);root.addView(status);
        activity=text("",17);activity.setTextColor(State.accent(this));root.addView(activity);
        metrics=text("",12);metrics.setTextColor(0xffaaaaaa);root.addView(metrics);
        pairRow(root,button("‹ Conversation",()->State.cycle(this,-1)),button("Conversation ›",()->State.cycle(this,1)));
        pairRow(root,button("Open ChatGPT ↗",this::openChat),button("Conversation link",this::chatLink));
        pairRow(root,button("Latest",()->State.page(this,false)),older=button("Older ↓",()->State.page(this,true)));
        root.addView(button("Connection & appearance",()->settings.setVisibility(settings.getVisibility()==View.VISIBLE?View.GONE:View.VISIBLE)));
        settings=new LinearLayout(this);settings.setOrientation(LinearLayout.VERTICAL);root.addView(settings);
        settings.addView(text("Private HTTPS host",14));
        endpoint=new EditText(this);endpoint.setSingleLine(true);endpoint.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI);
        endpoint.setHint("https://your-pc.example.ts.net");endpoint.setText(State.prefs(this).getString("endpoint",""));settings.addView(endpoint);
        settings.addView(text("Pairing token",14));
        token=new EditText(this);token.setSingleLine(true);token.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
        token.setText(State.prefs(this).getString("token",""));settings.addView(token);
        pairRow(settings,button("Start monitor",this::startMonitor),button("Stop monitor",()->stopService(new Intent(this,MonitorService.class))));
        settings.addView(button("Widget colors",this::chooseTheme));
        if(Build.VERSION.SDK_INT>=36){
            settings.addView(button("Enable Live Alerts / status chip",this::promotionSettings));
            liveStatus=text("",12);settings.addView(liveStatus);
        }
        settings.setVisibility(State.prefs(this).getString("endpoint","").isEmpty()?View.VISIBLE:View.GONE);
        list=text("",15);list.setLineSpacing(3,1);root.addView(list);setContentView(scroll);
        root.setOnApplyWindowInsetsListener((view,insets)->{
            android.graphics.Insets bars=insets.getInsets(android.view.WindowInsets.Type.systemBars());
            view.setPadding(p+bars.left,p+bars.top,p+bars.right,p+bars.bottom);return insets;
        });root.requestApplyInsets();
    }
    private void promotionSettings(){
        try{startActivity(new Intent("android.settings.APP_NOTIFICATION_PROMOTION_SETTINGS").putExtra(Settings.EXTRA_APP_PACKAGE,getPackageName()));}
        catch(Exception unavailable){
            try{startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,getPackageName()));}
            catch(Exception ignored){Toast.makeText(this,"Open app notification settings",Toast.LENGTH_LONG).show();}
        }
    }
    private void startMonitor(){
        String host=endpoint.getText().toString().trim().replaceAll("/+$","");
        String secret=token.getText().toString().trim();
        try{
            URI uri=new URI(host);
            if(!"https".equals(uri.getScheme())||uri.getHost()==null||uri.getUserInfo()!=null||
               uri.getQuery()!=null||uri.getFragment()!=null||(uri.getPath()!=null&&!uri.getPath().isEmpty())||secret.length()<32)throw new Exception();
        }catch(Exception e){Toast.makeText(this,"Enter a valid HTTPS origin and pairing token",Toast.LENGTH_LONG).show();return;}
        boolean changed=!host.equals(State.prefs(this).getString("endpoint",""))||!secret.equals(State.prefs(this).getString("token",""));
        android.content.SharedPreferences.Editor editor=State.prefs(this).edit().putString("endpoint",host).putString("token",secret);
        if(changed)editor.remove("sessions").remove("checked").remove("selected").remove("history")
            .remove("history_session").remove("history_key").putLong("history_before",-1).putLong("history_next",-1).putString("connection","Connecting");
        editor.apply();SessionWidget.refresh(this);
        if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},10);else launch();
    }
    private void launch(){startForegroundService(new Intent(this,MonitorService.class));}
    @Override public void onRequestPermissionsResult(int request,String[] perms,int[] grants){
        super.onRequestPermissionsResult(request,perms,grants);
        if(request==10&&grants.length>0&&grants[0]==PackageManager.PERMISSION_GRANTED)launch();
        else Toast.makeText(this,"Notifications are needed for background monitoring",Toast.LENGTH_LONG).show();
    }
    @Override protected void onResume(){super.onResume();State.prefs(this).registerOnSharedPreferenceChangeListener(updates);refresh();}
    @Override protected void onPause(){State.prefs(this).unregisterOnSharedPreferenceChangeListener(updates);super.onPause();}
}
