package com.zeyu.rayneo.amapbridge;

import android.content.Context;
import android.os.Handler;
import android.os.SystemClock;
import java.lang.reflect.*;
import java.util.List;
import org.json.JSONObject;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/** Runs the upstream route geometry matcher against the host SDK's own fixes. */
final class NativeKeyGuidance {
    private final Context context;
    private final ClassLoader loader;
    private final Handler main;
    private NativeRoutePlanner.Plan plan;
    private final JSONObject routeInput;
    private final ReroutePolicy reroute=new ReroutePolicy();
    private NativeRoutePlanner replanner;
    private String rerouteNote="";
    private Object client, listener, position;
    private long fixAt,locationTime;
    private int step;
    private boolean closed;
    private float accuracy;
    private long fixes;

    NativeKeyGuidance(Context context,ClassLoader loader,Handler main,NativeRoutePlanner.Plan plan,JSONObject routeInput) throws Exception {
        this.context=context;this.loader=loader;this.main=main;this.plan=plan;
        this.routeInput=new JSONObject(routeInput.toString());
        position=plan.origin;
    }
    void start() throws Exception {
        Class<?> listenerType=type("com.amap.api.location.AMapLocationListener");
        listener=Proxy.newProxyInstance(loader,new Class[]{listenerType},(proxy,method,args)->{
            if(method.getDeclaringClass()==Object.class) {
                if(method.getName().equals("hashCode"))return System.identityHashCode(proxy);
                if(method.getName().equals("equals"))return args!=null&&args[0]==proxy;
                return "RayNeoKeyLocationListener";
            }
            if(method.getName().equals("onLocationChanged")&&args!=null&&args.length>0) {
                final Object loc=args[0];main.post(()->fix(loc));
            }
            return null;
        });
        client=type("com.amap.api.location.AMapLocationClient").getConstructor(Context.class).newInstance(context);
        invoke(client,"setLocationListener",listener);
        Object option=type("com.amap.api.location.AMapLocationClientOption").getConstructor().newInstance();
        invoke(option,"setInterval",250L); invoke(option,"setNeedAddress",false);
        invoke(client,"setLocationOption",option);invoke(client,"startLocation");
        XposedBridge.log("RayNeoTNV1: native key location started; scene cadence=180ms");
    }
    private void fix(Object loc) {
        if(closed||loc==null)return;
        try {
            int code=((Number)invoke(loc,"getErrorCode")).intValue();
            if(code!=0){invalidFix();return;}
            float nextAccuracy=((Number)invoke(loc,"getAccuracy")).floatValue();
            long at=((Number)invoke(loc,"getTime")).longValue(),age=System.currentTimeMillis()-at;
            if(!Float.isFinite(nextAccuracy)||nextAccuracy<0||nextAccuracy>50||age>15000||age< -5000){invalidFix();return;}
            // AMap can repeatedly deliver the same cached fix. It is not new
            // evidence of deviation and must not refresh its freshness timer.
            if(at<=locationTime)return;
            Object next=type("com.turboio.addon.NavCore$Point").getConstructor(double.class,double.class).newInstance(
                ((Number)invoke(loc,"getLatitude")).doubleValue(),((Number)invoke(loc,"getLongitude")).doubleValue());
            long now=SystemClock.elapsedRealtime();
            if(fixAt==0||now-fixAt>15000)reroute.resetEvidence();
            position=next;accuracy=nextAccuracy;fixAt=now-Math.max(0,age);locationTime=at;fixes++;
            if(fixes==1||fixes%20==0)XposedBridge.log("RayNeoTNV1: native key fix count="+fixes+" accuracy="+Math.round(accuracy));
        }catch(Throwable e){invalidFix();}
    }
    private void invalidFix(){fixAt=0;reroute.resetEvidence();}
    Object scene() throws Exception {
        if(closed)return null;
        long now=SystemClock.elapsedRealtime();
        if(reroute.timedOut(now)) {
            if(replanner!=null)replanner.cancel();
            reroute.finish(reroute.token(),now,false);
            rerouteNote="算路超时，稍后重试";
            BridgeDiagnostics.record("reroute timeout");
            XposedBridge.log("RayNeoTNV1: reroute timeout; retry retained");
        }
        if(fixAt==0||now-fixAt>15000){reroute.resetEvidence();return waiting("等待准确定位");}
        Class<?> pointType=type("com.turboio.addon.NavCore$Point");
        Object match=type("com.turboio.addon.NavCore").getMethod("match",List.class,pointType,int.class).invoke(null,plan.steps,position,step);
        int at=XposedHelpers.getIntField(match,"step");
        double off=XposedHelpers.getDoubleField(match,"offRoute"),remaining=XposedHelpers.getDoubleField(match,"remainingStep");
        boolean offRoute=at<0||!Double.isFinite(off)||off>Math.max(50,accuracy*1.5);
        reroute.observe(now,fixes,offRoute);
        if(offRoute) {
            if(fixes>0 && reroute.due(now))replan(now);
            return waiting(reroute.pending()?"偏离路线，正在重新规划":
                rerouteNote.isEmpty()?"偏离路线，正在确认位置":rerouteNote);
        }
        if(reroute.pending()){
            if(replanner!=null)replanner.cancel();
            reroute.abandon();
            BridgeDiagnostics.record("reroute cancelled returned_to_route");
        }
        rerouteNote="";
        step=at;
        return type("com.turboio.addon.NativeNavRoute").getMethod("scene",List.class,int.class,pointType,double.class,long.class,
            boolean.class,boolean.class,boolean.class).invoke(null,plan.steps,step,position,remaining,plan.duration,false,true,
                step==plan.steps.size()-1&&remaining<10);
    }
    private void replan(long now) throws Exception {
        // The old trip's length/index are meaningless after a deviation. Keep
        // destination, mode and preference, with the current GCJ-02 fix.
        JSONObject input=RerouteRequest.create(routeInput,XposedHelpers.getDoubleField(position,"lat"),
            XposedHelpers.getDoubleField(position,"lon"));
        final long token=reroute.begin(now);
        rerouteNote="";
        replanner=new NativeRoutePlanner(context,loader);
        XposedBridge.log("RayNeoTNV1: reroute requested mode="+plan.mode);
        BridgeDiagnostics.record("reroute requested mode="+plan.mode);
        replanner.start(input,new NativeRoutePlanner.Callback(){
            public void ready(NativeRoutePlanner.Plan next){main.post(()->{
                if(!reroute.finish(token,SystemClock.elapsedRealtime(),true))return;
                plan=next;step=0;rerouteNote="";
                BridgeDiagnostics.record("reroute applied steps="+next.steps.size());
                XposedBridge.log("RayNeoTNV1: reroute applied mode="+next.mode+" steps="+next.steps.size());
            });}
            public void failed(Throwable error){main.post(()->{
                if(!reroute.finish(token,SystemClock.elapsedRealtime(),false))return;
                rerouteNote="暂未找到路线，稍后自动重试";
                BridgeDiagnostics.record("reroute failed type="+error.getClass().getSimpleName());
                XposedBridge.log("RayNeoTNV1: reroute failed; retry retained "+error.getClass().getSimpleName());
            });}
        });
    }
    private Object waiting(String text) throws Exception {
        Object scene=type("com.turboio.addon.NativeNavCodec$Scene").getConstructor().newInstance();
        XposedHelpers.setObjectField(scene,"turn",text);XposedHelpers.setIntField(scene,"mode",1);
        return scene;
    }
    void close() {
        closed=true;
        reroute.close();if(replanner!=null)replanner.cancel();
        if(client!=null)try{invoke(client,"stopLocation");invoke(client,"onDestroy");}catch(Throwable ignored){}
        client=null;listener=null;
    }
    private Class<?> type(String name) throws Exception {return Class.forName(name,true,loader);}
    private Object invoke(Object value,String name,Object...args){return XposedHelpers.callMethod(value,name,args);}
}
