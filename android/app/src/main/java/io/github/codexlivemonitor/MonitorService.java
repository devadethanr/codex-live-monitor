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
import java.io.FileNotFoundException;
import javax.net.ssl.HttpsURLConnection;
import java.nio.charset.StandardCharsets;

public class MonitorService extends Service {
    static final String CHANNEL = "agent-watch-live";
    private volatile boolean running, refreshRequested;
    private Thread worker;
    private volatile HttpsURLConnection connection;
    private String last = "", previousStatus = "", previousNotification = "";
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
            State.prefs(this).edit().putBoolean("monitor_running",true).apply();
            running = true;
            worker = new Thread(this::loop, "session-monitor");
            worker.start();
        } else {
            refreshRequested=true;
            HttpsURLConnection inFlight=connection;
            if(inFlight!=null) inFlight.disconnect();
            worker.interrupt();
        }
        return START_STICKY;
    }
    private JSONObject alertSession(JSONArray rows) {
        JSONObject selected=State.selected(this,rows);
        if(selected!=null && State.active(selected)) return selected;
        for(int i=0;i<rows.length();i++) {
            JSONObject r=rows.optJSONObject(i);
            if(r!=null && State.active(r)) return r;
        }
        return selected;
    }
    private Notification notification(String status, JSONArray sessions) {
        int count=State.count(sessions);
        JSONObject current=alertSession(sessions);
        boolean active="Connected".equals(status) && count>0;
        String title=current==null?"Agent Watch":current.optString("title","Codex session");
        String activity=current==null?status:State.activity(current);
        String preview=current==null?"":current.optString("message").trim();
        String detail=active?activity+" · "+State.metrics(current):status+(current==null?"":" · "+State.status(current));
        String content=detail+(preview.isEmpty()?"":"\n"+preview);
        PendingIntent open=PendingIntent.getActivity(this,2,new Intent(this,MainActivity.class),
            PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent chat=PendingIntent.getActivity(this,3,State.chatIntent(this,current),
            PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b=new Notification.Builder(this,CHANNEL).setSmallIcon(R.drawable.ic_monitor)
            .setContentTitle(title).setContentText(content).setSubText(active?count+" running":status)
            .setContentIntent(open).addAction(new Notification.Action.Builder(null,"Open ChatGPT",chat).build())
            .setOnlyAlertOnce(true).setOngoing(true).setShowWhen(false).setColor(State.accent(this))
            .setCategory(Notification.CATEGORY_PROGRESS).setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(new Notification.Builder(this,CHANNEL).setSmallIcon(R.drawable.ic_monitor)
                .setContentTitle("Agent Watch").setContentText(count+" working").build());
        if(Build.VERSION.SDK_INT>=36 && active) {
            // Native system-controlled progress animation; no invented completion percentage.
            b.setStyle(new Notification.ProgressStyle().setProgressIndeterminate(true));
            long started=current==null?0:current.optLong("turn_started_at");
            if(started>0 && started<=System.currentTimeMillis()/1000) {
                b.setWhen(started*1000).setShowWhen(true).setUsesChronometer(true);
            }
            Bundle extra=new Bundle();
            extra.putBoolean("android.requestPromotedOngoing",true);
            b.addExtras(extra);
            int cmds=current==null?0:current.optInt("commands");
            b.setShortCriticalText(count==1 && cmds>0?(cmds>99?"99+ cmd":cmds+" cmd"):(count>999?"999+run":count+" run"));
        } else {
            b.setStyle(new Notification.BigTextStyle().bigText(content));
        }
        return b.build();
    }
    private JSONObject get(String endpoint,String secret,String path) throws Exception {
        URL url=new URL(endpoint+path);
        if(!"https".equals(url.getProtocol())||secret.trim().isEmpty()) throw new IllegalArgumentException();
        HttpsURLConnection c=(HttpsURLConnection)url.openConnection();
        connection=c;
        c.setConnectTimeout(5000);c.setReadTimeout(32000);
        c.setInstanceFollowRedirects(false);c.setUseCaches(false);
        c.setRequestProperty("Authorization","Bearer "+secret);
        try {
            int code=c.getResponseCode();
            if(code==401)throw new SecurityException();
            if(code==404)throw new FileNotFoundException();
            if(code!=200)throw new java.io.IOException();
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();
            try(InputStream in=c.getInputStream()) {
                byte[] buf=new byte[4096];int n;
                while((n=in.read(buf))!=-1) {
                    if(bytes.size()+n>2_000_000)throw new java.io.IOException();
                    bytes.write(buf,0,n);
                }
            }
            return new JSONObject(bytes.toString(StandardCharsets.UTF_8.name()));
        } finally {c.disconnect();connection=null;}
    }
    private boolean refreshHistory(String endpoint,String secret,JSONArray rows,String revision) {
        JSONObject row=State.selected(this,rows);
        if(row==null)return false;
        String id=row.optString("id");
        android.content.SharedPreferences p=State.prefs(this);
        if(!id.equals(p.getString("selected",""))) {
            p.edit().putString("selected",id).remove("history").remove("history_session")
                .putLong("history_before",-1).putLong("history_next",-1).remove("history_key").apply();
        }
        long before=p.getLong("history_before",-1);
        String epoch=revision.contains(":")?revision.substring(0,revision.indexOf(':')):revision;
        String key=id+"|"+epoch+"|"+before+"|"+(before<0?row.optLong("history_version",0):0);
        if(key.equals(p.getString("history_key","")))return false;
        try {
            String path="/v1/history?id="+URLEncoder.encode(id,"UTF-8")+(before>=0?"&before="+before:"");
            JSONObject answer=get(endpoint,secret,path);
            if(!id.equals(p.getString("selected",""))||before!=p.getLong("history_before",-1)||
                !endpoint.equals(p.getString("endpoint",""))||!secret.equals(p.getString("token","")))return false;
            JSONArray entries=answer.getJSONArray("entries");
            p.edit().putString("history_session",id).putString("history",entries.toString())
                .putLong("history_next",answer.isNull("next_before")?-1:answer.optLong("next_before",-1))
                .putString("history_key",key).putString("history_error","No public updates on this page").apply();
            return true;
        } catch(FileNotFoundException e) {
            if(!id.equals(p.getString("selected","")))return false;
            p.edit().putString("history_key",key).putString("history_error","Update the Windows monitor for history").apply();
            return true;
        } catch(Exception e) {return false;}
    }
    private void loop() {
        long delay=2000;
        String revision="",configuredEndpoint="",configuredToken="";
        JSONArray rows=State.sessions(this);
        while(running) {
            String state="Disconnected";
            String endpoint=State.prefs(this).getString("endpoint","");
            String secret=State.prefs(this).getString("token","");
            boolean refresh=refreshRequested;
            refreshRequested=false;
            Thread.interrupted();
            if(!endpoint.equals(configuredEndpoint)||!secret.equals(configuredToken)) {
                revision=""; rows=new JSONArray();
                configuredEndpoint=endpoint; configuredToken=secret;
            }
            try {
                String query=revision.isEmpty()||refresh?"":"?since="+URLEncoder.encode(revision,"UTF-8")+"&wait=25&delta=1";
                JSONObject response=get(endpoint,secret,"/v1/sessions"+query);
                if(!response.optString("error").isEmpty())throw new IllegalStateException();
                rows=State.merge(rows,response);revision=response.optString("revision","");
                state="Connected";delay=revision.isEmpty()?2000:100;
            }catch(SecurityException e){state="Pairing rejected";revision="";delay=10000;}
            catch(Exception e){
                if(refreshRequested)continue;
                revision="";delay=Math.min(30000,Math.max(4000,delay*2));
            }
            if(!running)break;
            if(!endpoint.equals(State.prefs(this).getString("endpoint",""))||
                !secret.equals(State.prefs(this).getString("token","")))continue;
            String encoded=rows.toString();
            long now=System.currentTimeMillis();
            boolean changed=!encoded.equals(last)||!state.equals(previousStatus);
            if(changed||now-lastRender>=60000) {
                android.content.SharedPreferences.Editor editor=State.prefs(this).edit().putString("connection",state);
                if(!encoded.equals(last))editor.putString("sessions",encoded);
                if("Connected".equals(state))editor.putLong("checked",now);
                editor.apply();last=encoded;previousStatus=state;lastRender=now;
            }
            boolean historyChanged="Connected".equals(state)&&refreshHistory(endpoint,secret,rows,revision);
            if(changed||historyChanged||refresh||now==lastRender)SessionWidget.refresh(this);
            String fingerprint=State.notificationFingerprint(state,rows)+"|"+State.accent(this)+"|"+
                State.prefs(this).getString("selected","");
            if(!fingerprint.equals(previousNotification)&&(Build.VERSION.SDK_INT<33||
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)==android.content.pm.PackageManager.PERMISSION_GRANTED)) {
                getSystemService(NotificationManager.class).notify(1,notification(state,rows));previousNotification=fingerprint;
            }
            try{Thread.sleep(delay);}catch(InterruptedException ignored){}
        }
    }
    @Override public void onDestroy() {
        running=false; HttpsURLConnection c=connection;
        if(c!=null)c.disconnect();
        if(worker!=null)worker.interrupt();
        State.prefs(this).edit().putBoolean("monitor_running",false).putString("connection","Monitor stopped").apply();
        SessionWidget.refresh(this);super.onDestroy();
    }
}
