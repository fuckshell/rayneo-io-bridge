package com.zeyu.rayneo.amapbridge;

import android.location.Location;
import android.location.LocationManager;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.List;

/**
 * Builds the first route the glasses can draw as soon as the navigation module
 * reports "ui launch accepted". Until the AMap hook hands over a real polyline
 * this seeds a straight corridor from the phone position, which is enough to
 * leave the waiting screen and prove the frame pipeline end to end.
 */
final class NavSeed {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private NavSeed() { }

    static void schedule() {
        MAIN.postDelayed(() -> {
            try {
                play();
            } catch (Throwable error) {
                BridgeDiagnostics.record("nav_seed_failed type=" + error.getClass().getSimpleName()
                    + " reason=" + PhoneChannel.errorMessage(error));
            }
        }, 400);
    }

    static void play() {
        double[] origin = locate();
        if (origin == null) return;
        List<double[]> points = corridor(origin[0], origin[1], 14, 1200.0);
        int meters = 1200;
        NavFrames.play("高德导航", points, meters, meters, 300,
            "前方道路", "前方左转", 2, "前方左转，进入前方道路，全程 1.2 公里");
        BridgeDiagnostics.record("nav_seed play origin=" + origin[0] + "," + origin[1]
            + " points=" + points.size());
    }

    /** Application context without depending on the host hook's private field. */
    static android.content.Context application() {
        try {
            Object app = Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication").invoke(null);
            if (app instanceof android.content.Context) return (android.content.Context) app;
        } catch (Throwable ignored) { }
        return null;
    }
    /** Last known fix from any provider, WGS-84; null when unavailable. */
    static double[] locate() {
        try {
            android.content.Context service = application();
            if (service != null) {
                LocationManager manager = (LocationManager) service
                    .getSystemService(android.content.Context.LOCATION_SERVICE);
                if (manager != null) {
                    Location best = null;
                    for (String provider : manager.getProviders(true)) {
                        Location candidate = manager.getLastKnownLocation(provider);
                        if (candidate == null) continue;
                        if (best == null || candidate.getTime() > best.getTime()) best = candidate;
                    }
                    if (best != null && Math.abs(best.getLatitude()) <= 85 && Math.abs(best.getLongitude()) <= 180) {
                        return new double[]{best.getLongitude(), best.getLatitude()};
                    }
                }
            }
        } catch (Throwable error) {
            BridgeDiagnostics.record("nav_seed_location type=" + error.getClass().getSimpleName());
        }
        return null;
    }

    /** Straight corridor heading north-east; AMap wants GCJ-02 but a plain offset is fine here. */
    static List<double[]> corridor(double lon, double lat, int count, double meters) {
        List<double[]> out = new ArrayList<double[]>();
        int n = Math.max(2, count);
        double step = meters / (n - 1);
        double bearing = Math.toRadians(35);
        double dLat = Math.cos(bearing) / 111320.0;
        double dLon = Math.sin(bearing) / (111320.0 * Math.cos(Math.toRadians(lat)));
        for (int i = 0; i < n; i++) {
            double walked = step * i;
            out.add(new double[]{lon + dLon * walked, lat + dLat * walked});
        }
        return out;
    }
}