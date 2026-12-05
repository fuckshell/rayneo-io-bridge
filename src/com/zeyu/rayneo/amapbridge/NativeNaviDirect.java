package com.zeyu.rayneo.amapbridge;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * Sends a destination through the vendor route pipeline.
 *
 * The app talks to MethodChannel "rayneo_native_map_plugin"; its handler
 * calculates the route with the AMap SDK, encodes the glasses payload and
 * pushes it over EventChannel. We replay those same calls inside the process,
 * so the geometry is whatever the official code produced and nothing synthetic
 * has to survive the firmware geometry check.
 */
final class NativeNaviDirect {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicInteger generation = new AtomicInteger();
    private static final String HOST = "com.rayneo.rayneo_native_map_plugin.";
    private static final String CHANNEL = "rayneo_native_map_plugin";

    private static ClassLoader loader;
    private static Context context;
    private static Object activity;

    private static volatile Object handler;
    private static volatile Class<?> callClass;
    private static volatile Class<?> resultClass;
    private static volatile Constructor<?> callCtor;

    private static volatile Constructor<?> replyCtor;
    private static volatile Object replySource;
    private static volatile Object replySink;

    private static volatile String phase = "idle";
    private static volatile String outcome = "";
    private static volatile String token = "";
    private static volatile long lastRouteAt;
    private static volatile Map<String, Object> lastRoute;
    private static volatile Object expected;
    private static volatile String expectedLabel = "";
    private static volatile int expectedGen = -1;
    private static volatile boolean relay;
    private static volatile Object relayListener;
    private static volatile String owner = "";
    private static volatile String displaySid = "";
    private static boolean sdkStarted;
    private static int retries;
    private static volatile long relayedAt;
    private static final AtomicInteger paced = new AtomicInteger();
    private static Handler sender;
    private static volatile Class<?> listenerClass;

    private NativeNaviDirect() { }

    static void install(ClassLoader cl, Context appContext, Object host) {
        loader = cl;
        context = appContext;
        activity = host;
        try {
            Class<?> plugin = Class.forName(HOST + "j6", false, cl);
            callClass = Class.forName("pp0.t", false, cl);
            resultClass = Class.forName("pp0.x", false, cl);
            callCtor = callClass.getConstructor(String.class, Object.class);
            callCtor.setAccessible(true);
            XposedBridge.hookAllConstructors(plugin, new XC_MethodHook() {
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.thisObject != null) handler = param.thisObject;
                }
            });
            XposedBridge.hookAllMethods(plugin, "onMethodCall", new XC_MethodHook() {
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.thisObject != null) handler = param.thisObject;
                }
            });
            probeDelivery();
            watchReplies(Class.forName("pp0.u", false, cl));
            phase = "armed";
            BridgeDiagnostics.record("native_navi=armed");
        } catch (Throwable error) {
            phase = "unavailable";
            outcome = error.getClass().getSimpleName();
            BridgeDiagnostics.record("native_navi_install_failed type=" + error.getClass().getSimpleName()
                + " reason=" + PhoneError(error));
            XposedBridge.log("RayNeoTNV1: native nav unavailable\n" + PhoneChannel.describe(error));
        }
    }

    /** The handler casts every reply to pp0.u, so replies must be real ones. */
    private static void watchReplies(Class<?> replyClass) {
        XposedBridge.hookAllMethods(replyClass, "b", new XC_MethodHook() {
            protected void beforeHookedMethod(MethodHookParam param) {
                if (param.thisObject != expected) return;
                settle(expectedGen, expectedLabel, true, "", "");
            }
        });
        XposedBridge.hookAllMethods(replyClass, "a", new XC_MethodHook() {
            protected void beforeHookedMethod(MethodHookParam param) {
                if (param.thisObject != expected) return;
                String code = param.args.length > 0 && param.args[0] != null ? String.valueOf(param.args[0]) : "error";
                String message = param.args.length > 2 && param.args[2] != null ? String.valueOf(param.args[2]) : "";
                settle(expectedGen, expectedLabel, false, code, message);
            }
        });
    }

    /** Registers the vendor PB listener so the SDK stops dropping every frame. */
    private static void register() {
        Object target = handler;
        if (target == null) { BridgeDiagnostics.record("native_navi register=no_handler"); return; }
        Object controller = controller();
        if (controller == null) { BridgeDiagnostics.record("native_navi register=no_controller"); return; }
        try {
            if (listenerClass == null) listenerClass = Class.forName(HOST + "e6", false, loader);
            Object wired = null;
            for (Constructor<?> candidate : listenerClass.getDeclaredConstructors()) {
                if (candidate.getParameterTypes().length != 1) continue;
                candidate.setAccessible(true);
                wired = candidate.newInstance(target);
                break;
            }
            if (wired == null) { BridgeDiagnostics.record("native_navi register=no_ctor"); return; }
            Method set = null;
            Class<?> cursor = controller.getClass();
            while (cursor != null && set == null) {
                try { set = cursor.getDeclaredMethod("x0", listenerClass); }
                catch (Throwable ignored) { cursor = cursor.getSuperclass(); }
            }
            if (set == null) { BridgeDiagnostics.record("native_navi register=no_setter"); return; }
            set.setAccessible(true);
            set.invoke(controller, wired);
            relayListener = wired;
            relay = true;
            BridgeDiagnostics.record("native_navi listener=registered relay=1");
        } catch (Throwable error) {
            BridgeDiagnostics.record("native_navi register_failed type=" + error.getClass().getSimpleName()
                + " reason=" + PhoneError(error));
        }
    }

    /** Holds the first frames back until the glasses finished the handshake. */
    private static long pace() {
        long wait = 700 - (SystemClock.elapsedRealtime() - relayedAt);
        if (wait > 0) return wait;
        return Math.min(400, paced.incrementAndGet() * 45L);
    }

    /** One relayed frame waiting for its turn on the wire. */
    private static final class Relay {
        final int type;
        final byte[] payload;
        Relay(int type, byte[] payload) { this.type = type; this.payload = payload; }
    }

    private static final java.util.ArrayDeque<Relay> QUEUE =
        new java.util.ArrayDeque<Relay>();
    private static volatile int inflightSeq;
    private static volatile long inflightAt;
    private static volatile boolean draining;

    /**
     * The glasses allow a single frame in flight: every frame is held until
     * its own acknowledgement arrives, then the next one goes out.
     */
    private static void enqueue(int type, byte[] payload) {
        synchronized (QUEUE) {
            if (!relay || !NavWake.owns(displaySid)) return;
            if (QUEUE.size() >= 96) QUEUE.pollFirst();
            QUEUE.addLast(new Relay(type, payload));
            if (!draining) {
                draining = true;
                sender().postDelayed(DRAIN, pace());
            }
        }

    }

    private static volatile long proxyQuietUntil;

    /** Keeps the SDK stream off the wire while a proxy answer is being pushed. */
    static void proxyWindow(long millis) {
        proxyQuietUntil = SystemClock.elapsedRealtime() + millis;
    }

    private static final Runnable DRAIN = new Runnable() {
        public void run() {
            synchronized (QUEUE) {
            if (!relay || !NavWake.owns(displaySid)) { draining = false; return; }
            try {
                if (SystemClock.elapsedRealtime() < proxyQuietUntil) {
                    sender().postDelayed(this, 40);
                    return;
                }
                if (inflightSeq != 0) {
                    int acked = NavFrames.acked();
                    long waited = SystemClock.elapsedRealtime() - inflightAt;
                    if (acked >= inflightSeq) {
                        BridgeDiagnostics.record("native_relay ack seq=" + inflightSeq
                            + " code=" + NavFrames.lastCode() + " dt=" + Math.round(waited));
                        inflightSeq = 0;
                    } else if (waited > 1500) {
                        BridgeDiagnostics.record("native_relay ack_timeout seq=" + inflightSeq
                            + " last=" + acked + " code=" + NavFrames.lastCode());
                        inflightSeq = 0;
                    } else {
                        sender().postDelayed(this, 40);
                        return;
                    }
                }
                Relay next;
                synchronized (QUEUE) { next = QUEUE.pollFirst(); }
                if (next == null) { draining = false; return; }
                int seq = NavFrames.sendRaw(next.type, next.payload);
                inflightSeq = seq;
                inflightAt = SystemClock.elapsedRealtime();
                if (next.type != 20 && next.type != 16) {
                    BridgeDiagnostics.record("native_relay type=" + next.type + " seq=" + seq
                        + " len=" + next.payload.length);
                }
                sender().postDelayed(this, 40);
            } catch (Throwable error) {
                inflightSeq = 0;
                BridgeDiagnostics.record("native_relay_failed type=error error="
                    + error.getClass().getSimpleName() + " " + PhoneError(error));
                sender().postDelayed(this, 150);
            }
            }
        }
    };

    /** Single worker so the SDK never blocks on the transport. */
    private static Handler sender() {
        synchronized (NativeNaviDirect.class) {
            if (sender == null) {
                HandlerThread thread = new HandlerThread("tnv1-nav-relay");
                thread.start();
                sender = new Handler(thread.getLooper());
            }
            return sender;
        }
    }

    /** Reports the vendor PB stream and forwards every frame the SDK produced. */
    private static void probeDelivery() {
        final AtomicInteger emitted = new AtomicInteger();
        final AtomicInteger failed = new AtomicInteger();
        try {
            Class<?> emitter = Class.forName(HOST + "e6", false, loader);
            listenerClass = emitter;
            XposedBridge.hookAllMethods(emitter, "a", new XC_MethodHook() {
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length < 2) return;
                    int type = param.args[0] instanceof Integer ? ((Integer) param.args[0]).intValue() : -1;
                    final byte[] payload = param.args[1] instanceof byte[] ? (byte[]) param.args[1] : null;
                    Object sink = fieldValue(fieldValue(param.thisObject, "a"), "e");
                    if (emitted.incrementAndGet() <= 40) {
                        BridgeDiagnostics.record("native_pb type=" + type + " len=" + (payload == null ? -1 : payload.length)
                            + " sink=" + (sink == null ? "missing" : "ok") + " head=" + head(payload, 16));
                    }
                    if (!relay || param.thisObject != relayListener || !NavWake.owns(displaySid) || payload == null || type < 0) return;
                    if (relayedAt == 0) relayedAt = SystemClock.elapsedRealtime();
                    enqueue(type, payload);
                }
            });
            BridgeDiagnostics.record("native_pb_probe=emit");
        } catch (Throwable error) {
            BridgeDiagnostics.record("native_pb_probe emit_failed type=" + error.getClass().getSimpleName());
        }
        try {
            Class<?> navi = Class.forName("fl0.m0", false, loader);
            XposedBridge.hookAllMethods(navi, "c", new XC_MethodHook() {
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length != 3 || !(param.args[0] instanceof String)) return;
                    String reason = String.valueOf(param.args[0]);
                    if (!"drop_no_listener".equals(reason) && !"sdk_callback".equals(reason)) return;
                    if (emitted.get() > 40 && "sdk_callback".equals(reason)) return;
                    BridgeDiagnostics.record("native_pb_route reason=" + reason
                        + " a=" + param.args[1] + " b=" + param.args[2]);
                }
            });
            BridgeDiagnostics.record("native_pb_probe=route");
        } catch (Throwable error) {
            BridgeDiagnostics.record("native_pb_probe route_failed type=" + error.getClass().getSimpleName());
        }
    }
    private static String head(byte[] data, int limit) {
        if (data == null) return "";
        StringBuilder out = new StringBuilder();
        int count = Math.min(data.length, limit);
        for (int i = 0; i < count; i++) {
            int value = data[i] & 0xff;
            if (value < 16) out.append('0');
            out.append(Integer.toHexString(value));
        }
        return out.toString();
    }

    static String status() {
        return phase + (outcome == null || outcome.isEmpty() ? "" : ":" + outcome);
    }

    private static String PhoneError(Throwable error) {
        try { return PhoneChannel.errorMessage(error); }
        catch (Throwable ignored) { return String.valueOf(error); }
    }

    /** Entry point: current position to the requested destination. */
    static void navigate(final double lat, final double lon, final String mode, final String name) {
        navigate("", lat, lon, mode, name);
    }

    static boolean owns(String session) {
        return session != null && !session.isEmpty() && session.equals(owner);
    }

    static void navigate(String session, final double lat, final double lon, final String mode, final String name) {
        if (!NavigationStartGate.supportsMode(mode)) return;
        if (!owner.isEmpty()) stopOwned(owner);
        final int gen = generation.incrementAndGet();
        owner = session;
        displaySid = "";
        sdkStarted = false;
        retries = 0;
        final String travel = NavigationStartContract.normalizeMode(mode);
        expected = null;
        outcome = "";
        MAIN.post(new Runnable() {
            public void run() {
                try {
                    begin(gen, travel, lat, lon, name);
                } catch (Throwable error) {
                    fail(gen, "start " + error.getClass().getSimpleName() + " " + PhoneError(error));
                    XposedBridge.log("RayNeoTNV1: native nav start failed\n" + PhoneChannel.describe(error));
                }
            }
        });
    }

    private static void begin(int gen, String mode, double lat, double lon, String name) {
        if (gen != generation.get()) return;
        if (NavWake.officialRecent()) { fail(gen, "official_navigation_busy"); return; }
        if (handler == null) locate();
        if (handler == null) { fail(gen, "plugin_not_constructed"); return; }
        try {
            build();
        } catch (Throwable error) {
            fail(gen, "build " + error.getClass().getSimpleName() + " " + PhoneError(error));
            return;
        }

        token = "tvb" + UUID.randomUUID().toString().replace("-", "");
        if (token.length() > 120) token = token.substring(0, 120);

        double[] origin = lastLocation();
        if (origin == null) { fail(gen, "location_unavailable"); return; }

        Map<String, Object> args = new HashMap<String, Object>();
        args.put("mode", mode);
        args.put("startLatitude", Double.valueOf(origin[0]));
        args.put("startLongitude", Double.valueOf(origin[1]));
        args.put("destinationLatitude", Double.valueOf(lat));
        args.put("destinationLongitude", Double.valueOf(lon));
        args.put("routeToken", token);
        args.put("multiple", Boolean.FALSE);
        lastRoute = args;
        lastRouteAt = SystemClock.elapsedRealtime();

        phase = "route";
        BridgeDiagnostics.record("native_navi begin mode=" + mode + " origin=" + origin[0] + "," + origin[1]
            + " dest=" + lat + "," + lon + " token=" + token + " name=" + name);

        NavFrames.delegated = true;
        relayedAt = 0;
        NavWake.awake(name);
        displaySid = NavWake.sessionId();
        MAIN.postDelayed(new Runnable() {
            public void run() {
                if (gen != generation.get() || !NavWake.owns(displaySid)) return;
                activate(gen);
                send(gen, args);
                MAIN.postDelayed(new Runnable() {
                    public void run() { poll(gen); }
                }, 400);
                MAIN.postDelayed(new Runnable() {
                    public void run() { watchdog(gen); }
                }, 45000);
            }
        }, 900);
    }

    private static void activate(int gen) {
        try {
            Class<?> gate = Class.forName(HOST + "b", false, loader);
            Field flag = gate.getDeclaredField("b");
            flag.setAccessible(true);
            if (flag.getBoolean(null)) return;
            Map<String, Object> args = new HashMap<String, Object>();
            args.put("languageTag", "zh");
            dispatch("activateAmapSdk", args, reply(gen, "activate"));
            BridgeDiagnostics.record("native_navi activate sent flagAfter=" + flag.getBoolean(null));
        } catch (Throwable error) {
            BridgeDiagnostics.record("native_navi activate_failed type=" + error.getClass().getSimpleName()
                + " reason=" + PhoneError(error));
        }
    }

    /**
     * Sends the route request. Before the AMap engine reports ready the handler
     * parks the request and returns without answering, so it is re-sent once
     * the engine is up.
     */
    private static void send(int gen, Map<String, Object> args) {
        if (gen != generation.get()) return;
        boolean ready = Boolean.TRUE.equals(naviReady());
        try {
            sdkStarted = true;
            dispatch("calculateRoute", args, reply(gen, ready ? "route" : "prime"));
            if (ready) phase = "route-sent";
            BridgeDiagnostics.record("native_navi calculate ready=" + ready);
        } catch (Throwable error) {
            fail(gen, "calculate " + error.getClass().getSimpleName() + " " + PhoneError(error));
        }
    }

    private static void poll(final int gen) {
        if (gen != generation.get()) return;
        if (!"route".equals(phase) && !"route-sent".equals(phase)) return;
        if ("route-sent".equals(phase)) return;
        if (controller() == null) {
            fail(gen, "controller_missing");
            return;
        }
        if (Boolean.TRUE.equals(naviReady())) {
            clearBusy();
            send(gen, lastRoute);
            return;
        }
        clearBusy();
        MAIN.postDelayed(new Runnable() {
            public void run() { poll(gen); }
        }, 400);
    }

    private static void watchdog(int gen) {
        if (gen != generation.get()) return;
        if ("navigating".equals(phase) || "failed".equals(phase)) return;
        fail(gen, "timeout_" + phase);
    }

    private static Object reply(int gen, String label) throws Exception {
        build();
        Object result = replyCtor.newInstance(replySource, replySink);
        expected = result;
        expectedGen = gen;
        expectedLabel = label;
        return result;
    }

    /** Builds a reply that encodes like a real one but goes nowhere. */
    private static void build() throws Exception {
        if (replyCtor != null) return;
        synchronized (NativeNaviDirect.class) {
            if (replyCtor != null) return;
            Class<?> channelClass = Class.forName("pp0.v", false, loader);
            Class<?> inboundClass = Class.forName("pp0.w", false, loader);
            Class<?> sinkClass = Class.forName("pp0.g", false, loader);
            Class<?> sourceClass = Class.forName("pp0.v$a", false, loader);
            Class<?> replyClass = Class.forName("pp0.u", false, loader);

            Object channel = fieldValue(handler, "c");
            if (channel == null) channel = fieldValue(handler, "i");
            if (channel == null) throw new IllegalStateException("vendor channel not available");

            Object noop = Proxy.newProxyInstance(loader, new Class<?>[]{inboundClass}, new InvocationHandler() {
                public Object invoke(Object proxy, Method method, Object[] args) {
                    Class<?> type = method.getReturnType();
                    if (type == boolean.class) return Boolean.FALSE;
                    if (type == int.class) return Integer.valueOf(0);
                    return null;
                }
            });
            Constructor<?> sourceCtor = sourceClass.getConstructor(channelClass, inboundClass);
            sourceCtor.setAccessible(true);
            replySource = sourceCtor.newInstance(channel, noop);
            replySink = Proxy.newProxyInstance(loader, new Class<?>[]{sinkClass}, new InvocationHandler() {
                public Object invoke(Object proxy, Method method, Object[] args) { return null; }
            });
            Constructor<?> ctor = replyClass.getConstructor(sourceClass, sinkClass);
            ctor.setAccessible(true);
            replyCtor = ctor;
            BridgeDiagnostics.record("native_navi reply=ready source=" + sourceClass.getName());
        }
    }

    private static void settle(int gen, String label, boolean ok, String code, String message) {
        if (gen != generation.get()) return;
        BridgeDiagnostics.record("native_navi reply label=" + label + " ok=" + ok
            + " code=" + code + " message=" + message);
        if (!ok) {
            if ("prime".equals(label) || "activate".equals(label)) return;
            String why = (code == null ? "" : code) + " " + (message == null ? "" : message);
            boolean stale = why.contains("ROUTE_CALCULATE_FAILED") || why.contains("NAVIGATION_START_FAILED");
            if (stale && retries < 1) {
                retries++;
                phase = "retry";
                BridgeDiagnostics.record("native_navi retry_route reason=" + why);
                MAIN.postDelayed(new Runnable() {
                    public void run() {
                        if (gen != generation.get()) return;
                        if (!NavWake.owns(displaySid)) return;
                        phase = "route";
                        try {
                            send(gen, lastRoute);
                            BridgeDiagnostics.record("native_navi retry_route sent token=" + token);
                        } catch (Throwable error) {
                            fail(gen, "retry " + error.getClass().getSimpleName() + " " + PhoneError(error));
                            return;
                        }
                        MAIN.postDelayed(new Runnable() {
                            public void run() { poll(gen); }
                        }, 400);
                        MAIN.postDelayed(new Runnable() {
                            public void run() { watchdog(gen); }
                        }, 45000);
                    }
                }, 1200);
                return;
            }
            fail(gen, code + " " + message);
            return;
        }
        if ("route".equals(label)) {
            register();
            phase = "route-ok";
            startNavigation(gen);
            return;
        }
        if ("start".equals(label)) {
            phase = "navigating";
            outcome = "";
            BridgeDiagnostics.record("native_navi start_accepted token=" + token);
        }
    }

    private static void startNavigation(int gen) {
        try {
            Map<String, Object> args = new HashMap<String, Object>();
            args.put("routeToken", token);
            dispatch("startNavigation", args, reply(gen, "start"));
            // A synchronous reply already moved phase to navigating; do not
            // walk it back, or the watchdog aborts a session that is live.
            if (!"navigating".equals(phase)) phase = "start-sent";
            BridgeDiagnostics.record("native_navi start sent token=" + token);
        } catch (Throwable error) {
            fail(gen, "start " + error.getClass().getSimpleName() + " " + PhoneError(error));
        }
    }

    private static void fail(int gen, String reason) {
        if (gen != generation.get()) return;
        if ("failed".equals(phase)) return;
        phase = "failed";
        outcome = reason;
        NavFrames.delegated = false;
        BridgeDiagnostics.record("native_navi failed reason=" + reason);
    }

    // Receiver invokes this on the main looper, which also dispatches SDK starts.
    static void stopOwned(String session) {
        if (!owns(session)) return;
        final int gen = generation.incrementAndGet();
        owner = "";
        final boolean ourDisplay = NavWake.owns(displaySid);
        displaySid = "";
        boolean stopSdk = sdkStarted && ourDisplay;
        sdkStarted = false;
        expected = null;
        clearRelay();
        phase = "stopped";
        outcome = "";
        if (ourDisplay) NavWake.end();
        // The SDK itself stops immediately; only the channel close frame is
        // late (about five seconds, built from the then-live session). That
        // frame is dropped by WireTap, so the SDK stop is safe to send here and
        // is required: without it the next calculateRoute is rejected with
        // AMAP_ROUTE_CALCULATE_FAILED and the second navigation never starts.
        final boolean requestSdk = stopSdk;
        MAIN.post(new Runnable() {
            public void run() {
                if (!requestSdk) {
                    BridgeDiagnostics.record("amap_stop sdk_requested=false wire_only=1 display_requested=" + ourDisplay);
                    return;
                }
                try {
                    build();
                    dispatch("stopNavigation", new HashMap<String, Object>(), reply(gen, "stop"));
                    BridgeDiagnostics.record("amap_stop sdk_requested=true display_requested=" + ourDisplay);
                } catch (Throwable error) {
                    BridgeDiagnostics.record("amap_stop sdk_requested=false stop_failed type="
                        + error.getClass().getSimpleName() + " reason=" + PhoneError(error));
                }
            }
        });
    }

    private static void clearRelay() {
        synchronized (QUEUE) {
            relay = false;
            relayListener = null;
            QUEUE.clear();
            if (sender != null) sender.removeCallbacks(DRAIN);
            inflightSeq = 0;
            proxyQuietUntil = 0;
            draining = false;
            paced.set(0);
            NavFrames.delegated = false;
        }
    }

    /** Clears a stale glasses session so the next start begins clean. */
    static void reset() {
        if (!owner.isEmpty()) { stopOwned(owner); return; }
        final int resetGen = generation.incrementAndGet();
        clearRelay();
        NavFrames.releaseEnd = true;
        phase = "reset";
        outcome = "";
        BridgeDiagnostics.record("native_navi reset requested");
        MAIN.post(new Runnable() {
            public void run() {
                try {
                    if (resetGen != generation.get()) return;
                    if (handler == null) locate();
                    if (handler == null) { BridgeDiagnostics.record("native_navi reset no_handler"); return; }
                    build();
                    dispatch("stopNavigation", new HashMap<String, Object>(), reply(0, "stop"));
                    BridgeDiagnostics.record("native_navi reset stop_sent");
                } catch (Throwable error) {
                    BridgeDiagnostics.record("native_navi reset_failed type="
                        + error.getClass().getSimpleName() + " reason=" + PhoneError(error));
                }
            }
        });
        MAIN.postDelayed(new Runnable() {
            public void run() { NavFrames.releaseEnd = false; }
        }, 6000);
    }

    /**
     * The vendor handler is built when Flutter registers the plugin, long
     * before this module starts, so instances cannot be captured from a
     * constructor hook. Pull it out of the engine message table instead.
     */
    private static void locate() {
        try {
            Object engine = call0(activity, "getFlutterEngine");
            if (engine == null) return;
            Object executor = call0(engine, "getDartExecutor");
            if (executor == null) return;
            Object messenger = call0(executor, "getBinaryMessenger");
            if (messenger == null) return;
            Object registered = null;
            Class<?> cursor = messenger.getClass();
            while (cursor != null && cursor != Object.class && registered == null) {
                for (Field field : cursor.getDeclaredFields()) {
                    if (!Map.class.isAssignableFrom(field.getType())) continue;
                    field.setAccessible(true);
                    Object value = field.get(messenger);
                    if (!(value instanceof Map)) continue;
                    Object candidate = ((Map<?, ?>) value).get(CHANNEL);
                    if (candidate != null) { registered = candidate; break; }
                }
                cursor = cursor.getSuperclass();
            }
            if (registered == null) {
                BridgeDiagnostics.record("native_navi_locate=no_handler");
                return;
            }
            Object target = unwrap(registered);
            if (target == null) {
                BridgeDiagnostics.record("native_navi_locate=unknown_wrapper " + registered.getClass().getName());
                return;
            }
            handler = target;
            BridgeDiagnostics.record("native_navi_locate=ok handler=" + target.getClass().getName());
        } catch (Throwable error) {
            BridgeDiagnostics.record("native_navi_locate_failed type=" + error.getClass().getSimpleName()
                + " reason=" + PhoneError(error));
        }
    }

    /** Flutter stores a message-handler wrapper that forwards to the plugin. */
    private static Object unwrap(Object registered) {
        if (hasEntry(registered.getClass())) return registered;
        try {
            Field inner = findField(registered.getClass(), "a");
            if (inner == null) return null;
            inner.setAccessible(true);
            Object candidate = inner.get(registered);
            if (candidate != null && hasEntry(candidate.getClass())) return candidate;
        } catch (Throwable ignored) { }
        return null;
    }

    private static boolean hasEntry(Class<?> type) {
        try {
            type.getMethod("onMethodCall", callClass, resultClass);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Object call0(Object target, String method) {
        if (target == null) return null;
        try {
            Method call = target.getClass().getMethod(method);
            call.setAccessible(true);
            return call.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void dispatch(String method, Map<String, Object> args, Object reply) throws Exception {
        Object target = handler;
        if (target == null) throw new IllegalStateException("vendor map plugin not constructed yet");
        Object call = callCtor.newInstance(method, args);
        Method entry = target.getClass().getMethod("onMethodCall", callClass, resultClass);
        entry.setAccessible(true);
        entry.invoke(target, call, reply);
    }

    /** True when the vendor navigation engine finished initialising. */
    private static Boolean naviReady() {
        try {
            Object controller = controller();
            if (controller == null) return Boolean.FALSE;
            Field ready = findField(controller.getClass(), "n0");
            if (ready == null) return Boolean.FALSE;
            ready.setAccessible(true);
            return Boolean.valueOf(ready.getBoolean(controller));
        } catch (Throwable ignored) {
            return Boolean.FALSE;
        }
    }

    private static Object controller() {
        try {
            Object target = handler;
            if (target == null) return null;
            Field field = findField(target.getClass(), "u");
            if (field == null) return null;
            field.setAccessible(true);
            return field.get(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** The vendor drops requests issued before the engine is ready but keeps
     *  the in-flight marker, which would poison every later request. */
    private static void clearBusy() {
        try {
            Object controller = controller();
            if (controller == null) return;
            Field busy = findField(controller.getClass(), "q0");
            if (busy == null) return;
            busy.setAccessible(true);
            busy.set(controller, null);
        } catch (Throwable ignored) { }
    }

    private static Object fieldValue(Object target, String name) {
        try {
            Field field = findField(target.getClass(), name);
            if (field == null) return null;
            field.setAccessible(true);
            return field.get(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field findField(Class<?> type, String name) {
        Class<?> cursor = type;
        while (cursor != null && cursor != Object.class) {
            try { return cursor.getDeclaredField(name); }
            catch (Throwable ignored) { cursor = cursor.getSuperclass(); }
        }
        return null;
    }

    private static double[] lastLocation() {
        try {
            android.location.LocationManager manager = (android.location.LocationManager)
                context.getSystemService(Context.LOCATION_SERVICE);
            if (manager == null) return null;
            android.location.Location best = null;
            for (String provider : manager.getProviders(true)) {
                android.location.Location candidate = manager.getLastKnownLocation(provider);
                if (candidate == null) continue;
                if (best == null || candidate.getTime() > best.getTime()) best = candidate;
            }
            if (best == null) return null;
            return new double[]{best.getLatitude(), best.getLongitude()};
        } catch (Throwable ignored) {
            return null;
        }
    }

    static long lastRouteAt() { return lastRouteAt; }

    static Map<String, Object> lastRoute() { return lastRoute; }
}
