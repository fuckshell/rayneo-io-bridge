package com.zeyu.rayneo.amapbridge;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.ZoneId;
import java.util.*;
import static com.zeyu.rayneo.amapbridge.FeishuSnapshot.*;

/** Phone-only decision logic. The host adapter must supply original transport evidence. */
public final class FeishuDashboardPolicy {
    public enum ActionKind { NONE, INSPECT, PUBLISH }
    public enum Outcome { VERIFIED, INSTALLED, FAILED, UNKNOWN }
    public static final class Action {
        public final ActionKind kind;
        public final long token;
        public final String peer,cardId,fingerprint;
        public final Map<String,Object> document;
        private Action(ActionKind kind,long token,String peer,String cardId,Map<String,Object> document) {
            this.kind=kind;this.token=token;this.peer=peer;this.cardId=cardId;this.document=document;
            this.fingerprint=document==null?"":fingerprint(document);
        }
    }
    public static final class Proof {
        public final long token;
        public final String peer,cardId;
        public final boolean successfulAck,matchingContent,matchingMetadata,preserved;
        public Proof(long token,String peer,String cardId,boolean successfulAck,boolean matchingContent,boolean preserved) {
            this(token,peer,cardId,successfulAck,matchingContent,matchingContent,preserved);
        }
        public Proof(long token,String peer,String cardId,boolean successfulAck,boolean matchingContent,boolean matchingMetadata,boolean preserved) {
            this.token=token;this.peer=peer;this.cardId=cardId;
            this.successfulAck=successfulAck;this.matchingContent=matchingContent;this.matchingMetadata=matchingMetadata;this.preserved=preserved;
        }
        private boolean matches(Action action,boolean strict) {
            return token==action.token&&action.peer.equals(peer)&&action.cardId.equals(cardId)
                &&successfulAck&&(strict?matchingContent:matchingMetadata)&&preserved;
        }
    }
    private static final Action NONE=new Action(ActionKind.NONE,0,"","",null);
    private final ZoneId zone;
    private final LinkedHashMap<String,Map<String,Object>> desired=new LinkedHashMap<>();
    private final Map<String,String> confirmed=new HashMap<>();
    private final Map<String,String> installed=new HashMap<>();
    private String epoch,peer="",uncertainCardId="";
    private Action active;
    private State snapshot;
    private long serial,nextAttempt,lastBatch=-1;
    private int failures;
    private boolean inspect=true,accountClear;

    public FeishuDashboardPolicy(ZoneId zone) {this.zone=Objects.requireNonNull(zone);}
    public void offer(State state,long wallMillis,long nowMillis) {
        time(nowMillis);Objects.requireNonNull(state);
        if(epoch==null)epoch=state.epoch;
        if(!epoch.equals(state.epoch))return;
        render(state,wallMillis);resume(nowMillis);
    }
    public void invalidate(String nextEpoch,long wallMillis,long nowMillis) {
        time(nowMillis);FeishuSnapshot.required(nextEpoch);
        if(nextEpoch.equals(epoch))return;
        epoch=nextEpoch;accountClear=true;
        render(new State(epoch,null,null),wallMillis);
        // An already-started host operation still owns the transport until it finishes.
        resume(nowMillis);
    }
    private void render(State state,long wallMillis) {
        snapshot=state;
        desired.clear();
        for(Map<String,Object> doc:FeishuCards.render(state,wallMillis,zone))
            desired.put((String)doc.get("id"),freezeMap(doc));
    }
    public void advanceTime(long wallMillis) {
        // Clock-only changes must not reset transport failures or retry deadlines.
        if(snapshot!=null)render(snapshot,wallMillis);
    }
    private void resume(long now) {failures=0;nextAttempt=now;}
    public Action tick(long nowMillis,boolean connected,boolean busy,String connectedPeer) {
        time(nowMillis);
        if(!connected||connectedPeer==null||connectedPeer.isEmpty()) {
            active=null;inspect=true;return NONE;
        }
        if(!peer.equals(connectedPeer)) {
            peer=connectedPeer;active=null;confirmed.clear();installed.clear();uncertainCardId="";inspect=true;resume(nowMillis);
        }
        if(active!=null||busy||desired.isEmpty()||nowMillis<nextAttempt)return NONE;
        if(inspect)return active=action(ActionKind.INSPECT,"",null);
        if(clean(installed))return NONE;
        if(!accountClear&&lastBatch>=0&&nowMillis-lastBatch<30000)return NONE;
        for(Map.Entry<String,Map<String,Object>> entry:desired.entrySet()) {
            if(!fingerprint(entry.getValue()).equals(installed.get(entry.getKey())))
                return active=action(ActionKind.PUBLISH,entry.getKey(),entry.getValue());
        }
        return NONE;
    }
    private Action action(ActionKind kind,String id,Map<String,Object> doc) {
        if(serial==Long.MAX_VALUE)throw new IllegalStateException("transaction exhausted");
        return new Action(kind,++serial,peer,id,doc);
    }
    public boolean complete(Action action,Outcome outcome,Proof proof,long nowMillis) {
        time(nowMillis);Objects.requireNonNull(outcome);
        if(!owns(action))return false;
        if(outcome==Outcome.VERIFIED||outcome==Outcome.INSTALLED) {
            if(action.kind!=ActionKind.PUBLISH||proof==null||!proof.matches(action,outcome==Outcome.VERIFIED))return false;
            installed.put(action.cardId,action.fingerprint);
            if(outcome==Outcome.VERIFIED)confirmed.put(action.cardId,action.fingerprint);
            else confirmed.remove(action.cardId);
            uncertainCardId="";active=null;resume(nowMillis);
            finishBatch(nowMillis);return true;
        }
        active=null;
        if(outcome==Outcome.UNKNOWN||action.kind==ActionKind.INSPECT)inspect=true;
        if(outcome==Outcome.UNKNOWN) {
            if(action.kind==ActionKind.PUBLISH)uncertainCardId=action.cardId;
            nextAttempt=nowMillis;
        }else backoff(nowMillis);
        return true;
    }
    public boolean reconcile(Action action,Map<String,String> installed,boolean preservationConfirmed,long nowMillis) {
        return reconcile(action,installed,Collections.<String>emptySet(),preservationConfirmed,nowMillis);
    }
    public boolean reconcile(Action action,Map<String,String> readback,Set<String> metadataIds,boolean preservationConfirmed,long nowMillis) {
        time(nowMillis);Objects.requireNonNull(readback);Objects.requireNonNull(metadataIds);
        if(!owns(action)||action.kind!=ActionKind.INSPECT)return false;
        active=null;
        if(!preservationConfirmed) {inspect=true;backoff(nowMillis);return true;}
        confirmed.clear();
        installed.keySet().retainAll(metadataIds);
        for(String id:desired.keySet())if(readback.get(id)!=null) {
            confirmed.put(id,readback.get(id));installed.put(id,readback.get(id));
        }
        inspect=false;
        if(!uncertainCardId.isEmpty()&&!Objects.equals(readback.get(uncertainCardId),
                fingerprint(desired.get(uncertainCardId))))backoff(nowMillis);
        else {uncertainCardId="";resume(nowMillis);}
        finishBatch(nowMillis);return true;
    }
    private boolean owns(Action action) {return action!=null&&active==action&&action.peer.equals(peer);}
    private boolean clean(Map<String,String> evidence) {
        for(Map.Entry<String,Map<String,Object>> entry:desired.entrySet())
            if(!fingerprint(entry.getValue()).equals(evidence.get(entry.getKey())))return false;
        return true;
    }
    private void finishBatch(long now) {
        if(clean(installed))lastBatch=now;
        if(clean(confirmed))accountClear=false;
    }
    private void backoff(long now) {
        long delay=FeishuWire.Retry.nextDelayMillis(failures++);
        nextAttempt=delay<0||now>Long.MAX_VALUE-delay?Long.MAX_VALUE:now+delay;
    }
    public boolean needsAccountClear() {return accountClear;}
    private static void time(long now) {if(now<0)throw new IllegalArgumentException("negative monotonic time");}

    /** Deterministic content identity, not a second implementation of the host JSON codec. */
    public static String fingerprint(Map<String,Object> document) {
        try {
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();DataOutputStream out=new DataOutputStream(bytes);
            encode(document,out);
            byte[] digest=MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray());
            StringBuilder text=new StringBuilder();for(byte b:digest)text.append(String.format(Locale.ROOT,"%02x",b&255));
            return text.toString();
        }catch(IOException|NoSuchAlgorithmException error){throw new IllegalStateException(error);}
    }
    private static void encode(Object value,DataOutputStream out)throws IOException {
        if(value instanceof Map) {
            out.writeByte(1);Map<String,Object> map=freezeMap((Map<?,?>)value);out.writeInt(map.size());
            for(Map.Entry<String,Object> entry:map.entrySet()){encode(entry.getKey(),out);encode(entry.getValue(),out);}
        }else if(value instanceof List) {
            out.writeByte(2);List<?> list=(List<?>)value;out.writeInt(list.size());for(Object item:list)encode(item,out);
        }else if(value instanceof String) {
            out.writeByte(3);byte[] bytes=((String)value).getBytes(StandardCharsets.UTF_8);out.writeInt(bytes.length);out.write(bytes);
        }else if(value instanceof Number) {out.writeByte(4);encode(value.toString(),out);}
        else if(value instanceof Boolean) {out.writeByte(5);out.writeBoolean((Boolean)value);}
        else throw new IllegalArgumentException("unsupported document value");
    }
    private static Map<String,Object> freezeMap(Map<?,?> map) {
        Map<String,Object> copy=new TreeMap<>();
        for(Map.Entry<?,?> entry:map.entrySet()) {
            if(!(entry.getKey() instanceof String))throw new IllegalArgumentException("document key");
            copy.put((String)entry.getKey(),freeze(entry.getValue()));
        }
        return Collections.unmodifiableMap(copy);
    }
    private static Object freeze(Object value) {
        if(value instanceof Map)return freezeMap((Map<?,?>)value);
        if(value instanceof List) {
            List<Object> copy=new ArrayList<>();for(Object item:(List<?>)value)copy.add(freeze(item));
            return Collections.unmodifiableList(copy);
        }
        if(value instanceof String||value instanceof Number||value instanceof Boolean)return value;
        throw new IllegalArgumentException("unsupported document value");
    }
}
