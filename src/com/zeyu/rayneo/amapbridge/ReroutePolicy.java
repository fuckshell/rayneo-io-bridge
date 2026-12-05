package com.zeyu.rayneo.amapbridge;

/** Debounce real fixes, not display ticks; bound retries and reject late results. */
final class ReroutePolicy {
    static final long TIMEOUT_MS=30000;
    private long firstOff=-1,lastFix=-1,nextAttempt,started,generation;
    private int offFixes,failures;
    private boolean pending,closed;

    void observe(long now,long fix,boolean offRoute) {
        if(closed || fix==lastFix)return;
        lastFix=fix;
        if(!offRoute){firstOff=-1;offFixes=0;return;}
        if(firstOff<0)firstOff=now;
        offFixes++;
    }
    boolean due(long now) {
        return !closed && !pending && firstOff>=0 && offFixes>=3
            && now-firstOff>=3000 && now>=nextAttempt;
    }
    long begin(long now) {
        if(!due(now))throw new IllegalStateException("reroute not due");
        pending=true;started=now;return ++generation;
    }
    boolean accepts(long token){return !closed && pending && generation==token;}
    boolean finish(long token,long now,boolean success) {
        if(!accepts(token))return false;
        pending=false;
        if(success){failures=0;firstOff=-1;offFixes=0;nextAttempt=now+5000;}
        else {failures=Math.min(5,failures+1);nextAttempt=now+Math.min(60000,5000L<<(failures-1));}
        return true;
    }
    boolean timedOut(long now){return pending && now-started>=TIMEOUT_MS;}
    long token(){return generation;}
    boolean pending(){return pending;}
    void resetEvidence(){firstOff=-1;offFixes=0;lastFix=-1;}
    void abandon(){pending=false;++generation;resetEvidence();}
    void close(){closed=true;pending=false;++generation;}
}
