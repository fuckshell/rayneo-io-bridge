package com.zeyu.rayneo.amapbridge;

final class AmapHookTarget {
    private AmapHookTarget() {}

    static String[] naviInfoClasses() {
        return new String[]{"defpackage.vx5", "vx5"};
    }

    static String moduleNaviClass() {
        return "com.autonavi.minimap.ajx3.modules.ModuleNavi";
    }

    static String[] moduleNaviStartMethods() {
        return new String[]{"startNavi", "startDriveNavi", "startFootNavi", "startRideNavi"};
    }
}
