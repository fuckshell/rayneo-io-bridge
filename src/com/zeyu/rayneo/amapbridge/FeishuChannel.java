package com.zeyu.rayneo.amapbridge;

import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import static com.zeyu.rayneo.amapbridge.FeishuSnapshot.*;

public final class FeishuChannel {
    private FeishuChannel() {}
    public interface Listener {
        void onSource(Source source);
        void onInvalidation(String epoch);
        void onRefresh(String epoch,String requestId);
    }
    public interface Outbox {void emit(String destination,String operation,byte[] bytes)throws IOException;}
    public static final class Endpoint {
        private final boolean producer;
        private final Peer peer;
        private final Store store;
        private final Outbox outbox;
        private final Listener listener;
        private final FeishuWire.Assembler assembler;
        private final FeishuWire.Retry retries;
        private final EnumMap<Kind,FeishuWire.Receipt> receipts=new EnumMap<>(Kind.class);
        private State state;
        private long generation,nextAnnouncement=Long.MAX_VALUE;
        private int announcements;
        private boolean announced;
        public Endpoint(boolean producer,Peer peer,Store store,Outbox outbox,Listener listener)throws IOException {
            if(!peer.packageName.equals(producer?"com.rayneo.venus.pub":"com.ss.android.lark"))throw new IOException("role identity");
            this.producer=producer;this.peer=peer;this.store=store;this.outbox=outbox;this.listener=listener;
            Saved saved=store.load();state=saved==null?new State("not-synchronized",null,null):saved.state;
            generation=saved==null?0:saved.generation;
            assembler=new FeishuWire.Assembler(state.epoch);retries=new FeishuWire.Retry(state.epoch);
            for(Source source:new Source[]{state.calendar,state.tasks})if(source!=null) {
                if(producer)retries.offer(source,0);
            }
            if(saved!=null&&!producer)for(FeishuWire.Receipt receipt:saved.receipts.values()) {
                receipts.put(receipt.kind,receipt);assembler.restore(receipt);
            }
        }
        public void invalidate(String epoch,long now)throws IOException {
            if(!producer||now<0)throw new IOException("invalidation direction");
            if(!state.epoch.equals(epoch)) {
                if(generation==Long.MAX_VALUE)throw new IOException("generation exhausted");
                State next=new State(epoch,null,null);store.save(next,generation+1);state=next;generation++;
                assembler.invalidate(epoch);retries.invalidate(epoch);receipts.clear();listener.onInvalidation(epoch);
            }
            announced=false;announcements=0;nextAnnouncement=now;tick(now);
        }
        public void send(Source source,long now)throws IOException {
            if(!producer||now<0||source==null||!source.epoch.equals(state.epoch)||generation==0)throw new IOException("source direction/account/time");
            FeishuWire.Receipt incoming=FeishuWire.Receipt.of(source);
            Source old=state.source(source.kind);
            if(old!=null&&source.lastChangeRevision<old.lastChangeRevision)return;
            if(old!=null&&source.lastChangeRevision==old.lastChangeRevision) {
                if(!incoming.same(FeishuWire.Receipt.of(old)))throw new IOException("source watermark conflict");
                retries.resume(source.kind,now);tick(now);return;
            }
            // Producer storage is the delivery envelope; the host retains the last usable list.
            State next=state.with(source);
            store.save(next,generation);state=next;retries.offer(source,now);tick(now);
        }
        public void requestRefresh(String epoch,String id,long now)throws IOException {
            if(producer||now<0||!state.epoch.equals(epoch)||id==null||id.isEmpty())throw new IOException("refresh direction/account");
            outbox.emit(peer.packageName,"refresh",control(epoch,generation,id));
        }
        public void tick(long now)throws IOException {
            if(!producer||now<0)return;
            if(!announced&&now>=nextAnnouncement&&generation>0) {
                long delay=FeishuWire.Retry.nextDelayMillis(announcements++);
                nextAnnouncement=delay<0?Long.MAX_VALUE:(now>Long.MAX_VALUE-delay?Long.MAX_VALUE:now+delay);
                outbox.emit(peer.packageName,"epoch",control(state.epoch,generation,""));
            }
            if(announced)for(Source source:retries.due(now))
                for(FeishuWire.Chunk chunk:FeishuWire.encode(source))outbox.emit(peer.packageName,"source",chunk.packet());
        }
        public long deadline() {return producer?(announced?retries.deadline():nextAnnouncement):Long.MAX_VALUE;}
        public boolean receive(int uid,String pkg,String[] packages,String op,byte[] bytes,long now) {
            if(now<0||!peer.accepts(uid,pkg,packages)||op==null)return false;
            try {
                if(!producer&&op.equals("source")) {
                    FeishuWire.Result result=assembler.accept(FeishuWire.Chunk.fromPacket(bytes),now,source->{
                        State next=FeishuPolicy.apply(state,source);
                        EnumMap<Kind,FeishuWire.Receipt> ledger=new EnumMap<>(receipts);
                        ledger.put(source.kind,FeishuWire.Receipt.of(source));
                        store.save(next,generation,ledger);state=next;receipts.clear();receipts.putAll(ledger);return true;
                    });
                    if(result.status==FeishuWire.Status.REJECTED)return false;
                    if(result.status==FeishuWire.Status.APPLIED)listener.onSource(result.source);
                    if(result.receipt!=null)outbox.emit(peer.packageName,"receipt",result.receipt.packet());
                    return true;
                }
                if(producer&&op.equals("receipt"))return retries.acknowledge(FeishuWire.Receipt.fromPacket(bytes));
                Control control=parseControl(bytes);
                if(!producer&&op.equals("epoch")) {
                    if(!control.id.isEmpty()||control.generation<generation||control.generation==0)return false;
                    if(control.generation==generation&&!control.epoch.equals(state.epoch))return false;
                    if(control.generation>generation) {
                        State next=new State(control.epoch,null,null);store.save(next,control.generation);
                        state=next;generation=control.generation;assembler.invalidate(state.epoch);receipts.clear();listener.onInvalidation(state.epoch);
                    }
                    outbox.emit(peer.packageName,"epoch_ack",control(state.epoch,generation,""));return true;
                }
                if(producer&&op.equals("epoch_ack")) {
                    if(!control.id.isEmpty()||control.generation!=generation||!control.epoch.equals(state.epoch))return false;
                    announced=true;nextAnnouncement=Long.MAX_VALUE;tick(now);return true;
                }
                if(producer&&op.equals("refresh")) {
                    boolean first=control.generation==0&&control.epoch.equals("not-synchronized");
                    if(control.id.isEmpty()||generation==0||!first&&(control.generation!=generation||!control.epoch.equals(state.epoch)))return false;
                    outbox.emit(peer.packageName,"epoch",control(state.epoch,generation,""));
                    for(Kind kind:Kind.values())retries.resume(kind,now);
                    listener.onRefresh(state.epoch,control.id);tick(now);return true;
                }
            } catch(IOException | IllegalArgumentException error) {return false;}
            return false;
        }
        public State state() {return state;}
        private static byte[] control(String epoch,long generation,String id)throws IOException {
            if(generation<0)throw new IOException("generation bounds");
            ByteArrayOutputStream buffer=new ByteArrayOutputStream();DataOutputStream out=new DataOutputStream(buffer);
            out.writeInt(0x46490101);out.writeLong(generation);FeishuWire.writeString(out,epoch,256);FeishuWire.writeString(out,id,256);return buffer.toByteArray();
        }
        private static Control parseControl(byte[] bytes)throws IOException {
            DataInputStream in=FeishuWire.input(bytes,1024);if(in.readInt()!=0x46490101)throw new IOException("control schema");
            long generation=in.readLong();String epoch=FeishuWire.readString(in,256),id=FeishuWire.readString(in,256);
            FeishuWire.end(in);if(generation<0||epoch.isEmpty())throw new IOException("control metadata");return new Control(epoch,generation,id);
        }
        private static final class Control {
            final String epoch,id;final long generation;
            Control(String epoch,long generation,String id) {this.epoch=epoch;this.generation=generation;this.id=id;}
        }
    }
    public static final class Peer {
        public final String packageName;
        public volatile int uid;
        public Peer(String packageName,int uid) {
            if(uid<10000||uid>=100000||(!"com.rayneo.venus.pub".equals(packageName)&&!"com.ss.android.lark".equals(packageName)))
                throw new IllegalArgumentException("untrusted peer provision");
            this.packageName=packageName;this.uid=uid;
        }
        public boolean accepts(int uid,String packageName,String[] packages) {
            return this.uid==uid&&TrustedSender.matches(this.packageName,uid,packageName,packages);
        }
        public boolean rebindAuthenticatedSender(int uid,String packageName,String[] packages) {
            if(!TrustedSender.matches(this.packageName,uid,packageName,packages))return false;
            this.uid=uid;return true;
        }
    }
    public static final class Saved {
        public final State state;
        public final long generation;
        final EnumMap<Kind,FeishuWire.Receipt> receipts;
        Saved(State state,long generation,EnumMap<Kind,FeishuWire.Receipt> receipts) {this.state=state;this.generation=generation;this.receipts=new EnumMap<>(receipts);}
    }
    public static final class Store {
        public interface FileGuard {void opened(FileDescriptor descriptor,boolean writing)throws IOException;}
        private static final int MAX=2099200,MAGIC=0x46500102;
        private final File file,tmp;
        private final FileGuard guard;
        public Store(File directory) {this(directory,null);}
        public Store(File directory,FileGuard guard) {file=new File(directory,"feishu-state-v1");tmp=new File(directory,"feishu-state-v1.tmp");this.guard=guard;}
        public void save(State state,long generation)throws IOException {
            EnumMap<Kind,FeishuWire.Receipt> ledger=new EnumMap<>(Kind.class);
            for(Source source:new Source[]{state.calendar,state.tasks})if(source!=null)ledger.put(source.kind,FeishuWire.Receipt.of(source));
            save(state,generation,ledger);
        }
        void save(State state,long generation,EnumMap<Kind,FeishuWire.Receipt> ledger)throws IOException {
            if(generation<0)throw new IOException("generation bounds");
            byte[] epoch=state.epoch.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            if(epoch.length==0||epoch.length>256||!state.epoch.equals(decode(epoch)))throw new IOException("epoch bounds");
            ByteArrayOutputStream buffer=new ByteArrayOutputStream();DataOutputStream out=new DataOutputStream(buffer);
            out.writeInt(MAGIC);out.writeLong(generation);out.writeInt(epoch.length);out.write(epoch);
            for(Source source:new Source[]{state.calendar,state.tasks}) {
                byte[] bytes=source==null?new byte[0]:FeishuWire.serialize(source);
                out.writeInt(bytes.length);out.write(bytes);
            }
            for(Kind kind:Kind.values()) {
                FeishuWire.Receipt receipt=ledger.get(kind);
                if(receipt!=null&&(!receipt.epoch.equals(state.epoch)||receipt.kind!=kind))throw new IOException("receipt identity");
                byte[] packet=receipt==null?new byte[0]:receipt.packet();out.writeInt(packet.length);out.write(packet);
            }
            byte[] bytes=buffer.toByteArray();if(bytes.length+32>MAX)throw new IOException("state bounds");
            try(FileOutputStream stream=new FileOutputStream(tmp)) {
                tmp.setReadable(false,false);tmp.setWritable(false,false);tmp.setReadable(true,true);tmp.setWritable(true,true);
                if(guard!=null)guard.opened(stream.getFD(),true);
                stream.write(bytes);stream.write(sha(bytes));stream.getFD().sync();
            }
            // No non-atomic fallback: a failed commit leaves the previous snapshot authoritative.
            Files.move(tmp.toPath(),file.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }
        public Saved load()throws IOException {
            if(!file.exists())return null;
            long size=file.length();if(size<32||size>MAX)throw new IOException("stored state bounds");
            byte[] bytes;
            try(FileInputStream stream=new FileInputStream(file);ByteArrayOutputStream buffer=new ByteArrayOutputStream()) {
                if(guard!=null)guard.opened(stream.getFD(),false);
                byte[] piece=new byte[16384];int length;
                while((length=stream.read(piece))!=-1) {
                    if(length>MAX-buffer.size())throw new IOException("stored state bounds");buffer.write(piece,0,length);
                }
                bytes=buffer.toByteArray();
            }
            if(bytes.length<32)throw new IOException("stored state truncated");
            byte[] body=Arrays.copyOf(bytes,bytes.length-32);
            if(!MessageDigest.isEqual(sha(body),Arrays.copyOfRange(bytes,bytes.length-32,bytes.length)))throw new IOException("state checksum");
            DataInputStream in=new DataInputStream(new ByteArrayInputStream(body));
            if(in.readInt()!=MAGIC)throw new IOException("state schema");
            long generation=in.readLong();int epochLength=in.readInt();
            if(generation<0||epochLength<=0||epochLength>256||epochLength>in.available())throw new IOException("state metadata");
            byte[] epochBytes=new byte[epochLength];in.readFully(epochBytes);String epoch=decode(epochBytes);
            Source[] sources=new Source[2];
            for(int i=0;i<2;i++) {
                int length=in.readInt();if(length<0||length>FeishuWire.MAX_BYTES||length>in.available())throw new IOException("stored source bounds");
                if(length!=0){byte[] source=new byte[length];in.readFully(source);sources[i]=FeishuWire.deserialize(source);}
            }
            EnumMap<Kind,FeishuWire.Receipt> ledger=new EnumMap<>(Kind.class);
            for(Kind kind:Kind.values()) {
                int length=in.readInt();if(length<0||length>1024||length>in.available())throw new IOException("stored receipt bounds");
                if(length>0) {
                    byte[] packet=new byte[length];in.readFully(packet);FeishuWire.Receipt receipt=FeishuWire.Receipt.fromPacket(packet);
                    Source source=sources[kind.ordinal()];
                    if(receipt.kind!=kind||!receipt.epoch.equals(epoch)||source==null||receipt.lastChangeRevision<source.lastChangeRevision)
                        throw new IOException("stored receipt identity");
                    ledger.put(kind,receipt);
                }
            }
            if(in.available()!=0)throw new IOException("stored trailing bytes");
            try {return new Saved(new State(epoch,sources[0],sources[1]),generation,ledger);}
            catch(IllegalArgumentException invalid) {throw new IOException("stored source identity",invalid);}
        }
        private static byte[] sha(byte[] bytes)throws IOException {
            try {return MessageDigest.getInstance("SHA-256").digest(bytes);}catch(NoSuchAlgorithmException e){throw new IOException(e);}
        }
        private static String decode(byte[] bytes)throws IOException {
            return java.nio.charset.StandardCharsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        }
    }
}
