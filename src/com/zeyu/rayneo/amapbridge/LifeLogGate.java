package com.zeyu.rayneo.amapbridge;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.*;
import java.lang.reflect.*;
import java.util.Map;
import java.util.ArrayList;
import java.util.List;
import de.robv.android.xposed.*;

/** Uses the existing message lease and observes vendor delivery; no second BLE listener. */
final class LifeLogGate {
    private static final Handler MAIN=new Handler(Looper.getMainLooper());
    private static ClassLoader loader;
    private static Class<?> transfer, navigation, music, bounded;
    private static SharedPreferences prefs;
    private static LifeLogPolicy policy;
    private static String peer="", lease="", previous="";
    private static long leaseOperation, queuedOperation;
    private static Boolean queuedEnabled;
    private static final ThreadLocal<Boolean> internalSend=new ThreadLocal<>();
    private static boolean installed;
    private static final List<XC_MethodHook.Unhook> hooks=new ArrayList<>();

    static void install(ClassLoader cl)throws Exception {
        try{installHooks(cl);}catch(Exception|LinkageError e){
            for(XC_MethodHook.Unhook hook:hooks)hook.unhook();hooks.clear();throw e;
        }
    }
    private static void installHooks(ClassLoader cl)throws Exception {
        loader=cl;transfer=type("NativeTransfer");navigation=type("NativeNavigation");
        music=type("MusicBridge");bounded=type("BoundedJson");
        Class<?> messageClass=Class.forName("E3.Q",false,cl);
        boolean compatible=false;
        for(Constructor<?> c:messageClass.getDeclaredConstructors()){
            Class<?>[] args=c.getParameterTypes();if(args.length>=4 && args[0]==byte[].class)compatible=true;
        }
        if(!compatible)throw new NoSuchMethodException("vendor message constructor");
        hooks.add(XposedHelpers.findAndHookMethod(transfer,"event",String.class,Map.class,new XC_MethodHook(){
            protected void afterHookedMethod(MethodHookParam p){
                if(!"messageReceived".equals(p.args[0])||!(p.args[1] instanceof Map))return;
                Object raw=((Map<?,?>)p.args[1]).get("message");if(!(raw instanceof Map))return;
                Map<?,?> message=(Map<?,?>)raw;
                Object business=message.get("businessId"),bytes=message.get("payload"),device=message.get("deviceId");
                int id;try{id=((Number)call(type("HostBusiness"),"id",business)).intValue();}catch(Throwable e){return;}
                if(id!=15||!(device instanceof String)||!(bytes instanceof byte[])||((byte[])bytes).length>8192)return;
                byte[] body=LifeLogEnvelope.json((byte[])bytes,21);if(body==null)return;
                // Copy immutable metadata before returning control to the SDK.
                String source=(String)device;MAIN.post(()->receive(source,body));
            }
        }));
        // Manual changes from the official host override automatic restoration.
        hooks.addAll(XposedBridge.hookAllConstructors(messageClass,new XC_MethodHook(){
            protected void afterHookedMethod(MethodHookParam p){
                if(Boolean.TRUE.equals(internalSend.get())||p.args.length<4||!(p.args[0] instanceof byte[]))return;
                byte[] body=LifeLogEnvelope.json((byte[])p.args[0],20);if(body==null)return;
                try{
                    if(((Number)call(type("HostBusiness"),"id",p.args[3])).intValue()!=15)return;
                    String source=String.valueOf(p.args[2]);
                    Map<?,?> j=json(body);
                    if("life_log_switch".equals(j.get("cmd")))MAIN.post(()->{
                        if(policy!=null){connection();if(!source.equals(peer))return;
                            releaseLease();queuedEnabled=null;policy.manualIntent();log();}
                    });
                }catch(Throwable ignored){}
            }
        }));
        installed=true;
    }
    static void init(Context context){
        if(!installed||policy!=null)return;
        prefs=context.getSharedPreferences("rayneo_lifelog_gate",0);
        policy=new LifeLogPolicy(new LifeLogPolicy.Port(){
            public boolean send(boolean enabled,long operation){return sendSwitch(enabled,operation);}
            public boolean cancel(long operation){
                if(queuedEnabled==null||queuedOperation!=operation)return false;
                queuedEnabled=null;return true;
            }
            public void debt(boolean value){
                // A crash never turns a stale recording preference into an automatic ON.
                prefs.edit().putBoolean("restore_pending",value).putString("peer",peer).commit();
            }
        });
        if(prefs.getBoolean("restore_pending",false))
            BridgeDiagnostics.record("lifelog recovery_pending=1 automatic_restore=withheld");
        MAIN.post(tick);
    }
    static boolean ready(String owner){
        if(policy==null)return false;
        connection();if(peer.isEmpty())return false;
        boolean ready=policy.ready(owner,SystemClock.elapsedRealtime());
        settleLease();log();return ready;
    }
    static void release(String owner){
        if(policy==null)return;
        policy.release(owner,SystemClock.elapsedRealtime());settleLease();log();
    }
    static String status(){
        if(policy==null)return "全天智记自动切换尚未初始化";
        String note=policy.status();
        if(prefs.getBoolean("restore_pending",false)&&!policy.debt())
            note+="；上次录音恢复未确认，请核对全天智记开关";
        return note;
    }
    static boolean unknown(){return policy==null || policy.state()==LifeLogPolicy.State.UNKNOWN;}
    private static boolean sendSwitch(boolean enabled,long operation){
        if(peer.isEmpty()||!peer.equals(connected()))return false;
        queuedEnabled=enabled;queuedOperation=operation;
        // Wait only for an unused message lane. Once submitted, never resend
        // merely because a result or state report was delayed.
        flushSwitch();return true;
    }
    private static void flushSwitch(){
        if(queuedEnabled==null)return;
        boolean enabled=queuedEnabled;long operation=queuedOperation;
        try{
            if(peer.isEmpty()||!peer.equals(connected()))return;
            String next="lifelog-"+operation;
            if(!Boolean.TRUE.equals(call(transfer,"acquireMessages",next)))return;
            queuedEnabled=null;
            lease=next;leaseOperation=operation;
            internalSend.set(true);
            try{call(transfer,"sendMessage",lease,peer,LifeLogEnvelope.request(enabled),(Runnable)()->{
                MAIN.post(()->{if(policy!=null && leaseOperation==operation){policy.failed(operation);settleLease();log();}});
            });}finally{internalSend.remove();}
            BridgeDiagnostics.record("lifelog request="+(enabled?"ON":"OFF"));
        }catch(Throwable e){queuedEnabled=null;releaseLease();policy.failed(operation);
            BridgeDiagnostics.record("lifelog send_error="+e.getClass().getSimpleName());}
    }
    private static void receive(String source,byte[] bytes){
        if(policy==null)return;
        connection();if(peer.isEmpty()||!source.equals(peer))return;
        try{
            Map<?,?> root=json(bytes);Object raw=root.get("payload");if(!(raw instanceof Map))return;
            Object v=((Map<?,?>)raw).get("value");if(!(v instanceof Number))return;
            double d=((Number)v).doubleValue();if(!Double.isFinite(d)||d!=Math.rint(d))return;
            String cmd=String.valueOf(root.get("cmd"));int value=((Number)v).intValue();
            if("life_log_switch_result".equals(cmd)){
                policy.result(value);BridgeDiagnostics.record("lifelog result="+value);
            }else if("life_log_switch".equals(cmd)&&(d==0||d==1)){
                Object mode=((Map<?,?>)raw).get("mode");
                if(!(mode instanceof Number)||((Number)mode).doubleValue()!=1)return;
                // Release the OFF lease before an immediate cancellation can restore ON.
                if((policy.pending()==LifeLogPolicy.Pending.DISABLE && value==0)
                    ||(policy.pending()==LifeLogPolicy.Pending.RESTORE && value==1))releaseLease();
                policy.observed(value==1,SystemClock.elapsedRealtime());
                if(value==1&&!policy.debt()&&peer.equals(prefs.getString("peer","")))
                    prefs.edit().putBoolean("restore_pending",false).commit();
                BridgeDiagnostics.record("lifelog observed="+(value==1?"ON":"OFF"));
            }
            settleLease();log();
        }catch(Throwable e){BridgeDiagnostics.record("lifelog decode_error="+e.getClass().getSimpleName());}
    }
    private static void settleLease(){if(policy!=null&&policy.pending()==LifeLogPolicy.Pending.NONE){queuedEnabled=null;releaseLease();}}
    private static void releaseLease(){
        String old=lease;lease="";
        if(!old.isEmpty())try{call(transfer,"releaseMessages",old);}catch(Throwable ignored){}
    }
    private static String connected(){try{return String.valueOf(call(transfer,"connected"));}catch(Throwable e){return "";}}
    private static void connection(){
        String current=connected();if(current.equals(peer))return;
        releaseLease();queuedEnabled=null;policy.disconnected();peer=current;
        BridgeDiagnostics.record("lifelog connection_changed=1");
    }
    private static void log(){
        if(policy==null)return;
        String current=policy.state()+" pending="+policy.pending()+" restore="+policy.debt()+" note="+policy.status();
        if(!current.equals(previous)){previous=current;BridgeDiagnostics.record("lifelog "+current);}
    }
    private static final Runnable tick=new Runnable(){public void run(){
        try{
            connection();policy.tick(SystemClock.elapsedRealtime());settleLease();flushSwitch();
            // Idle is confirmed by the existing ACK-gated session policy. UNCERTAIN retains ownership.
            // Do not release an UNKNOWN lease.  Until the glasses report a
            // real state, releasing here makes the next frame reacquire it,
            // producing a 250ms session churn that wedges Turbo IO.
            if(policy.canAutoRelease() && !RayNeoHook.wantsLifeLogLease()&&"idle".equals(call(navigation,"phase")))release("navigation");
            if(policy.canAutoRelease() && !OfficialMusic.wantsLifeLogLease() && !Boolean.TRUE.equals(call(music,"active"))
                && !XposedHelpers.getStaticBooleanField(music,"failed")
                && !XposedHelpers.getStaticBooleanField(music,"pending"))release("music");
            log();
        }catch(Throwable e){BridgeDiagnostics.record("lifelog tick_error="+e.getClass().getSimpleName());}
        MAIN.postDelayed(this,1000);
    }};
    private static Class<?> type(String name)throws ClassNotFoundException{return Class.forName("com.turboio.addon."+name,false,loader);}
    private static Object call(Class<?> c,String name,Object... args){return XposedHelpers.callStaticMethod(c,name,args);}
    private static Map<?,?> json(byte[] body){return (Map<?,?>)call(bounded,"read",(Object)body);}
}
