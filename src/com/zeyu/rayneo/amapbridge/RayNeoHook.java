package com.zeyu.rayneo.amapbridge;

import android.app.Activity;
import android.content.*;
import android.os.*;
import java.io.*;
import java.lang.reflect.*;
import org.json.JSONObject;
import de.robv.android.xposed.*;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/** Reuse the installed host runtime without adding a second vendor listener. */
public final class RayNeoHook {
    private static final String HOST_PACKAGE = "com.rayneo.venus.pub";
    private static Handler main;
    private static final String JOB="独立高德导航";
    private static Context context;
    private static ClassLoader loader;
    private static SharedPreferences prefs;
    private static boolean installed, enabled, active, owned, orphan;
    private static String epoch="", route="", suppressed="", note="等待高德开始导航";
    private static String navigationSession="", navigationMode="", navigationExtra="";
    private static final NavigationSessionPolicy navigationPolicy = new NavigationSessionPolicy();
    private static JSONObject nativeStart;
    private static NativeRoutePlanner routePlanner;
    private static NativeRoutePlanner.Plan nativePlan;
    private static JSONObject nativeFrame;
    private static boolean nativeReady;
    private static boolean startBlocked;
    private static boolean heartbeatDelayed;
    private static long planGeneration;
    private static NativeKeyGuidance keyGuidance;
    private static long sceneOffers, sceneWindow;
    private static long seq=-1, heartbeat, frameAt, lastStart;
    private static JSONObject frame;

    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam p) {
        loader=p.classLoader;
        main=new Handler(Looper.getMainLooper());
        try { WeatherHook.install(loader); }
        catch(Throwable e){XposedBridge.log("RayNeoWeather: observer unavailable: "+e.getClass().getSimpleName());}
        try { LifeLogGate.install(loader); }
        catch(Throwable e){XposedBridge.log("RayNeoLifeLog: hook unavailable: "+e.getClass().getSimpleName());}
        XposedBridge.log("RayNeoTNV1: RayNeoHook entered " + p.packageName + "/" + p.processName);
        try { OfficialMusic.install(loader); }
        catch(Throwable e){XposedBridge.log("RayNeoMusic: host API unavailable: "+e.getClass().getSimpleName());}
        try { NativeRecovery.install(loader); XposedBridge.log("RayNeoTNV1: recovery hook installed"); }
        catch(Throwable e){ XposedBridge.log("RayNeoTNV1: recovery hook unavailable: "+e.getClass().getSimpleName()); }
        try { NativeCadence.install(loader); XposedBridge.log("RayNeoTNV1: cadence hook installed"); }
        catch(Throwable e){ XposedBridge.log("RayNeoTNV1: cadence hook unavailable: "+e.getClass().getSimpleName()); }
        try { NativeControls.install(loader); XposedBridge.log("RayNeoTNV1: controls hook installed"); }
        catch(Throwable e){ XposedBridge.log("RayNeoTNV1: controls hook unavailable: "+e.getClass().getSimpleName()); }
        installActivityLifecycleHook(p.classLoader);
        try {
            XposedHelpers.findAndHookMethod("com.turboio.addon.TurboAddon",loader,"install",Activity.class,new XC_MethodHook(){
                protected void afterHookedMethod(MethodHookParam p){
                    XposedBridge.log("RayNeoTNV1: TurboAddon.install callback");
                    if(!p.hasThrowable() && p.args.length>0 && p.args[0] instanceof Activity) main.post(()->init((Activity)p.args[0]));
                }
            });
            XposedBridge.log("RayNeoTNV1: TurboAddon.install hook installed");
        } catch(Throwable e){ XposedBridge.log("RayNeoTNV1: TurboAddon.install hook unavailable: "+e.getClass().getSimpleName()); }
    }
    private static void installActivityLifecycleHook(ClassLoader cl) {
        XC_MethodHook callback=new XC_MethodHook(){
            protected void afterHookedMethod(MethodHookParam p){
                if(p.hasThrowable() || !(p.thisObject instanceof Activity)) return;
                Activity host=(Activity)p.thisObject;
                try {
                    if(HostInitPolicy.shouldInitialize(installed, host.getPackageName(), HOST_PACKAGE)) {
                        XposedBridge.log("RayNeoTNV1: host Activity lifecycle entry");
                        main.post(()->init(host));
                    }
                } catch(Throwable ignored) { }
            }
        };
        boolean hooked=false;
        try { hooked=!XposedBridge.hookAllMethods(Activity.class,"onPostResume",callback).isEmpty(); }
        catch(Throwable ignored) { }
        try {
            Class<?> mainActivity=Class.forName("com.rayneo.venus.MainActivity",false,cl);
            hooked=!XposedBridge.hookAllMethods(mainActivity,"onPostResume",callback).isEmpty() || hooked;
        } catch(Throwable ignored) { }
        if(hooked) XposedBridge.log("RayNeoTNV1: Activity lifecycle host-init hook installed");
        else XposedBridge.log("RayNeoTNV1: Activity lifecycle host-init hook unavailable");
    }
    private interface Step { void run() throws Throwable; }
    /** Optional host features are isolated: a missing class only disables itself. */
    private static void step(String label, Step body) {
        try { body.run(); }
        catch (Throwable e) {
            XposedBridge.log("RayNeoTNV1: step " + label + " failed: " + e.getClass().getName() + ": "
                + e.getMessage() + "\n" + android.util.Log.getStackTraceString(e));
            BridgeDiagnostics.record("step_failed name=" + label + " type=" + e.getClass().getSimpleName());
        }
    }
    private static void init(Activity host) {
        if (installed) return;
        try {
            context = host.getApplicationContext();
            prefs = context.getSharedPreferences("amap_tnv1_bridge", 0);
            orphan = prefs.getBoolean("owned", false);
            enabled = prefs.getBoolean("enabled", false);
            route = prefs.getString("route", "");
            epoch = prefs.getString("epoch", "");
            suppressed = prefs.getString("suppressed", "");
            navigationPolicy.reset();
            if (!HostInitPolicy.shouldRestorePersistedRoute(orphan)) {
                // route/epoch are only a hint for recovery. After a normal
                // process restart they are stale and must not reject the
                // first frame that races ahead of navigation_start.
                route = ""; epoch = ""; suppressed = ""; enabled = false;
                prefs.edit().remove("route").remove("epoch").remove("suppressed")
                    .putBoolean("enabled", false).apply();
            }
        } catch (Throwable e) {
            XposedBridge.log("RayNeoTNV1: host context unavailable: " + android.util.Log.getStackTraceString(e));
            return;
        }
        // The phone receiver is the only mandatory step. Every vendor feature
        // outside it may be missing after a host upgrade and must never keep
        // the bridge from answering the sender.
        try { installPhoneReceiver(); }
        catch (Throwable e) {
            XposedBridge.log("RayNeoTNV1: host init failed: " + e.getClass().getSimpleName() + ": "
                + e.getMessage() + "\n" + android.util.Log.getStackTraceString(e));
            return;
        }
        installed = true;
        main.post(tick);
        XposedBridge.log("RayNeoTNV1: host bridge ready");
        step("diagnostics", () -> BridgeDiagnostics.start(context, loader));

        step("wire", () -> WireTap.install(loader));
            step("navwake", () -> NavWake.install(loader));
        step("native-navi", () -> NativeNaviDirect.install(loader, context, host));
        step("weather", () -> WeatherHook.init(context));
        step("weather-district", () -> WeatherFrame.init(context));
        step("weather-frame", () -> WeatherFrame.install(loader));
        step("lifelog", () -> LifeLogGate.init(context));
        step("feishu-calendar", () -> FeishuCalendarSync.install(context));
        step("feishu-todo-frame", () -> TodoFrame.install(loader));
        step("recovery", () -> NativeRecovery.init(prefs));
        step("background", () -> call("BackgroundWork", "register", new Class[]{String.class, Runnable.class}, JOB,
            (Runnable) () -> { enabled = false; suppressed = route; saveControl(); stop("后台任务已停止"); }));
        step("arm", () -> { if (!arm()) XposedBridge.log("RayNeoTNV1: background lease unavailable"); });
    }
    private static void installPhoneReceiver() {
        if (Build.VERSION.SDK_INT < 34) throw new IllegalStateException("sender identity unavailable");
        context.registerReceiver(new BroadcastReceiver() {
            public void onReceive(Context c, Intent intent) {
                try {
                    int uid = getSentFromUid(); String sender = getSentFromPackage();
                    String[] packages = context.getPackageManager().getPackagesForUid(uid);
                    boolean amap = TrustedSender.matches("com.autonavi.minimap", uid, sender, packages);
                    if (!amap && !TrustedSender.matches("com.zeyu.rayneo.displaytoggle", uid, sender, packages)) {
                        return;
                    }
                    String payload = intent.getStringExtra("request");
                    if (payload == null || payload.length() > 4096) return;
                    setResultData(handle(new JSONObject(payload), amap).toString());
                } catch (Throwable error) {
                    XposedBridge.log("RayNeoTNV1: phone request decode failed:\n" + PhoneChannel.describe(error));
                    try { setResultData(new JSONObject().put("ok", false)
                        .put("error", error.getClass().getSimpleName())
                        .put("message", PhoneChannel.errorMessage(error)).toString()); }
                    catch (Throwable ignored) { }
                }
            }
        }, new IntentFilter(PhoneChannel.ACTION), null, main, Context.RECEIVER_EXPORTED);
    }    private static boolean arm() throws Exception {
        context.getSharedPreferences("turboio_background",0).edit().putBoolean("enabled",true).apply();
        if(Boolean.TRUE.equals(call("BackgroundWork","held",new Class[]{String.class},JOB))) return true;
        return Boolean.TRUE.equals(call("BackgroundWork","acquire",new Class[]{String.class,int.class},JOB,16));
    }
    private static void installReceiverLeaseRecovery() throws Exception {
        Class<?> work=Class.forName("com.turboio.addon.BackgroundWork",false,loader);
        XposedHelpers.findAndHookMethod(work,"onForeground",boolean.class,new XC_MethodHook(){
            protected void afterHookedMethod(MethodHookParam p){
                if(p.hasThrowable() || !Boolean.TRUE.equals(p.args[0]) || !installed)return;
                // Only a real foreground transition may recover a lost receiver.
                // Do not restart guidance or override the user's background toggle.
                try{
                    if(!Boolean.TRUE.equals(call("BackgroundWork","enabled",new Class[0])))return;
                    if(Boolean.TRUE.equals(call("BackgroundWork","held",new Class[]{String.class},JOB)))return;
                    boolean accepted=Boolean.TRUE.equals(call("BackgroundWork","acquire",new Class[]{String.class,int.class},JOB,16));
                    BridgeDiagnostics.record("receiver_recovery foreground=true accepted="+accepted);
                }catch(Throwable e){BridgeDiagnostics.record("receiver_recovery error="+e.getClass().getSimpleName());}
            }
        });
        XposedHelpers.findAndHookMethod(work,"onTaskRemoved",Intent.class,new XC_MethodHook(){
            protected void beforeHookedMethod(MethodHookParam p){
                try{
                    // Match the host's built-in navigation lease: swiping away
                    // its launcher is not the notification's explicit Stop action.
                    if(!Boolean.TRUE.equals(call("BackgroundWork","held",new Class[]{String.class},JOB)))return;
                    Method update=work.getDeclaredMethod("update");update.setAccessible(true);update.invoke(p.thisObject);
                    p.setResult(null);
                    BridgeDiagnostics.record("receiver_lease retained_on_task_removed=true");
                }catch(Throwable e){BridgeDiagnostics.record("receiver_lease task_removed_error="+e.getClass().getSimpleName());}
            }
        });
    }
    private static Object call(String name,String method,Class<?>[] types,Object... args) throws Exception {
        Method m=Class.forName("com.turboio.addon."+name,false,loader).getDeclaredMethod(method,types);m.setAccessible(true);
        return m.invoke(null,args);
    }
    private static Object nav(String name) throws Exception {return call("NativeNavigation",name,new Class[0]);}
    private static String phase() {try {return orphan ? "uncertain" : String.valueOf(nav("phase"));} catch (Throwable e) {return "unsupported";}}
    private static JSONObject handle(JSONObject j,boolean amap) {
        try {
            String op=j.getString("op");
            if(amap && "navigation_start".equals(op)) navigationStart(j);
            else if(amap && "navigation".equals(op)) navigation(j);
            else if(!amap) {
                if("nav-wake".equals(op)) {
                    if(j.has("toLat")&&j.has("toLon")) NativeNaviDirect.navigate(j.optDouble("toLat"),j.optDouble("toLon"),j.optString("mode","walk"),j.optString("destination",""));
                    else NavWake.awake(j.optString("destination",""));
                }else if("set".equals(op)) {
                    enabled=j.getBoolean("enabled");
                    if(!enabled){suppressed=route;stop("手动关闭，等待眼镜退出回执");}
                    else {
                        suppressed="";startBlocked=false;
                        if(!arm()) note="请先回到 Turbo IO 前台开启后台运行";
                        else if(active && nativeStart!=null && keyGuidance==null) prepareNativeRoute();
                        else applyFrame();
                    }
                    saveControl();
                }else if("nav-reset".equals(op)) {
                    NativeNaviDirect.reset();
                }else if("confirm-idle".equals(op)) {
                    if(enabled || (!orphan && Boolean.TRUE.equals(nav("active")))) throw new IllegalStateException("still active");
                    nav("confirmIdle");
                    if(!"idle".equals(String.valueOf(nav("phase"))))throw new IllegalStateException("transport still busy");
                    orphan=false;owned=false;prefs.edit().putBoolean("owned",false).apply();note="用户已确认镜片退出";
                }else if(!"status".equals(op) && !"nav-wake".equals(op)) throw new IllegalArgumentException("invalid operation");
            }else throw new IllegalArgumentException("invalid source operation");
            return status().put("ok",true);
        }catch(Throwable e){
            String diagnostic=PhoneChannel.errorMessage(e);
            try {
                String body=String.valueOf(j);
                if(body.length()>360) body=body.substring(0,360);
                BridgeDiagnostics.record("request_rejected op="+j.optString("op")
                    +" type="+e.getClass().getSimpleName()+" reason="+diagnostic+" body="+body);
            } catch(Throwable ignored) {}
            XposedBridge.log("RayNeoTNV1: phone request rejected: "+diagnostic+"\n"+PhoneChannel.describe(e));
            try{return new JSONObject().put("ok",false)
                .put("error",e.getClass().getSimpleName())
                .put("message",diagnostic);}catch(Exception ignored){return new JSONObject();}
        }
    }
    private static void navigationStart(JSONObject j) throws Exception {
        long now=SystemClock.elapsedRealtime(), at=j.getLong("at"), nextRoute=j.getLong("route"), nextSeq=j.getLong("seq");
        String nextEpoch=j.getString("epoch"), session=j.getString("session"), mode=j.optString("mode","drive");
        if (!NavigationStartGate.supportsMode(mode)) return;
        // A start that was queued while the host was unreachable is delivered
        // late. Reject only a future stamp; the frame stream decides liveness.
        if(at>now && at-now>2000) throw new IllegalArgumentException("navigation start from the future");
        if(now-at>5000) BridgeDiagnostics.record("late_start age="+(now-at)+" route="+nextRoute);
        if(nextRoute<1 || nextSeq<0 || nextEpoch.isEmpty() || nextEpoch.length()>64
            || session.length()<3 || session.length()>128 || !session.equals(nextEpoch+":"+nextRoute))
            throw new IllegalArgumentException("invalid native navigation start");
        if(j.has("origin") && !j.isNull("origin") && !pointObject(j.optJSONObject("origin"))) throw new IllegalArgumentException("invalid origin");
        if(j.has("destination") && !j.isNull("destination") && !pointObject(j.optJSONObject("destination"))) throw new IllegalArgumentException("invalid destination");
        if(!navigationPolicy.bindStart(nextEpoch,nextRoute,session,nextSeq,now))
            throw new IllegalArgumentException("navigation session rejected");
        XposedBridge.log("RayNeoTNV1: navigation_start epoch="+nextEpoch+" route="+nextRoute
            +" mode="+mode+" seq="+nextSeq);
        if(!epoch.equals(nextEpoch) || !route.equals(nextEpoch+":"+nextRoute)) {
            if(owned || NativeNaviDirect.owns(navigationSession)) stop("高德原生导航会话切换");
            epoch=nextEpoch; route=nextEpoch+":"+nextRoute; seq=-1; frame=null; frameAt=0;
        }
        navigationSession=session; navigationMode=mode; navigationExtra=j.optString("extra",""); nativeStart=j;
        active=true; enabled=true; suppressed=""; startBlocked=false; heartbeat=now; seq=Math.max(seq,nextSeq); saveControl();
        // Current firmware ships no Turbo route planner. A start from AMap goes
        // straight into the verified path: calculateRoute plus frame relay.
        JSONObject destination=j.optJSONObject("destination");
        double toLat=destination==null?Double.NaN:destination.optDouble("lat",Double.NaN);
        double toLon=destination==null?Double.NaN:destination.optDouble("lon",Double.NaN);
        boolean routed=destination!=null && !Double.isNaN(toLat) && !Double.isNaN(toLon) && Math.abs(toLat)>0.0001;
        if (routed) {
            String name=destination.optString("name","");
            note="高德已发起导航，正在交给眼镜原生导航";
            BridgeDiagnostics.record("amap_start_direct mode="+mode+" dest="+toLat+","+toLon+" name="+name);
            if (!NativeNaviDirect.owns(session)) NativeNaviDirect.navigate(session,toLat,toLon,mode,name);
        } else {
            note="高德导航已开始，但还没有终点坐标";
            String body=String.valueOf(j);
            if(body.length()>240) body=body.substring(0,240);
            BridgeDiagnostics.record("amap_start_no_point mode="+mode+" body="+body);
        }
        if (!routed) try { prepareNativeRoute(); }
        catch(Throwable plan) {
            note="已接收起终点，但旧版 Turbo 算路通道不可用："+PhoneChannel.errorMessage(plan);
            BridgeDiagnostics.record("native_plan_unavailable type="+plan.getClass().getSimpleName()
                +" reason="+PhoneChannel.errorMessage(plan));
            XposedBridge.log("RayNeoTNV1: native plan unavailable "+PhoneChannel.describe(plan));
        }
    }
    private static void prepareNativeRoute() {
        final String session=navigationSession;
        final long generation=++planGeneration;
        note="已接收起终点和出行方式，正在调用高德 Key 重算";
        if (routePlanner != null) routePlanner.cancel();
        if (keyGuidance != null) keyGuidance.close();
        keyGuidance=null;
        nativePlan=null; nativeFrame=null; nativeReady=false;
        routePlanner=new NativeRoutePlanner(context,loader);
        routePlanner.start(nativeStart, new NativeRoutePlanner.Callback() {
            public void ready(NativeRoutePlanner.Plan plan) {
                Runnable done=()->{
                    if (generation!=planGeneration || !session.equals(navigationSession) || !active || !enabled) return;
                    nativePlan=plan; nativeReady=true;
                    note="高德 Key 已重算路线，正在启动独立定位";
                    try {
                        if(!Boolean.TRUE.equals(call("BackgroundWork","acquire",new Class[]{String.class,int.class},JOB,24)))
                            throw new IllegalStateException("navigation foreground location lease rejected");
                        keyGuidance=new NativeKeyGuidance(context,loader,main,plan,nativeStart);
                        keyGuidance.start(); applyFrame();
                    } catch(Throwable error) {
                        note="高德 Key 路线已算出，但眼镜提交失败";
                        if(keyGuidance!=null)keyGuidance.close();keyGuidance=null;nativeReady=false;
                        XposedBridge.log("RayNeoTNV1: native route scene failed "+PhoneChannel.describe(error));
                    }
                };
                if (main != null) main.post(done); else done.run();
            }
            public void failed(Throwable error) {
                Runnable failed=()->{
                    if (generation!=planGeneration || !session.equals(navigationSession) || !active || !enabled) return;
                    nativeReady=false;
                    note="高德 Key 算路失败："+PhoneChannel.errorMessage(error);
                    XposedBridge.log("RayNeoTNV1: native key route failed "+PhoneChannel.describe(error));
                };
                if (main != null) main.post(failed); else failed.run();
            }
        });
    }
    private static boolean pointObject(JSONObject point) {
        if(point==null) return false;
        double lat=point.optDouble("lat",Double.NaN), lon=point.optDouble("lon",Double.NaN);
        return Double.isFinite(lat)&&Double.isFinite(lon)&&lat>=-90&&lat<=90&&lon>=-180&&lon<=180;
    }
    private static void navigation(JSONObject j) throws Exception {
        long now=SystemClock.elapsedRealtime(),at=j.getLong("at"),nextSeq=j.getLong("seq"),nextRouteNumber=j.getLong("route");
        String nextEpoch=j.getString("epoch"), session=j.getString("session");
        if(at>now || now-at>5000 || nextSeq<0 || nextEpoch.isEmpty() || nextEpoch.length()>64) {
            BridgeDiagnostics.record("frame_rejected age="+(now-at)+" seq="+nextSeq+" epochLen="+nextEpoch.length());
            throw new IllegalArgumentException("stale event");
        }
        boolean nextActive=j.getBoolean("active");
        String nextRoute=nextEpoch+":"+nextRouteNumber;
        long staleAfter=NavigationSessionPolicy.STALE_SESSION_MS;
        boolean wasBound=navigationPolicy.isBound();
        boolean routeMismatch=!nextEpoch.equals(epoch)||!nextRoute.equals(route);
        boolean staleTakeover=routeMismatch && wasBound && navigationPolicy.isStale(now,staleAfter);
        if (routeMismatch) {
            XposedBridge.log("RayNeoTNV1: navigation frame route change current="+epoch+":"+route
                +" incoming="+nextRoute+" bound="+wasBound+" staleTakeover="+staleTakeover);
        }
        // A terminal for a superseded/already closed route is consumed. Retrying
        // it would keep the sender's newer start parked behind that terminal.
        if (!nextActive && session.equals(nextRoute) && (routeMismatch || navigationPolicy.isStopped()
                || !navigationPolicy.isBound() || nextSeq < seq)) {
            BridgeDiagnostics.record("amap_stop ignored stale_or_duplicate route=" + nextRouteNumber);
            return;
        }
        if(!navigationPolicy.acceptFrame(nextEpoch,nextRouteNumber,session,nextActive,nextSeq,now,staleAfter))
            throw new IllegalArgumentException("navigation session rejected");
        if(routeMismatch) {
            // A missed start hook may bootstrap exactly one session from its first frame.
            if(!staleTakeover && !HostInitPolicy.allowFirstFrameTakeover(wasBound,epoch,route,nextEpoch,nextRoute))
                throw new IllegalArgumentException("navigation route is not bound by start");
            epoch=nextEpoch; route=nextRoute; navigationSession=session; seq=-1; frame=null; frameAt=0;
        }
        if(nextSeq<seq) throw new IllegalArgumentException("old sequence");
        active=nextActive;seq=nextSeq;heartbeat=now;
        if(!active){
            XposedBridge.log("RayNeoTNV1: navigation STOP received route="+nextRouteNumber+" seq="+nextSeq);
            frame=null;enabled=false;saveControl();stop("高德已退出导航，等待眼镜退出回执");return;
        }
        if(j.has("icon")) {
            long seen=j.getLong("frameAt"),distance=j.getLong("distance");int icon=j.getInt("icon");
            if(seen>now || distance<0 || distance>1000000 || icon<1 || icon>10) throw new IllegalArgumentException("invalid frame");
            frame=j;frameAt=seen;
        }
        if (nativeReady) {
            // Frontmost AMap frames are retained for diagnostics only.  They do
            // not become input to the Key planner or overwrite its scene.
            if (nativeFrame != null && j.has("distance") && Math.abs(j.optLong("distance")-nativeFrame.optLong("distance"))>30)
                XposedBridge.log("RayNeoTNV1: foreground/native route distance differs foreground="
                    +j.optLong("distance")+" native="+nativeFrame.optLong("distance"));
            applyFrame();
        }
    }
    private static void applyFrame() throws Exception {
        if(!active || !enabled || route.equals(suppressed) || !nativeReady || keyGuidance==null) return;
        if(orphan){note="正在核对重启前的导航会话";return;}
        String phase=phase();
        if("uncertain".equals(phase)||"stopping".equals(phase)) return;
        Class<?> sceneClass=Class.forName("com.turboio.addon.NativeNavCodec$Scene",false,loader);
        Object scene=keyGuidance.scene();if(scene==null)return;
        nativeFrame=new JSONObject().put("icon",sceneClass.getField("icon").getInt(scene))
            .put("distance",sceneClass.getField("distance").getLong(scene))
            .put("turn",sceneClass.getField("turn").get(scene)).put("frameAt",SystemClock.elapsedRealtime());
        if(owned) {
            call("NativeNavigation","offerExternal",new Class[]{sceneClass},scene);
            long now=SystemClock.elapsedRealtime();if(sceneWindow==0)sceneWindow=now;sceneOffers++;
            if(now-sceneWindow>=10000) {
                XposedBridge.log("RayNeoTNV1: native key scene offers="+sceneOffers+" elapsedMs="+(now-sceneWindow)+" phase="+phase);
                sceneWindow=now;sceneOffers=0;
            }
        }
        else if("idle".equals(phase) && !startBlocked) {
            // A missing LifeLog state must not prevent the native navigation
            // session from being attempted.  The previous gate returned
            // false for UNKNOWN and silently left session=none forever,
            // even though the glasses and the native transfer were idle.
            // Keep the gate for an automatic OFF request when it can prove
            // the state, but fall through on UNKNOWN so startExternal gives
            // us the real transport result instead of a local deadlock.
            boolean lifeLogReady=LifeLogGate.ready("navigation");
            if(!lifeLogReady && !LifeLogGate.unknown()) {note=LifeLogGate.status();return;}
            if(!lifeLogReady) BridgeDiagnostics.record("navigation lifelog_unknown_fallback=1");
            long now=SystemClock.elapsedRealtime();if(now-lastStart<2000) return;lastStart=now;
            if(!arm()){note="后台服务未启动，请回到 Turbo IO 前台";return;}
            prefs.edit().putBoolean("owned",true).commit();
            owned=Boolean.TRUE.equals(call("NativeNavigation","startExternal",new Class[]{sceneClass},scene));
            BridgeDiagnostics.record("navigation startExternal="+(owned?"true":"false"));
            if(!owned) prefs.edit().putBoolean("owned",false).apply();
            note=owned ? "已提交高德原生导航，等待眼镜回执" : "原生通道忙或眼镜未连接";
        }else if(!startBlocked) note="原生导航正被其他任务使用";
    }
    private static void stop(String why) {
        NativeNaviDirect.stopOwned(navigationSession);
        note=why;++planGeneration;if(routePlanner!=null)routePlanner.cancel();
        if(keyGuidance!=null)keyGuidance.close();keyGuidance=null;
        nativeReady=false;nativePlan=null;nativeFrame=null;sceneOffers=0;sceneWindow=0;
        // Keep the receiver lease: release+acquire can race stopSelf/onDestroy
        // and leave startForegroundService without a foreground notification.
        try {
            if(Boolean.TRUE.equals(call("BackgroundWork","held",new Class[]{String.class},JOB)))
                call("BackgroundWork","acquire",new Class[]{String.class,int.class},JOB,16);
        } catch(Throwable error) {
            XposedBridge.log("RayNeoTNV1: receiver lease update failed "+PhoneChannel.errorMessage(error));
        }
        if(!owned) return;
        try{nav("stopExternal");}catch(Exception e){note="退出请求失败，未确认镜片关闭";}
    }
    private static void saveControl(){prefs.edit().putBoolean("enabled",enabled).putString("route",route)
        .putString("epoch",epoch).putString("suppressed",suppressed).apply();}
    static boolean wantsDisplay(){return active && enabled && !route.equals(suppressed);}
    static boolean wantsLifeLogLease(){return wantsDisplay() && nativeReady && !startBlocked;}
    static boolean hasAmapRoute(){return active;}
    static boolean ownsNavigation(){return owned||orphan;}
    static void startRejected(int result){
        startBlocked=true;
        note="眼镜拒绝导航（"+result+"），已停止自动重试；可手动重新开启";
        XposedBridge.log("RayNeoTNV1: native START rejected result="+result+"; retry latched");
    }
    static void manualSet(boolean value){
        if(!installed)return;
        try{handle(new JSONObject().put("op","set").put("enabled",value),false);
            call("NativeNavigation","notifyUI",new Class[0]);
        }catch(Exception e){note="控制请求失败";}
    }
    private static JSONObject status() throws Exception {
        return new JSONObject().put("enabled",enabled).put("amapActive",active).put("phase",phase())
            .put("owned",owned||orphan).put("note",note).put("runtime",runtime())
            .put("distance",nativeFrame==null?-1:nativeFrame.optLong("distance")).put("icon",nativeFrame==null?0:nativeFrame.optInt("icon"))
            .put("session",navigationSession).put("mode",navigationMode)
            .put("lifelog",LifeLogGate.status())
            .put("startBlocked",startBlocked).put("heartbeatDelayed",heartbeatDelayed).put("nativeNavi",NativeNaviDirect.status()).put("version", "0.2.54");
    }
    private static String runtime() {try {return String.valueOf(nav("status"));} catch (Throwable e) {return "unsupported";}}
    static boolean shouldExpireHeartbeat(boolean active, boolean independentGuidance, long age) {
        return active && !independentGuidance && age>6500;
    }
    private static final Runnable tick=new Runnable(){public void run(){
        try {
            long heartbeatAge=SystemClock.elapsedRealtime()-heartbeat;
            boolean delayed=active && heartbeatAge>6500;
            if(delayed!=heartbeatDelayed) {
                heartbeatDelayed=delayed;
                XposedBridge.log("RayNeoTNV1: foreground heartbeat "+(delayed?"delayed; independent Key guidance retained":"resumed"));
            }
            // Screen-off can defer foreground-app broadcasts. Once Key guidance
            // is running, only an explicit exit/manual stop ends that session.
            if(shouldExpireHeartbeat(active,(nativeReady && keyGuidance!=null) || NativeNaviDirect.owns(navigationSession),heartbeatAge)) {
                active=false;frame=null;enabled=false;saveControl();stop("高德心跳中断，已请求退出");
            }
            if(orphan) {
                try { if(NativeRecovery.restore()){orphan=false;owned=true;} }
                catch(Throwable ignored) { }
            }
            try { NativeRecovery.tick(owned); }
            catch(Throwable ignored) { }
            if(owned && "idle".equals(phase())){
                owned=false;prefs.edit().putBoolean("owned",false).apply();
                if(wantsDisplay()) {
                    startBlocked=true;
                    if(!note.contains("拒绝"))note="眼镜导航已结束，已停止自动重试；可手动重新开启";
                }else note="眼镜已确认退出原生导航";
            }
            applyFrame();
            try {
                NativeControls.refresh(frame==null?"等待高德转弯指令":frame.optString("turn")+"\n"+frame.optLong("distance")+" m",
                    (enabled?"高德导航显示已允许":"高德导航显示已关闭")+" · "+note);
            } catch(Throwable ignored) { }
        }catch(Throwable e){note="桥接异常，未确认镜片状态";XposedBridge.log("RayNeoTNV1: tick failed "+PhoneChannel.errorMessage(e));}
        main.postDelayed(this,180);
    }};
}
