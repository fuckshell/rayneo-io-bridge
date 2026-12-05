package com.zeyu.rayneo.amapbridge;

import android.content.SharedPreferences;
import android.os.SystemClock;
import java.lang.reflect.*;
import de.robv.android.xposed.*;

/** Patch the installed session policy; retain the host's transport lock and ACK gate. */
final class NativeRecovery {
    private static ClassLoader loader;
    private static Class<?> navigation,sessionType,transfer,replyType,stateType;
    private static SharedPreferences prefs;
    private static boolean restored;
    private static final RecoveryPolicy.Budget budget=new RecoveryPolicy.Budget();

    static void install(ClassLoader cl) throws Exception {
        loader=cl;
        navigation=type("NativeNavigation");sessionType=type("NativeNavSession");
        transfer=type("NativeTransfer");replyType=type("NativeNavCodec$Reply");stateType=type("NativeNavSession$State");
        XposedHelpers.findAndHookMethod(sessionType,"send",int.class,byte[].class,long.class,new XC_MethodHook(){
            protected void afterHookedMethod(MethodHookParam p){checkpoint(p.thisObject);}
            // Persist the next sequence before handing the packet to the transport.
            protected void beforeHookedMethod(MethodHookParam p){
                if(prefs==null || p.thisObject!=get(navigation,"session") || bool(p.thisObject,"pending"))return;
                long seq=number(p.thisObject,"seq");
                if(seq<0xffffffffL)save(p.thisObject,seq+1);
            }
        });
        XposedHelpers.findAndHookMethod(sessionType,"complete",long.class,boolean.class,int.class,replyType,long.class,new XC_MethodHook(){
            protected void beforeHookedMethod(MethodHookParam p){
                Object s=p.thisObject,r=p.args[3],gate=get(transfer,"gate");
                if(s!=get(navigation,"session") || r==null || gate==null)return;
                String terminal=String.valueOf(get(gate,"state"));
                boolean identity=number(s,"sid")==number(r,"sid") && number(s,"seq")==number(r,"seq")
                    && (Long)p.args[0]==number(s,"seq") && number(gate,"session")==number(s,"sid")
                    && number(gate,"request")==number(s,"seq") && get(s,"peer").equals(get(gate,"peer"));
                if(RecoveryPolicy.startRejected("REJECTED".equals(terminal),bool(s,"pending"),identity,
                    (Long)p.args[4]<number(s,"deadline"),((Number)get(s,"op")).intValue(),
                    (Integer)p.args[2],((Number)get(r,"result")).intValue()))
                    RayNeoHook.startRejected((Integer)p.args[2]);
                int decision=RecoveryPolicy.reply("CONFIRMED".equals(terminal)||"REJECTED".equals(terminal),
                    bool(s,"pending"),identity,(Long)p.args[4]<number(s,"deadline"),
                    ((Number)get(s,"op")).intValue(),(Integer)p.args[2],((Number)get(r,"result")).intValue(),
                    bool(r,"active"),restored || !RayNeoHook.wantsDisplay());
                if(decision==RecoveryPolicy.KEEP)return;
                set(s,"pending",false);set(s,"sending",null);set(s,"next",(Long)p.args[4]);
                state(s,decision==RecoveryPolicy.CLOSED?"STOPPED":decision==RecoveryPolicy.STOPPING?"STOPPING":"RUNNING");
                set(s,"note",decision==RecoveryPolicy.CLOSED?"眼镜确认旧导航会话已结束":"已查询眼镜会话，恢复统一控制");
                if(decision==RecoveryPolicy.CLOSED)restored=false;
                p.setResult(null);
            }
        });
    }
    static void init(SharedPreferences value){prefs=value;checkpoint(get(navigation,"session"));}
    static boolean restore() throws Exception {
        if(get(navigation,"session")!=null)return true;
        long sid=prefs.getLong("recovery_sid",0),seq=prefs.getLong("recovery_seq",0);
        String peer=prefs.getString("recovery_peer","");
        if(sid<=0 || seq>=0xffffffffL || peer.isEmpty() || !peer.equals(invoke(transfer,"connected",new Class[0])))return false;
        Class<?> sender=type("NativeNavSession$Sender"),completion=type("NativeTransfer$Completion");
        Object proxy=Proxy.newProxyInstance(loader,new Class[]{sender},(p,m,a)->{
            if(!m.getName().equals("send"))return objectMethod(p,m,a);
            if(!peer.equals(invoke(transfer,"connected",new Class[0])))return false;
            long identity=(Long)a[1],request=(Long)a[2];
            set(navigation,"pending",null);
            Object done=Proxy.newProxyInstance(loader,new Class[]{completion},(q,n,b)->{
                if(!n.getName().equals("done"))return objectMethod(q,n,b);
                Object current=get(navigation,"session");
                if(current!=null && number(current,"sid")==identity){
                    invoke(current,"complete",new Class[]{long.class,boolean.class,int.class,replyType,long.class},
                        request,"CONFIRMED".equals(String.valueOf(b[0])),b[1],get(navigation,"pending"),SystemClock.elapsedRealtime());
                    set(navigation,"pending",null);invoke(navigation,"notifyUI",new Class[0]);
                }
                return null;
            });
            return invoke(transfer,"send",new Class[]{String.class,byte[].class,long.class,long.class,long.class,completion},
                "turbo-navigation.tnv",a[0],request,identity,8000L,done);
        });
        Object s=sessionType.getConstructor(String.class,long.class,sender).newInstance(peer,sid,proxy);
        set(s,"seq",seq);state(s,"UNCERTAIN");set(s,"note","查询重启前的导航会话");
        set(navigation,"session",s);set(navigation,"target",peer);restored=true;return true;
    }
    static void tick(boolean owned) throws Exception {
        if(!owned)return;
        Object s=get(navigation,"session");if(s==null)return;
        long now=SystemClock.elapsedRealtime();String peer=String.valueOf(invoke(transfer,"connected",new Class[0]));
        if(!get(s,"peer").equals(peer))return;
        String state=String.valueOf(get(s,"state"));
        if("UNCERTAIN".equals(state)){
            if(bool(s,"pending") || Boolean.TRUE.equals(invoke(transfer,"busy",new Class[0]))
                || now<number(transfer,"quarantine") || !budget.allowed(number(s,"sid"),now))return;
            if(Boolean.TRUE.equals(invoke(s,"send",new Class[]{int.class,byte[].class,long.class},6,null,now)))budget.sent(now);
        }else if(!RayNeoHook.wantsDisplay() && ("RUNNING".equals(state)||"STARTING".equals(state))) {
            invoke(s,"stop",new Class[]{long.class},now);
        }
        invoke(s,"pump",new Class[]{String.class,long.class},peer,now);
    }
    private static void checkpoint(Object s){if(prefs!=null && s!=null && s==get(navigation,"session"))save(s,number(s,"seq"));}
    private static void save(Object s,long seq){
        prefs.edit().putLong("recovery_sid",number(s,"sid")).putLong("recovery_seq",seq)
            .putString("recovery_peer",String.valueOf(get(s,"peer"))).commit();
    }
    private static Object objectMethod(Object p,Method m,Object[] a){
        if(m.getName().equals("hashCode"))return System.identityHashCode(p);
        if(m.getName().equals("equals"))return p==a[0];return "NativeRecovery callback";
    }
    private static Class<?> type(String name)throws Exception{return Class.forName("com.turboio.addon."+name,false,loader);}
    private static Object get(Object o,String name){return o instanceof Class?XposedHelpers.getStaticObjectField((Class<?>)o,name):XposedHelpers.getObjectField(o,name);}
    private static long number(Object o,String name){return ((Number)get(o,name)).longValue();}
    private static boolean bool(Object o,String name){return Boolean.TRUE.equals(get(o,name));}
    private static void set(Object o,String name,Object v){if(o instanceof Class)XposedHelpers.setStaticObjectField((Class<?>)o,name,v);else XposedHelpers.setObjectField(o,name,v);}
    @SuppressWarnings({"rawtypes","unchecked"}) private static void state(Object s,String value){set(s,"state",Enum.valueOf((Class)stateType,value));}
    private static Object invoke(Object o,String name,Class<?>[] types,Object... args)throws Exception{
        Class<?> c=o instanceof Class?(Class<?>)o:o.getClass();Method m=c.getDeclaredMethod(name,types);m.setAccessible(true);
        return m.invoke(o instanceof Class?null:o,args);
    }
}
