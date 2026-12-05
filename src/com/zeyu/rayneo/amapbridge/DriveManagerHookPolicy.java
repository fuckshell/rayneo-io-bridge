package com.zeyu.rayneo.amapbridge;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Runtime guard for AMap's service interface versus its concrete implementation. */
final class DriveManagerHookPolicy {
    private DriveManagerHookPolicy() { }

    static boolean shouldHook(Class<?> candidate, Class<?> api) {
        if (candidate == null || candidate.isInterface() || Modifier.isAbstract(candidate.getModifiers())) return false;
        return api == null || api.isAssignableFrom(candidate);
    }

    static boolean hasNavigationMethod(Class<?> type) {
        if (type == null || type == Object.class) return false;
        // AMap's service is commonly a generated subclass whose public methods
        // come from an interface or a superclass. Check the complete visible
        // contract first, then walk declared methods for non-public bridges.
        for (Method method : type.getMethods()) {
            if ("startNavi".equals(method.getName()) || "finishNavi".equals(method.getName())) return true;
        }
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if ("startNavi".equals(method.getName()) || "finishNavi".equals(method.getName())) return true;
            }
        }
        return false;
    }
}
