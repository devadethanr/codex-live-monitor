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
import android.view.View;

public class SessionWidget extends AppWidgetProvider {
    private static final String PREFIX="io.github.codexlivemonitor.widget.";
    @Override public void onUpdate(Context context, AppWidgetManager manager, int[] ids) { refresh(context); }
    @Override public void onReceive(Context c, Intent i) {
        String action=i.getAction();
        if((PREFIX+"PREV").equals(action)) State.cycle(c,-1);
        else if((PREFIX+"NEXT").equals(action)) State.cycle(c,1);
        else if((PREFIX+"OLDER").equals(action)) State.page(c,true);
        else if((PREFIX+"LATEST").equals(action)) State.page(c,false);
        else super.onReceive(c,i);
    }
    private static PendingIntent action(Context c,String a,int code) {
        return PendingIntent.getBroadcast(c,code,new Intent(c,SessionWidget.class).setAction(PREFIX+a),
            PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
    }
    static void refresh(Context context) {
        AppWidgetManager manager = AppWidgetManager.getInstance(context);
        int[] ids = manager.getAppWidgetIds(new ComponentName(context, SessionWidget.class));
        if (ids.length == 0) return;
        JSONArray sessions = State.sessions(context);
        JSONObject selected=State.selected(context,sessions);
        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.widget);
        int accent=State.accent(context);
        views.setInt(R.id.widget_bg,"setColorFilter",State.bg(context));
        views.setTextViewText(R.id.header,selected==null?"No sessions":selected.optString("title","Codex session"));
        long checked=State.prefs(context).getLong("checked",0);
        String state=State.prefs(context).getString("connection","Open to connect");
        views.setTextViewText(R.id.connection,state+" · "+State.count(sessions)+" working"+
            (sessions.length()>1?" / "+sessions.length():"")+(checked>0?" · "+State.stamp(checked/1000):""));
        String label=selected==null?"":State.status(selected)+" · "+State.activity(selected);
        if(selected!=null && State.status(selected).equals(State.activity(selected))) label=State.status(selected);
        views.setTextViewText(R.id.live_activity,label);
        views.setTextColor(R.id.live_activity,accent);
        views.setTextViewText(R.id.metrics,selected==null?"":State.metrics(selected)+
            (State.prefs(context).getLong("history_before",-1)>=0?" · Older page":""));
        views.setOnClickPendingIntent(R.id.header,PendingIntent.getActivity(context,1,new Intent(context,MainActivity.class),
            PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT));
        views.setOnClickPendingIntent(R.id.prev,action(context,"PREV",10));
        views.setOnClickPendingIntent(R.id.next,action(context,"NEXT",11));
        views.setOnClickPendingIntent(R.id.older,action(context,"OLDER",12));
        views.setOnClickPendingIntent(R.id.latest,action(context,"LATEST",13));
        views.setOnClickPendingIntent(R.id.open_chat,PendingIntent.getActivity(context,14,State.chatIntent(context,selected),
            PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT));
        views.setTextColor(R.id.older,State.prefs(context).getLong("history_next",-1)>=0?accent:0xff777777);
        views.setTextColor(R.id.latest,accent);
        views.setTextColor(R.id.open_chat,accent);
        views.setViewVisibility(R.id.prev,sessions.length()>1?View.VISIBLE:View.GONE);
        views.setViewVisibility(R.id.next,sessions.length()>1?View.VISIBLE:View.GONE);
        JSONArray history=State.history(context,selected);
        RemoteViews.RemoteCollectionItems.Builder rows=new RemoteViews.RemoteCollectionItems.Builder()
            .setHasStableIds(true).setViewTypeCount(1);
        for(int i=0;i<Math.min(36,history.length());i++) {
            JSONObject e=history.optJSONObject(i);
            if(e==null)continue;
            RemoteViews row=new RemoteViews(context.getPackageName(),R.layout.session_row);
            String kind=e.optString("kind");
            String stamp=State.stamp(e.optLong("at"));
            row.setTextViewText(R.id.title,("message".equals(kind)?"UPDATE":"tool".equals(kind)?"ACTIVITY":"STATUS")+
                (stamp.isEmpty()?"":"  ·  "+stamp));
            row.setTextViewText(R.id.message,e.optString("text"));
            row.setTextColor(R.id.message,"message".equals(kind)?0xffeeeeee:accent);
            rows.addItem(e.optLong("id",i),row);
        }
        if(history.length()==0 && selected!=null && !selected.optString("message").isEmpty() && State.prefs(context).getLong("history_before",-1)<0) {
            RemoteViews row=new RemoteViews(context.getPackageName(),R.layout.session_row);
            row.setTextViewText(R.id.title,"LATEST UPDATE");
            row.setTextViewText(R.id.message,selected.optString("message"));
            rows.addItem(-1,row);
        }
        views.setRemoteAdapter(R.id.sessions,rows.build());
        views.setEmptyView(R.id.sessions,R.id.empty);
        views.setTextViewText(R.id.empty, selected==null?"No recent sessions":
            State.prefs(context).getString("history_error","Waiting for updates…"));
        manager.updateAppWidget(ids,views);
    }
}
