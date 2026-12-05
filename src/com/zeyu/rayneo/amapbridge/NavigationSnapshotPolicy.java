package com.zeyu.rayneo.amapbridge;

/** Decides whether a phone snapshot has a valid navigation session to report. */
final class NavigationSnapshotPolicy {
    private NavigationSnapshotPolicy() {}

    static boolean shouldSend(boolean active, long route) {
        // route zero is the initial idle state; sending it creates an invalid
        // session and makes the host reject a request every heartbeat.
        return active || route > 0;
    }

    static boolean shouldSendStart(boolean wasActive, boolean active) {
        return !wasActive && active;
    }
}
