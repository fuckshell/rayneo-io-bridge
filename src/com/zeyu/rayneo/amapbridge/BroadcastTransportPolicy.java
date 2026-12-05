package com.zeyu.rayneo.amapbridge;

/** Policy for Android broadcast IPC compatibility. */
final class BroadcastTransportPolicy {
    private BroadcastTransportPolicy() { }

    static boolean shouldFallbackToUnordered(Throwable error) {
        return error instanceof IllegalArgumentException;
    }
}
