package com.zeyu.rayneo.amapbridge;

import android.content.Context;
import android.content.SharedPreferences;
import android.location.Address;
import android.location.Geocoder;
import android.location.Location;
import android.location.LocationManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.io.File;
import java.io.FileInputStream;
import java.lang.reflect.Field;
import java.nio.charset.Charset;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * The official app asks the RayNeo cloud with the phone's coordinates, so the
 * data it gets back is already district level, but it labels the card with the
 * city ("市级名称"). Rewriting only the label on the outgoing frame turns the
 * card into "区级名称" while the numbers stay the ones the cloud returned.
 */
final class WeatherFrame {
    private static final int TYPE_WEATHER = 18;
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final long CACHE_MS = 600000L;
    private static final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "rayneo-weather-district");
        t.setDaemon(true);
        return t;
    });
    private static volatile Context context;
    private static volatile Handler main;
    private static volatile SharedPreferences prefs;
    private static volatile String district = "";
    private static volatile long resolvedAt;
    private static volatile boolean resolving;
    private static volatile long rewrites, seen;

    private WeatherFrame() { }

    static void install(final ClassLoader loader) {
        try {
            Class<?> bridge = Class.forName("com.ffalconxr.mercury.coreconnect.y", false, loader);
            XC_MethodHook hook = new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        rewrite(p);
                    } catch (Throwable error) {
                        BridgeDiagnostics.record("weather_out_failed type=" + error.getClass().getSimpleName()
                            + " msg=" + error.getMessage());
                    }
                }
            };
            XposedBridge.hookAllMethods(bridge, "v", hook);
            XposedBridge.hookAllMethods(bridge, "u", hook);
            BridgeDiagnostics.record("weather_frame=installed");
        } catch (Throwable error) {
            BridgeDiagnostics.record("weather_frame_unavailable type=" + error.getClass().getSimpleName());
        }
    }

    static void init(Context c) {
        context = c.getApplicationContext();
        main = new Handler(Looper.getMainLooper());
        prefs = context.getSharedPreferences("amap_tnv1_bridge", 0);
    }

    private static void rewrite(XC_MethodHook.MethodHookParam p) throws Exception {
        if (p.args == null || p.args.length < 1) return;
        Object message = p.args[0];
        if (message == null) return;
        Object channel = field(message, "c");
        if (channel == null || !"LAUNCHER".equals(String.valueOf(channel))) return;
        byte[] data = (byte[]) field(message, "e");
        if (data == null || data.length < 6) return;
        if (field2(data) != TYPE_WEATHER) return;
        byte[] raw = fieldBytes(data, 3);
        if (raw == null) return;
        JSONObject root = new JSONObject(new String(raw, UTF8));
        String cmd = root.optString("cmd");
        if (!"weather_update".equals(cmd) && !"current_weather_update".equals(cmd)) return;
        seen++;
        JSONObject body = root.optJSONObject("payload");
        if (body == null) return;
        String label = ensureDistrict();
        if (label.isEmpty()) return;
        boolean changed = false;
        if ("weather_update".equals(cmd)) {
            String text = body.optString("data", "");
            if (text.isEmpty()) return;
            JSONArray entries = new JSONArray(text);
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.optJSONObject(i);
                if (entry == null) continue;
                if (!label.equals(entry.optString("location", ""))) {
                    entry.put("location", label);
                    changed = true;
                }
            }
            if (!changed) return;
            body.put("data", entries.toString());
        } else {
            if (label.equals(body.optString("location", ""))) return;
            body.put("location", label);
            changed = true;
        }
        if (!changed) return;
        setPayload(message, reframe(data, root.toString()));
        rewrites++;
        if (rewrites <= 3 || rewrites % 20 == 0) {
            BridgeDiagnostics.record("weather_out_rewrite n=" + rewrites + " seen=" + seen
                + " cmd=" + cmd + " label=" + label);
        }
    }

    /** 08 01 | 10 12 | 1a <len> <json> | <original tail>. */
    private static byte[] reframe(byte[] source, String json) {
        int[] pos = {0};
        readVarint(source, pos);
        if (pos[0] >= source.length) return null;
        readVarint(source, pos);
        if (pos[0] >= source.length) return null;
        long key = readVarint(source, pos);
        if ((int) (key & 7) != 2 || (int) (key >>> 3) != 3) return null;
        long size = readVarint(source, pos);
        int end = pos[0] + (int) size;
        if (size < 0 || end > source.length) return null;
        byte[] text = json.getBytes(UTF8);
        byte[] length = varint(text.length);
        int tail = source.length - end;
        byte[] out = new byte[5 + length.length + text.length + tail];
        out[0] = 0x08; out[1] = 0x01; out[2] = 0x10; out[3] = (byte) TYPE_WEATHER; out[4] = 0x1a;
        System.arraycopy(length, 0, out, 5, length.length);
        System.arraycopy(text, 0, out, 5 + length.length, text.length);
        System.arraycopy(source, end, out, 5 + length.length + text.length, tail);
        return out;
    }

    private static void setPayload(Object message, byte[] data) throws Exception {
        if (data == null) return;
        Field payload = message.getClass().getDeclaredField("e");
        payload.setAccessible(true);
        payload.set(message, data);
    }

    /** A file in the app's own directory wins, so the district can be pinned. */
    private static String override() {
        Context c = context;
        if (c != null) {
            File file = new File(c.getFilesDir(), "weather-district.txt");
            if (file.isFile() && file.length() > 0 && file.length() < 128) {
                try (FileInputStream in = new FileInputStream(file)) {
                    byte[] buf = new byte[(int) file.length()];
                    int got = in.read(buf);
                    if (got > 0) {
                        String text = new String(buf, 0, got, UTF8).trim();
                        if (!text.isEmpty()) return text;
                    }
                } catch (Throwable ignored) { }
            }
        }
        SharedPreferences store = prefs;
        if (store != null) {
            String value = store.getString("weather_district", "");
            if (value != null && !value.trim().isEmpty()) return value.trim();
        }
        return "";
    }

    private static String ensureDistrict() {
        String pinned = override();
        if (!pinned.isEmpty()) return pinned;
        long now = SystemClock.elapsedRealtime();
        if (!district.isEmpty() && now - resolvedAt < CACHE_MS) return district;
        if (!resolving) {
            resolving = true;
            Runnable run = WeatherFrame::resolve;
            Handler handler = main;
            if (handler != null) handler.post(run);
            else io.execute(run);
        }
        return district;
    }

    private static void resolve() {
        Context c = context;
        if (c == null) {
            resolving = false;
            return;
        }
        Location best = null;
        try {
            LocationManager manager = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
            if (manager != null) {
                for (String provider : new String[]{LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER}) {
                    try {
                        if (!manager.isProviderEnabled(provider)) continue;
                        Location candidate = manager.getLastKnownLocation(provider);
                        if (candidate == null) continue;
                        if (best == null || candidate.getTime() > best.getTime()) best = candidate;
                    } catch (Throwable ignored) { }
                }
            }
        } catch (Throwable ignored) { }
        final Location known = best;
        io.execute(() -> {
            String label = "";
            try {
                if (known != null) label = lookup(c, known);
            } catch (Throwable error) {
                BridgeDiagnostics.record("weather_geocode_failed type=" + error.getClass().getSimpleName());
            }
            if (!label.isEmpty()) {
                district = label;
                resolvedAt = SystemClock.elapsedRealtime();
                BridgeDiagnostics.record("weather_district_resolved label=" + label);
            }
            resolving = false;
        });
    }

    private static String lookup(Context c, Location location) throws Exception {
        Geocoder geocoder = new Geocoder(c, Locale.CHINA);
        java.util.List<Address> addresses =
            geocoder.getFromLocation(location.getLatitude(), location.getLongitude(), 1);
        if (addresses == null || addresses.isEmpty()) return "";
        Address address = addresses.get(0);
        String value = address.getSubLocality();
        if (value == null || value.isEmpty()) value = address.getSubAdminArea();
        if (value == null || value.isEmpty()) value = address.getLocality();
        if (value == null || value.isEmpty()) return "";
        String city = address.getLocality();
        if (city != null && !city.isEmpty() && value.startsWith(city) && value.length() > city.length())
            value = value.substring(city.length());
        if (city != null && city.equals(value)) return "";
        return value;
    }

    private static byte[] varint(int value) {
        byte[] buffer = new byte[5];
        int at = 0;
        int rest = value;
        while (rest > 0x7f) {
            buffer[at++] = (byte) ((rest & 0x7f) | 0x80);
            rest >>>= 7;
        }
        buffer[at++] = (byte) rest;
        byte[] out = new byte[at];
        System.arraycopy(buffer, 0, out, 0, at);
        return out;
    }

    private static long readVarint(byte[] bytes, int[] pos) {
        long value = 0;
        int shift = 0;
        while (pos[0] < bytes.length && shift < 64) {
            int b = bytes[pos[0]++] & 0xff;
            value |= (long) (b & 0x7f) << shift;
            if ((b & 0x80) == 0) return value;
            shift += 7;
        }
        return -1;
    }

    static int field2(byte[] bytes) {
        if (bytes == null) return -1;
        int[] pos = {0};
        while (pos[0] < bytes.length) {
            long key = readVarint(bytes, pos);
            if (key < 0) return -1;
            int wire = (int) (key & 7);
            int tag = (int) (key >>> 3);
            if (wire == 0) {
                long value = readVarint(bytes, pos);
                if (value < 0) return -1;
                if (tag == 2) return (int) value;
            } else if (wire == 2) {
                long size = readVarint(bytes, pos);
                if (size < 0 || size > bytes.length - pos[0]) return -1;
                if (tag == 2) return -1;
                pos[0] += (int) size;
            } else return -1;
        }
        return -1;
    }

    static byte[] fieldBytes(byte[] bytes, int want) {
        if (bytes == null) return null;
        int[] pos = {0};
        while (pos[0] < bytes.length) {
            long key = readVarint(bytes, pos);
            if (key < 0) return null;
            int wire = (int) (key & 7);
            int tag = (int) (key >>> 3);
            if (wire == 0) {
                if (readVarint(bytes, pos) < 0) return null;
            } else if (wire == 2) {
                long size = readVarint(bytes, pos);
                if (size < 0 || size > bytes.length - pos[0]) return null;
                if (tag == want) {
                    byte[] out = new byte[(int) size];
                    System.arraycopy(bytes, pos[0], out, 0, (int) size);
                    return out;
                }
                pos[0] += (int) size;
            } else return null;
        }
        return null;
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