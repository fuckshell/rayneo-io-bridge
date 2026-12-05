package com.zeyu.rayneo.amapbridge;

/** Exact guide pages only; route planning, preview and end pages are not navigation. */
public final class NavPage {
    public static boolean isGuide(String cls, String url) {
        if("com.amap.bundle.drive.navi.drivenavi.normal.page.AjxRouteCarNaviPage".equals(cls) ||
           "com.autonavi.minimap.route.foot.page.AjxFootNaviPage".equals(cls) ||
           "com.autonavi.minimap.route.ride.dest.page.AjxRideNaviPageNew".equals(cls)) return true;
        return "path://amap_bundle_drive/src/car/navi_page/CarNaviPage.page.js".equals(url) ||
               "path://amap_bundle_foot/src/navi_page/FootNaviPage.page.js".equals(url);
    }
}
