package com.zeyu.rayneo.amapbridge;

/** Keeps route-preview candidates separate from a real navigation session. */
final class NavigationStartLifecyclePolicy {
    private NavigationStartContract pending;
    private boolean committed;

    synchronized void offer(NavigationStartContract candidate) {
        if (candidate == null || !candidate.valid()) return;
        pending = candidate;
        committed = false;
    }

    synchronized NavigationStartContract commit() {
        if (pending == null || !pending.valid()) return null;
        NavigationStartContract result = pending;
        pending = null;
        committed = true;
        return result;
    }

    synchronized void clear() {
        pending = null;
        committed = false;
    }

    synchronized boolean hasPending() { return pending != null; }
    synchronized boolean isCommitted() { return committed; }
}
