package com.zeyu.rayneo.amapbridge;
import java.util.regex.*;

public final class NavInstruction {
    public final int icon;
    public final long distance;
    public final String turn;
    private NavInstruction(int icon, long distance, String turn) { this.icon=icon;this.distance=distance;this.turn=turn; }
    private static final Pattern NEXT=Pattern.compile("^\\s*(\\d+(?:\\.\\d+)?)\\s*(公里|千米|km|米|m)\\s*(?:后|之?后)?\\s*(.+)$",Pattern.CASE_INSENSITIVE);
    private static final Pattern DIRECTION_FIRST=Pattern.compile("^\\s*(直行|向左急转|向右急转|左急转|右急转|向左前方|向右前方|靠左|靠右|稍向左|稍向右|向左转|向右转|左转|右转|掉头)\\s*(\\d+(?:\\.\\d+)?)\\s*(公里|千米|km|米|m)\\s*$",Pattern.CASE_INSENSITIVE);
    private static final Pattern SOU=Pattern.compile("^path://amap_bundle_drive/ajx_modules/amap_bundle_lib_drivecommon/src/img/sou(\\d+)\\.webp$");
    public static NavInstruction fromAjxCard(String image, String amount, String unit) {
        if(image==null || amount==null || unit==null || !amount.matches("\\d+(?:\\.\\d+)?")) return null;
        if(!unit.matches("m|km|米|公里|千米")) return null;
        Matcher m=SOU.matcher(image); if(!m.matches()) return null;
        String turn;
        // AMap IconType is not TNV1: straight is 9 in AMap, 1 in TNV1.
        switch(m.group(1)) {
            case "2": turn="左转";break;
            case "3": turn="右转";break;
            case "4": turn="向左前方";break;
            case "5": turn="向右前方";break;
            case "6": turn="向左急转";break;
            case "7": turn="向右急转";break;
            case "8": turn="掉头";break;
            case "9": turn="直行";break;
            case "11": turn="进入环岛";break;
            case "15": turn="到达目的地";break;
            default: return null;
        }
        return parse(amount+unit+"后"+turn);
    }
    public static NavInstruction parse(String raw) {
        if (raw==null || raw.length()>200 || raw.contains("剩余") || raw.contains("预计") ||
                raw.contains("总路程") || raw.contains("导航") || raw.contains("分钟")) return null;
        String input=raw.replace('\n',' ').trim();
        Matcher m=NEXT.matcher(input), first=DIRECTION_FIRST.matcher(input);
        String t, amount, unit;
        if(m.matches()){t=m.group(3).trim();amount=m.group(1);unit=m.group(2);}
        else if(first.matches()){t=first.group(1);amount=first.group(2);unit=first.group(3);}
        else return null;
        int icon;
        if(t.startsWith("向左急转") || t.startsWith("左急转")) icon=6;
        else if(t.startsWith("向右急转") || t.startsWith("右急转")) icon=7;
        else if(t.startsWith("向左前方") || t.startsWith("靠左") || t.startsWith("稍向左")) icon=4;
        else if(t.startsWith("向右前方") || t.startsWith("靠右") || t.startsWith("稍向右")) icon=5;
        else if(t.startsWith("左转") || t.startsWith("向左转")) icon=2;
        else if(t.startsWith("右转") || t.startsWith("向右转")) icon=3;
        else if(t.startsWith("掉头")) icon=8;
        else if(t.startsWith("直行")) icon=1;
        else if(t.startsWith("进入环岛") || t.startsWith("环岛")) icon=9;
        else if(t.startsWith("到达目的地")) icon=10;
        else return null;
        double n=Double.parseDouble(amount);
        if(unit.equals("公里") || unit.equals("千米") || unit.equalsIgnoreCase("km")) n*=1000;
        if(!Double.isFinite(n) || n>1000000) return null;
        return new NavInstruction(icon,Math.round(n),t);
    }
    public boolean same(NavInstruction other){return icon==other.icon && distance==other.distance && turn.equals(other.turn);}
}
