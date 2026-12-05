package com.zeyu.rayneo.amapbridge;

import java.util.HashSet;
import java.util.Set;

/** Serialized on the host main thread. Only observed switch state grants entry. */
final class LifeLogPolicy {
    enum State { UNKNOWN, ON, OFF }
    enum Pending { NONE, DISABLE, RESTORE }
    interface Port {
        boolean send(boolean enabled, long operation);
        boolean cancel(long operation);
        void debt(boolean value);
    }
    private final Port port;
    private final Set<String> owners=new HashSet<>();
    private State state=State.UNKNOWN;
    private Pending pending=Pending.NONE;
    private long operation, deadline, observed=-1, waitUntil;
    private boolean restore, blocked, verifiedLease, manualOverride, restoreFailed;
    private String note="等待全天智记真实开关状态";
    LifeLogPolicy(Port port){this.port=port;}
    String status(){return note;}
    State state(){return state;}
    Pending pending(){return pending;}
    boolean debt(){return restore;}
    long operation(){return operation;}

    /**
     * Automatic callers may release a lease only after the glasses have
     * reported a real state.  UNKNOWN is deliberately sticky: releasing on
     * every scheduler tick while the probe is unknown caused an acquire /
     * release storm and starved the host message lane.
     */
    boolean canAutoRelease(){
        // A queued DISABLE can be cancelled safely when its owner disappears.
        // A RESTORE must remain until its real ON observation, and UNKNOWN
        // must retain ownership to avoid the acquire/release storm.
        return pending==Pending.DISABLE || (state!=State.UNKNOWN && pending==Pending.NONE);
    }

    boolean ready(String owner,long now){
        owners.add(owner);
        if(waitUntil==0)waitUntil=now+10000;
        tick(now);
        if(blocked || pending!=Pending.NONE)return false;
        if(state==State.OFF && (verifiedLease || now-observed<=30000)){verifiedLease=true;return true;}
        if(manualOverride){note="已尊重手动开关；本次不再自动关闭全天智记";return false;}
        if(state==State.ON && now-observed<=30000){
            // Save before a potentially delivered command, including a failed send.
            restore=true;port.debt(true);
            begin(Pending.DISABLE,false,now);
        }else note="未读到当前全天智记开关；请手动关闭后重试";
        return false;
    }
    void release(String owner,long now){
        owners.remove(owner);
        if(owners.isEmpty()){
            waitUntil=0;verifiedLease=false;manualOverride=false;
            if(pending==Pending.DISABLE && port.cancel(operation)){
                ++operation;pending=Pending.NONE;restore=false;port.debt(false);note="已取消尚未发送的关闭请求";
            }
            if(pending==Pending.NONE && !restore)blocked=false;
        }
        tick(now);
    }
    private void begin(Pending next,boolean enabled,long now){
        pending=next;deadline=now+8000;long id=++operation;
        note=enabled?"正在恢复全天智记，等待开启状态":"正在关闭全天智记，等待关闭状态";
        if(!port.send(enabled,id))failed(id);
    }
    void failed(long id){
        if(id!=operation || pending==Pending.NONE)return;
        restoreFailed=pending==Pending.RESTORE;
        pending=Pending.NONE;blocked=true;
        note="全天智记切换结果未确认；未继续进入，也未反复发指令";
    }
    // A result-code ACK is deliberately not an enabled/disabled observation.
    void result(int code){if(code!=0)failed(operation);}
    void observed(boolean enabled,long now){
        State next=enabled?State.ON:State.OFF;
        state=next;observed=now;
        if(pending==Pending.DISABLE && !enabled){
            pending=Pending.NONE;blocked=false;verifiedLease=true;note="已确认全天智记关闭";
        }else if(pending==Pending.RESTORE && enabled){
            pending=Pending.NONE;blocked=false;restoreFailed=false;restore=false;port.debt(false);note="全天智记已恢复";
        }else if(pending==Pending.NONE){
            // A repeated OFF report is not evidence of a manual override.
            if(enabled && (restore || verifiedLease)){
                manualOverride=!owners.isEmpty();restore=false;verifiedLease=false;port.debt(false);
            }
            if(enabled)restoreFailed=false;
            blocked=restoreFailed;
            note=restoreFailed?"全天智记恢复未确认；请核对手机开关":enabled?"全天智记已开启":"全天智记已关闭";
        }
        tick(now);
    }
    void manualIntent(){
        ++operation;pending=Pending.NONE;blocked=false;restore=false;port.debt(false);
        manualOverride=!owners.isEmpty();restoreFailed=false;
        state=State.UNKNOWN;verifiedLease=false;observed=-1;note="已让出控制，等待手动开关状态";
    }
    void disconnected(){
        boolean owed=restore;
        ++operation;pending=Pending.NONE;blocked=true;state=State.UNKNOWN;observed=-1;
        owners.clear();waitUntil=0;verifiedLease=false;manualOverride=false;restoreFailed=false;
        restore=false; // Retain persisted debt, but discard authority to restore across a disconnect.
        note=owed?"连接中断，全天智记待恢复；需重新核对状态":"眼镜未连接";
        // A reconnection is not evidence that the previous display session exited.
    }
    void tick(long now){
        if(pending!=Pending.NONE && now>=deadline){failed(operation);return;}
        if(pending==Pending.NONE && !blocked && restore && owners.isEmpty() && state==State.OFF)
            begin(Pending.RESTORE,true,now);
        if(!owners.isEmpty() && waitUntil>0 && now>=waitUntil && pending==Pending.NONE && state==State.UNKNOWN)
            note="全天智记状态读取超时；请手动关闭后重试";
    }
}
