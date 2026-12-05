package com.zeyu.rayneo.amapbridge;
final class AmapProbe {
    static void bind(android.content.Context context) {}
    static void note(String message) {}
    static String point(NavigationStartContract.Point point) { return point == null ? "none" : "present"; }
}
