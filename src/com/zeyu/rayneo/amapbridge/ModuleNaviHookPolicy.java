package com.zeyu.rayneo.amapbridge;

/** Version-stable mode and method selection for AMap's AJX navigation boundary. */
final class ModuleNaviHookPolicy {
    private ModuleNaviHookPolicy() { }

    static boolean shouldHandle(String method) {
        return "startNavi".equals(method) || "startDriveNavi".equals(method)
            || "startFootNavi".equals(method) || "startRideNavi".equals(method);
    }

    static String mode(Object routeType, String payloadMode) {
        String route = routeType == null ? "" : String.valueOf(routeType).trim().toLowerCase(java.util.Locale.ROOT);
        if (route.contains("foot") || route.contains("onfoot") || route.equals("walk")) return "walk";
        if (route.contains("ride") || route.contains("bike") || route.contains("motor")) return "ride";
        if (!route.isEmpty() && (route.contains("car") || route.contains("truck") || route.contains("energy"))) return "drive";
        return NavigationStartContract.normalizeMode(payloadMode);
    }
}
