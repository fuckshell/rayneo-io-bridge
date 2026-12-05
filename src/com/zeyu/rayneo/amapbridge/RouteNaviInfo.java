package com.zeyu.rayneo.amapbridge;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Converts AMap's route-common callback payload into a TNV1 maneuver. */
final class RouteNaviInfo {
    private static final Pattern DISTANCE = Pattern.compile(
        "(\\d+(?:\\.\\d+)?)\\s*(公里|千米|km|米|m)", Pattern.CASE_INSENSITIVE);

    private RouteNaviInfo() {}

    static NavInstruction parse(String bizType, String title, String content, int amapIcon) {
        if (bizType == null || bizType.trim().isEmpty() || title == null || content == null
                || title.length() > 120 || content.length() > 200) return null;
        String all = (title + " " + content).trim();
        if (all.contains("总路程") || all.contains("剩余") || all.contains("预计")) return null;
        String turn = turn(amapIcon);
        if (turn == null) return null;
        Matcher match = DISTANCE.matcher(content);
        boolean found = match.find();
        if (!found) {
            match = DISTANCE.matcher(title);
            found = match.find();
        }
        if (!found) return null;
        String amount = match.group(1);
        String unit = match.group(2).toLowerCase(Locale.ROOT);
        return NavInstruction.parse(amount + unit + "后" + turn);
    }

    private static String turn(int icon) {
        switch (icon) {
            case 2: return "左转";
            case 3: return "右转";
            case 4: return "向左前方";
            case 5: return "向右前方";
            case 6: return "向左急转";
            case 7: return "向右急转";
            case 8: return "掉头";
            // AMap 9 is forward; TNV1 uses icon 1 for straight.
            case 9: return "直行";
            // Route-common's mid-way/end values are safe fallback arrows.
            case 10: return "进入环岛";
            case 11: return "到达目的地";
            default: return null;
        }
    }
}
