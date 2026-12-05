package com.zeyu.rayneo.amapbridge;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Parses only the small navigation event envelope emitted by NaviEventReceiver. */
final class NaviEventParser {
    private static final Pattern EVENT = Pattern.compile(
        "\\\"eventType\\\"\\s*:\\s*(\\d+)");
    private static final Pattern FIRST_INFO = Pattern.compile(
        "\\\"commonInfos\\\"\\s*:\\s*\\[\\s*\\{(.*?)\\}", Pattern.DOTALL);
    private static final Pattern STRING_FIELD = Pattern.compile(
        "\\\"%s\\\"\\s*:\\s*\\\"((?:\\\\.|[^\\\"\\\\])*)\\\"");
    private static final Pattern NUMBER_FIELD = Pattern.compile(
        "\\\"%s\\\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?)");
    private static final Pattern BUSINESS_GAODE = Pattern.compile(
        "\\\"type\\\"\\s*:\\s*\\\"BUSSINESS\\\".*?"
        + "\\\"subtype\\\"\\s*:\\s*\\\"GAODE\\\".*?"
        + "\\\"value\\\"\\s*:\\s*\\\\?\\\"?\\s*\\{(.*?)\\}\\s*\\\\?\\\"?",
        Pattern.DOTALL);

    private NaviEventParser() {}

    static NavInstruction parse(String json) {
        if (json == null || json.length() > 10000) return null;
        Matcher event = EVENT.matcher(json);
        if (!event.find() || !"26035".equals(event.group(1))) return null;
        Matcher info = FIRST_INFO.matcher(json);
        if (!info.find()) return null;
        String object = info.group(1);

        String biz = string(object, "bizType");
        String title = string(object, "title");
        String content = string(object, "content");
        Integer icon = number(object, "icon");
        if (biz != null && title != null && content != null && icon != null) {
            NavInstruction direct = RouteNaviInfo.parse(biz, title, content, icon);
            if (direct != null) return direct;
        }

        String maneuver = string(object, "maneuver");
        Number distance = numberValue(object, "distance");
        if (maneuver == null || distance == null || distance.doubleValue() < 0) return null;
        long meters = Math.round(distance.doubleValue());
        if (meters > 1000000L) return null;
        return NavInstruction.parse(meters + "米后" + maneuver);
    }

    /** Parses AMap's native BUSINESS/GAODE navigation heartbeat, if present. */
    static NativeNavigationSignal parseNativeNavigation(String json) {
        if (json == null || json.length() > 20000) return null;
        Matcher envelope = BUSINESS_GAODE.matcher(json);
        if (!envelope.find()) return null;
        String value = envelope.group(1);
        String category = string(value, "category");
        if (!"Navigation".equalsIgnoreCase(category)) return null;
        String status = string(value, "travel_status");
        String mode = mode(numberValue(value, "travel_type"));
        long remain = whole(value, "remain_distance");
        long travelled = whole(value, "travel_distance");
        long time = whole(value, "travel_time");
        double lat = decimal(value, "point_lat");
        double lon = decimal(value, "point_lon");
        String navId = string(value, "navId");
        if (status == null || status.isEmpty()) return null;
        if (remain < 0 || travelled < 0 || time < 0) return null;
        return new NativeNavigationSignal(status, mode, remain, travelled, time, lat, lon, navId);
    }

    private static long whole(String object, String key) {
        Number value = numberValue(object, key);
        if (value == null || !Double.isFinite(value.doubleValue())
                || value.doubleValue() < 0 || value.doubleValue() > 1000000000d) return -1L;
        return Math.round(value.doubleValue());
    }

    private static double decimal(String object, String key) {
        Number value = numberValue(object, key);
        return value == null ? Double.NaN : value.doubleValue();
    }

    private static String mode(Number raw) {
        if (raw == null) return "drive";
        int value = raw.intValue();
        // AMap's GAODE envelope uses 1=drive, 2=ride, 3=walk on this branch.
        if (value == 2) return "ride";
        if (value == 3) return "walk";
        return "drive";
    }

    private static String string(String object, String key) {
        Matcher m = Pattern.compile(String.format(STRING_FIELD.pattern(),
            Pattern.quote(key))).matcher(object);
        if (!m.find()) return null;
        return unescape(m.group(1));
    }

    private static Integer number(String object, String key) {
        Number value = numberValue(object, key);
        if (value == null || value.doubleValue() != Math.rint(value.doubleValue())) return null;
        return Integer.valueOf(value.intValue());
    }

    private static Number numberValue(String object, String key) {
        Matcher m = Pattern.compile(String.format(NUMBER_FIELD.pattern(),
            Pattern.quote(key))).matcher(object);
        if (!m.find()) return null;
        try { return Double.valueOf(m.group(1)); }
        catch (NumberFormatException ignored) { return null; }
    }

    private static String unescape(String value) {
        return value.replace("\\\\\"", "\\\"").replace("\\\\\\", "\\");
    }
}
