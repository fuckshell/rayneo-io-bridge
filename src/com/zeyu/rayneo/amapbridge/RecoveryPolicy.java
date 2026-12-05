package com.zeyu.rayneo.amapbridge;

/** Only a completed file transfer plus its matching application reply is evidence. */
public final class RecoveryPolicy {
    public static final int KEEP=0, CLOSED=1, RUNNING=2, STOPPING=3;
    public static boolean startRejected(boolean terminal, boolean pending, boolean identity, boolean inTime,
                                        int operation, int result, int replyResult) {
        return terminal && pending && identity && inTime && operation==1
            && result==replyResult && result>=1 && result<=6;
    }
    public static int reply(boolean terminal, boolean pending, boolean identity, boolean inTime,
                            int operation, int result, int replyResult, boolean active, boolean stopWanted) {
        if(!terminal || !pending || !identity || !inTime || result!=replyResult) return KEEP;
        if(result==6 && !active) return CLOSED;
        if(operation==6 && result==0 && active) return stopWanted ? STOPPING : RUNNING;
        return KEEP;
    }
    public static final class Budget {
        private long sid=-1, next;
        private int attempts;
        public boolean allowed(long identity,long now) {
            if(identity!=sid){sid=identity;attempts=0;next=0;}
            return attempts<3 && now>=next;
        }
        public void sent(long now){attempts++;next=now+5000;}
    }
}
