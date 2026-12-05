package com.zeyu.rayneo.amapbridge;

/** AMap 17's verified walking service marker, not notification body text. */
final class WalkNavigationSignal {
    static final int ID=99910002;
    static boolean matches(int id,String channel,String category,boolean ongoing,boolean navigating) {
        return id==ID && "ROUTE_CHANNEL_ID".equals(channel) && "navigation".equals(category)
            && ongoing && navigating;
    }
}
