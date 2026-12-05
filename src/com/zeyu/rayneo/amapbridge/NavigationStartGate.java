package com.zeyu.rayneo.amapbridge;

/** Single gate shared by native starts and live maneuver updates. */
final class NavigationStartGate {
    private NavigationStartGate() { }

    static boolean canStart(NavigationStartContract contract) {
        return contract != null && contract.valid() && supportsMode(contract.mode);
    }

    static boolean supportsMode(String rawMode) {
        return !"drive".equals(NavigationStartContract.normalizeMode(rawMode));
    }

    static boolean canUpdate(boolean active, NavigationStartContract contract) {
        return active && canStart(contract);
    }
}
