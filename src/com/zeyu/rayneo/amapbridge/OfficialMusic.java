package com.zeyu.rayneo.amapbridge;

import android.app.Activity;
import android.content.*;
import android.graphics.Bitmap;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;
import de.robv.android.xposed.*;

/** Official App owns playback; reuse the host's TMU1 UI, arbitration and ACK transport. */
final class OfficialMusic {
    private static final Handler main=new Handler(Looper.getMainLooper());
    private static final ExecutorService io=Executors.newSingleThreadExecutor();
    private static final OfficialMusicPolicy policy=new OfficialMusicPolicy();
    private static ClassLoader loader;
    private static Class<?> player, bridge, codec;
    private static Context app;
    private static SharedPreferences preferences;
    private static MediaSessionManager manager;
    private static MediaController controller;
    private static MediaController.Callback callback;
    private static boolean watching, internalClose;
    private static int backgroundDepth, uiDepth;
    private static LinearLayout musicBody;
    private static PlaybackState playback;
    private static long duration, ticket, displayed=-1, deadline;
    private static String identity="", title="", artist="", note="请在官方网易云播放歌曲";
    private static boolean pendingDisplay, lifeLogSession;
    private static long musicFallbackTicket=-1;
    private static final List<XC_MethodHook.Unhook> hooks=new ArrayList<>();

    static void install(ClassLoader classLoader) throws Throwable {
        try { installHooks(classLoader); }
        catch(Throwable error){
            for(XC_MethodHook.Unhook hook:hooks)hook.unhook();
            hooks.clear();throw error;
        }
    }
    private static void installHooks(ClassLoader classLoader) throws Exception {
        loader=classLoader;
        player=Class.forName("com.turboio.addon.MusicPlayer",false,loader);
        bridge=Class.forName("com.turboio.addon.MusicBridge",false,loader);
        codec=Class.forName("com.turboio.addon.MusicCodec",false,loader);
        Class<?> song=Class.forName(player.getName()+"$Song",false,loader);
        hook(player,"init",new Class[]{Context.class},new XC_MethodHook(){
            protected void afterHookedMethod(MethodHookParam p){if(!p.hasThrowable())safe(()->init((Context)p.args[0]));}
        });
        replace("position",new Class[0],p->position());
        replace("duration",new Class[0],p->duration);
        replace("playing",new Class[0],p->playing());
        replace("status",new Class[0],p->note+"\n"+call(bridge,"status"));
        replace("play",new Class[]{boolean.class},p->{command((boolean)p.args[0]?2:3);return null;});
        replace("seek",new Class[]{long.class},p->{
            if(controller!=null && playback!=null && (playback.getActions()&PlaybackState.ACTION_SEEK_TO)!=0)
                controller.getTransportControls().seekTo(Math.max(0,Math.min(duration,(long)p.args[0])));
            return null;
        });
        replace("skip",new Class[]{int.class},p->{command((int)p.args[0]>0?4:5);return null;});
        replace("select",new Class[]{song,List.class},p->{launch();return null;});
        replace("install",new Class[]{String.class,long.class,boolean.class},p->null);
        replace("testDisplay",new Class[0],p->{launch();return null;});
        replace("showOnGlasses",new Class[0],p->{show();return null;});
        replace("showOnGlasses",new Class[]{long.class,long.class,int.class},p->null);
        replace("closeDisplay",new Class[0],p->{close();return null;});
        replace("sync",new Class[]{boolean.class},p->{
            boolean enabled=(boolean)p.args[0];
            XposedHelpers.setStaticBooleanField(player,"sync",enabled);
            ((SharedPreferences)get("prefs")).edit().putBoolean("sync",enabled).apply();
            preferences.edit().putBoolean("closed",false).apply();
            policy.update(enabled,!identity.isEmpty(),playing());
            if(!enabled){pendingDisplay=false;lifeLogSession=false;closeBridge();}else requestDisplay();
            call(player,"notifyUI");return null;
        });
        hook(player,"background",new Class[0],new XC_MethodHook(){
            protected void beforeHookedMethod(MethodHookParam p){backgroundDepth++;}
            protected void afterHookedMethod(MethodHookParam p){backgroundDepth--;}
        });
        hook(bridge,"close",new Class[0],new XC_MethodHook(){
            protected void beforeHookedMethod(MethodHookParam p){if(!internalClose && backgroundDepth==0)safe(()->suppress());}
        });
        hook(bridge,"rejected",new Class[]{int.class,Class.forName("com.turboio.addon.TransferGate$State",false,loader),int.class},new XC_MethodHook(){
            protected void afterHookedMethod(MethodHookParam p){
                // The host treats only a matched OPEN/BUSY as definitely not entered.
                // Other failed delivery retains the lease until explicit idle confirmation.
                if((int)p.args[0]==XposedHelpers.getStaticIntField(codec,"OPEN") && (int)p.args[2]==3
                    && "REJECTED".equals(String.valueOf(p.args[1])) && !bool(bridge,"active")
                    && !XposedHelpers.getStaticBooleanField(bridge,"failed"))safe(()->suppress());
            }
        });
        hook(bridge,"resetAfterUserConfirmation",new Class[0],new XC_MethodHook(){
            protected void afterHookedMethod(MethodHookParam p){
                if(!bool(bridge,"active")&&!bool(bridge,"busy")&&!XposedHelpers.getStaticBooleanField(bridge,"failed"))safe(()->suppress());
            }
        });
        installUI();
        XposedBridge.log("RayNeoMusic: official NetEase hooks installed");
    }

    private interface Operation {Object run(XC_MethodHook.MethodHookParam p)throws Exception;}
    private interface Work {void run()throws Exception;}
    private static void safe(Work work){try{work.run();}catch(Throwable e){
        note="官方网易云接入异常："+e.getClass().getSimpleName();
        XposedBridge.log("RayNeoMusic: "+e.getClass().getSimpleName());
    }}
    private static void hook(Class<?> c,String name,Class<?>[] types,XC_MethodHook h)throws Exception {
        Method m=c.getDeclaredMethod(name,types);m.setAccessible(true);hooks.add(XposedBridge.hookMethod(m,h));
    }
    private static void replace(String name,Class<?>[] types,Operation operation)throws Exception {
        hook(player,name,types,new XC_MethodHook(){
            protected void beforeHookedMethod(MethodHookParam p){
                // Never fall back to the anonymous audio player on adapter failure.
                Object result=null;try{result=operation.run(p);}catch(Throwable e){
                    note="官方网易云控制不可用";
                    Class<?> type=((Method)p.method).getReturnType();
                    if(type==long.class)result=0L;
                    else if(type==boolean.class)result=false;
                    else if(type==String.class)result=note;
                    XposedBridge.log("RayNeoMusic: control failed: "+e.getClass().getSimpleName());
                }
                p.setResult(result);
            }
        });
    }
    private static Object call(Class<?> c,String name,Object... args){return XposedHelpers.callStaticMethod(c,name,args);}
    private static Object get(String name){return XposedHelpers.getStaticObjectField(player,name);}
    private static void set(String name,Object value){XposedHelpers.setStaticObjectField(player,name,value);}
    private static boolean bool(Class<?> c,String name){return Boolean.TRUE.equals(call(c,name));}
    private static boolean sync(){return XposedHelpers.getStaticBooleanField(player,"sync");}

    private static void init(Context context)throws Exception {
        if(app==null){
            app=context.getApplicationContext();preferences=app.getSharedPreferences("rayneo_official_music",0);
            manager=(MediaSessionManager)app.getSystemService(Context.MEDIA_SESSION_SERVICE);
            policy.update(sync(),false,false);
            if(preferences.getBoolean("closed",false))policy.close();
            Class<?> source=Class.forName(bridge.getName()+"$Source",false,loader);
            Object adapter=Proxy.newProxyInstance(loader,new Class[]{source},(proxy,m,args)->{
                if("state".equals(m.getName()))return call(codec,"state",position(),duration,playing(),
                        XposedHelpers.getStaticIntField(player,"mode"),(long)args[0],title,artist);
                if("command".equals(m.getName())){safe(()->{
                    int event=(int)args[0];
                    if(event==6)suppress();else if(event==1)show();else if(sync())command(event);
                });return null;}
                if("toString".equals(m.getName()))return "OfficialNetEase";
                if("hashCode".equals(m.getName()))return System.identityHashCode(proxy);
                return proxy==args[0];
            });
            call(bridge,"init",app,adapter);
        }
        ComponentName access=new ComponentName(app.getPackageName(),"im.zoe.labs.flutter_notification_listener.NotificationsHandlerService");
        try {
            if(!watching){manager.addOnActiveSessionsChangedListener(OfficialMusic::sessions,access,main);watching=true;}
            sessions(manager.getActiveSessions(access));
        }catch(SecurityException e){bind(null);note="请在系统通知使用权中允许 Turbo IO";}
    }

    private static void sessions(List<MediaController> list) {
        MediaController found=null;
        if(list!=null)for(MediaController c:list)if(OfficialMusicPolicy.accepts(c.getPackageName())){
            if(found==null)found=c;
            PlaybackState state=c.getPlaybackState();
            if(state!=null && state.getState()==PlaybackState.STATE_PLAYING){found=c;break;}
        }
        final MediaController selected=found;safe(()->bind(selected));
    }
    private static void bind(MediaController next)throws Exception {
        if(controller!=null && next!=null && controller.getSessionToken().equals(next.getSessionToken()))return;
        if(controller!=null && callback!=null)controller.unregisterCallback(callback);
        controller=next;
        if(next!=null){
            final MediaController selected=next;
            callback=new MediaController.Callback(){
                public void onMetadataChanged(MediaMetadata m){if(controller==selected)safe(()->metadata(m));}
                public void onPlaybackStateChanged(PlaybackState s){if(controller==selected)safe(()->state(s));}
                public void onSessionDestroyed(){if(controller==selected)safe(()->bind(null));}
            };
            next.registerCallback(callback,main);
            playback=next.getPlaybackState();metadata(next.getMetadata());state(playback);
            if(playing())requestDisplay();
        }else {playback=null;metadata(null);}
    }
    private static boolean playing(){return playback!=null && playback.getState()==PlaybackState.STATE_PLAYING;}
    private static long position(){return playback==null?0:OfficialMusicPolicy.position(playback.getPosition(),duration,
            playing(),playback.getPlaybackSpeed(),playback.getLastPositionUpdateTime(),SystemClock.elapsedRealtime());}
    private static void state(PlaybackState next)throws Exception {
        boolean before=playing();playback=next;
        policy.update(sync(),!identity.isEmpty(),playing());
        note=controller==null?"请在官方网易云播放歌曲":"官方网易云 · "+(playing()?"播放中":"已暂停");
        call(bridge,"changed");call(player,"notifyUI");
        if(!before && playing())requestDisplay();
    }
    private static String text(MediaMetadata m,String key){String value=m.getString(key);return value==null?"":value;}
    private static void metadata(MediaMetadata m)throws Exception {
        String name=m==null?"":text(m,MediaMetadata.METADATA_KEY_TITLE);
        String by=m==null?"":text(m,MediaMetadata.METADATA_KEY_ARTIST);
        long length=m==null?0:Math.max(0,m.getLong(MediaMetadata.METADATA_KEY_DURATION));
        String id=m==null?"":text(m,MediaMetadata.METADATA_KEY_MEDIA_ID);
        String key=name.isEmpty()?"":id+"\n"+name+"\n"+by+"\n"+length;
        if(identity.equals(key)){
            if(m!=null && !key.isEmpty() && get("artwork")==null){
                Bitmap late=m.getBitmap(MediaMetadata.METADATA_KEY_ART);
                if(late==null)late=m.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                if(late==null)late=m.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
                if(late!=null){final Bitmap art=late;final long version=ticket;io.execute(()->assets(version,art,0));}
            }
            return;
        }
        identity=key;title=name;artist=by;duration=length;long version=++ticket;
        XposedHelpers.setStaticLongField(player,"ticket",ticket);
        if(bool(bridge,"active"))closeBridge();
        set("artwork",null);set("mono",null);set("lines",new ArrayList<>());
        Object song=null;
        if(!key.isEmpty()){
            JSONObject json=new JSONObject().put("id",OfficialMusicPolicy.songId(id)).put("name",name).put("dt",length)
                    .put("ar",new JSONArray().put(new JSONObject().put("name",by)));
            Constructor<?> constructor=Class.forName(player.getName()+"$Song",false,loader).getDeclaredConstructor(JSONObject.class);
            constructor.setAccessible(true);song=constructor.newInstance(json);
        }
        set("song",song);policy.update(sync(),song!=null,playing());
        // MediaSession may briefly clear metadata between tracks. Do not restore
        // recording in that gap, or merely because playback was paused.
        if(song==null)main.postDelayed(()->{
            if(ticket==version && identity.isEmpty()){pendingDisplay=false;lifeLogSession=false;}
        },3000);
        call(player,"notifyUI");requestDisplay();
        if(m!=null && song!=null){
            Bitmap art=m.getBitmap(MediaMetadata.METADATA_KEY_ART);
            if(art==null)art=m.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
            if(art==null)art=m.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
            final Bitmap cover=art;final long songId=OfficialMusicPolicy.songId(id);
            io.execute(()->assets(version,cover,songId));
        }
    }
    private static void assets(long version,Bitmap art,long songId){
        Bitmap small=null;byte[] gray=null;Object lines=new ArrayList<>();
        try {
            if(art!=null && !art.isRecycled() && (long)art.getWidth()*art.getHeight()<=40000000){
                int side=Math.min(art.getWidth(),art.getHeight());
                small=Bitmap.createScaledBitmap(Bitmap.createBitmap(art,(art.getWidth()-side)/2,(art.getHeight()-side)/2,side,side),144,144,true);
                int[] pixels=new int[20736];small.getPixels(pixels,0,144,0,0,144,144);gray=new byte[20736];
                for(int i=0;i<pixels.length;i++){
                    int c=pixels[i];gray[i]=(byte)((((c>>16&255)*54+(c>>8&255)*183+(c&255)*19)>>8)*(c>>>24)/255);
                }
            }
            if(songId>0){
                Class<?> api=Class.forName("com.turboio.addon.MusicApi",false,loader);
                JSONObject result=(JSONObject)call(api,"request","/api/song/lyric",new JSONObject().put("id",songId).put("lv",-1).put("kv",-1).put("tv",-1),false);
                JSONObject lrc=result.optJSONObject("lrc");lines=call(codec,"lrc",lrc==null?"":lrc.optString("lyric"));
            }
        }catch(Throwable ignored){ }
        final Bitmap bitmap=small;final byte[] mono=gray;final Object lyrics=lines;
        main.post(()->safe(()->{
            if(ticket!=version)return;
            if(bitmap!=null){set("artwork",bitmap);set("mono",mono);}
            if(!((List<?>)lyrics).isEmpty())set("lines",lyrics);
            if(displayed==ticket && bool(bridge,"active"))call(bridge,"assets",get("mono"),get("lines"));
            call(player,"notifyUI");
        }));
    }
    private static void command(int event){
        if(controller==null){note="请先在官方网易云播放歌曲";return;}
        MediaController.TransportControls controls=controller.getTransportControls();
        OfficialMusicCommands.route(event,playback==null?0:playback.getActions(),backgroundDepth>0,new OfficialMusicCommands.Transport(){
            public void play(){controls.play();}public void pause(){controls.pause();}
            public void next(){controls.skipToNext();}public void previous(){controls.skipToPrevious();}
        });
    }
    private static void launch(){
        try {
            if(controller!=null && controller.getSessionActivity()!=null){controller.getSessionActivity().send();return;}
            Intent intent=new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    .setComponent(new ComponentName("com.netease.cloudmusic","com.netease.cloudmusic.activity.LoadingActivity"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            app.startActivity(intent);
        }catch(Exception e){note="请从手机桌面打开官方网易云";}
    }
    private static void suppress(){policy.close();pendingDisplay=false;lifeLogSession=false;preferences.edit().putBoolean("closed",true).apply();}
    private static void close(){suppress();closeBridge();}
    private static void closeBridge(){internalClose=true;try{call(bridge,"close");}finally{internalClose=false;}}
    private static void show(){policy.show();preferences.edit().putBoolean("closed",false).apply();requestDisplay();}
    static boolean wantsLifeLogLease(){return pendingDisplay || lifeLogSession;}
    private static void requestDisplay(){
        if(!policy.wantsDisplay())return;
        if(displayed==ticket && bool(bridge,"active")){call(bridge,"changed");return;}
        pendingDisplay=true;deadline=SystemClock.elapsedRealtime()+20000;
        main.removeCallbacks(display);main.post(display);
    }
    private static final Runnable display=new Runnable(){public void run(){safe(()->{
        if(!pendingDisplay)return;
        if(!policy.wantsDisplay()){pendingDisplay=false;return;}
        if(SystemClock.elapsedRealtime()>deadline){pendingDisplay=false;return;}
        if(RayNeoHook.wantsDisplay() || RayNeoHook.ownsNavigation() || bool(bridge,"busy") || bool(bridge,"active")){
            main.postDelayed(this,1000);return;
        }
        boolean lifeLogReady=LifeLogGate.ready("music");
        if(!lifeLogReady){
            // A disconnected or not-yet-observed 全天智记 state is not proof
            // that music is blocked.  Navigation already uses this fallback;
            // music must do the same or a stale UNKNOWN state makes the
            // official NetEase source appear dead after reconnect.
            if(LifeLogGate.unknown()){
                if(musicFallbackTicket!=ticket){
                    musicFallbackTicket=ticket;
                    BridgeDiagnostics.record("music lifelog_unknown_fallback=1");
                }
            }else{
                note=LifeLogGate.status();
                BridgeDiagnostics.record("music gate_blocked=1");
                main.postDelayed(this,250);return;
            }
        }else musicFallbackTicket=-1;
        pendingDisplay=false;
        try{
            call(bridge,"open",get("mono"),get("lines"));
            BridgeDiagnostics.record("music bridge_open=true");
        }
        catch(RuntimeException e){lifeLogSession=false;throw e;}
        lifeLogSession=bool(bridge,"active");
        if(lifeLogSession)displayed=ticket;
        call(player,"notifyUI");
    });}};

    private static void installUI()throws Exception {
        Class<?> ui=Class.forName("com.turboio.addon.MusicUI",false,loader);
        Class<?> editorial=Class.forName("com.turboio.addon.EditorialUI",false,loader);
        hook(ui,"show",new Class[]{Activity.class},new XC_MethodHook(){
            protected void beforeHookedMethod(MethodHookParam p){uiDepth++;musicBody=null;}
            protected void afterHookedMethod(MethodHookParam p){uiDepth--;if(musicBody!=null)hideSearch(musicBody);musicBody=null;}
        });
        hooks.addAll(XposedBridge.hookAllConstructors(Class.forName(editorial.getName()+"$Screen",false,loader),new XC_MethodHook(){
            protected void afterHookedMethod(MethodHookParam p){if(uiDepth>0)musicBody=(LinearLayout)XposedHelpers.getObjectField(p.thisObject,"body");}
        }));
        hook(editorial,"text",new Class[]{Activity.class,String.class,int.class,int.class},new XC_MethodHook(){
            protected void beforeHookedMethod(MethodHookParam p){if(uiDepth>0 && ((String)p.args[1]).startsWith("可播放服务端"))p.args[1]="官方网易云音乐";}
        });
        hook(editorial,"button",new Class[]{Activity.class,LinearLayout.class,String.class,boolean.class,Runnable.class},new XC_MethodHook(){
            protected void beforeHookedMethod(MethodHookParam p){if(uiDepth>0 && "搜索".equals(p.args[2])){p.args[2]="打开官方网易云";p.args[4]=(Runnable)OfficialMusic::launch;}}
            protected void afterHookedMethod(MethodHookParam p){if(uiDepth>0 && ((String)p.args[2]).startsWith("离线同步测试"))((View)p.getResult()).setVisibility(View.GONE);}
        });
    }
    private static void hideSearch(View v){
        if(v instanceof EditText)v.setVisibility(View.GONE);
        if(v instanceof ViewGroup){ViewGroup group=(ViewGroup)v;for(int i=0;i<group.getChildCount();i++)hideSearch(group.getChildAt(i));}
    }
}
