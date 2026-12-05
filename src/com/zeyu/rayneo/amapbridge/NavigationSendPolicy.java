package com.zeyu.rayneo.amapbridge;

import org.json.JSONObject;

/**
 * Keeps the navigation_start handshake durable across transport failures.
 * A normal frame cannot overtake an unacknowledged start packet.
 */
final class NavigationSendPolicy {
    static final long SEND_INTERVAL_MS = 180L;
    private JSONObject pendingStart;
    private JSONObject pendingFrame;
    private JSONObject pendingStop;
    private JSONObject inFlight;
    private boolean inFlightStart;
    private boolean inFlightStop;
    private long lastSendAt = Long.MIN_VALUE;

    synchronized void enqueueStart(JSONObject payload) {
        if (payload != null) pendingStart = payload;
    }

    synchronized void enqueueFrame(JSONObject payload) {
        if (payload != null) pendingFrame = payload;
    }

    synchronized void enqueueStop(JSONObject payload) {
        if (payload == null) return;
        pendingStart = null;
        pendingFrame = null;
        pendingStop = payload;
        // Keep the actual in-flight request until its callback completes.
    }

    synchronized JSONObject begin(long now) {
        if (inFlight != null) return null;
        if (lastSendAt != Long.MIN_VALUE && now - lastSendAt < SEND_INTERVAL_MS) return null;
        JSONObject payload = pendingStop != null ? pendingStop : pendingStart != null ? pendingStart : pendingFrame;
        if (payload == null) return null;
        inFlight = payload;
        inFlightStart = payload == pendingStart;
        inFlightStop = payload == pendingStop;
        if (!inFlightStart && !inFlightStop) pendingFrame = null;
        lastSendAt = now;
        return payload;
    }

    synchronized void complete(JSONObject payload, boolean success) {
        if (payload == null || payload != inFlight) return;
        if (inFlightStop) {
            if (success && pendingStop == payload) pendingStop = null;
        } else if (inFlightStart) {
            // A newer start may have replaced this one while it was in flight.
            if (success && pendingStart == payload) pendingStart = null;
        } else if (!success && pendingFrame == null && pendingStop == null) {
            pendingFrame = payload;
        }
        inFlight = null;
        inFlightStart = false;
        inFlightStop = false;
    }

    synchronized boolean startPending() {
        return pendingStart != null || (inFlightStart && inFlight != null);
    }

    synchronized boolean hasPending() {
        return pendingStop != null || pendingStart != null || pendingFrame != null;
    }

    synchronized void reset() {
        pendingStart = null;
        pendingFrame = null;
        pendingStop = null;
        inFlight = null;
        inFlightStart = false;
        inFlightStop = false;
        lastSendAt = Long.MIN_VALUE;
    }
}
