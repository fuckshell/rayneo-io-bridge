package com.zeyu.rayneo.amapbridge;

import java.net.URI;

public final class OfficialMusicPolicy {
    private boolean sync, song, playing, closed, manual;

    public static boolean accepts(String name) { return "com.netease.cloudmusic".equals(name); }

    public static long position(long base, long duration, boolean playing, float speed, long updated, long now) {
        double result=Math.max(0,base);
        if(playing && updated>0 && now>updated && Float.isFinite(speed) && speed>0)
            result+=(now-updated)*(double)speed;
        return (long)Math.min(duration>0 ? duration : Long.MAX_VALUE,result);
    }

    public static int command(int event,long actions) {
        if(event==2 && (actions&(4|512))!=0) return 1;
        if(event==3 && (actions&(2|512))!=0) return 2;
        if(event==4 && (actions&32)!=0) return 3;
        if(event==5 && (actions&16)!=0) return 4;
        return 0;
    }

    public static long songId(String value) {
        if(value==null) return 0;
        try {
            if(value.matches("[0-9]+")) return Math.max(0,Long.parseLong(value));
            URI uri=new URI(value);
            if(!"music.163.com".equals(uri.getHost()) || !"/song".equals(uri.getPath()) ||
                    !("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))) return 0;
            if(uri.getRawQuery()!=null) for(String part:uri.getRawQuery().split("&"))
                if(part.matches("id=[0-9]+")) return Math.max(0,Long.parseLong(part.substring(3)));
        }catch(Exception ignored){ }
        return 0;
    }

    public void update(boolean nextSync,boolean hasSong,boolean isPlaying) {
        if(sync!=nextSync) {closed=false;manual=false;}
        sync=nextSync; song=hasSong; playing=isPlaying;
        if(!song) manual=false;
    }
    public boolean wantsDisplay(){return (sync || manual) && song && !closed && (playing || manual);}
    public void close(){closed=true;}
    public void show(){closed=false;manual=true;}
}
