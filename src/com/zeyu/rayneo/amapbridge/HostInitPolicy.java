package com.zeyu.rayneo.amapbridge;

final class HostInitPolicy {
    private HostInitPolicy() {}

    static boolean shouldInitialize(boolean installed, String packageName, String expectedPackage) {
        return !installed && expectedPackage != null && expectedPackage.equals(packageName);
    }

    /**
     * A host process restart does not prove that the persisted route is still
     * the live foreground session. Only an unconfirmed external owner needs
     * the old route for recovery; normal restarts must wait for a fresh start
     * or frame event.
     */
    static boolean shouldRestorePersistedRoute(boolean orphanedExternalOwner) {
        return orphanedExternalOwner;
    }

    /**
     * A frame may establish the first live session after process recovery even
     * when persisted route strings still describe an older session. Once the
     * in-memory session policy is bound, a route change must still be rejected.
     */
    static boolean allowFirstFrameTakeover(boolean policyBound,
                                           String currentEpoch, String currentRoute,
                                           String nextEpoch, String nextRoute) {
        if (policyBound) return false;
        if (currentEpoch == null || currentRoute == null || nextEpoch == null || nextRoute == null) {
            return false;
        }
        return !(currentEpoch.equals(nextEpoch) && currentRoute.equals(nextRoute));
    }
}
