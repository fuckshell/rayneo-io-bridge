package com.zeyu.rayneo.amapbridge;

import android.os.Handler;
import android.os.Looper;
import org.json.JSONObject;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.Charset;
import java.util.UUID;

/**
 * Wakes the glasses navigation module the way the official app does.
 *
 * The official capture shows the glasses ignore every channel-32 data frame
 * until two things happen: the phone asks for capabilities (field 2 = 48) and
 * then opens a session (field 2 = 1). Only after "ui launch accepted" does the
 * glasses acknowledgement (field 2 = 33) start arriving. Without that preamble
 * the navigation frames are dropped silently, which is exactly what the old
 * Turbo-derived injection did.
 */
final class NavWake {
    static final int FIELD_CAPABILITY = 48;
    static final int FIELD_SESSION = 1;
    static final int FIELD_ACK = 33;
    static final int FIELD_LAUNCHED = 2;

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static ClassLoader loader;
    private static volatile String deviceId = "";
    private static volatile String sid = "";

    private NavWake() { }

    static void install(ClassLoader cl) {
        loader = cl;
        BridgeDiagnostics.record("nav_wake=installed");
    }

    static void device(String value) {
        if (value == null || value.isEmpty() || value.equals(deviceId)) return;
        deviceId = value;
        BridgeDiagnostics.record("nav_device=" + (value.length() > 12 ? value.substring(0, 12) : value));
    }

    /** Our own session, or the official one we adopted, whichever is live. */
    static String sessionId() {
        String official = officialSid;
        if (official != null && !official.isEmpty()) return official;
        return sid;
    }

    /** Sends the capability query and then the session start the glasses waits for. */
    private static volatile long officialAt;
    private static volatile String officialSid = "";

    /**
     * The official app opened its own channel-32 session. The glasses serve one
     * session and bind the sid it accepts first, so a second session under a
     * different sid leaves every frame of ours ack-less. Keep the official sid
     * and send on it instead of opening a competing one.
     */
    static boolean owns(String session) {
        return session != null && !session.isEmpty() && session.equals(sid) && session.equals(sessionId());
    }

    static void officialSession(String sessionId) {
        if (owns(sessionId)) return;
        officialAt = android.os.SystemClock.elapsedRealtime();
        if (sessionId != null && sessionId.length() >= 8) {
            if (!sessionId.equals(officialSid)) {
                officialSid = sessionId;
                BridgeDiagnostics.record("nav_official sid=" + sessionId + " adopted");
            }
        } else {
            BridgeDiagnostics.record("nav_official session seen no_sid");
        }
    }

    /** True while the official session is live enough to carry our frames. */
    static boolean officialRecent() {
        return officialSid != null && !officialSid.isEmpty()
            && android.os.SystemClock.elapsedRealtime() - officialAt < 20000;
    }

    static String shortSession(String value) {
        if (value == null || value.isEmpty()) return "-";
        return value.length() > 8 ? value.substring(0, 8) : value;
    }

    static void awake(String destinationName) {
        final String name = destinationName == null || destinationName.trim().isEmpty()
            ? "高德导航" : destinationName.trim();
        final String session = UUID.randomUUID().toString();
        NavFrames.reset();
        end();
        officialSid = "";
        officialAt = 0;
        sid = session;
        try {
            send(FIELD_CAPABILITY, "{\"request_id\":\"capability-1\",\"required_protocol_version\":1}", 2, 1);
            BridgeDiagnostics.record("nav_wake capability sent");
        } catch (Throwable error) {
            BridgeDiagnostics.record("nav_wake capability failed type=" + error.getClass().getSimpleName()
                + " reason=" + PhoneChannel.errorMessage(error));
        }
        MAIN.postDelayed(() -> {
            if (!owns(session)) return;
            try {
                String json = "{\"sid\":\"" + session + "\",\"trigger\":1,\"code\":0,"
                    + "\"destination_name\":\"" + escape(name) + "\",\"area\":\"mainland\"}";
                send(FIELD_SESSION, json, 0, 0);
                BridgeDiagnostics.record("nav_wake session sent sid=" + session);
            } catch (Throwable error) {
                BridgeDiagnostics.record("nav_wake session failed type=" + error.getClass().getSimpleName()
                    + " reason=" + PhoneChannel.errorMessage(error));
            }
        }, 350);
    }

    /**
     * Closes the session (field 2 = 3, reason_code 6). The glasses serve one
     * navigation session at a time, so an abandoned session makes the user's
     * own navigation fail with a mirroring error until it is released.
     */
    static void end() {
        final String session = sid;
        if (session == null || session.isEmpty()) return;
        sid = "";
        if (!officialSid.isEmpty()) return;
        allowEndUntil = android.os.SystemClock.elapsedRealtime() + 1500;
        try {
            sendFrame(3, "{\"sid\":\"" + session + "\",\"reason_code\":6}", null, 0, 0);
            BridgeDiagnostics.record("nav_wake end sid=" + session);
        } catch (Throwable error) {
            BridgeDiagnostics.record("nav_wake end_failed type=" + error.getClass().getSimpleName()
                + " reason=" + PhoneChannel.errorMessage(error));
        }
    }
    private static volatile long allowEndUntil;

    /**
     * The vendor plugin answers its own stopNavigation several seconds after it
     * is asked, and builds the frame from whatever session is live by then, so
     * a route switch kills the session that replaced it. Only a frame this
     * class sends may close a live session; everything else is dropped.
     */
    static boolean blockEnd(String claimedSid) {
        if (android.os.SystemClock.elapsedRealtime() < allowEndUntil) return false;
        String live = sessionId();
        if (live == null || live.isEmpty()) return false;
        String claimed = claimedSid == null ? "" : claimedSid;
        return claimed.isEmpty() || claimed.equals(live) || claimed.equals(sid);
    }

    /** Envelope: 08 01 | 10 <field> | 1a <len> <json> | 22 <len> <body> | 28 <f5> | 30 <f6>. */
    static byte[] envelope(int field, byte[] json, byte[] body, int f5, int f6) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(json.length + (body == null ? 0 : body.length) + 16);
        out.write(0x08); out.write(0x01);
        out.write(0x10); writeVarint(out, field);
        out.write(0x1a); writeVarint(out, json.length);
        out.write(json, 0, json.length);
        out.write(0x22); writeVarint(out, body == null ? 0 : body.length);
        if (body != null) out.write(body, 0, body.length);
        out.write(0x28); writeVarint(out, f5);
        out.write(0x30); writeVarint(out, f6);
        return out.toByteArray();
    }

    static final Object SEND_LOCK = new Object();

    static void send(int field, String json, int f5, int f6) throws Exception {
        sendFrame(field, json, null, f5, f6);
    }

    /** One frame on the wire at a time; the module allows a single frame in flight. */
    static void sendFrame(int field, String json, byte[] body, int f5, int f6) throws Exception {
        byte[] payload = envelope(field, json.replace("\\/", "/").getBytes(UTF8), body, f5, f6);
        synchronized (SEND_LOCK) { post(payload); }
    }

    /** hands the frame to the vendor bridge exactly like the official app does. */
    static void post(byte[] payload) throws Exception {
        Object bridge = bridge();
        Class<?> frameClass = Class.forName("com.ffalconxr.mercury.coreconnect.y0", false, loader);
        Class<?> businessClass = Class.forName("wb.h", false, loader);
        Object navigation = navigation(businessClass);
        Constructor<?> constructor = frameClass.getConstructor(byte[].class, String.class,
            businessClass, String.class, String.class);
        String device = deviceId;
        Object frame = constructor.newInstance(payload, device, navigation,
            UUID.randomUUID().toString(), "");
        Class<?> callbackClass = Class.forName("kotlin.jvm.functions.Function2", false, loader);
        Object callback = Proxy.newProxyInstance(loader, new Class<?>[]{callbackClass},
            new InvocationHandler() {
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("toString".equals(method.getName())) return "nav-wake";
                    if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                    if ("equals".equals(method.getName())) return proxy == args[0];
                    return unit();
                }
            });
        Method send = bridge.getClass().getMethod("v", frameClass, callbackClass);
        send.setAccessible(true);
        send.invoke(bridge, frame, callback);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object navigation(Class<?> businessClass) {
        return Enum.valueOf((Class) businessClass, "NAVIGATION");
    }

    private static Object unit() {
        try {
            Class<?> type = Class.forName("kotlin.Unit", false, loader);
            Field field = type.getField("INSTANCE");
            return field.get(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object bridge() throws Exception {
        Class<?> bridgeClass = Class.forName("com.ffalconxr.mercury.coreconnect.y", false, loader);
        Object captured = WireTap.bridge();
        if (captured != null) return captured;
        Field instance = bridgeClass.getDeclaredField("h");
        instance.setAccessible(true);
        Object value = instance.get(null);
        if (value == null) throw new IllegalStateException("core bridge not ready");
        return value;
    }

    private static void writeVarint(java.io.ByteArrayOutputStream out, int value) {
        int remaining = value;
        while (remaining > 0x7f) {
            out.write((remaining & 0x7f) | 0x80);
            remaining >>>= 7;
        }
        out.write(remaining);
    }

    private static String escape(String value) {
        StringBuilder text = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') text.append('\\').append(c);
            else if (c >= 0x20) text.append(c);
        }
        return text.toString();
    }
}