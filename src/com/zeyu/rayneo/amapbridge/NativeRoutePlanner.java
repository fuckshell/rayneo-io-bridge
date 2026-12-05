package com.zeyu.rayneo.amapbridge;

import android.content.Context;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.Semaphore;
import org.json.*;
import de.robv.android.xposed.XposedBridge;

/**
 * Re-plans the selected AMap trip inside the RayNeo host process.  This class
 * deliberately has no compile-time AMap dependency: the host owns the SDK and
 * its configured key, so the module only reflects the versioned public API.
 */
final class NativeRoutePlanner {
    interface Callback {
        void ready(Plan plan);
        void failed(Throwable error);
    }

    static final class Plan {
        final String mode;
        final int routeIndex;
        final long distance;
        final long duration;
        final List<Instruction> instructions;
        final List<Object> steps;
        final Object origin;

        Plan(String mode, int routeIndex, long distance, long duration, List<Instruction> instructions,
             List<Object> steps, Object origin) {
            this.mode = mode;
            this.routeIndex = routeIndex;
            this.distance = distance;
            this.duration = duration;
            this.instructions = Collections.unmodifiableList(new ArrayList<>(instructions));
            this.steps = Collections.unmodifiableList(new ArrayList<>(steps));
            this.origin = origin;
        }

        Instruction first() { return instructions.isEmpty() ? null : instructions.get(0); }
    }

    static final class Instruction {
        final String text;
        final int icon;
        final long distance;
        Instruction(String text, long distance) {
            this.text = text == null ? "" : text;
            this.icon = iconFor(this.text);
            this.distance = Math.max(0, distance);
        }
    }

    private final Context context;
    private final ClassLoader loader;
    private volatile boolean cancelled;
    private volatile Thread worker;
    private static final Semaphore WORKERS=new Semaphore(2);

    NativeRoutePlanner(Context context, ClassLoader loader) {
        this.context = context;
        this.loader = loader;
    }

    void cancel() { cancelled = true;Thread running=worker;if(running!=null)running.interrupt(); }

    void start(final JSONObject input, final Callback callback) {
        cancelled = false;
        worker=new Thread(() -> {
            boolean acquired=false;
            try {
                acquired=WORKERS.tryAcquire();
                if(!acquired)throw new IllegalStateException("route workers still busy; retry later");
                if(cancelled)return;
                Plan plan = calculate(input);
                if (!cancelled) callback.ready(plan);
            } catch (Throwable error) {
                if (!cancelled) callback.failed(error);
            } finally {
                if(acquired)WORKERS.release();
            }
        }, "rayneo-native-route");
        worker.start();
    }

    private Plan calculate(JSONObject input) throws Exception {
        if (context == null || input == null) throw new IllegalArgumentException("missing route input");
        initializeMap();
        JSONObject from = input.optJSONObject("origin"), to = input.optJSONObject("destination");
        if (!validPoint(from) || !validPoint(to)) throw new IllegalArgumentException("invalid route points");
        String mode = NavigationStartContract.normalizeMode(input.optString("mode", "drive"));
        JSONObject policy = input.optJSONObject("routePolicy");
        int routeIndex = policy == null ? 0 : Math.max(0, policy.optInt("routeIndex", 0));
        String strategy = policy == null ? "selected" : policy.optString("strategy", "selected");
        int driveMode = RouteStrategyPolicy.toDriveMode(strategy);

        Object start = make("com.amap.api.services.core.LatLonPoint", from.getDouble("lat"), from.getDouble("lon"));
        Object end = make("com.amap.api.services.core.LatLonPoint", to.getDouble("lat"), to.getDouble("lon"));
        Object pair = make("com.amap.api.services.route.RouteSearch$FromAndTo", start, end);
        String suffix = "drive";
        Object query;
        if ("walk".equals(mode)) {
            suffix = "walk";
            query = make("com.amap.api.services.route.RouteSearch$WalkRouteQuery", pair, 0);
        } else if ("ride".equals(mode)) {
            suffix = "ride";
            query = make("com.amap.api.services.route.RouteSearch$RideRouteQuery", pair, 0);
        } else {
            query = make("com.amap.api.services.route.RouteSearch$DriveRouteQuery", pair, driveMode, null, null, null);
        }
        Object api = make("com.amap.api.services.route.RouteSearch", context);
        Object response = call(api, "calculate" + capitalize(suffix) + "Route", query);
        if (response == null) throw new IllegalStateException("RouteSearch returned null");
        Object pathsObject = call(response, "getPaths");
        if (!(pathsObject instanceof List) || ((List<?>)pathsObject).isEmpty()) throw new IllegalStateException("no route paths");
        List<?> paths = (List<?>)pathsObject;
        // App path indexes are not SDK path indexes. Match the selected trip's
        // distance/time, retaining the index only as an explicitly approximate fallback.
        long selectedDistance = policy == null ? 0 : policy.optLong("selectedDistance");
        long selectedSeconds = policy == null ? 0 : policy.optLong("selectedSeconds");
        int chosen = 0;
        if (selectedDistance > 0) {
            double best = Double.POSITIVE_INFINITY;
            for (int i=0;i<paths.size();i++) {
                double score = Math.abs(number(paths.get(i),"getDistance")-selectedDistance)/(double)selectedDistance;
                if (selectedSeconds > 0) score += Math.abs(number(paths.get(i),"getDuration")-selectedSeconds)/(double)selectedSeconds;
                if (score < best) { best=score; chosen=i; }
            }
        } else if (routeIndex < paths.size()) chosen=routeIndex;
        Object path = paths.get(chosen);
        long totalDistance = number(path, "getDistance");
        long duration = number(path, "getDuration");
        List<Instruction> instructions = new ArrayList<>();
        List<Object> geometry = new ArrayList<>();
        Object stepsObject = call(path, "getSteps");
        if (stepsObject instanceof List) for (Object step : (List<?>)stepsObject) {
            if (step == null) continue;
            String text = text(step, "getInstruction", "getRoad");
            long distance = number(step, "getDistance");
            if (!text.isEmpty()) instructions.add(new Instruction(text, distance));
            Object line = call(step,"getPolyline");
            List<Object> points = new ArrayList<>();
            if (line instanceof List) for(Object p:(List<?>)line) {
                points.add(make("com.turboio.addon.NavCore$Point",
                    ((Number)call(p,"getLatitude")).doubleValue(), ((Number)call(p,"getLongitude")).doubleValue()));
            }
            if(points.size()>=2) geometry.add(make("com.turboio.addon.NavCore$Step",text,points));
        }
        if (instructions.isEmpty() || geometry.isEmpty()) throw new IllegalStateException("route has no geometry");
        XposedBridge.log("RayNeoTNV1: native key route ready mode=" + mode + " index=" + chosen
            + " strategy=" + driveMode + " distance=" + totalDistance + " steps=" + instructions.size());
        return new Plan(mode, chosen, totalDistance, duration, instructions, geometry,
            make("com.turboio.addon.NavCore$Point",from.getDouble("lat"),from.getDouble("lon")));
    }

    private void initializeMap() throws Exception {
        if(!context.getSharedPreferences("turboio_settings",0).getBoolean("navigation_consent",false))
            throw new IllegalStateException("navigation consent not granted");
        Method apply=type("com.turboio.addon.MapConfiguration").getDeclaredMethod("apply",Context.class);
        apply.setAccessible(true); apply.invoke(null,context);
        for(String name:new String[]{"com.amap.api.maps.MapsInitializer","com.amap.api.services.core.ServiceSettings","com.amap.api.location.AMapLocationClient"}) {
            type(name).getMethod("updatePrivacyShow",Context.class,boolean.class,boolean.class).invoke(null,context,true,true);
            type(name).getMethod("updatePrivacyAgree",Context.class,boolean.class).invoke(null,context,true);
        }
    }

    private Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(name, true, loader == null ? getClass().getClassLoader() : loader);
    }
    private Object make(String name, Object... args) throws Exception {
        for (Constructor<?> c : type(name).getConstructors()) if (fits(c.getParameterTypes(), args)) return c.newInstance(args);
        throw new NoSuchMethodException(name);
    }
    private Object call(Object target, String name, Object... args) throws Exception {
        for (Method m : target.getClass().getMethods()) if (m.getName().equals(name) && fits(m.getParameterTypes(), args)) return m.invoke(target, args);
        throw new NoSuchMethodException(target.getClass().getName() + "." + name);
    }
    private static boolean fits(Class<?>[] types, Object[] args) {
        if (types.length != args.length) return false;
        for (int i = 0; i < types.length; i++) {
            if (args[i] == null) { if (types[i].isPrimitive()) return false; continue; }
            Class<?> boxed = box(types[i]);
            if (!boxed.isInstance(args[i])) return false;
        }
        return true;
    }
    private static Class<?> box(Class<?> c) {
        if (!c.isPrimitive()) return c;
        if (c == int.class) return Integer.class;
        if (c == long.class) return Long.class;
        if (c == boolean.class) return Boolean.class;
        if (c == float.class) return Float.class;
        if (c == double.class) return Double.class;
        return c;
    }
    private static boolean validPoint(JSONObject p) {
        if (p == null) return false;
        double lat = p.optDouble("lat", Double.NaN), lon = p.optDouble("lon", Double.NaN);
        return Double.isFinite(lat) && Double.isFinite(lon) && lat >= -90 && lat <= 90 && lon >= -180 && lon <= 180;
    }
    private long number(Object target, String... names) throws Exception {
        for (String name : names) try {
            Object value = call(target, name);
            if (value instanceof Number) return Math.max(0, Math.round(((Number)value).doubleValue()));
        } catch (Throwable ignored) { }
        return 0;
    }
    private String text(Object target, String... names) {
        for (String name : names) try {
            Object value = call(target, name);
            if (value != null && !String.valueOf(value).trim().isEmpty()) return String.valueOf(value).trim();
        } catch (Throwable ignored) { }
        return "";
    }
    private static String capitalize(String value) { return value.substring(0, 1).toUpperCase(Locale.ROOT) + value.substring(1); }
    private static int iconFor(String text) {
        if (text.contains("掉头")) return 8;
        if (text.contains("左转")) return 2;
        if (text.contains("右转")) return 3;
        if (text.contains("到达") || text.contains("目的地")) return 10;
        if (text.contains("直行")) return 1;
        return 0;
    }
}
