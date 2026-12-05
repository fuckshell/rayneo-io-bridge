package com.zeyu.rayneo.amapbridge;

import java.util.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.*;
import java.security.*;
import static com.zeyu.rayneo.amapbridge.FeishuSnapshot.*;

public final class FeishuWire {
    public static final int MAX_BYTES=1048576, CHUNK_BYTES=16384, MAX_PACKET=17408;
    private static final int SOURCE_MAGIC=0x46530101, CHUNK_MAGIC=0x46430101, RECEIPT_MAGIC=0x46520101;
    private FeishuWire() {}
    public enum Status { REJECTED, PENDING, APPLIED, DUPLICATE }
    public static byte[] serialize(Source source) throws IOException {
        BoundedOutput buffer=new BoundedOutput(MAX_BYTES);
        DataOutputStream out=new DataOutputStream(buffer);
        out.writeInt(SOURCE_MAGIC); writeString(out,source.epoch,256); out.writeByte(source.kind.ordinal());
        writeString(out,source.snapshotId,256); out.writeLong(source.revision);
        out.writeLong(source.obtainedAtMillis); out.writeLong(source.lastChangeRevision);
        out.writeBoolean(source.complete); out.writeBoolean(source.needsRefresh); writeString(out,source.error,256);
        out.writeInt(source.entries.size());
        for(Entry row:source.entries) {
            writeString(out,row.id,16384); writeString(out,row.identity,16384); writeString(out,row.title,16384);
            out.writeLong(row.startMillis); out.writeLong(row.endMillis); out.writeLong(row.dueMillis); out.writeBoolean(row.allDay);
        }
        return buffer.bytes();
    }
    public static Source deserialize(byte[] data) throws IOException {
        DataInputStream in=input(data,MAX_BYTES);
        if(in.readInt()!=SOURCE_MAGIC)throw new IOException("source schema");
        String epoch=readString(in,256); Kind kind=readKind(in); String id=readString(in,256);
        long revision=in.readLong(),time=in.readLong(),change=in.readLong();
        boolean complete=readBoolean(in),refresh=readBoolean(in); String error=readString(in,256);
        int count=in.readInt();
        if(count<0||count>10000||count>in.available()/37)throw new IOException("record count");
        List<Entry> rows=new ArrayList<>(count);
        try {
            for(int i=0;i<count;i++)rows.add(new Entry(readString(in,16384),readString(in,16384),readString(in,16384),
                in.readLong(),in.readLong(),in.readLong(),readBoolean(in)));
            end(in);
            return new Source(epoch,kind,id,revision,time,complete,rows,error,refresh,change);
        } catch(IllegalArgumentException errorValue) { throw new IOException("source values",errorValue); }
    }
    public static List<Chunk> encode(Source source) throws IOException {
        byte[] bytes=serialize(source); byte[] digest=digest(bytes);
        Receipt metadata=new Receipt(source.epoch,source.kind,source.snapshotId,source.revision,
            source.obtainedAtMillis,source.lastChangeRevision,source.complete,bytes.length,digest);
        int count=(bytes.length+CHUNK_BYTES-1)/CHUNK_BYTES;
        List<Chunk> chunks=new ArrayList<>(count);
        for(int i=0;i<count;i++)chunks.add(new Chunk(metadata,i,count,Arrays.copyOfRange(bytes,i*CHUNK_BYTES,Math.min(bytes.length,(i+1)*CHUNK_BYTES))));
        return Collections.unmodifiableList(chunks);
    }
    public static final class Chunk {
        public final int index,count;
        private final Receipt metadata;
        private final byte[] bytes;
        private Chunk(Receipt metadata,int index,int count,byte[] bytes) {
            this.metadata=metadata;this.index=index;this.count=count;this.bytes=bytes.clone();
        }
        public byte[] packet() throws IOException {
            BoundedOutput buffer=new BoundedOutput(MAX_PACKET);DataOutputStream out=new DataOutputStream(buffer);
            out.writeInt(CHUNK_MAGIC);metadata.write(out);out.writeInt(index);out.writeInt(count);
            out.writeInt(bytes.length);out.write(bytes);return buffer.bytes();
        }
        public byte[] data() { return bytes.clone(); }
        public static Chunk fromPacket(byte[] data) throws IOException {
            DataInputStream in=input(data,MAX_PACKET);
            if(in.readInt()!=CHUNK_MAGIC)throw new IOException("chunk schema");
            Receipt receipt=Receipt.read(in); int index=in.readInt(),count=in.readInt(),length=in.readInt();
            int expectedCount=(receipt.total+CHUNK_BYTES-1)/CHUNK_BYTES;
            if(count!=expectedCount||count>64||index<0||index>=count||length!=Math.min(CHUNK_BYTES,receipt.total-index*CHUNK_BYTES)
                    ||length!=in.available())throw new IOException("chunk bounds");
            byte[] bytes=new byte[length];in.readFully(bytes);end(in);return new Chunk(receipt,index,count,bytes);
        }
    }
    public static final class Receipt {
        public final String epoch,snapshotId;
        public final Kind kind;
        public final long revision,obtainedAtMillis,lastChangeRevision;
        public final boolean complete;
        private final int total;
        private final byte[] digest;
        private Receipt(String epoch,Kind kind,String id,long revision,long time,long change,boolean complete,int total,byte[] digest) {
            this.epoch=epoch;this.kind=kind;this.snapshotId=id;this.revision=revision;this.obtainedAtMillis=time;
            this.lastChangeRevision=change;this.complete=complete;this.total=total;this.digest=digest.clone();
        }
        private void write(DataOutputStream out)throws IOException {
            writeString(out,epoch,256);out.writeByte(kind.ordinal());writeString(out,snapshotId,256);
            out.writeLong(revision);out.writeLong(obtainedAtMillis);out.writeLong(lastChangeRevision);
            out.writeBoolean(complete);out.writeInt(total);out.write(digest);
        }
        private static Receipt read(DataInputStream in)throws IOException {
            String epoch=readString(in,256);Kind kind=readKind(in);String id=readString(in,256);
            long revision=in.readLong(),time=in.readLong(),change=in.readLong();boolean complete=readBoolean(in);int total=in.readInt();
            if(epoch.isEmpty()||id.isEmpty()||revision<0||time<0||change<revision||total<=0||total>MAX_BYTES)throw new IOException("metadata bounds");
            byte[] digest=new byte[32];in.readFully(digest);return new Receipt(epoch,kind,id,revision,time,change,complete,total,digest);
        }
        public byte[] packet()throws IOException {
            BoundedOutput buffer=new BoundedOutput(1024);DataOutputStream out=new DataOutputStream(buffer);
            out.writeInt(RECEIPT_MAGIC);write(out);return buffer.bytes();
        }
        public static Receipt fromPacket(byte[] bytes)throws IOException {
            DataInputStream in=input(bytes,1024);if(in.readInt()!=RECEIPT_MAGIC)throw new IOException("receipt schema");
            Receipt receipt=read(in);end(in);return receipt;
        }
        boolean same(Receipt other) {
            return other!=null&&kind==other.kind&&epoch.equals(other.epoch)&&snapshotId.equals(other.snapshotId)
                &&revision==other.revision&&obtainedAtMillis==other.obtainedAtMillis&&lastChangeRevision==other.lastChangeRevision
                &&complete==other.complete&&total==other.total&&MessageDigest.isEqual(digest,other.digest);
        }
        static Receipt of(Source source)throws IOException {return encode(source).get(0).metadata;}
        private boolean describes(Source source) {
            return kind==source.kind&&epoch.equals(source.epoch)&&snapshotId.equals(source.snapshotId)&&revision==source.revision
                &&obtainedAtMillis==source.obtainedAtMillis&&complete==source.complete&&lastChangeRevision==source.lastChangeRevision;
        }
    }
    public static final class Result {
        public final Status status;
        public final Source source;
        public final Receipt receipt;
        private Result(Status status,Source source,Receipt receipt) {this.status=status;this.source=source;this.receipt=receipt;}
    }
    public static final class Assembler {
        private String epoch;
        private final EnumMap<Kind,Assembly> pending=new EnumMap<>(Kind.class);
        private final EnumMap<Kind,Receipt> accepted=new EnumMap<>(Kind.class);
        public Assembler(String epoch) { this.epoch=FeishuSnapshot.required(epoch); }
        void restore(Receipt receipt) {
            if(receipt!=null&&epoch.equals(receipt.epoch))accepted.put(receipt.kind,receipt);
        }
        public interface Committer {boolean commit(Source source)throws IOException;}
        public Result accept(Chunk chunk,long now) {return accept(chunk,now,source->true);}
        public Result accept(Chunk chunk,long now,Committer committer) {
            if(chunk==null||now<0||!epoch.equals(chunk.metadata.epoch))return result(Status.REJECTED);
            Receipt receipt=chunk.metadata,previous=accepted.get(receipt.kind);
            if(receipt.same(previous))return new Result(Status.DUPLICATE,null,previous);
            if(previous!=null&&receipt.lastChangeRevision<=previous.lastChangeRevision)return result(Status.REJECTED);
            Assembly current=pending.get(receipt.kind);
            if(current!=null&&(now<current.created||now-current.created>=60000)) {
                pending.remove(receipt.kind);current=null;
            }
            if(chunk.index==0) {
                if(current!=null&&receipt.lastChangeRevision<current.metadata.lastChangeRevision)return result(Status.REJECTED);
                current=new Assembly(receipt,now);pending.put(receipt.kind,current);
            }
            if(current==null)return result(Status.REJECTED);
            if(!current.metadata.same(receipt)||chunk.index!=current.next) {
                pending.remove(receipt.kind);return result(Status.REJECTED);
            }
            current.bytes.write(chunk.bytes,0,chunk.bytes.length);current.next++;
            if(current.next<chunk.count)return result(Status.PENDING);
            pending.remove(receipt.kind);
            byte[] bytes=current.bytes.toByteArray();
            try {
                if(bytes.length!=receipt.total||!MessageDigest.isEqual(digest(bytes),receipt.digest))return result(Status.REJECTED);
                Source source=deserialize(bytes);if(!receipt.describes(source))return result(Status.REJECTED);
                if(!committer.commit(source))return result(Status.REJECTED);
                accepted.put(receipt.kind,receipt);return new Result(Status.APPLIED,source,receipt);
            } catch(IOException error) { return result(Status.REJECTED); }
        }
        public void invalidate(String epoch) { this.epoch=FeishuSnapshot.required(epoch);pending.clear();accepted.clear(); }
        private static Result result(Status status) { return new Result(status,null,null); }
        private static final class Assembly {
            final Receipt metadata;final long created;final ByteArrayOutputStream bytes=new ByteArrayOutputStream();int next;
            Assembly(Receipt metadata,long created) {this.metadata=metadata;this.created=created;}
        }
    }
    public static final class Retry {
        private String epoch;
        private final EnumMap<Kind,Pending> pending=new EnumMap<>(Kind.class);
        private final EnumMap<Kind,Long> acknowledged=new EnumMap<>(Kind.class);
        public Retry(String epoch) { this.epoch=FeishuSnapshot.required(epoch); }
        public void offer(Source source,long now) throws IOException {
            if(now<0||!epoch.equals(source.epoch)||source.lastChangeRevision<=acknowledged(source.kind))return;
            Pending previous=pending.get(source.kind);
            if(previous!=null&&source.lastChangeRevision<=previous.source.lastChangeRevision)return;
            pending.put(source.kind,new Pending(source,encode(source).get(0).metadata,now));
        }
        public List<Source> due(long now) {
            List<Source> result=new ArrayList<>(2);
            for(Pending value:pending.values())if(value.next>=0&&now>=value.next) {
                result.add(value.source);long delay=nextDelayMillis(value.attempt++);
                value.next=delay<0?-1:saturatingAdd(now,delay);
            }
            return Collections.unmodifiableList(result);
        }
        public static long nextDelayMillis(int attempt) { return attempt==0?5000:attempt==1?15000:attempt==2?60000:-1; }
        public Source pending(Kind kind) { Pending value=pending.get(kind);return value==null?null:value.source; }
        public long acknowledged(Kind kind) { Long revision=acknowledged.get(kind);return revision==null?-1:revision; }
        public boolean acknowledge(Receipt receipt) {
            if(receipt==null||!epoch.equals(receipt.epoch))return false;
            Pending value=pending.get(receipt.kind);if(value==null||!value.receipt.same(receipt))return false;
            acknowledged.put(receipt.kind,receipt.lastChangeRevision);pending.remove(receipt.kind);return true;
        }
        public void invalidate(String epoch) {this.epoch=FeishuSnapshot.required(epoch);pending.clear();acknowledged.clear();}
        public void resume(Kind kind,long now) {Pending value=pending.get(kind);if(value!=null&&now>=0){value.attempt=0;value.next=now;}}
        long deadline() {
            long next=Long.MAX_VALUE;for(Pending value:pending.values())if(value.next>=0)next=Math.min(next,value.next);return next;
        }
        private static final class Pending {
            final Source source;final Receipt receipt;long next;int attempt;
            Pending(Source source,Receipt receipt,long now) {this.source=source;this.receipt=receipt;this.next=now;}
        }
    }
    private static long saturatingAdd(long a,long b) { return a>Long.MAX_VALUE-b?Long.MAX_VALUE:a+b; }
    private static byte[] digest(byte[] data)throws IOException {
        try {return MessageDigest.getInstance("SHA-256").digest(data);}catch(NoSuchAlgorithmException e){throw new IOException("digest unavailable",e);}
    }
    private static Kind readKind(DataInputStream in)throws IOException {
        int value=in.readUnsignedByte();if(value>=Kind.values().length)throw new IOException("source kind");return Kind.values()[value];
    }
    private static boolean readBoolean(DataInputStream in)throws IOException {
        int value=in.readUnsignedByte();if(value>1)throw new IOException("boolean value");return value==1;
    }
    static DataInputStream input(byte[] bytes,int max)throws IOException {
        if(bytes==null||bytes.length>max)throw new IOException("payload bounds");return new DataInputStream(new ByteArrayInputStream(bytes));
    }
    static void end(DataInputStream in)throws IOException {if(in.available()!=0)throw new IOException("trailing bytes");}
    static void writeString(DataOutputStream out,String value,int max)throws IOException {
        if(value==null||value.length()>max)throw new IOException("text bounds");
        ByteBuffer encoded=StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value));
        if(encoded.remaining()>max)throw new IOException("text bounds");
        out.writeInt(encoded.remaining());byte[] bytes=new byte[encoded.remaining()];encoded.get(bytes);out.write(bytes);
    }
    static String readString(DataInputStream in,int max)throws IOException {
        int length=in.readInt();if(length<0||length>max||length>in.available())throw new IOException("text bounds");
        byte[] bytes=new byte[length];in.readFully(bytes);
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
    }
    private static final class BoundedOutput extends OutputStream {
        private final ByteArrayOutputStream buffer=new ByteArrayOutputStream();private final int max;
        BoundedOutput(int max) {this.max=max;}
        @Override public void write(int value)throws IOException {check(1);buffer.write(value);}
        @Override public void write(byte[] bytes,int offset,int length)throws IOException {check(length);buffer.write(bytes,offset,length);}
        private void check(int length)throws IOException {if(length<0||length>max-buffer.size())throw new IOException("payload bounds");}
        byte[] bytes() {return buffer.toByteArray();}
    }
}
