package com.zeyu.rayneo.amapbridge;

/** Bounded startup retry with a quiet steady-state interval. */
public final class FeishuRetryPolicy {
    private static final long STARTUP_DELAY = 1000L;
    private static final long STEADY_DELAY = 300000L;
    private static final int STARTUP_ATTEMPTS = 60;

    private FeishuRetryPolicy() {}

    public static boolean shouldRetry(boolean installed, int attempts) {
        return !installed && attempts >= 0;
    }

    public static long delayMillis(int attempts) {
        return attempts < STARTUP_ATTEMPTS ? STARTUP_DELAY : STEADY_DELAY;
    }
}
