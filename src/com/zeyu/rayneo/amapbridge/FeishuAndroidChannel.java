package com.zeyu.rayneo.amapbridge;
import android.app.BroadcastOptions;
import android.content.*;
import android.os.*;
import android.system.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static com.zeyu.rayneo.amapbridge.FeishuSnapshot.*;
public final class FeishuAndroidChannel implements AutoCloseable {
    public static final String ACTION="com.zeyu.rayneo.FEISHU_V1";
    private static final Map<Context,FeishuAndroidChannel> INSTALLED=new IdentityHashMap<>();
    private final Context context;
    private final FeishuChannel.Peer peer;
    private final HandlerThread thread;
    private final Handler worker;
    private final AtomicBoolean closed=new AtomicBoolean();
    private final EnumMap<Kind,Source> offered=new EnumMap<>(Kind.class);
    private final BroadcastReceiver receiver;
    private FeishuChannel.Endpoint endpoint;
    private String pendingEpoch,refreshEpoch,refreshId;
    private boolean pumpQueued,registered;
    private volatile String failure="";
    private final Runnable wake=()->runSafely(()->endpoint.tick(SystemClock.elapsedRealtime()));
    private final Runnable pump=this::drain;

    public static synchronized FeishuAndroidChannel install(Context context,String role,FeishuChannel.Listener listener)throws IOException {
        if(context==null||listener==null||Build.VERSION.SDK_INT<34)throw new IOException("unsupported channel context/platform");
        Context app=context.getApplicationContext();if(app==null)app=context;
        boolean producer="producer".equals(role);
        if(!producer&&!"host".equals(role))throw new IOException("channel role");
        String own=producer?"com.ss.android.lark":"com.rayneo.venus.pub";
        if(!own.equals(app.getPackageName())||android.os.Process.myUid()<10000||android.os.Process.myUid()>=100000)
            throw new IOException("channel package/user");
        FeishuAndroidChannel existing=INSTALLED.get(app);if(existing!=null&&!existing.closed.get())return existing;
        FeishuChannel.Peer peer=readPeer(app,producer?"com.rayneo.venus.pub":"com.ss.android.lark");
        File directory=app.getDir("feishu-dashboard-v1",Context.MODE_PRIVATE);
        try {
            StructStat stat=Os.lstat(directory.getPath());
            if(stat.st_uid!=android.os.Process.myUid()||(stat.st_mode&0170000)!=0040000)
                throw new IOException("private directory identity");
            // Android getDir creates 0771 directories; protect only our own storage.
            if((stat.st_mode&07777)!=0700)Os.chmod(directory.getPath(),0700);
            checkStat(Os.lstat(directory.getPath()),0040000,0700);
        }catch(ErrnoException e){throw new IOException("private directory unavailable",e);}
        FeishuAndroidChannel channel=new FeishuAndroidChannel(app,producer,peer,directory,listener);
        INSTALLED.put(app,channel);return channel;
    }
    private FeishuAndroidChannel(Context app,boolean producer,FeishuChannel.Peer peer,File directory,FeishuChannel.Listener listener)throws IOException {
        this.context=app;this.peer=peer;thread=new HandlerThread("feishu-local-channel");thread.start();worker=new Handler(thread.getLooper());
        receiver=new BroadcastReceiver(){public void onReceive(Context c,Intent intent) {
            if(closed.get()||endpoint==null||intent==null||!ACTION.equals(intent.getAction()))return;
            try {
                int uid=getSentFromUid();String pkg=getSentFromPackage();
                String[] packages=context.getPackageManager().getPackagesForUid(uid);
                int previousUid=peer.uid;
                if(!peer.rebindAuthenticatedSender(uid,pkg,packages))return;
                if(previousUid!=uid)android.util.Log.i("FeishuDashboard","peer-rebound "+pkg+" "+previousUid+" -> "+uid);
                String operation=intent.getStringExtra("operation");byte[] bytes=intent.getByteArrayExtra("payload");
                if(operation==null||bytes==null||bytes.length>FeishuWire.MAX_PACKET)return;
                endpoint.receive(uid,pkg,packages,operation,bytes,SystemClock.elapsedRealtime());schedule();
            }catch(RuntimeException e){failure="receive-failed";}
        }};
        try {context.registerReceiver(receiver,new IntentFilter(ACTION),null,worker,Context.RECEIVER_EXPORTED);registered=true;}
        catch(RuntimeException e){close();throw new IOException("receiver registration failed",e);}
        worker.post(()->{
            if(closed.get())return;
            try {
                FeishuChannel.Store store=new FeishuChannel.Store(directory,(descriptor,writing)->{
                    try {if(writing)Os.fchmod(descriptor,0600);checkStat(Os.fstat(descriptor),0100000,0600);}
                    catch(ErrnoException e){throw new IOException("private file permissions",e);}
                });
                endpoint=new FeishuChannel.Endpoint(producer,peer,store,this::emit,new FeishuChannel.Listener(){
                    public void onSource(Source source){notifySafely(()->listener.onSource(source));}
                    public void onInvalidation(String epoch){notifySafely(()->listener.onInvalidation(epoch));}
                    public void onRefresh(String epoch,String id){notifySafely(()->listener.onRefresh(epoch,id));}
                });
                if(!producer) {
                    State restored=endpoint.state();
                    notifySafely(()->listener.onInvalidation(restored.epoch));
                    for(Source source:new Source[]{restored.calendar,restored.tasks})
                        if(source!=null)notifySafely(()->listener.onSource(source));
                }
                schedule();
            }catch(IOException|RuntimeException e){failure="storage-initialization-failed";close();}
        });
    }
    public void send(Source source) {
        if(source==null)return;
        try {FeishuWire.serialize(source);}catch(IOException e){failure="snapshot-bounds";return;}
        synchronized(this){if(closed.get())return;Source old=offered.get(source.kind);
            if(old==null||source.lastChangeRevision>old.lastChangeRevision)offered.put(source.kind,source);queuePump();}
    }
    public synchronized void invalidate(String epoch) {
        if(closed.get())return;
        if(epoch==null||epoch.isEmpty()||epoch.length()>256){failure="epoch-bounds";return;}
        pendingEpoch=epoch;offered.clear();refreshEpoch=null;refreshId=null;queuePump();
    }
    public synchronized void requestRefresh(String epoch,String id) {
        if(closed.get())return;
        if(epoch==null||id==null||epoch.isEmpty()||id.isEmpty()||epoch.length()>256||id.length()>256){failure="refresh-bounds";return;}
        refreshEpoch=epoch;refreshId=id;queuePump();
    }
    public String failure(){return failure;}
    public boolean isClosed(){return closed.get();}
    private void queuePump(){if(!pumpQueued){pumpQueued=true;worker.post(pump);}}
    private void drain() {
        String epoch,refresh,request;List<Source> sources;
        synchronized(this){pumpQueued=false;epoch=pendingEpoch;pendingEpoch=null;refresh=refreshEpoch;request=refreshId;
            refreshEpoch=null;refreshId=null;sources=new ArrayList<>(offered.values());offered.clear();}
        if(closed.get()||endpoint==null)return;
        long now=SystemClock.elapsedRealtime();
        if(epoch!=null)runSafely(()->endpoint.invalidate(epoch,now));
        for(Source source:sources)runSafely(()->endpoint.send(source,now));
        if(refresh!=null)runSafely(()->endpoint.requestRefresh(refresh,request,now));
    }
    private void emit(String destination,String operation,byte[] bytes)throws IOException {
        if(closed.get()||!peer.packageName.equals(destination)||bytes==null||bytes.length>FeishuWire.MAX_PACKET)throw new IOException("outbound channel bounds");
        // A normal dynamic broadcast is deferred while Android freezes a cached app.
        // Keep OS sender identity checks; only change delivery scheduling.
        try {context.sendBroadcast(new Intent(ACTION).setPackage(destination).addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            .putExtra("operation",operation).putExtra("payload",bytes),
            null,BroadcastOptions.makeBasic().setShareIdentityEnabled(true)
                .setDeferralPolicy(BroadcastOptions.DEFERRAL_POLICY_NONE).toBundle());}
        catch(RuntimeException e){throw new IOException("broadcast failed",e);}
    }
    private void schedule() {
        worker.removeCallbacks(wake);if(closed.get()||endpoint==null)return;
        long deadline=endpoint.deadline();if(deadline!=Long.MAX_VALUE)worker.postDelayed(wake,Math.max(0,deadline-SystemClock.elapsedRealtime()));
    }
    private interface Operation {void run()throws IOException;}
    private void runSafely(Operation operation) {
        if(closed.get()||endpoint==null)return;
        try {operation.run();}catch(IOException|RuntimeException e){failure="channel-operation-failed";}finally{schedule();}
    }
    private void notifySafely(Runnable callback){try{callback.run();}catch(RuntimeException e){failure="channel-listener-failed";}}
    public void close() {
        if(!closed.compareAndSet(false,true))return;
        worker.removeCallbacksAndMessages(null);
        if(registered){try{context.unregisterReceiver(receiver);}catch(RuntimeException ignored){}registered=false;}
        synchronized(this){offered.clear();pendingEpoch=null;refreshEpoch=null;refreshId=null;}
        thread.quitSafely();
        synchronized(FeishuAndroidChannel.class){if(INSTALLED.get(context)==this)INSTALLED.remove(context);}
    }
    private static FeishuChannel.Peer readPeer(Context context,String expected)throws IOException {
        File file=new File(context.getFilesDir(),"feishu-peer-v1");
        try {StructStat stat=Os.lstat(file.getPath());checkStat(stat,0100000,0600);if(stat.st_size<=0||stat.st_size>256)throw new IOException("peer bounds");}
        catch(ErrnoException e){throw new IOException("peer provision unavailable",e);}
        byte[] bytes;
        try(FileInputStream input=new FileInputStream(file);ByteArrayOutputStream buffer=new ByteArrayOutputStream()) {
            try{checkStat(Os.fstat(input.getFD()),0100000,0600);}catch(ErrnoException e){throw new IOException("peer file identity",e);}
            int value;while((value=input.read())!=-1){if(buffer.size()>=256)throw new IOException("peer bounds");buffer.write(value);}bytes=buffer.toByteArray();
        }
        String text=new String(bytes,java.nio.charset.StandardCharsets.US_ASCII);String[] fields=text.split("\n",-1);
        if(fields.length!=4||!fields[0].equals("1")||!fields[1].equals(expected)||!fields[3].isEmpty()||!fields[2].matches("[1-9][0-9]{4}"))throw new IOException("peer schema");
        int uid=Integer.parseInt(fields[2]);
        try {
            uid=context.getPackageManager().getApplicationInfo(expected,0).uid;
            if(!TrustedSender.matches(expected,uid,expected,context.getPackageManager().getPackagesForUid(uid)))
                throw new IOException("peer package identity");
        }catch(android.content.pm.PackageManager.NameNotFoundException ignored){
            // A stale provision must not prevent receiving the explicit peer
            // handshake. Every received packet still requires OS identity.
        }
        android.util.Log.i("FeishuDashboard","peer-resolved "+expected+" provisioned="+fields[2]+" current="+uid);
        return new FeishuChannel.Peer(expected,uid);
    }
    private static void checkStat(StructStat stat,int type,int permissions)throws IOException {
        if(stat.st_uid!=android.os.Process.myUid()||(stat.st_mode&0170000)!=type||(stat.st_mode&07777)!=permissions)
            throw new IOException("private owner/mode");
    }
}
