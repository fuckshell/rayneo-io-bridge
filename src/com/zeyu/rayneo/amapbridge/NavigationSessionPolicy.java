package com.zeyu.rayneo.amapbridge;

/**
 * Keeps the foreground AMap route as the only navigation source.
 *
 * A live session is bound by navigation_start.  The first valid frame may
 * establish a fallback session when an implementation hook missed the start
 * call, but no later frame can change that route.  Once stopped, the session
 * cannot be revived without a new start event.
 */
final class NavigationSessionPolicy {
    /** A route that has not produced a frame for this long is no longer live. */
    static final long STALE_SESSION_MS = 7000L;
    private String epoch = "";
    private String session = "";
    private long route = -1L;
    private long lastSeq = -1L;
    private long lastActivityAt = -1L;
    private boolean bound;
    private boolean everBound;
    private boolean stopped;

    boolean bindStart(String nextEpoch, long nextRoute, String nextSession, long nextSeq) {
        return bindStart(nextEpoch, nextRoute, nextSession, nextSeq, -1L);
    }

    boolean bindStart(String nextEpoch, long nextRoute, String nextSession,
                      long nextSeq, long activityAt) {
        if (!validIdentity(nextEpoch, nextRoute, nextSession) || nextSeq < 0) return false;
        if (bound && !same(nextEpoch, nextRoute, nextSession)) {
            epoch = nextEpoch;
            route = nextRoute;
            session = nextSession;
            lastSeq = nextSeq;
            lastActivityAt = activityAt;
            bound = true;
            everBound = true;
            stopped = false;
            return true;
        }
        if (bound && stopped) return false;
        if (!bound) {
            epoch = nextEpoch;
            route = nextRoute;
            session = nextSession;
            bound = true;
            everBound = true;
            stopped = false;
        }
        if (nextSeq < lastSeq) return false;
        lastSeq = nextSeq;
        if (activityAt >= 0) lastActivityAt = activityAt;
        return true;
    }

    boolean acceptFrame(String nextEpoch, long nextRoute, String nextSession,
                        boolean active, long nextSeq) {
        return acceptFrame(nextEpoch, nextRoute, nextSession, active, nextSeq,
            -1L, Long.MAX_VALUE);
    }

    boolean acceptFrame(String nextEpoch, long nextRoute, String nextSession,
                        boolean active, long nextSeq, long activityAt,
                        long staleAfterMs) {
        if (!validIdentity(nextEpoch, nextRoute, nextSession) || nextSeq < 0) return false;
        if (!active) return stop(nextEpoch, nextRoute, nextSession, nextSeq);
        if (!bound) {
            if (everBound) return false;
            epoch = nextEpoch;
            route = nextRoute;
            session = nextSession;
            lastSeq = -1L;
            lastActivityAt = activityAt;
            bound = true;
            everBound = true;
            stopped = false;
        }
        if (!same(nextEpoch, nextRoute, nextSession)) {
            if (!canTakeover(activityAt, staleAfterMs)) return false;
            epoch = nextEpoch;
            route = nextRoute;
            session = nextSession;
            lastSeq = -1L;
            lastActivityAt = activityAt;
            stopped = false;
        }
        if (nextSeq < lastSeq) return false;
        if (stopped) return false;
        lastSeq = nextSeq;
        if (activityAt >= 0) lastActivityAt = activityAt;
        return true;
    }

    /**
     * Closes the currently bound foreground session without accepting a frame.
     * Repeated or foreign stops are rejected so a stale callback cannot close a
     * newer route.
     */
    boolean stop(String nextEpoch, long nextRoute, String nextSession, long nextSeq) {
        if (!validIdentity(nextEpoch, nextRoute, nextSession) || nextSeq < 0
            || !bound || stopped || !same(nextEpoch, nextRoute, nextSession)
            || nextSeq < lastSeq) return false;
        lastSeq = nextSeq;
        stopped = true;
        lastActivityAt = -1L;
        return true;
    }

    void reset() {
        epoch = "";
        session = "";
        route = -1L;
        lastSeq = -1L;
        lastActivityAt = -1L;
        bound = false;
        everBound = false;
        stopped = false;
    }

    boolean isBound() { return bound; }
    boolean isStopped() { return stopped; }
    String session() { return session; }

    boolean isStale(long now, long staleAfterMs) {
        return stopped || canTakeover(now, staleAfterMs);
    }

    private boolean canTakeover(long now, long staleAfterMs) {
        if (stopped) return true;
        if (now < 0 || lastActivityAt < 0 || staleAfterMs <= 0 || now < lastActivityAt) return false;
        return now - lastActivityAt >= staleAfterMs;
    }

    private boolean same(String nextEpoch, long nextRoute, String nextSession) {
        return epoch.equals(nextEpoch) && route == nextRoute && session.equals(nextSession);
    }

    private static boolean validIdentity(String nextEpoch, long nextRoute, String nextSession) {
        if (nextEpoch == null || nextEpoch.length() == 0 || nextEpoch.length() > 64) return false;
        if (nextRoute < 1 || nextSession == null || nextSession.length() < 3 || nextSession.length() > 128) return false;
        return nextSession.equals(nextEpoch + ":" + nextRoute);
    }
}
