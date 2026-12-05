package com.zeyu.rayneo.amapbridge;

import java.util.Locale;

/** Converts the bridge's route-policy names to AMap DriveRouteQuery modes. */
final class RouteStrategyPolicy {
    private RouteStrategyPolicy() { }

    static int toDriveMode(String raw) {
        String value = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty() || "selected".equals(value) || "default".equals(value)) return 0;
        try {
            int numeric = Integer.parseInt(value);
            return numeric >= 0 && numeric <= 12 ? numeric : 0;
        } catch (NumberFormatException ignored) { }
        if ("save_money".equals(value) || "cheapest".equals(value) || "economical".equals(value)) return 1;
        if ("shortest".equals(value) || "distance".equals(value)) return 2;
        if ("no_highway".equals(value) || "avoid_highway".equals(value)) return 3;
        if ("fastest".equals(value) || "time".equals(value)) return 4;
        if ("avoid_congestion".equals(value) || "congestion".equals(value)) return 5;
        if ("multiple".equals(value) || "alternate".equals(value)) return 6;
        if ("no_highway_save_money".equals(value)) return 7;
        if ("no_highway_shortest".equals(value)) return 8;
        if ("avoid_congestion_save_money".equals(value)) return 9;
        if ("avoid_congestion_no_highway".equals(value)) return 10;
        if ("avoid_congestion_no_highway_save_money".equals(value)) return 11;
        if ("avoid_congestion_no_highway_shortest".equals(value)) return 12;
        return 0;
    }
}
