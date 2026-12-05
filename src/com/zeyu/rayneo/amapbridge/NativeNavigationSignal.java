package com.zeyu.rayneo.amapbridge;

/**
 * Bounded, host-independent data from AMap's BUSINESS/GAODE navigation
 * envelope. It proves that the real navigation engine is running, but it
 * intentionally does not pretend to contain a destination or turn icon.
 */
final class NativeNavigationSignal {
    final String status;
    final String mode;
    final long remainDistance;
    final long travelDistance;
    final long travelTime;
    final double latitude;
    final double longitude;
    final String navId;

    NativeNavigationSignal(String status, String mode, long remainDistance,
                           long travelDistance, long travelTime,
                           double latitude, double longitude, String navId) {
        this.status = status == null ? "" : status;
        this.mode = NavigationStartContract.normalizeMode(mode);
        this.remainDistance = remainDistance;
        this.travelDistance = travelDistance;
        this.travelTime = travelTime;
        this.latitude = latitude;
        this.longitude = longitude;
        this.navId = navId == null ? "" : navId;
    }

    boolean active() {
        return "travel_process".equals(status) || "travel_start".equals(status)
            || "navi_start".equals(status) || "navigating".equals(status);
    }

    boolean stopped() {
        return "travel_end".equals(status) || "travel_stop".equals(status)
            || "navi_end".equals(status) || "navi_stop".equals(status)
            || "finish".equals(status);
    }

    boolean hasPoint() {
        return Double.isFinite(latitude) && Double.isFinite(longitude)
            && latitude >= -90.0 && latitude <= 90.0
            && longitude >= -180.0 && longitude <= 180.0;
    }
}
