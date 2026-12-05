package com.zeyu.rayneo.amapbridge;

public final class OfficialMusicCommands {
    public interface Transport {void play();void pause();void next();void previous();}
    public static void route(int event,long actions,boolean background,Transport target) {
        if(target==null || (background && event==3)) return;
        switch(OfficialMusicPolicy.command(event,actions)) {
            case 1: target.play();break;
            case 2: target.pause();break;
            case 3: target.next();break;
            case 4: target.previous();break;
            default: break;
        }
    }
}
