package com.zeyu.rayneo.amapbridge;

import java.lang.reflect.Field;
import de.robv.android.xposed.*;

/** Shorten only the host's proven successful ACK cooldown, never its ACK gate. */
final class NativeCadence {
    static void install(ClassLoader loader) throws Exception {
        Class<?> session=Class.forName("com.turboio.addon.NativeNavSession",false,loader);
        Class<?> reply=Class.forName("com.turboio.addon.NativeNavCodec$Reply",false,loader);
        for(String name:new String[]{"pending","state","seq","next","op"})session.getDeclaredField(name);
        XposedHelpers.findAndHookMethod(session,"complete",long.class,boolean.class,int.class,reply,long.class,new XC_MethodHook(){
            protected void beforeHookedMethod(MethodHookParam p){
                try{p.setObjectExtra("cadencePending",Boolean.TRUE.equals(read(p.thisObject,"pending"))
                    && ((Long)p.args[0]).longValue()==((Number)read(p.thisObject,"seq")).longValue());}
                catch(Exception ignored){p.setObjectExtra("cadencePending",false);}
            }
            protected void afterHookedMethod(MethodHookParam p){
                if(p.hasThrowable() || !Boolean.TRUE.equals(p.getObjectExtra("cadencePending")))return;
                try{afterComplete(p.thisObject,(Long)p.args[0],(Long)p.args[4]);}
                catch(Exception e){XposedBridge.log("RayNeoTNV1: native cadence unavailable: "+e.getClass().getSimpleName());}
            }
        });
        XposedBridge.log("RayNeoTNV1: native ACK cadence installed, cooldown=180ms (0.2.6)");
    }
    static void afterComplete(Object session,long request,long now) throws Exception {
        String state=String.valueOf(read(session,"state"));
        int op=((Number)read(session,"op")).intValue();
        // The original complete() assigns now+1000 only after all ACK checks pass.
        // Recovery QUERY replies use next=now and must not pass this condition.
        if(Boolean.TRUE.equals(read(session,"pending")) || request!=((Number)read(session,"seq")).longValue()
            || (!"RUNNING".equals(state) && !"STOPPING".equals(state))
            || op<1 || op>3 || ((Number)read(session,"next")).longValue()!=now+1000)return;
        Field next=field(session,"next");next.setLong(session,now+180);
        XposedBridge.log("RayNeoTNV1: native ACK op="+op+" seq="+request+" at="+now);
    }
    private static Field field(Object value,String name) throws Exception {
        Field f=value.getClass().getDeclaredField(name);f.setAccessible(true);return f;
    }
    private static Object read(Object value,String name) throws Exception {return field(value,name).get(value);}
}
