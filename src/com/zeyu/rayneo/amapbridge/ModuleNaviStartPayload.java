package com.zeyu.rayneo.amapbridge;

import org.json.JSONObject;

/** Parses the JSON passed by AMap's AJX ModuleNavi before it is converted to POI. */
final class ModuleNaviStartPayload {
    final NavigationStartContract.Point destination;
    final String mode;
    final String extra;

    private ModuleNaviStartPayload(NavigationStartContract.Point destination, String mode, String extra) {
        this.destination = destination;
        this.mode = NavigationStartContract.normalizeMode(mode);
        this.extra = extra == null ? "" : extra;
    }

    static ModuleNaviStartPayload parse(String raw, String modeHint) {
        if (raw == null || raw.trim().isEmpty()) return null;
        try {
            JSONObject root = new JSONObject(raw);
            Object rawPoi = root.opt("poi");
            JSONObject poi = object(rawPoi);
            NavigationStartContract.Point destination = point(poi);
            if (destination == null) return null;
            String mode = root.optString("naviType", "");
            if (mode.isEmpty()) mode = modeHint;
            String extra = root.optString("extraInfo", root.optString("extra", ""));
            return new ModuleNaviStartPayload(destination, mode, extra);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static JSONObject object(Object value) {
        if (value instanceof JSONObject) return (JSONObject) value;
        if (value instanceof java.util.Map) try { return new JSONObject((java.util.Map) value); }
        catch (Throwable ignored) { }
        if (value instanceof String) try { return new JSONObject((String) value); }
        catch (Throwable ignored) { }
        return null;
    }

    private static NavigationStartContract.Point point(JSONObject value) {
        if (value == null) return null;
        Double lat = number(value, "latitude", "lat");
        Double lon = number(value, "longitude", "lon", "lng");
        if ((lat == null || lon == null) && value.has("location")) {
            JSONObject nested = object(value.opt("location"));
            return point(nested);
        }
        if (lat == null || lon == null) return null;
        String name = value.optString("name", value.optString("poiName", value.optString("title", "")));
        NavigationStartContract.Point result = new NavigationStartContract.Point(lat, lon, name);
        return result.valid() ? result : null;
    }

    private static Double number(JSONObject value, String... names) {
        for (String name : names) {
            if (!value.has(name)) continue;
            Object raw = value.opt(name);
            if (raw instanceof Number) return ((Number) raw).doubleValue();
            try { return Double.valueOf(String.valueOf(raw)); }
            catch (Throwable ignored) { }
        }
        return null;
    }
}
