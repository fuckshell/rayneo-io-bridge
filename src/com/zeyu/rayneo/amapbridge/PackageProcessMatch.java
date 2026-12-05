package com.zeyu.rayneo.amapbridge;

/** Matches an app's main process and Android's named secondary processes. */
public final class PackageProcessMatch {
    private PackageProcessMatch() {}

    public static boolean matches(String packageName, String processName) {
        if (packageName == null || packageName.isEmpty() || processName == null || processName.isEmpty()) return false;
        return processName.equals(packageName) || processName.startsWith(packageName + ":");
    }

    /** Returns true only for the package's default Android process. */
    public static boolean isMainProcess(String packageName, String processName) {
        if (packageName == null || packageName.isEmpty() || processName == null || processName.isEmpty()) return false;
        return processName.equals(packageName);
    }
}
