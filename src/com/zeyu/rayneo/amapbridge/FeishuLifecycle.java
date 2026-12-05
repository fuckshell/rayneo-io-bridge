package com.zeyu.rayneo.amapbridge;

/** Serial account lifecycle; each login and process gets a new delivery epoch. */
public final class FeishuLifecycle {
    private final FeishuAcquisition acquisition;
    private final String session;
    private volatile FeishuReadPort.Account current;
    private long generation;
    private boolean stopped;
    public FeishuLifecycle(FeishuAcquisition.Clock clock,FeishuAcquisition.ReadPort reads,FeishuAcquisition.Sink sink,String session) {
        this.session=FeishuSnapshot.required(session);acquisition=new FeishuAcquisition(clock,reads,sink);
    }
    public FeishuReadPort.Account current(){return current;}
    public void account(String user,String tenant) {
        if(stopped)return;
        if(user==null||tenant==null||user.isEmpty()||tenant.isEmpty()) {
            if(current!=null){current=null;acquisition.accountUnavailable(session+"-"+(++generation));}
            return;
        }
        FeishuReadPort.Account old=current;
        if(old!=null&&old.user.equals(user)&&old.tenant.equals(tenant))return;
        current=new FeishuReadPort.Account(session+"-"+(++generation),user,tenant);
        acquisition.accountReady(current.epoch);
    }
    public void refresh(String ignoredEpoch){if(!stopped&&current!=null)acquisition.refresh();}
    public void changed(){if(!stopped&&current!=null)acquisition.changed(FeishuSnapshot.Kind.TASKS,java.util.Collections.emptySet(),false,true);}
    public void stop(){stopped=true;current=null;acquisition.stop();}
}
