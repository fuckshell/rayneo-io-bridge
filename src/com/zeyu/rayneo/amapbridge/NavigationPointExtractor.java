package com.zeyu.rayneo.amapbridge;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Map;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** Extracts route points from AMap's versioned POI/coordinate objects. */
final class NavigationPointExtractor {
    static final class Extraction {
        final NavigationStartContract.Point origin;
        final NavigationStartContract.Point destination;
        final boolean originMissing;
        final boolean destinationMissing;

        Extraction(NavigationStartContract.Point origin, NavigationStartContract.Point destination) {
            this.origin = origin;
            this.destination = destination;
            this.originMissing = origin == null;
            this.destinationMissing = destination == null;
        }
    }

    private static final String[] NESTED = {"getPoint", "getLatLonPoint", "getCoordinate", "getLocation"};
    private static final String[] LAT = {"getLatitude", "getLat", "latitude", "lat"};
    private static final String[] LON = {"getLongitude", "getLon", "getLng", "longitude", "lon", "lng"};
    private static final String[] NAME = {"getName", "getPoiName", "getTitle"};
    private static final String[] ORIGIN_KEYS = {
        "origin", "start", "from", "startpoi", "originpoi", "startpoint", "originpoint"
    };
    private static final String[] DESTINATION_KEYS = {
        "destination", "dest", "end", "to", "endpoi", "destinationpoi", "endpoint", "destinationpoint"
    };
    private static final String[] WRAPPER_KEYS = {
        "route", "routeplan", "plan", "request", "navigation", "navi", "navinfo", "params", "options", "data", "payload"
    };

    private NavigationPointExtractor() { }

    static Extraction extract(Object[] args) {
        if (args == null || args.length == 0) return new Extraction(null, null);
        NavigationStartContract.Point origin = null;
        NavigationStartContract.Point destination = null;

        // AMap 17's explicit route overload is (origin, via, destination, extra).
        if (args.length >= 3) {
            NavigationStartContract.Point explicitOrigin = point(args[0]);
            NavigationStartContract.Point explicitDestination = point(args[2]);
            if (explicitOrigin != null && explicitDestination != null) {
                origin = explicitOrigin;
                destination = explicitDestination;
            }
        }
        for (Object arg : args) {
            if (origin == null) {
                origin = rolePoint(arg, ORIGIN_KEYS,
                    Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>()), 0);
            }
            if (destination == null) {
                destination = rolePoint(arg, DESTINATION_KEYS,
                    Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>()), 0);
            }
        }
        if (destination == null) {
            List<NavigationStartContract.Point> points = points(args);
            if (!points.isEmpty()) destination = points.get(0);
        }
        return new Extraction(origin, destination);
    }

    private static List<NavigationStartContract.Point> points(Object[] args) {
        List<NavigationStartContract.Point> result = new ArrayList<>();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        for (Object arg : args) collect(arg, result, seen, 0);
        return result;
    }

    private static void collect(Object value, List<NavigationStartContract.Point> result,
                                Set<Object> seen, int depth) {
        if (value == null || depth > 3 || seen.contains(value)) return;
        if (value instanceof CharSequence || value instanceof Number || value instanceof Boolean) return;
        seen.add(value);
        NavigationStartContract.Point direct = point(value);
        if (direct != null) { result.add(direct); return; }
        if (value instanceof Iterable<?>) {
            for (Object item : (Iterable<?>) value) collect(item, result, seen, depth + 1);
        } else if (value.getClass().isArray()) {
            int length = java.lang.reflect.Array.getLength(value);
            for (int i = 0; i < length; i++) collect(java.lang.reflect.Array.get(value, i), result, seen, depth + 1);
        } else if (value instanceof Map<?, ?>) {
            for (Object item : ((Map<?, ?>) value).values()) collect(item, result, seen, depth + 1);
        } else {
            for (String key : ORIGIN_KEYS) collect(readNamed(value, key), result, seen, depth + 1);
            for (String key : DESTINATION_KEYS) collect(readNamed(value, key), result, seen, depth + 1);
            for (String key : WRAPPER_KEYS) collect(readNamed(value, key), result, seen, depth + 1);
        }
    }

    /** Reads only route-shaped names so an AMap object graph cannot be walked indiscriminately. */
    private static NavigationStartContract.Point rolePoint(Object value, String[] keys,
                                                            Set<Object> seen, int depth) {
        if (value == null || depth > 4 || seen.contains(value)) return null;
        if (value instanceof CharSequence || value instanceof Number || value instanceof Boolean) return null;
        seen.add(value);
        if (value instanceof Map<?, ?>) {
            Map<?, ?> map = (Map<?, ?>) value;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = normalize(entry.getKey());
                if (matches(key, keys)) {
                    NavigationStartContract.Point point = pointDeep(entry.getValue(), depth + 1, seen);
                    if (point != null) return point;
                }
            }
            for (String wrapper : WRAPPER_KEYS) {
                NavigationStartContract.Point point = rolePoint(mapChild(map, wrapper), keys, seen, depth + 1);
                if (point != null) return point;
            }
            return null;
        }
        for (String key : keys) {
            Object child = readNamed(value, key);
            NavigationStartContract.Point point = pointDeep(child, depth + 1, seen);
            if (point != null) return point;
        }
        for (String wrapper : WRAPPER_KEYS) {
            Object child = readNamed(value, wrapper);
            NavigationStartContract.Point point = rolePoint(child, keys, seen, depth + 1);
            if (point != null) return point;
        }
        return null;
    }

    private static Object mapChild(Map<?, ?> map, String wanted) {
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (wanted.equals(normalize(entry.getKey()))) return entry.getValue();
        }
        return null;
    }

    private static NavigationStartContract.Point pointDeep(Object value, int depth, Set<Object> seen) {
        if (value == null || depth > 5) return null;
        NavigationStartContract.Point direct = point(value);
        if (direct != null) return direct;
        if (value instanceof Map<?, ?>) {
            for (Object child : ((Map<?, ?>) value).values()) {
                NavigationStartContract.Point nested = pointDeep(child, depth + 1, seen);
                if (nested != null) return nested;
            }
        } else {
            for (String key : WRAPPER_KEYS) {
                NavigationStartContract.Point nested = pointDeep(readNamed(value, key), depth + 1, seen);
                if (nested != null) return nested;
            }
        }
        return null;
    }

    private static boolean matches(String value, String[] keys) {
        if (value == null) return false;
        for (String key : keys) if (key.equals(value)) return true;
        return false;
    }

    private static String normalize(Object value) {
        return value == null ? "" : String.valueOf(value).replace("_", "").replace("-", "")
            .toLowerCase(java.util.Locale.ROOT);
    }

    private static Object readNamed(Object target, String key) {
        if (target == null || key == null) return null;
        String suffix = key.length() == 0 ? key : Character.toUpperCase(key.charAt(0)) + key.substring(1);
        Object value = call(target, "get" + suffix);
        if (value == null) value = call(target, "is" + suffix);
        if (value == null) value = namedMethod(target, key);
        if (value == null) value = field(target, key);
        if (value == null) value = field(target, key.toLowerCase(java.util.Locale.ROOT));
        if (value == null) value = namedField(target, key);
        if (value == null) {
            for (String lookup : new String[]{displayKey(key), key, key.toLowerCase(java.util.Locale.ROOT)}) {
                value = callGet(target, lookup);
                if (value != null) break;
            }
        }
        return value;
    }

    private static String displayKey(String key) {
        if ("startpoi".equals(key)) return "startPoi";
        if ("originpoi".equals(key)) return "originPoi";
        if ("destinationpoi".equals(key)) return "destinationPoi";
        if ("endpoi".equals(key)) return "endPoi";
        if ("startpoint".equals(key)) return "startPoint";
        if ("originpoint".equals(key)) return "originPoint";
        if ("endpoint".equals(key)) return "endPoint";
        if ("destinationpoint".equals(key)) return "destinationPoint";
        return key;
    }

    private static Object namedMethod(Object target, String key) {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                for (Method method : type.getDeclaredMethods()) {
                    String name = method.getName();
                    if (method.getParameterTypes().length == 0 && methodMatches(name, key)) {
                        method.setAccessible(true);
                        return method.invoke(target);
                    }
                }
            } catch (Throwable ignored) { }
            type = type.getSuperclass();
        }
        return null;
    }

    private static Object namedField(Object target, String key) {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                for (Field candidate : type.getDeclaredFields()) {
                    if (normalize(candidate.getName()).equals(key)) {
                        candidate.setAccessible(true);
                        return candidate.get(target);
                    }
                }
            } catch (Throwable ignored) { }
            type = type.getSuperclass();
        }
        return null;
    }

    private static boolean methodMatches(String name, String key) {
        if (name.startsWith("get") && name.length() > 3)
            return normalize(name.substring(3)).equals(key);
        if (name.startsWith("is") && name.length() > 2)
            return normalize(name.substring(2)).equals(key);
        return false;
    }

    private static Object callGet(Object target, String key) {
        try {
            Method method = target.getClass().getMethod("get", String.class);
            return method.invoke(target, key);
        } catch (Throwable ignored) { return null; }
    }

    private static NavigationStartContract.Point point(Object value) {
        if (value == null) return null;
        Double lat = number(value, LAT);
        Double lon = number(value, LON);
        if (lat != null && lon != null) {
            String name = string(value, NAME);
            NavigationStartContract.Point point = new NavigationStartContract.Point(lat, lon, name);
            return point.valid() ? point : null;
        }
        for (String nested : NESTED) {
            Object child = call(value, nested);
            if (child != null && child != value) {
                NavigationStartContract.Point point = point(child);
                if (point != null) {
                    String name = string(value, NAME);
                    if (!name.isEmpty()) return new NavigationStartContract.Point(point.lat, point.lon, name);
                    return point;
                }
            }
        }
        return null;
    }

    private static Double number(Object target, String[] names) {
        for (String name : names) {
            Object value = name.startsWith("get") ? call(target, name) : field(target, name);
            if (value instanceof Number) return ((Number) value).doubleValue();
        }
        return null;
    }

    private static String string(Object target, String[] names) {
        for (String name : names) {
            Object value = call(target, name);
            if (value != null && !String.valueOf(value).trim().isEmpty()) return String.valueOf(value).trim();
        }
        return "";
    }

    private static Object call(Object target, String name) {
        try {
            Method method = target.getClass().getMethod(name);
            return method.invoke(target);
        } catch (Throwable ignored) { return null; }
    }

    private static Object field(Object target, String name) {
        Class<?> type = target.getClass();
        while (type != null) try {
            Field field = type.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(target);
        } catch (NoSuchFieldException missing) {
            type = type.getSuperclass();
        } catch (Throwable failure) { return null; }
        return null;
    }
}
