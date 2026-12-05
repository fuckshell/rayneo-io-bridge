package com.zeyu.rayneo.amapbridge;

import java.lang.reflect.Field;
import java.nio.charset.Charset;
import de.robv.android.xposed.*;

/** Routes host navigation frames to the bridge. */
final class WireTap {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static volatile boolean installed;
    private static volatile Object bridgeInstance;
    private static volatile Object navigationTemplate;

    static Object bridge() { return bridgeInstance; }
    static Object navigationFrame() { return navigationTemplate; }

    static void install(ClassLoader loader) {
        if (installed) return;
        installed = true;
        try {
            Class<?> bridge = Class.forName("com.ffalconxr.mercury.coreconnect.y", false, loader);
            XposedBridge.hookAllMethods(bridge, "v", new XC_MethodHook() {
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args == null || p.args.length < 2) return;
                        Object message = p.args[0];
                        if (message == null) return;
                        bridgeInstance = p.thisObject;
                        Object device = read(message, "b");
                        if (device instanceof String) NavWake.device((String) device);
                        byte[] data = (byte[]) read(message, "e");
                        String channel = channelName(message, "c");
                        if ("NAVIGATION".equals(channel) && data != null && data.length > 1
                                && (data[0] & 0xff) == 0x08 && (data[1] & 0xff) == 0x01) {
                            navigationTemplate = message;
                        }
                        if (blockForeignEnd(p, channel, data)) return;
                        String stamp = (data != null && "NAVIGATION".equals(channel)) ? navField(data) : "";
                        if ("NAVIGATION".equals(channel) && data != null && field2(data) == 3) {
                            StringBuilder trace = new StringBuilder("wire_out_end");
                            StackTraceElement[] stack = new Throwable().getStackTrace();
                            for (int i = 1; i < Math.min(stack.length, 14); i++) {
                                trace.append(" <- ").append(stack[i].getClassName())
                                     .append(':').append(stack[i].getMethodName())
                                     .append(':').append(stack[i].getLineNumber());
                            }
                            BridgeDiagnostics.record(trace.toString());
                        }
                        if ("1".equals(stamp)) {
                            byte[] sessionJson = fieldBytes(data, 3);
                            String sessionSid = "";
                            if (sessionJson != null) {
                                try {
                                    sessionSid = new org.json.JSONObject(
                                        new String(sessionJson, UTF8)).optString("sid", "");
                                } catch (Throwable ignored) { }
                            }
                            NavWake.officialSession(sessionSid);
                        }
                        if ("64".equals(stamp) || "98".equals(stamp)) {
                            NavProxy.observeHostReply(fieldBytes(data, 3));
                        }
                        BridgeDiagnostics.record("wire_out ch=" + channel
                            + " len=" + (data == null ? -1 : data.length) + " head=" + hex(data, 40));
                    } catch (Throwable ignored) { }
                }
            });
            // The SDK also sends without a callback; same body, same guard.
            XposedBridge.hookAllMethods(bridge, "u", new XC_MethodHook() {
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args == null || p.args.length < 1) return;
                        Object message = p.args[0];
                        if (message == null) return;
                        blockForeignEnd(p, channelName(message, "c"), (byte[]) read(message, "e"));
                    } catch (Throwable ignored) { }
                }
            });
            BridgeDiagnostics.record("wire_out_hook=installed");
        } catch (Throwable e) {
            BridgeDiagnostics.record("wire_out_hook=unavailable type=" + e.getClass().getSimpleName());
        }
        try {
            Class<?> dispatch = Class.forName("com.ffalconxr.mercury.coreconnect.b1", false, loader);
            XposedBridge.hookAllMethods(dispatch, "l", new XC_MethodHook() {
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args == null || p.args.length < 2) return;
                        Object packet = p.args[1];
                        if (packet == null) return;
                        byte[] data = (byte[]) read(packet, "i");
                        String channel = channelName(packet, "p");
                        BridgeDiagnostics.record("wire_in ch=" + channel
                            + " len=" + (data == null ? -1 : data.length) + " head=" + hex(data, 40));
                        if ("NAVIGATION".equals(channel)) {
                            int field2 = field2(data);
                            BridgeDiagnostics.record("nav_in f2=" + field2 + " len=" + (data == null ? -1 : data.length));
                            NavProxy.onFrame(field2, NavEnvelope.number(data, 5), fieldBytes(data, 3));
                        }
                    } catch (Throwable ignored) { }
                }
            });
            BridgeDiagnostics.record("wire_in_hook=installed");
        } catch (Throwable e) {
            BridgeDiagnostics.record("wire_in_hook=unavailable type=" + e.getClass().getSimpleName());
        }
    }

    /**
     * A channel-32 close frame that this module did not send is swallowed. The
     * vendor plugin emits one from its Dart side seconds after a route switch
     * and stamps it with the new session id, which is the whole "enter and it
     * exits immediately" failure.
     */
    private static boolean blockForeignEnd(XC_MethodHook.MethodHookParam p, String channel, byte[] data) {
        if (!"NAVIGATION".equals(channel) || data == null || field2(data) != 3) return false;
        String sid = "";
        byte[] json = fieldBytes(data, 3);
        if (json != null) {
            try { sid = new org.json.JSONObject(new String(json, UTF8)).optString("sid", ""); }
            catch (Throwable ignored) { }
        }
        if (!NavWake.blockEnd(sid)) return false;
        BridgeDiagnostics.record("wire_out_end_blocked sid=" + NavWake.shortSession(sid)
            + " len=" + data.length);
        p.setResult(null);
        return true;
    }

    /** Decodes the outer envelope: varint fields, the JSON header and the inner protobuf. */
    private static String describe(byte[] data) {
        if (data == null) return "len=-1";
        StringBuilder text = new StringBuilder(data.length * 2 + 64);
        text.append("len=").append(data.length);
        int at = 0;
        while (at < data.length) {
            int tag = data[at++] & 0xff;
            int number = tag >>> 3;
            int wire = tag & 7;
            if (number == 0) break;
            if (wire == 0) {
                long value = 0;
                int shift = 0;
                while (at < data.length) {
                    int b = data[at++] & 0xff;
                    value |= ((long) (b & 0x7f)) << shift;
                    shift += 7;
                    if ((b & 0x80) == 0) break;
                }
                if (number != 1) text.append(" f").append(number).append('=').append(value);
            } else if (wire == 2) {
                int length = 0;
                int shift = 0;
                while (at < data.length) {
                    int b = data[at++] & 0xff;
                    length |= (b & 0x7f) << shift;
                    shift += 7;
                    if ((b & 0x80) == 0) break;
                }
                if (length < 0 || at + length > data.length) { text.append(" truncated"); break; }
                byte[] slice = new byte[length];
                System.arraycopy(data, at, slice, 0, length);
                at += length;
                String printable = printable(slice);
                if (printable != null) {
                    text.append(" f").append(number).append("=\"").append(printable).append('"');
                } else {
                    text.append(" f").append(number).append("(pb)=").append(hex(slice, 4000));
                }
            } else if (wire == 1) {
                at += 8;
            } else if (wire == 5) {
                at += 4;
            } else {
                break;
            }
        }
        return text.toString();
    }

    /** Returns the text when the slice is a readable JSON/UTF-8 header, else null. */
    private static String printable(byte[] slice) {
        if (slice.length == 0) return null;
        String value;
        try { value = new String(slice, UTF8); } catch (Throwable e) { return null; }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c > 0x7e) return null;
        }
        return value;
    }

    static String navField(byte[] data) { return String.valueOf(field2(data)); }

    /** Returns the raw bytes of one length-delimited field, or null. */
    static byte[] fieldBytes(byte[] data, int target) {
        if (data == null) return null;
        int at = 0;
        while (at < data.length) {
            int tag = data[at++] & 0xff;
            int number = tag >>> 3;
            int wire = tag & 7;
            if (number == 0) return null;
            if (wire == 0) {
                while (at < data.length && (data[at++] & 0x80) != 0) { }
            } else if (wire == 2) {
                int length = 0, shift = 0;
                while (at < data.length) {
                    int b = data[at++] & 0xff;
                    length |= (b & 0x7f) << shift;
                    shift += 7;
                    if ((b & 0x80) == 0) break;
                }
                if (length < 0 || at + length > data.length) return null;
                if (number == target) {
                    byte[] slice = new byte[length];
                    System.arraycopy(data, at, slice, 0, length);
                    return slice;
                }
                at += length;
            } else if (wire == 1) {
                at += 8;
            } else if (wire == 5) {
                at += 4;
            } else {
                return null;
            }
        }
        return null;
    }

    /** Reads the second varint of the envelope: 08 01 | 10 <n>. */
    static int field2(byte[] data) {
        if (data == null || data.length < 4) return -1;
        if ((data[0] & 0xff) != 0x08) return -1;
        int at = 1;
        while (at < data.length && (data[at] & 0x80) != 0) at++;
        at++;
        if (at >= data.length || (data[at] & 0xff) != 0x10) return -1;
        at++;
        int value = 0, shift = 0;
        while (at < data.length) {
            int b = data[at++] & 0xff;
            value |= (b & 0x7f) << shift;
            if ((b & 0x80) == 0) break;
            shift += 7;
        }
        return value;
    }

    private static String channelName(Object target, String field) {
        Object value = read(target, field);
        if (value == null) return "null";
        if (value instanceof Enum) return ((Enum<?>) value).name();
        return String.valueOf(value);
    }

    private static Object read(Object target, String name) {
        try {
            Field f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(target);
        } catch (Throwable e) {
            return null;
        }
    }

    private static String hex(byte[] data, int limit) {
        if (data == null) return "-";
        int count = Math.min(data.length, limit);
        StringBuilder text = new StringBuilder(count * 2);
        for (int i = 0; i < count; i++) {
            int v = data[i] & 0xff;
            if (v < 16) text.append('0');
            text.append(Integer.toHexString(v));
        }
        return text.toString();
    }
}
