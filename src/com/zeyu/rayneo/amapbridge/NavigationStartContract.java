package com.zeyu.rayneo.amapbridge;

/** Host-independent contract for the native AMap navigation start envelope. */
final class NavigationStartContract {
    static final String NATIVE_KEY_PLANNER = "native_key_replan";

    static final class RoutePolicy {
        final int routeIndex;
        final String strategy;
        final String raw;

        RoutePolicy(int routeIndex, String strategy, String raw) {
            this.routeIndex = routeIndex < 0 ? 0 : routeIndex;
            this.strategy = strategy == null || strategy.trim().isEmpty() ? "selected" : strategy.trim();
            this.raw = raw == null ? "" : raw;
        }

        boolean valid() {
            return routeIndex >= 0 && routeIndex < 64 && !strategy.isEmpty();
        }
    }

    static final class Point {
        final double lat;
        final double lon;
        final String name;

        Point(double lat, double lon, String name) {
            this.lat = lat;
            this.lon = lon;
            this.name = name == null ? "" : name;
        }

        boolean valid() {
            return Double.isFinite(lat) && Double.isFinite(lon)
                && lat >= -90.0 && lat <= 90.0 && lon >= -180.0 && lon <= 180.0;
        }
    }

    final String session;
    final String mode;
    final Point origin;
    final Point destination;
    final String extra;
    final RoutePolicy routePolicy;
    final String planner;

    NavigationStartContract(String session, String rawMode, Point origin, Point destination, String extra) {
        this(session, rawMode, origin, destination, extra, new RoutePolicy(0, "selected", extra));
    }

    NavigationStartContract(String session, String rawMode, Point origin, Point destination,
                            String extra, RoutePolicy routePolicy) {
        this.session = session == null ? "" : session;
        this.mode = normalizeMode(rawMode);
        this.origin = origin;
        this.destination = destination;
        this.extra = extra == null ? "" : extra;
        this.routePolicy = routePolicy == null ? new RoutePolicy(0, "selected", this.extra) : routePolicy;
        this.planner = NATIVE_KEY_PLANNER;
    }

    boolean valid() {
        return !session.isEmpty() && origin != null && origin.valid()
            && destination != null && destination.valid() && routePolicy != null && routePolicy.valid();
    }

    static boolean isPlanningField(String field) {
        return "origin".equals(field) || "destination".equals(field)
            || "mode".equals(field) || "routePolicy".equals(field);
    }

    static String normalizeMode(String raw) {
        String value = raw == null ? "" : raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (value.equals("walk") || value.equals("walking") || value.equals("onfoot")
            || value.equals("on_foot") || value.equals("foot")) return "walk";
        if (value.equals("ride") || value.equals("riding") || value.equals("bike")
            || value.equals("bicycle") || value.equals("cycling") || value.equals("motorbike")) return "ride";
        return "drive";
    }

    static long routeNumber(String value) {
        if (value == null) throw new IllegalArgumentException("missing route");
        int separator = value.lastIndexOf(':');
        if (separator < 0 || separator == value.length() - 1)
            throw new IllegalArgumentException("invalid route");
        return Long.parseLong(value.substring(separator + 1));
    }
}
