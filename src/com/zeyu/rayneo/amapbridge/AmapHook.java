package com.zeyu.rayneo.amapbridge;

import android.os.SystemClock;
import android.view.View;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.Service;
import java.lang.ref.WeakReference;
import java.util.IdentityHashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.json.JSONObject;
import de.robv.android.xposed.*;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/** Navigation lifecycle, not foreground/background or button captions. */
public final class AmapHook implements IXposedHookLoadPackage {
    private static final IdentityHashMap<Object, Boolean> navPages = new IdentityHashMap<>();
    private static Object navigationPage;
    private static final IdentityHashMap<Object, Boolean> naviReceivers = new IdentityHashMap<>();
    private static final Set<String> decodeErrors = new HashSet<>();
    private static boolean routeActive, walkingActive, active;
    private static long sequence, frameAt, route;
    private static NavInstruction frame;
    private static NavigationStartContract startContract;
    private static NavigationStartContract pendingWalk;
    private static long pendingWalkAt;
    private static final String AI_WALK_PAGE =
        "path://amap_bundle_kaleidoscope/src/kaleidoscope/page/AIExplorer.page.js";
    private static NavigationStartContract.RoutePolicy routePolicy;
    private static NativeNavigationSignal nativeSignal;
    private static final NavigationSessionPolicy navigationPolicy = new NavigationSessionPolicy();
    private static final NavigationStartLifecyclePolicy startLifecycle =
        new NavigationStartLifecyclePolicy();
    private static final String epoch = UUID.randomUUID().toString();
    private static final android.os.HandlerThread worker = new android.os.HandlerThread("amap-tnv1");
    private static android.os.Handler io;
    private static volatile android.content.Context context;
    private static android.os.Handler main;
    private static boolean samplePending;
    private static JSONObject queued;
    private static JSONObject queuedStart;
    private static boolean sendInFlight,sendTimer;
    private static final NavigationSendPolicy sendPolicy = new NavigationSendPolicy();
    private static ClassLoader loader;
    private static final Set<Class<?>> driveManagerImplementations = new HashSet<>();
    private static Object lastNativeStartTarget;
    private static Object lastNativeStartFirst;
    private static Object lastNativeStartThird;
    private static long lastNativeStartAt;
    private static long moduleBoundaryStartAt;
    private static String lastModuleRaw = "";
    private static String lastModuleMode = "";
    private static WeakReference<Activity> activity = new WeakReference<>(null);
    /** Route received from a map-share/deep-link before AMap builds its POI objects. */
    private static volatile ExternalRouteIntent pendingExternalRoute;
    private static final String NOTIFY_SERVICE = "com.autonavi.bundle.amaphome.compat.service.NotifyServiceImpl";

    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam p) {
        XposedBridge.log("RayNeoTNV1: load " + p.packageName + "/" + p.processName);
        AmapProbe.note("load " + p.packageName + "/" + p.processName);
        FeishuEntry.install(p.packageName,p.processName,p.classLoader,new FeishuEntry.Installer(){
            public void producer(ClassLoader cl){FeishuHook.install(cl);}
            public void dashboard(ClassLoader cl)throws Exception{FeishuDashboardHook.install(cl);}
            public void failed(String feature,Throwable failure){
                XposedBridge.log("FeishuDashboard: "+feature+"-entry-failed "+failure.getClass().getSimpleName());
            }
        });
        if ("com.rayneo.venus.pub".equals(p.packageName) && PackageProcessMatch.matches(p.packageName,p.processName)) {
            XposedBridge.log("RayNeoTNV1: turbo package matched");
            new RayNeoHook().handleLoadPackage(p); return;
        }
        if (!"com.autonavi.minimap".equals(p.packageName) || !PackageProcessMatch.matches(p.packageName,p.processName)) return;
        if (!PackageProcessMatch.isMainProcess(p.packageName, p.processName)) {
            // AMap's widgetProvider/locationservice load the same classes but do not own
            // the foreground route. Letting them hook start/frames creates competing sessions.
            XposedBridge.log("RayNeoTNV1: skip AMap navigation hooks in secondary process " + p.processName);
            AmapProbe.note("skip secondary process " + p.processName);
            return;
        }
        loader=p.classLoader;
        // LSPosed loads the entry class before the app main Looper exists.
        main = new android.os.Handler(android.os.Looper.getMainLooper());
        worker.start(); io = new android.os.Handler(worker.getLooper());
        XposedHelpers.findAndHookMethod(android.app.Application.class,"attach",android.content.Context.class,new XC_MethodHook(){
            protected void afterHookedMethod(MethodHookParam p){context=(android.content.Context)p.args[0];AmapProbe.bind(context);}
        });
        installWalkingLifecycle();
        installNaviEventReceiverHook(p.classLoader);
        XposedBridge.hookAllMethods(Activity.class,"onResume",new XC_MethodHook(){
            protected void afterHookedMethod(MethodHookParam p){
                activity=new WeakReference<>((Activity)p.thisObject);requestSample();
            }
        });
        XposedBridge.hookAllMethods(Activity.class,"onCreate",new XC_MethodHook(){
            protected void afterHookedMethod(MethodHookParam p){
                captureExternalRoute((Activity)p.thisObject, null);
            }
        });
        XposedBridge.hookAllMethods(Activity.class,"onNewIntent",new XC_MethodHook(){
            protected void afterHookedMethod(MethodHookParam p){
                android.content.Intent intent = null;
                if (p.args != null) for (Object arg : p.args) {
                    if (arg instanceof android.content.Intent) { intent = (android.content.Intent)arg; break; }
                }
                captureExternalRoute((Activity)p.thisObject, intent);
            }
        });
        XposedBridge.hookAllMethods(Activity.class,"onDestroy",new XC_MethodHook(){
            protected void afterHookedMethod(MethodHookParam p){
                if(activity.get()==p.thisObject)activity.clear();
            }
        });
        hook(p.classLoader, "com.autonavi.bundle.routecommon.util.NaviStateManager", "startNavi", new XC_MethodHook() {
            protected void afterHookedMethod(MethodHookParam p) { manager(p.thisObject); }
        });
        hook(p.classLoader, "com.autonavi.bundle.routecommon.util.NaviStateManager", "stopNavi", new XC_MethodHook() {
            protected void afterHookedMethod(MethodHookParam p) { manager(p.thisObject); }
        });
        hookDriveManager(p.classLoader, "com.autonavi.minimap.drive.navi.IDriveNaviManager");
        installModuleNaviHook(p.classLoader);
        installModuleFootHook(p.classLoader);
        installRealNavigationPageHooks(p.classLoader);
        hook(p.classLoader, "com.autonavi.amap.manager.AMapServiceManager", "getService", new XC_MethodHook() {
            protected void afterHookedMethod(MethodHookParam p) {
                if (p.hasThrowable() || p.getResult() == null) return;
                Object service = p.getResult();
                try {
                    Class<?> drive = XposedHelpers.findClass("com.autonavi.minimap.drive.navi.IDriveNaviManager", loader);
                    if (drive.isInstance(service)) {
                        XposedBridge.log("RayNeoTNV1: drive manager service=" + service.getClass().getName());
                        hookDriveManager(service.getClass().getClassLoader(), service.getClass().getName());
                    }
                } catch (Throwable ignored) { }
            }
        });
        String ajx = "com.autonavi.minimap.ajx3.Ajx3Page";
        XC_MethodHook pageReady=new XC_MethodHook() {
            protected void afterHookedMethod(MethodHookParam p) { if(!p.hasThrowable()) registerPage(p.thisObject); }
        };
        for(String method:new String[]{"onCreate","pageCreated","onAjxContxtCreated"}) hook(p.classLoader,ajx,method,pageReady);
        hook(p.classLoader, ajx, "destroy", new XC_MethodHook() {
            protected void afterHookedMethod(MethodHookParam p) {
                if (!p.hasThrowable()) guideDestroyed(p.thisObject);
            }
        });
        hook(p.classLoader, "com.autonavi.minimap.ajx3.widget.view.Label", "setText", new XC_MethodHook() {
            protected void afterHookedMethod(MethodHookParam p) {
                if (p.args.length == 1 && p.args[0] instanceof String) text((String)p.args[0]);
                requestSample();
            }
        });
        hook(p.classLoader, "com.autonavi.minimap.ajx3.widget.view.Html", "setText", new XC_MethodHook() {
            protected void afterHookedMethod(MethodHookParam p) {
                if(p.args.length>0 && p.args[0]!=null) text(p.args[0].toString());
                requestSample();
            }
        });
        hook(p.classLoader, "com.autonavi.minimap.ajx3.widget.view.Image", "setAttribute", new XC_MethodHook() {
            protected void afterHookedMethod(MethodHookParam p) { if(p.args.length>0 && "src".equals(p.args[0]))requestSample(); }
        });
        XposedHelpers.findAndHookMethod(View.class, "setContentDescription", CharSequence.class, new XC_MethodHook() {
            protected void afterHookedMethod(MethodHookParam p) { if (p.args[0] != null) text(p.args[0].toString());requestSample(); }
        });
        for (String target : AmapHookTarget.naviInfoClasses()) {
            try {
                Class<?> targetClass = XposedHelpers.findClass(target, p.classLoader);
                java.util.Set<?> installed = XposedBridge.hookAllMethods(targetClass, "notifyNaviInfo", new XC_MethodHook() {
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (p.args[0] == null) return;
                    try {
                        Object v=p.args[0];
                        String biz=fieldString(v, "a", "f16918a");
                        String title=fieldString(v, "b");
                        String content=fieldString(v, "c");
                        Object iconObject=fieldObject(v, "e", "icon");
                        if (!(iconObject instanceof Number)) throw new IllegalStateException("icon field missing");
                        int icon=((Number)iconObject).intValue();
                        NavInstruction direct=RouteNaviInfo.parse(biz,title,content,icon);
                        if (direct != null) accept(direct);
                        else if (title != null && content != null) { text(title + "后" + content); text(title + " " + content); }
                    } catch (Throwable failure) {
                        logDecodeFailure(p.args[0], failure);
                    }
                }
                });
                if (installed.isEmpty()) XposedBridge.log("RayNeoTNV1: hook unavailable " + target + ".notifyNaviInfo");
                else XposedBridge.log("RayNeoTNV1: notifyNaviInfo hook installed " + target);
            } catch (Throwable failure) {
                XposedBridge.log("RayNeoTNV1: hook unavailable " + target + ".notifyNaviInfo " + failure.getClass().getSimpleName());
            }
        }
        main.post(new Runnable() { public void run() { requestSample(); main.postDelayed(this,150); }});
        io.postDelayed(new Runnable() { public void run() { queueSnapshot(); io.postDelayed(this,2000); }},2000);
        XposedBridge.log("RayNeoTNV1: AMap17 guide-page, durable start handshake and live card hooks installed (0.2.19), sample=150ms send=180ms heartbeat=2000ms");
    }

    private static void installModuleNaviHook(ClassLoader cl) {
        try {
            Class<?> module = XposedHelpers.findClass(AmapHookTarget.moduleNaviClass(), cl);
            boolean installed = false;
            for (String method : AmapHookTarget.moduleNaviStartMethods()) {
                final String hookedMethod = method;
                Set<?> hooks = XposedBridge.hookAllMethods(module, method, new XC_MethodHook() {
                    protected void beforeHookedMethod(MethodHookParam p) {
                        moduleStart(hookedMethod, p.args);
                    }
                });
                if (!hooks.isEmpty()) {
                    installed = true;
                    XposedBridge.log("RayNeoTNV1: ModuleNavi." + method + " hook installed");
                } else {
                    XposedBridge.log("RayNeoTNV1: ModuleNavi." + method + " hook unavailable");
                }
            }
            if (!installed) XposedBridge.log("RayNeoTNV1: ModuleNavi hooks unavailable");
        } catch (Throwable failure) {
            XposedBridge.log("RayNeoTNV1: ModuleNavi hook unavailable " + failure.getClass().getSimpleName());
        }
    }

    /**
     * Capture only external map-share payloads. AMap still owns route planning;
     * this candidate is consumed later by a real ModuleNavi/drive-manager call.
     */
    private static void captureExternalRoute(Activity owner, android.content.Intent supplied) {
        try {
            android.content.Intent intent = supplied != null ? supplied : owner.getIntent();
            if (intent == null) return;
            ExternalRouteIntent route = ExternalRouteIntent.parse(intent.getDataString());
            if (route == null) {
                String text = intent.getStringExtra(android.content.Intent.EXTRA_TEXT);
                route = ExternalRouteIntent.parse(text);
            }
            if (route == null && intent.getClipData() != null) {
                for (int i = 0; i < intent.getClipData().getItemCount(); i++) {
                    CharSequence value = intent.getClipData().getItemAt(i).getText();
                    route = ExternalRouteIntent.parse(value == null ? null : value.toString());
                    if (route != null) break;
                }
            }
            if (route == null) return;
            pendingExternalRoute = route;
            XposedBridge.log("RayNeoTNV1: external route captured source=" + route.source
                + " mode=" + route.mode + " destination="
                + route.destination.lat + "," + route.destination.lon);
        } catch (Throwable failure) {
            XposedBridge.log("RayNeoTNV1: external route capture failed "
                + failure.getClass().getSimpleName());
        }
    }

    private static void moduleStart(String method, Object[] args) {
        String raw = ModuleNaviArgumentPolicy.payload(args);
        Object routeType = "startDriveNavi".equals(method) && args != null && args.length > 2 ? args[2] : null;
        if (routeType == null && "startFootNavi".equals(method)) routeType = "foot";
        if (routeType == null && "startRideNavi".equals(method)) routeType = "ride";
        ModuleNaviStartPayload payload = ModuleNaviStartPayload.parse(raw, "");
        String payloadMode = payload == null ? "" : payload.mode;
        if (payloadMode.isEmpty() && args != null) {
            for (Object arg : args) if (arg instanceof String && isModeToken((String) arg)) {
                payloadMode = (String) arg;
                break;
            }
        }
        String mode = ModuleNaviHookPolicy.mode(routeType, payloadMode);
        NavigationPointExtractor.Extraction extracted = NavigationPointExtractor.extract(args);
        ExternalRouteIntent external = pendingExternalRoute;
        long now = SystemClock.elapsedRealtime();
        if (!raw.isEmpty() && raw.equals(lastModuleRaw) && mode.equals(lastModuleMode)
            && now - moduleBoundaryStartAt < 1200) {
            XposedBridge.log("RayNeoTNV1: ModuleNavi." + method + " duplicate ignored");
            return;
        }
        XposedBridge.log("RayNeoTNV1: ModuleNavi." + method + " reached");
        NavigationStartContract.Point destination = payload != null && payload.destination != null
            ? payload.destination : extracted.destination;
        if (destination == null && external != null) destination = external.destination;
        if (destination == null) {
            XposedBridge.log("RayNeoTNV1: ModuleNavi." + method + " payload missing destination args="
                + ModuleNaviArgumentPolicy.summary(args));
            return;
        }
        NavigationStartContract.Point start = extracted.origin;
        if (start == null && external != null) start = external.origin;
        if (start == null) start = latestLocation();
        if (payloadMode.isEmpty() && external != null && routeType == null) mode = external.mode;
        String extra = payload == null ? "" : payload.extra;
        NavigationStartContract.RoutePolicy parsedPolicy = parseRoutePolicy(extra);
        NavigationStartContract candidate = new NavigationStartContract(
            epoch + ":" + (route + 1), mode, start, destination, extra, parsedPolicy);
        if (!NavigationStartGate.canStart(candidate)) {
            XposedBridge.log("RayNeoTNV1: ModuleNavi." + method
                + " rejected: real origin/destination unavailable");
            return;
        }
        synchronized (AmapHook.class) {
            startLifecycle.offer(candidate);
            moduleBoundaryStartAt = now;
            lastModuleRaw = raw;
            lastModuleMode = mode;
        }
        XposedBridge.log("RayNeoTNV1: ModuleNavi pending mode=" + mode
            + " origin=" + (start == null ? "missing" : start.lat + "," + start.lon)
            + " destination=" + destination.lat + "," + destination.lon
            + " source=" + (payload == null ? "object_args" : "json_payload"));
    }

    private static void installModuleFootHook(ClassLoader cl) {
        String module = "com.autonavi.bundle.footresult.ajx.ModuleFoot";
        for (String method : new String[]{"startFootNaviPage", "startFootExplorePage"}) {
            final String field = method.equals("startFootNaviPage") ? "mDestNaviParams" : "mFootExploreParams";
            hook(cl, module, method, new XC_MethodHook() {
                protected void beforeHookedMethod(MethodHookParam p) {
                    try { captureWalkingInput(fieldString(p.thisObject, field)); }
                    catch (Throwable failure) {
                        XposedBridge.log("RayNeoTNV1: walking entry failed " + failure.getClass().getSimpleName());
                    }
                }
            });
        }
    }

    private static void captureWalkingInput(String raw) {
        synchronized (AmapHook.class) { pendingWalk = null; pendingWalkAt = 0; }
        if (raw == null || raw.length() > 262144) return;
        try {
            JSONObject input = new JSONObject(raw);
            Object pointInfo = input.opt("pointInfo");
            if (pointInfo instanceof JSONObject) input = (JSONObject) pointInfo;
            else if (pointInfo instanceof String) input = new JSONObject((String) pointInfo);
            NavigationStartContract.Point from = guidePoint(input, "startPoint", "startPoi", "origin", "start", "from");
            NavigationStartContract.Point to = guidePoint(input, "endPoint", "endPoi", "destination", "end", "to");
            XposedBridge.log("RayNeoTNV1: walking input fields=" + input.names()
                + " origin=" + (from != null) + " destination=" + (to != null));
            if (from == null) from = latestLocation();
            JSONObject policy = input.optJSONObject("routePolicy");
            if (policy == null) policy = new JSONObject();
            policy.put("routeIndex", input.optInt("focusIndex", input.optInt("routeIndex", input.optInt("pathIndex", 0))))
                .put("selectedDistance", input.optLong("length", 0))
                .put("selectedSeconds", input.optLong("time", 0));
            if (input.has("pathID")) policy.put("sourcePathId", input.opt("pathID"));
            NavigationStartContract candidate = new NavigationStartContract(epoch + ":" + (route + 1),
                "walk", from, to, policy.toString(), parseRoutePolicy(policy.toString()));
            synchronized (AmapHook.class) {
                if (!NavigationStartGate.canStart(candidate)) return;
                pendingWalk = candidate;
                pendingWalkAt = SystemClock.elapsedRealtime();
            }
            main.post(AmapHook::commitWalkingInput);
        } catch (Throwable failure) {
            XposedBridge.log("RayNeoTNV1: walking input failed " + failure.getClass().getSimpleName());
        }
    }

    private static void commitWalkingInput() {
        synchronized (AmapHook.class) {
            if (!walkingActive || pendingWalk == null) return;
            if (SystemClock.elapsedRealtime() - pendingWalkAt > 15000) {
                pendingWalk = null;
                return;
            }
            NavigationStartContract candidate = pendingWalk;
            pendingWalk = null;
            commitCandidate(candidate, "walking entry and service", SystemClock.elapsedRealtime());
        }
    }

    private static void installRealNavigationPageHooks(ClassLoader cl) {
        for (String page : new String[]{
            "com.amap.bundle.drive.navi.drivenavi.normal.page.AjxRouteCarNaviPage",
            "com.autonavi.minimap.route.foot.page.AjxFootNaviPage",
            "com.autonavi.minimap.route.ride.dest.page.AjxRideNaviPageNew"}) {
            hook(cl, page, "k", new XC_MethodHook() {
                protected void afterHookedMethod(MethodHookParam p) {
                    if (!p.hasThrowable()) captureGuideInput(p.thisObject);
                }
            });
            hook(cl, page, "destroy", new XC_MethodHook() {
                protected void afterHookedMethod(MethodHookParam p) {
                    if (!p.hasThrowable()) guideDestroyed(p.thisObject);
                }
            });
        }
        hook(cl, "com.amap.bundle.drive.navi.drivenavi.normal.page.AjxRouteCarNaviPage",
            "onAjxContxtCreated", new XC_MethodHook() {
                protected void afterHookedMethod(MethodHookParam p) {
                    if (!p.hasThrowable()) commitPending("AjxRouteCarNaviPage.onAjxContxtCreated");
                }
            });
        hook(cl, "com.autonavi.minimap.route.foot.page.AjxFootNaviPage",
            "onAjxContxtCreated", new XC_MethodHook() {
                protected void afterHookedMethod(MethodHookParam p) {
                    if (!p.hasThrowable()) commitPending("AjxFootNaviPage.onAjxContxtCreated");
                }
            });
        hook(cl, "com.autonavi.minimap.route.ride.dest.page.AjxRideNaviPageNew",
            "onAjxContxtCreated", new XC_MethodHook() {
                protected void afterHookedMethod(MethodHookParam p) {
                    if (!p.hasThrowable()) commitPending("AjxRideNaviPageNew.onAjxContxtCreated");
                }
            });
    }

    private static void commitPending(String reason) {
        NavigationStartContract candidate;
        synchronized (AmapHook.class) {
            if (!startLifecycle.hasPending()) return;
            candidate = startLifecycle.commit();
        }
        if (candidate == null) return;
        if (!commitCandidate(candidate, reason, SystemClock.elapsedRealtime())) {
            synchronized (AmapHook.class) {
                if (!active) startLifecycle.offer(candidate);
            }
        }
    }

    private static boolean commitCandidate(NavigationStartContract candidate, String reason, long now) {
        if (candidate != null && !NavigationStartGate.supportsMode(candidate.mode)) {
            nativeStop("drive bridge disabled");
            return true;
        }
        if (!NavigationStartGate.canStart(candidate)) {
            XposedBridge.log("RayNeoTNV1: real navigation start rejected: invalid candidate");
            AmapProbe.note("commit rejected invalid candidate reason=" + reason);
            return false;
        }
        synchronized (AmapHook.class) {
            if (active && startContract != null) {
                XposedBridge.log("RayNeoTNV1: real navigation start duplicate ignored " + reason);
                return true;
            }
            frame = null;
            frameAt = 0;
            sequence++;
            route++;
            String session = epoch + ":" + route;
            if (!navigationPolicy.bindStart(epoch, route, session, sequence, now)) {
                XposedBridge.log("RayNeoTNV1: real navigation start rejected by session policy");
                AmapProbe.note("commit rejected by session policy reason=" + reason);
                return false;
            }
            routePolicy = candidate.routePolicy;
            startContract = new NavigationStartContract(session, candidate.mode,
                candidate.origin, candidate.destination, candidate.extra, routePolicy);
            routeActive = true;
            walkingActive = walkingActive && "walk".equals(candidate.mode);
            moduleBoundaryStartAt = now;
            pendingExternalRoute = null;
        }
        XposedBridge.log("RayNeoTNV1: real navigation start reason=" + reason
            + " mode=" + candidate.mode + " origin=true destination=true");
        AmapProbe.note("start commit reason=" + reason + " mode=" + candidate.mode
            + " origin=" + AmapProbe.point(candidate.origin) + " dest=" + AmapProbe.point(candidate.destination));
        refresh();
        return true;
    }

    private static void hookDriveManager(ClassLoader cl, String className) {
        try {
            Class<?> manager = XposedHelpers.findClass(className, cl);
            if (!DriveManagerHookPolicy.shouldHook(manager, null)) {
                XposedBridge.log("RayNeoTNV1: drive manager API deferred " + manager.getName());
                return;
            }
            boolean startInstalled = false, stopInstalled = false;
            for (Class<?> current = manager; current != null && current != Object.class; current = current.getSuperclass()) {
                if (!DriveManagerHookPolicy.hasNavigationMethod(current)) continue;
                final Class<?> hookedClass = current;
                synchronized (driveManagerImplementations) {
                    if (!driveManagerImplementations.add(current)) continue;
                }
                Set<?> starts = XposedBridge.hookAllMethods(current, "startNavi", new XC_MethodHook() {
                    protected void afterHookedMethod(MethodHookParam p) {
                        if (!p.hasThrowable()) nativeStart(p.thisObject, p.args);
                    }
                });
                Set<?> stops = XposedBridge.hookAllMethods(current, "finishNavi", new XC_MethodHook() {
                    protected void afterHookedMethod(MethodHookParam p) {
                        if (!p.hasThrowable()) nativeStop(hookedClass.getName() + ".finishNavi");
                    }
                });
                startInstalled |= !starts.isEmpty();
                stopInstalled |= !stops.isEmpty();
            }
            if (startInstalled) XposedBridge.log("RayNeoTNV1: drive manager start hook installed " + manager.getName());
            if (stopInstalled) XposedBridge.log("RayNeoTNV1: drive manager stop hook installed " + manager.getName());
            if (!startInstalled && !stopInstalled) XposedBridge.log("RayNeoTNV1: drive manager methods missing " + manager.getName());
        } catch (Throwable failure) {
            XposedBridge.log("RayNeoTNV1: drive manager hook unavailable " + className + " " + failure.getClass().getSimpleName());
        }
    }
    private static boolean walkingNotification(int id,Notification n) {
        return n!=null && WalkNavigationSignal.matches(id,n.getChannelId(),n.category,
            (n.flags & Notification.FLAG_ONGOING_EVENT)!=0,
            n.extras!=null && n.extras.getBoolean("com.autonavi.minimap.navigating",false));
    }
    private static void installWalkingLifecycle() {
        // Use the service calls even when Android hides foreground notifications.
        XposedBridge.hookAllMethods(Service.class,"startForeground",new XC_MethodHook(){
            protected void afterHookedMethod(MethodHookParam p){
                if(p.hasThrowable() || !NOTIFY_SERVICE.equals(p.thisObject.getClass().getName()))return;
                if(p.args.length>=2 && p.args[0] instanceof Integer && p.args[1] instanceof Notification)
                    walking(walkingNotification((Integer)p.args[0],(Notification)p.args[1]));
            }
        });
        XposedBridge.hookAllMethods(Service.class,"stopForeground",new XC_MethodHook(){
            protected void afterHookedMethod(MethodHookParam p){
                if(p.hasThrowable() || !NOTIFY_SERVICE.equals(p.thisObject.getClass().getName()) || p.args.length!=1)return;
                Object flag=p.args[0];
                if(Boolean.TRUE.equals(flag) || (flag instanceof Integer && (((Integer)flag)&Service.STOP_FOREGROUND_REMOVE)!=0))walking(false);
            }
        });
        XposedBridge.hookAllMethods(NotificationManager.class,"notify",new XC_MethodHook(){
            protected void afterHookedMethod(MethodHookParam p){
                if(p.hasThrowable() || p.args.length<2)return;
                Object id=p.args[p.args.length-2],n=p.args[p.args.length-1];
                if(id instanceof Integer && n instanceof Notification && walkingNotification((Integer)id,(Notification)n))walking(true);
            }
        });
        XposedBridge.hookAllMethods(NotificationManager.class,"cancel",new XC_MethodHook(){
            protected void afterHookedMethod(MethodHookParam p){
                if(!p.hasThrowable() && p.args.length>0 && Integer.valueOf(WalkNavigationSignal.ID).equals(p.args[p.args.length-1]))walking(false);
            }
        });
    }
    private static void walking(boolean value) {
        main.post(()->{
            synchronized(AmapHook.class){
                if(walkingActive==value)return;
                walkingActive=value;
                XposedBridge.log("RayNeoTNV1: walking service " + (value?"start":"stop"));
                if (value) {
                    commitWalkingInput();
                    captureVisibleWalkingPage();
                    main.postDelayed(AmapHook::captureVisibleWalkingPage, 500);
                    main.postDelayed(AmapHook::captureVisibleWalkingPage, 1500);
                }
                else {
                    pendingWalk = null;
                    pendingWalkAt = 0;
                    if (startContract != null && "walk".equals(startContract.mode)) {
                        nativeStop("walking service stopped");
                        return;
                    }
                }
                refresh();
            }
            if(value)requestSample();
        });
    }

    private static void captureVisibleWalkingPage() {
        if (!walkingActive) return;
        try {
            Class<?> util = XposedHelpers.findClass(
                "com.autonavi.map.fragmentcontainer.page.utils.AMapPageUtil", loader);
            Object page = XposedHelpers.callStaticMethod(util, "getVisibleTopPage");
            if (page == null) page = XposedHelpers.callStaticMethod(util, "getPageContext");
            if (page == null) return;
            captureAiWalkingPage(page);
        } catch (Throwable failure) {
            XposedBridge.log("RayNeoTNV1: walking page capture failed " + failure.getClass().getSimpleName());
        }
    }

    private static void captureAiWalkingPage(Object page) {
        try {
            String url = String.valueOf(XposedHelpers.callMethod(page, "getAjx3Url"));
            if (!AI_WALK_PAGE.equals(url)) return;
            synchronized (AmapHook.class) { if (active && startContract != null) return; }
            Object data = fieldObject(page, "d");
            if (data instanceof String || data instanceof JSONObject) captureWalkingInput(data.toString());
        } catch (Throwable failure) {
            XposedBridge.log("RayNeoTNV1: AI walking input failed " + failure.getClass().getSimpleName());
        }
    }
    private static void hook(ClassLoader cl, String name, String method, XC_MethodHook callback) {
        try { Class<?> c=XposedHelpers.findClass(name,cl); if (XposedBridge.hookAllMethods(c,method,callback).isEmpty())
            throw new IllegalStateException("missing method"); }
        catch (Throwable e) { XposedBridge.log("RayNeoTNV1: unavailable " + name + "." + method); }
    }

    private static void installNaviEventReceiverHook(ClassLoader cl) {
        final Class<?> manager;
        try {
            manager = XposedHelpers.findClass("com.autonavi.jni.eyrie.amap.tbt.NaviManager", cl);
        } catch (Throwable failure) {
            XposedBridge.log("RayNeoTNV1: hook unavailable NaviManager.registerEventReceiver "
                + failure.getClass().getSimpleName());
            return;
        }
        Set<?> installed = XposedBridge.hookAllMethods(manager, "registerEventReceiver", new XC_MethodHook() {
            protected void afterHookedMethod(MethodHookParam p) {
                if (p.hasThrowable() || p.args.length == 0 || p.args[0] == null) return;
                installNaviReceiver(p.args[0]);
            }
        });
        if (installed.isEmpty()) {
            XposedBridge.log("RayNeoTNV1: hook unavailable NaviManager.registerEventReceiver");
        } else {
            XposedBridge.log("RayNeoTNV1: NaviManager.registerEventReceiver hook installed");
        }
    }

    private static void installNaviReceiver(final Object receiver) {
        synchronized (naviReceivers) {
            if (naviReceivers.containsKey(receiver)) return;
            naviReceivers.put(receiver, Boolean.TRUE);
        }
        Class<?> receiverClass = receiver.getClass();
        XC_MethodHook serial = new XC_MethodHook() {
            protected void afterHookedMethod(MethodHookParam p) {
                if (!p.hasThrowable() && p.args.length > 0 && p.args[0] instanceof String)
                    receiveEvent((String)p.args[0]);
            }
        };
        XC_MethodHook nonSerial = new XC_MethodHook() {
            protected void afterHookedMethod(MethodHookParam p) {
                if (!p.hasThrowable() && p.args.length > 0 && p.args[0] instanceof String)
                    receiveEvent((String)p.args[0]);
            }
        };
        Set<?> serialHooks = XposedBridge.hookAllMethods(receiverClass, "onNaviEvent", serial);
        Set<?> nonSerialHooks = XposedBridge.hookAllMethods(receiverClass, "onNaviNonSerialEvent", nonSerial);
        if (!serialHooks.isEmpty()) XposedBridge.log("RayNeoTNV1: receiver onNaviEvent hook installed " + receiverClass.getName());
        else XposedBridge.log("RayNeoTNV1: hook unavailable " + receiverClass.getName() + ".onNaviEvent");
        if (!nonSerialHooks.isEmpty()) XposedBridge.log("RayNeoTNV1: receiver onNaviNonSerialEvent hook installed " + receiverClass.getName());
        else XposedBridge.log("RayNeoTNV1: hook unavailable " + receiverClass.getName() + ".onNaviNonSerialEvent");
    }

    private static void receiveEvent(String payload) {
        NativeNavigationSignal signal = NaviEventParser.parseNativeNavigation(payload);
        if (signal != null) {
            synchronized (AmapHook.class) {
                nativeSignal = signal;
            }
            if (signal.stopped()) {
                synchronized (AmapHook.class) {
                    if (active || routeActive || walkingActive) nativeStop("native GAODE navigation end");
                }
                return;
            }
            if (signal.active()) {
                // AMap emits this only after the real route is running. Use it
                // as the commit boundary for a route candidate captured from
                // ModuleNavi, without inventing a destination from GPS.
                commitPending("native GAODE navigation signal");
                synchronized (AmapHook.class) {
                    if (active && NavigationStartGate.canStart(startContract)) requestSend();
                }
            }
        }
        NavInstruction next = NaviEventParser.parse(payload);
        if (next == null) return;
        synchronized (AmapHook.class) {
            if (!NavigationStartGate.canUpdate(active, startContract)
                || !navigationPolicy.isBound() || navigationPolicy.isStopped()) {
                XposedBridge.log("RayNeoTNV1: drop AMap event before real navigation start");
                return;
            }
            accept(next);
        }
    }

    private static Object fieldObject(Object object, String... names) throws Throwable {
        Throwable last = null;
        for (String name : names) {
            try { return XposedHelpers.getObjectField(object, name); }
            catch (Throwable failure) { last = failure; }
        }
        if (last != null) throw last;
        return null;
    }

    private static String fieldString(Object object, String... names) throws Throwable {
        Object value = fieldObject(object, names);
        return value == null ? null : String.valueOf(value);
    }

    private static void logDecodeFailure(Object value, Throwable failure) {
        String key = value == null ? "null" : value.getClass().getName();
        synchronized (decodeErrors) {
            if (!decodeErrors.add(key)) return;
        }
        XposedBridge.log("RayNeoTNV1: notifyNaviInfo decode failed " + key + " "
            + failure.getClass().getSimpleName());
    }
    private static void nativeStart(Object target, Object[] args) {
        try {
            long now = SystemClock.elapsedRealtime();
            synchronized (AmapHook.class) {
                if (active && startContract != null) {
                    XposedBridge.log("RayNeoTNV1: native manager start duplicate ignored");
                    return;
                }
            }
            Object first = args != null && args.length > 0 ? args[0] : null;
            Object third = args != null && args.length > 2 ? args[2] : null;
            if (target == lastNativeStartTarget && first == lastNativeStartFirst && third == lastNativeStartThird
                && now - lastNativeStartAt < 250) return;
            lastNativeStartTarget = target;
            lastNativeStartFirst = first;
            lastNativeStartThird = third;
            lastNativeStartAt = now;
            NavigationPointExtractor.Extraction extracted = NavigationPointExtractor.extract(args);
            ExternalRouteIntent external = pendingExternalRoute;
            Object destination = null, origin = null;
            String mode = detectMode(args), extra = "";
            // Only (POI, ArrayList<POI>, POI, String) carries explicit origin and destination.
            // The (POI, String, boolean, String) overload carries destination, mode and options.
            if (args != null && args.length == 4 && isPoi(args[0]) && args[1] instanceof java.util.ArrayList
                && isPoi(args[2])) {
                origin = args[0];
                destination = args[2];
                if (args[3] instanceof String) extra = (String) args[3];
            } else {
                destination = firstPoi(args);
                if (args != null) for (Object arg : args) {
                    if (arg instanceof String) {
                        String value = (String) arg;
                    if (value.startsWith("{") || value.startsWith("[")) extra = value;
                        else if (isModeToken(value)) mode = value;
                    }
                }
            }
            NavigationStartContract.Point end = extracted.destination != null ? extracted.destination : point(destination);
            NavigationStartContract.Point start = extracted.origin != null ? extracted.origin : point(origin);
            if (end == null && external != null) end = external.destination;
            if (start == null && external != null) start = external.origin;
            if (start == null) start = latestLocation();
            if (external != null && mode.isEmpty()) mode = external.mode;
            NavigationStartContract.RoutePolicy parsedPolicy = parseRoutePolicy(extra);
            NavigationStartContract candidate = new NavigationStartContract(
                epoch + ":" + (route + 1), mode, start, end, extra, parsedPolicy);
            if (!NavigationStartGate.canStart(candidate)) {
                XposedBridge.log("RayNeoTNV1: native AMap start rejected: real origin/destination unavailable");
                return;
            }
            commitCandidate(candidate, "native drive manager", now);
        } catch (Throwable failure) {
            XposedBridge.log("RayNeoTNV1: native AMap start decode failed " + failure.getClass().getSimpleName());
        }
    }
    private static boolean isPoi(Object value) {
        return value != null && value.getClass().getName().endsWith("POI");
    }
    private static boolean isModeToken(String value) {
        if (value == null) return false;
        String v = value.trim().toLowerCase(java.util.Locale.ROOT);
        return v.equals("drive") || v.equals("car") || v.equals("walk") || v.equals("walking")
            || v.equals("ride") || v.equals("riding") || v.equals("bike") || v.equals("bicycle")
            || v.equals("cycling") || v.equals("motorbike");
    }
    private static String detectMode(Object[] args) {
        if (args != null) for (Object arg : args) {
            if (arg == null) continue;
            String name = arg.getClass().getName().toLowerCase(java.util.Locale.ROOT);
            if (name.contains("walk") || name.contains("foot")) return "walk";
            if (name.contains("ride") || name.contains("bike")) return "ride";
            if (arg instanceof String && isModeToken((String)arg)) return (String)arg;
        }
        return "drive";
    }
    private static NavigationStartContract.RoutePolicy parseRoutePolicy(String raw) {
        int index = 0;
        String strategy = "selected";
        if (raw != null && !raw.isEmpty()) try {
            JSONObject j = new JSONObject(raw);
            index = j.optInt("routeIndex", j.optInt("pathIndex", j.optInt("selectedRoute", 0)));
            strategy = j.optString("strategy", j.optString("policy", "selected"));
        } catch (Throwable ignored) { }
        return new NavigationStartContract.RoutePolicy(index, strategy, raw);
    }
    private static Object firstPoi(Object[] args) {
        if (args == null) return null;
        for (Object arg : args) if (isPoi(arg)) return arg;
        return null;
    }
    private static void nativeStop(String reason) {
        synchronized (AmapHook.class) {
            boolean wasRunning = active || routeActive || walkingActive;
            startLifecycle.clear();
            pendingWalk = null;
            pendingWalkAt = 0;
            if (!wasRunning) return;
            String session = startContract == null ? epoch + ":" + route : startContract.session;
            long stopSequence = ++sequence;
            try {
                // Capture the terminal identity before clearing the start contract.
                sendPolicy.enqueueStop(new JSONObject().put("op", "navigation")
                    .put("epoch", epoch).put("session", session).put("route", route)
                    .put("seq", stopSequence).put("at", SystemClock.elapsedRealtime())
                    .put("active", false).put("frameAt", 0));
            } catch (Exception error) {
                XposedBridge.log("RayNeoTNV1: navigation stop encode failed " + error);
            }
            if (navigationPolicy.isBound()
                && !navigationPolicy.stop(epoch, route, session, stopSequence)) {
                XposedBridge.log("RayNeoTNV1: native AMap stop rejected by session policy");
            }
            routeActive = false;
            walkingActive = false;
            active = false;
            navPages.clear();
            navigationPage = null;
            frame = null;
            frameAt = 0;
            queuedStart = null;
            queued = null;
            nativeSignal = null;
            pendingExternalRoute = null;
            startContract = null;
        }
        XposedBridge.log("RayNeoTNV1: native AMap stop " + reason);
        if (io != null) io.post(AmapHook::drainSend);
    }
    private static NavigationStartContract.Point point(Object poi) {
        if (poi == null) return null;
        try {
            Object raw = tryCall(poi, "getPoint", "getLatLonPoint");
            if (raw == null) raw = poi;
            Double lat = number(raw, "getLatitude", "getLat", "latitude", "lat");
            Double lon = number(raw, "getLongitude", "getLon", "longitude", "lon");
            if (lat == null || lon == null) return null;
            String name = string(poi, "getName", "getPoiName", "getTitle");
            NavigationStartContract.Point result = new NavigationStartContract.Point(lat, lon, name);
            return result.valid() ? result : null;
        } catch (Throwable ignored) { return null; }
    }
    private static NavigationStartContract.Point latestLocation() {
        try {
            Class<?> app = Class.forName("com.amap.AppInterfaces", false, loader);
            Object service = app.getMethod("getLocationService").invoke(null);
            Object location = tryCall(service, "getLatestLocation", "getLatestOriginalLocation", "getCurrentLocation");
            if (location == null) return null;
            Double lat = number(location, "getLatitude", "latitude");
            Double lon = number(location, "getLongitude", "longitude");
            if (lat == null || lon == null) return null;
            NavigationStartContract.Point result = new NavigationStartContract.Point(lat, lon, "当前位置");
            return result.valid() ? result : null;
        } catch (Throwable ignored) { return null; }
    }
    private static Object tryCall(Object target, String... methods) {
        if (target == null) return null;
        for (String method : methods) try { return XposedHelpers.callMethod(target, method); } catch (Throwable ignored) { }
        return null;
    }
    private static String string(Object target, String... methods) {
        Object value = tryCall(target, methods);
        return value == null ? "" : String.valueOf(value);
    }
    private static Double number(Object target, String... names) {
        if (target == null) return null;
        for (String name : names) {
            try {
                Object value;
                if (name.startsWith("get")) value = XposedHelpers.callMethod(target, name);
                else value = XposedHelpers.getObjectField(target, name);
                if (value instanceof Number) return ((Number) value).doubleValue();
            } catch (Throwable ignored) { }
        }
        return null;
    }
    private static void manager(Object v) {
        boolean inState;
        try { inState = Boolean.TRUE.equals(XposedHelpers.callMethod(v,"isInNaviState")); }
        catch (Throwable ignored) { return; }
        if (!inState) {
            nativeStop("NaviStateManager.stopNavi");
            return;
        }
        commitPending("NaviStateManager.startNavi");
        synchronized (AmapHook.class) {
            if (!NavigationStartGate.canStart(startContract)) {
                XposedBridge.log("RayNeoTNV1: NaviStateManager active without real navigation start; waiting");
                return;
            }
        }
        refresh();
    }
    private static void registerPage(Object page) {
        captureAiWalkingPage(page);
        try {
            String cls=page.getClass().getName(),url=String.valueOf(XposedHelpers.callMethod(page,"getAjx3Url"));
            if(!NavPage.isGuide(cls,url))return;
            synchronized(AmapHook.class){navPages.put(page,true);}
            captureGuideInput(page);
            requestSample();
        }catch(Throwable ignored){ }
    }
    private static void guideDestroyed(Object page) {
        synchronized (AmapHook.class) {
            navPages.remove(page);
            // Destruction of the actual guide is an exit; pause/screen-off is not.
            if (page != navigationPage) return;
            nativeStop("guide page destroyed");
        }
    }
    private static void captureGuideInput(Object page) {
        synchronized (AmapHook.class) { if (active && startContract != null) return; }
        try {
            String cls = page.getClass().getName();
            if (!NavPage.isGuide(cls, "")) return;
            Object data = XposedHelpers.getObjectField(page, "d");
            if (!(data instanceof String) || ((String)data).length() > 262144) return;
            String raw = (String)data;
            JSONObject input = new JSONObject(raw);
            if (context != null) try (java.io.FileOutputStream out = context.openFileOutput(
                "rayneo-navigation-page.json", android.content.Context.MODE_PRIVATE)) {
                out.write(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            String mode = cls.contains("Ride") ? "ride" : cls.contains("Foot") ? "walk" : "drive";
            NavigationStartContract.Point from = guidePoint(input, "startPoi", "origin", "start", "from");
            NavigationStartContract.Point to = guidePoint(input, "endPoi", "destination", "end", "to");
            XposedBridge.log("RayNeoTNV1: guide input mode=" + mode + " fields=" + input.names()
                + " origin=" + (from != null) + " destination=" + (to != null));
            if (from == null) from = latestLocation();
            if (to == null) return;
            JSONObject policy = input.optJSONObject("routePolicy");
            if (policy == null) policy = new JSONObject();
            policy.put("routeIndex", input.optInt("focusIndex",input.optInt("routeIndex", input.optInt("pathIndex", policy.optInt("routeIndex",0)))))
                .put("selectedDistance",input.optLong("length",0)).put("selectedSeconds",input.optLong("time",0));
            String extra = policy.toString();
            NavigationStartContract candidate = new NavigationStartContract(epoch + ":" + (route + 1),
                mode, from, to, extra, parseRoutePolicy(extra));
            if (commitCandidate(candidate, "guide page input", SystemClock.elapsedRealtime())) {
                synchronized (AmapHook.class) { navigationPage = page; }
            }
        } catch (Throwable failure) {
            XposedBridge.log("RayNeoTNV1: guide input failed " + failure.getClass().getSimpleName());
        }
    }
    private static NavigationStartContract.Point guidePoint(JSONObject input, String... keys) {
        for (String key : keys) try {
            Object raw = input.opt(key);
            JSONObject p = raw instanceof JSONObject ? (JSONObject)raw :
                raw instanceof String ? new JSONObject((String)raw) : null;
            if (p == null) continue;
            JSONObject point = p.optJSONObject("location");
            if (point == null) point = p;
            double lat = point.optDouble("latitude", point.optDouble("lat",Double.NaN));
            double lon = point.optDouble("longitude", point.optDouble("lon",point.optDouble("lng",Double.NaN)));
            NavigationStartContract.Point value = new NavigationStartContract.Point(lat,lon,p.optString("name",""));
            if (value.valid()) return value;
        } catch (Throwable ignored) { }
        return null;
    }
    private static synchronized void requestSample() {
        if(!active || samplePending)return;
        samplePending=true;main.postDelayed(()->{
            Object[] pages;boolean walk;
            synchronized(AmapHook.class){samplePending=false;if(!active)return;walk=walkingActive;pages=navPages.keySet().toArray();}
            if(walk){
                Activity current=activity.get();
                if(current!=null && !current.isDestroyed() && current.getWindow()!=null
                    && sampleRoot(current.getWindow().getDecorView()))return;
                try{
                    Object page=XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                        "com.autonavi.map.fragmentcontainer.page.utils.AMapPageUtil",loader),"getVisibleTopPage");
                    if(page!=null)sampleRoot(XposedHelpers.callMethod(page,"getContentView"));
                }catch(Throwable ignored){ }
                return;
            }
            for(Object page:pages)try {
                if(sampleRoot(XposedHelpers.callMethod(page,"getContentView")))return;
            }catch(Throwable ignored){ }
        },16);
    }
    private static boolean sampleRoot(Object root) {
        if(!(root instanceof View))return false;
        NavInstruction next=AjxNavCard.read((View)root);
        if(next==null)return false;
        accept(next);return true;
    }
    private static void refresh() {
        boolean wasActive = active;
        boolean next=walkingActive || routeActive;
        if (next==active) return;
        if (next) {
            synchronized (AmapHook.class) {
                if (!NavigationStartGate.canStart(startContract)) {
                    if (!active) XposedBridge.log("RayNeoTNV1: navigation active signal waiting for real start");
                    return;
                }
            }
        }
        active=next; frame=null; frameAt=0; sequence++;
        XposedBridge.log("RayNeoTNV1: navigation " + (active ? "start" : "stop"));
        if (NavigationSnapshotPolicy.shouldSendStart(wasActive, active)) requestStartSend();
        requestSend();
    }
    private static synchronized void text(String text) {
        if (!active) return;
        // Walking's AI/chat page has unrelated labels: read its visible card instead.
        if(walkingActive){requestSample();return;}
        NavInstruction next=NavInstruction.parse(text);if (next==null) return;
        accept(next);
    }
    private static synchronized void accept(NavInstruction next) {
        if(!active)return;
        if (!NavigationStartGate.canUpdate(active, startContract)) {
            XposedBridge.log("RayNeoTNV1: drop AMap frame before real navigation start");
            return;
        }
        frameAt=SystemClock.elapsedRealtime();
        if (frame!=null && frame.same(next)) return;
        String session = startContract == null ? epoch + ":" + route : startContract.session;
        long nextSequence = sequence + 1;
        if (!navigationPolicy.isBound() || !navigationPolicy.acceptFrame(epoch, route, session, true, nextSequence)) {
            XposedBridge.log("RayNeoTNV1: drop AMap frame outside active session");
            return;
        }
        frame=next; sequence++; requestSend();
        XposedBridge.log("RayNeoTNV1: maneuver distance="+next.distance+" icon="+next.icon);
    }
    private static void requestSend() {
        if(io!=null)io.post(AmapHook::queueSnapshot);
    }
    private static void requestStartSend() {
        if(io!=null)io.post(AmapHook::queueStart);
    }
    private static void queueStart() {
        synchronized (AmapHook.class) {
            NavigationStartContract s = startContract;
            if (!NavigationStartGate.canStart(s)) {
                XposedBridge.log("RayNeoTNV1: suppress navigation_start without real origin/destination");
                AmapProbe.note("suppress start: contract missing origin/destination mode="
                    + (startContract == null ? "null" : startContract.mode));
                return;
            }
            try {
                queuedStart = new JSONObject().put("op", "navigation_start")
                    .put("epoch", epoch).put("session", s.session)
                    // `route` is already the numeric route sequence used by the session.
                    .put("route", route)
                    .put("seq", sequence).put("at", SystemClock.elapsedRealtime())
                    .put("mode", s.mode)
                    .put("source", "amap_foreground_hook")
                    .put("planner", s.planner)
                    .put("routePolicy", new JSONObject()
                        .put("routeIndex", s.routePolicy.routeIndex)
                        .put("strategy", s.routePolicy.strategy)
                        .put("selectedDistance", routeMetric(s,"selectedDistance"))
                        .put("selectedSeconds", routeMetric(s,"selectedSeconds")))
                    .put("extra", s.extra.length() > 1800 ? s.extra.substring(0, 1800) : s.extra);
                if (s.origin != null && s.origin.valid()) queuedStart.put("origin", jsonPoint(s.origin));
                else queuedStart.put("origin", JSONObject.NULL);
                if (s.destination != null && s.destination.valid()) queuedStart.put("destination", jsonPoint(s.destination));
                else queuedStart.put("destination", JSONObject.NULL);
            } catch (Exception ignored) { return; }
            sendPolicy.enqueueStart(queuedStart);
        }
        drainSend();
    }
    private static JSONObject jsonPoint(NavigationStartContract.Point p) throws Exception {
        return new JSONObject().put("lat", p.lat).put("lon", p.lon).put("name", p.name);
    }
    private static long routeMetric(NavigationStartContract start,String field) {
        try{return new JSONObject(start.extra).optLong(field,0);}catch(Exception ignored){return 0;}
    }
    private static void queueSnapshot() {
        synchronized(AmapHook.class){
            if (!NavigationSnapshotPolicy.shouldSend(active, route)
                || !NavigationStartGate.canStart(startContract)) return;
            try {
                String session = startContract == null ? epoch + ":" + route : startContract.session;
            queued=new JSONObject().put("op","navigation").put("epoch",epoch).put("session",session).put("seq",sequence)
                    .put("at",SystemClock.elapsedRealtime()).put("active",active).put("frameAt",frameAt).put("route",route);
                if(frame!=null)queued.put("icon",frame.icon).put("distance",frame.distance).put("turn",frame.turn);
                if (nativeSignal != null) {
                    queued.put("nativeStatus", nativeSignal.status)
                        .put("nativeRemainDistance", nativeSignal.remainDistance)
                        .put("nativeTravelDistance", nativeSignal.travelDistance)
                        .put("nativeTravelTime", nativeSignal.travelTime)
                        .put("nativeMode", nativeSignal.mode);
                    if (nativeSignal.hasPoint()) {
                        queued.put("nativeLat", nativeSignal.latitude)
                            .put("nativeLon", nativeSignal.longitude);
                    }
                    if (!nativeSignal.navId.isEmpty()) queued.put("nativeNavId", nativeSignal.navId);
                }
            } catch(Exception ignored){return;}
            sendPolicy.enqueueFrame(queued);
        }
        drainSend();
    }
    private static void drainSend() {
        final JSONObject payload;
        synchronized(AmapHook.class){
            if(sendInFlight||io==null)return;
            long now=SystemClock.elapsedRealtime();
            payload = sendPolicy.begin(now);
            if (payload == null) {
                if (!sendTimer && sendPolicy.hasPending()) {
                    sendTimer=true;
                    io.postDelayed(()->{synchronized(AmapHook.class){sendTimer=false;}drainSend();},NavigationSendPolicy.SEND_INTERVAL_MS);
                }
                return;
            }
            // The receiver rejects future stamps and needs a fresh delivery
            // time for anything that waited in the retry queue.
            String op = payload.optString("op");
            if ("navigation_start".equals(op) || ("navigation".equals(op) && !payload.optBoolean("active", true))) {
                try { payload.put("at", now); } catch (Exception ignored) { }
            }
            if (payload == queuedStart) queuedStart = null;
            else if (payload == queued) queued = null;
            sendInFlight=true;
        }
        try {
            PhoneChannel.requestAsync(context,payload,(response,error)->io.post(()->{
                synchronized(AmapHook.class){
                    sendInFlight=false;
                    boolean success=error==null && response!=null && response.optBoolean("ok",true);
                    sendPolicy.complete(payload,success);
                    if ("navigation".equals(payload.optString("op")) && !payload.optBoolean("active",true))
                        XposedBridge.log("RayNeoTNV1: navigation STOP delivered="+success+" route="+payload.optLong("route")+" seq="+payload.optLong("seq"));
                    if(error!=null)XposedBridge.log("RayNeoTNV1: phone navigation send failed; retained for retry:\n"+PhoneChannel.describe(error));
                    AmapProbe.note("send op=" + payload.optString("op") + " active=" + payload.optBoolean("active",true)
                        + " route=" + payload.optLong("route") + " ok=" + success
                        + (error == null ? "" : " error=" + PhoneChannel.errorMessage(error)));
                }
                drainSend();
            }));
        } catch (Throwable error) {
            synchronized(AmapHook.class){sendInFlight=false;sendPolicy.complete(payload,false);}
            XposedBridge.log("RayNeoTNV1: phone navigation sender failed:\n"+PhoneChannel.describe(error));
            io.postDelayed(AmapHook::drainSend,NavigationSendPolicy.SEND_INTERVAL_MS);
        }
    }
}
