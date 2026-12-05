package com.zeyu.rayneo.amapbridge;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.Charset;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;
import de.robv.android.xposed.*;

/**
 * The app only mirrors its own cloud to-dos onto the glasses, so the glasses
 * to-do page stays empty. This pushes the Feishu list as an extra type-6 frame
 * after the app's own sync, merged with the to-dos the glasses already hold, so
 * nothing the app put there is lost.
 */
final class TodoFrame {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String CHANNEL = "SCHEDULE_TODO";
    private static final String FRAME_CLASS = "com.ffalconxr.mercury.coreconnect.y0";
    private static volatile boolean installed;
    private static volatile Object template;
    private static volatile String nativeItems = "[]";
    private static volatile long pushed, sent, seen;
    private static volatile boolean pending;
    /** Every id this module ever put on the wire, so a removed row never lingers. */
    /** Set while we are the ones sending, so our own frame is not merged into itself. */
    private static final ThreadLocal<Boolean> POSTING = new ThreadLocal<Boolean>();
    private static final java.util.Set<Long> injected = java.util.Collections.synchronizedSet(new java.util.HashSet<Long>());
    private static final Object LOCK = new Object();

    private TodoFrame() {}

    static void install(ClassLoader loader) {
        if (installed) return;
        installed = true;
        try {
            Class<?> bridge = Class.forName("com.ffalconxr.mercury.coreconnect.y", false, loader);
            XC_MethodHook hook = new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try { rewrite(p); } catch (Throwable error) {
                        BridgeDiagnostics.record("todo_frame_failed type=" + error.getClass().getSimpleName()
                            + " msg=" + error.getMessage());
                    }
                }
            };
            XposedBridge.hookAllMethods(bridge, "v", hook);
            XposedBridge.hookAllMethods(bridge, "u", hook);
            BridgeDiagnostics.record("todo_frame installed");
        } catch (Throwable error) {
            BridgeDiagnostics.record("todo_frame_unavailable type=" + error.getClass().getSimpleName());
        }
        try {
            Class<?> dispatch = Class.forName("com.ffalconxr.mercury.coreconnect.b1", false, loader);
            XposedBridge.hookAllMethods(dispatch, "l", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try { capture(p.args); } catch (Throwable ignored) { }
                }
            });
        } catch (Throwable ignored) { }
    }

    /** Remembers what the glasses report, so our push never drops the app's own items. */
    private static void capture(Object[] args) {
        if (args == null || args.length < 2) return;
        Object packet = args[1];
        if (packet == null) return;
        Object channel = field(packet, "p");
        if (channel == null || !CHANNEL.equals(String.valueOf(channel))) return;
        byte[] data = (byte[]) field(packet, "i");
        if (data == null) return;
        if (WireTap.field2(data) != 16) return;
        byte[] raw = WireTap.fieldBytes(data, 3);
        if (raw == null) return;
        try {
            JSONObject body = new JSONObject(new String(raw, UTF8));
            JSONArray list = body.optJSONArray("dataList");
            if (list == null) return;
            nativeItems = list.toString();
        } catch (Throwable ignored) { }
    }

    private static void rewrite(XC_MethodHook.MethodHookParam p) throws Exception {
        if (p.args == null || p.args.length < 1) return;
        if (Boolean.TRUE.equals(POSTING.get())) return;
        Object message = p.args[0];
        if (message == null) return;
        Object channel = field(message, "c");
        if (channel == null || !CHANNEL.equals(String.valueOf(channel))) return;
        byte[] data = (byte[]) field(message, "e");
        if (data == null || data.length < 4) return;
        int type = WireTap.field2(data);
        template = message;
        seen++;
        int count = FeishuTodoFeed.count();
        if (count > 0 && type == 6) mergeInto(message, data);
        if (count > 0 && (type == 5 || type == 9)) schedulePush(false);
        if (pending) { pending = false; schedulePush(true); }
    }

    /** Appends the Feishu items to a frame the app is about to send. */
    private static void mergeInto(Object message, byte[] data) throws Exception {
        JSONArray own = new JSONArray();
        try {
            byte[] raw = WireTap.fieldBytes(data, 3);
            if (raw != null) {
                JSONArray list = new JSONObject(new String(raw, UTF8)).optJSONArray("eventList");
                if (list != null) own = list;
            }
        } catch (Throwable ignored) { }
        nativeItems = own.toString();
        String next = merged(own);
        if (next == null) return;
        setPayload(message, frame(6, next));
        pushed++;
        if (pushed <= 3 || pushed % 40 == 0) {
            BridgeDiagnostics.record("todo_frame merged pushes=" + pushed + " seen=" + seen);
        }
    }

    /** The Feishu snapshot changed; push it even if the app sends nothing. */
    static void notifyFeedChanged() {
        if (template == null) { pending = true; return; }
        schedulePush(true);
    }

    private static String merged() {
        try {
            return merged(new JSONArray(nativeItems));
        } catch (Throwable error) {
            return null;
        }
    }

    /**
     * Glasses list = the app's own rows minus anything we injected earlier,
     * plus the current Feishu rows. Dropping the stale ids is what lets a
     * to-do that disappeared from Feishu disappear from the glasses too.
     */
    private static String merged(JSONArray own) {
        try {
            JSONArray out = new JSONArray();
            for (int i = 0; i < own.length(); i++) {
                JSONObject item = own.optJSONObject(i);
                if (item != null && !isOurs(item.optLong("eventID", 0L))) out.put(item);
            }
            JSONArray mine = new JSONArray(FeishuTodoFeed.items());
            remember(mine);
            for (int i = 0; i < mine.length(); i++) {
                JSONObject item = mine.optJSONObject(i);
                if (item != null) out.put(item);
            }
            JSONObject body = new JSONObject();
            body.put("total", out.length());
            body.put("isLastBatch", true);
            body.put("eventList", out);
            return body.toString();
        } catch (Throwable error) {
            BridgeDiagnostics.record("todo_frame merge_failed type=" + error.getClass().getSimpleName());
            return null;
        }
    }

    /** True for ids this module generated, so a re-push never keeps a removed row. */
    private static boolean isOurs(long id) {
        return injected.contains(id);
    }

    /** Remembers the ids of the rows we hand over, so a later push can strip them. */
    private static void remember(JSONArray items) {
        try {
            if (injected.size() > 400) injected.clear();
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item != null) injected.add(item.optLong("eventID", 0L));
            }
        } catch (Throwable ignored) { }
    }

    /** The app only sends type 6 when its own list changes, so nudge one out. */
    private static void schedulePush(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - sent < 45000L) return;
        sent = now;
        Thread worker = new Thread(() -> {
            try {
                Thread.sleep(1500L);
                String body = merged();
                if (body == null) return;
                post(frame(6, body));
                BridgeDiagnostics.record("todo_frame pushed n=" + FeishuTodoFeed.count());
            } catch (Throwable error) {
                BridgeDiagnostics.record("todo_frame push_failed type=" + error.getClass().getSimpleName()
                    + " msg=" + error.getMessage());
            }
        }, "feishu-todo-push");
        worker.setDaemon(true);
        worker.start();
    }

    private static synchronized void post(byte[] payload) throws Exception {
        Object message = template;
        if (message == null) throw new IllegalStateException("no template");
        Class<?> frameClass = Class.forName(FRAME_CLASS, false, message.getClass().getClassLoader());
        Class<?> channelClass = message.getClass().getDeclaredField("c").getType();
        @SuppressWarnings({"unchecked", "rawtypes"})
        Object channel = Enum.valueOf((Class) channelClass, CHANNEL);
        String device = String.valueOf(field(message, "b"));
        Constructor<?> constructor = frameClass.getConstructor(byte[].class, String.class,
            channelClass, String.class, String.class);
        Object frame = constructor.newInstance(payload, device, channel, UUID.randomUUID().toString(), "");
        Object bridge = WireTap.bridge();
        if (bridge == null) throw new IllegalStateException("bridge gone");
        final ClassLoader loader = frameClass.getClassLoader();
        Class<?> callbackClass = Class.forName("kotlin.jvm.functions.Function2", false, loader);
        Object callback = Proxy.newProxyInstance(loader, new Class<?>[]{callbackClass},
            new InvocationHandler() {
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("toString".equals(method.getName())) return "feishu-todo";
                    if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                    if ("equals".equals(method.getName())) return proxy == args[0];
                    try {
                        return Class.forName("kotlin.Unit", false, loader).getField("INSTANCE").get(null);
                    } catch (Throwable ignored) { return null; }
                }
            });
        Method v = bridge.getClass().getMethod("v", frameClass, callbackClass);
        v.setAccessible(true);
        POSTING.set(Boolean.TRUE);
        try { v.invoke(bridge, frame, callback); } finally { POSTING.remove(); }
    }

    /** 08 01 | 10 <type> | 1a <len> <json> | 22 00 28 00 30 00. */
    private static byte[] frame(int type, String json) {
        byte[] text = json.getBytes(UTF8);
        int len = text.length;
        int lenBytes = len > 0x3fff ? 3 : (len > 0x7f ? 2 : 1);
        byte[] out = new byte[11 + lenBytes + len];
        out[0] = 0x08; out[1] = 0x01;
        out[2] = 0x10; out[3] = (byte) type;
        out[4] = 0x1a;
        if (lenBytes == 1) {
            out[5] = (byte) len;
        } else if (lenBytes == 2) {
            out[5] = (byte) (0x80 | (len & 0x7f));
            out[6] = (byte) (len >>> 7);
        } else {
            out[5] = (byte) (0x80 | (len & 0x7f));
            out[6] = (byte) (0x80 | ((len >>> 7) & 0x7f));
            out[7] = (byte) (len >>> 14);
        }
        System.arraycopy(text, 0, out, 5 + lenBytes, len);
        int tail = 5 + lenBytes + len;
        out[tail] = 0x22; out[tail + 1] = 0x00;
        out[tail + 2] = 0x28; out[tail + 3] = 0x00;
        out[tail + 4] = 0x30; out[tail + 5] = 0x00;
        return out;
    }

    private static void setPayload(Object message, byte[] data) throws Exception {
        Field payload = message.getClass().getDeclaredField("e");
        payload.setAccessible(true);
        payload.set(message, data);
    }

    private static Object field(Object target, String name) {
        try {
            Field f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(target);
        } catch (Throwable error) {
            return null;
        }
    }
}
