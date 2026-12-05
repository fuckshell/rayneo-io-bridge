package com.zeyu.rayneo.amapbridge;

import java.net.URI;
import java.net.URLDecoder;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Bounded parser for map-share route intents before AMap converts them to POIs. */
final class ExternalRouteIntent {
    final NavigationStartContract.Point origin;
    final NavigationStartContract.Point destination;
    final String mode;
    final String source;

    private ExternalRouteIntent(NavigationStartContract.Point origin,
                                NavigationStartContract.Point destination,
                                String mode, String source) {
        this.origin = origin;
        this.destination = destination;
        this.mode = NavigationStartContract.normalizeMode(mode);
        this.source = source == null ? "" : source;
    }

    static ExternalRouteIntent parse(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        try {
            URI uri = new URI(raw.trim());
            String scheme = lower(uri.getScheme());
            String host = lower(uri.getHost());
            String path = lower(uri.getPath());
            if (!("qqmap".equals(scheme) || "amapuri".equals(scheme)
                || "amap".equals(scheme))) return null;
            Map<String, String> q = query(uri.getRawQuery());
            if (q.isEmpty()) return null;

            NavigationStartContract.Point origin = point(q, "fromcoord", "fromlat", "fromlon",
                "fromlng", q.get("from"));
            NavigationStartContract.Point destination = point(q, "tocoord", "tolat", "tolon",
                "tolng", first(q, "to", "dname"));
            if (destination == null) destination = point(q, "dcoord", "dlat", "dlon", "dlng",
                first(q, "dname", "destination"));
            if (destination == null) return null;
            String mode = mode(first(q, "type", "t", "naviType", "mode"));
            if (mode.isEmpty()) mode = "drive";
            return new ExternalRouteIntent(origin, destination, mode,
                scheme + "://" + (host == null ? "" : host) + path);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> result = new LinkedHashMap<>();
        if (raw == null) return result;
        for (String part : raw.split("&")) {
            if (part.isEmpty()) continue;
            int split = part.indexOf('=');
            String key = decode(split < 0 ? part : part.substring(0, split));
            String value = decode(split < 0 ? "" : part.substring(split + 1));
            if (!key.isEmpty()) result.put(key.toLowerCase(Locale.ROOT), value);
        }
        return result;
    }

    private static NavigationStartContract.Point point(Map<String, String> q, String coordKey,
                                                       String latKey, String lonKey, String lngKey,
                                                       String name) {
        double[] coord = coordinates(q.get(coordKey));
        if (coord == null) {
            Double lat = number(q.get(latKey));
            Double lon = number(q.get(lonKey));
            if (lon == null) lon = number(q.get(lngKey));
            if (lat == null || lon == null) return null;
            coord = new double[]{lat, lon};
        }
        NavigationStartContract.Point result = new NavigationStartContract.Point(coord[0], coord[1],
            name == null ? "" : name);
        return result.valid() ? result : null;
    }

    private static double[] coordinates(String raw) {
        if (raw == null) return null;
        String[] parts = raw.trim().split(",");
        if (parts.length != 2) return null;
        Double lat = number(parts[0]);
        Double lon = number(parts[1]);
        return lat == null || lon == null ? null : new double[]{lat, lon};
    }

    private static Double number(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        try { return Double.valueOf(raw.trim()); }
        catch (Throwable ignored) { return null; }
    }

    private static String mode(String raw) {
        String value = lower(raw);
        if ("walk".equals(value) || "walking".equals(value) || "foot".equals(value)) return "walk";
        if ("ride".equals(value) || "riding".equals(value) || "bike".equals(value)
            || "bicycle".equals(value) || "cycling".equals(value)) return "ride";
        if ("drive".equals(value) || "car".equals(value) || "motorbike".equals(value)) return "drive";
        return "";
    }

    private static String first(Map<String, String> q, String... keys) {
        for (String key : keys) {
            String value = q.get(key);
            if (value != null && !value.trim().isEmpty()) return value;
        }
        return "";
    }

    private static String decode(String value) {
        try { return URLDecoder.decode(value, "UTF-8"); }
        catch (Throwable ignored) { return value; }
    }

    private static String lower(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }
}
