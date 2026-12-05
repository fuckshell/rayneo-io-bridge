package com.zeyu.rayneo.amapbridge;

import android.app.*;
import android.os.*;
import android.widget.*;
import java.lang.ref.WeakReference;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import de.robv.android.xposed.*;
import static com.zeyu.rayneo.amapbridge.FeishuDashboardPolicy.*;
import static com.zeyu.rayneo.amapbridge.FeishuSnapshot.*;

/** Uses the installed original card publisher; does not own an additional BLE receiver. */
public final class FeishuDashboardHook {
    private static final String PREFIX="com.turboio.addon.";
    private static ClassLoader loader;
    private static FeishuHostContract contract;
    private static final FeishuHookTransaction.Gate installation=new FeishuHookTransaction.Gate();
    private static Handler main;
    private static FeishuAndroidChannel channel;
    private static FeishuBackgroundRefresh backgroundRefresh;
    private static FeishuDashboardPolicy policy;
    private static State state=new State("not-synchronized",null,null);
    private static List<Map<String,Object>> documents=Collections.emptyList();
    private static Action active;
    private static FeishuTransportSession session;
    private static String lease="",status="等待飞书同步";
    private static Map<String,Object> inspected;
    private static boolean starting,rejected,initialized;
    private static Activity hostActivity;
    private static boolean hostRetryScheduled,tickStarted;
    private static int hostAttempts;
    private static WeakReference<TextView> statusView=new WeakReference<>(null);
    private static WeakReference<Dialog> statusDialog=new WeakReference<>(null);
    private static final ThreadLocal<Integer> opening=new ThreadLocal<>();
    private FeishuDashboardHook(){}

    public static synchronized void install(ClassLoader hostLoader)throws Exception {
        if(installation.ready())return;
        FeishuHostContract resolved=FeishuHostContract.resolve(hostLoader);
        List<java.util.concurrent.Callable<Runnable>> hooks=new ArrayList<>();
        add(hooks,resolved,"TurboAddon.install",new XC_MethodHook(){
            protected void afterHookedMethod(MethodHookParam p){if(installation.ready()&&!p.hasThrowable()){
                if(main==null)main=new Handler(Looper.getMainLooper());
                main.post(()->initialize((Activity)p.args[0]));
            }}
        });
        add(hooks,resolved,"CardTransport.query",new XC_MethodHook(){
            protected void beforeHookedMethod(MethodHookParam p){
                if(!installation.ready())return;
                if(!starting||active==null)return;
                try {String owner=(String)field("CardTransport","owner"),peer=(String)field("CardTransport","peer");
                    if(owner.isEmpty()||!active.peer.equals(peer)||!lease.isEmpty())return;
                    lease=owner;if(session!=null)session.bind(owner,peer);
                }catch(Exception e){log("lease-observation-failed");}
            }
        });
        add(hooks,resolved,"CardTransport.event",new XC_MethodHook(){
            protected void beforeHookedMethod(MethodHookParam p){if(installation.ready())observe((String)p.args[0],(byte[])p.args[1]);}
        });
        add(hooks,resolved,"CardTransport.end",new XC_MethodHook(){
            protected void beforeHookedMethod(MethodHookParam p){if(installation.ready())finishOwned();}
        });
        add(hooks,resolved,"CardUI.show",new XC_MethodHook(){
            protected void beforeHookedMethod(MethodHookParam p){if(!installation.ready())return;Integer n=opening.get();opening.set(n==null?1:n+1);}
            protected void afterHookedMethod(MethodHookParam p){if(!installation.ready())return;Integer n=opening.get();if(n==null||n<=1)opening.remove();else opening.set(n-1);refresh();}
        });
        add(hooks,resolved,"EditorialUI$Screen.new",new XC_MethodHook(){
            protected void afterHookedMethod(MethodHookParam p){
                if(!installation.ready())return;
                if(p.hasThrowable()||opening.get()==null||p.args.length!=2||!"仪表盘".equals(p.args[1]))return;
                try {Activity a=(Activity)p.args[0];TextView view=new TextView(a);view.setTextSize(14);view.setTextColor(0xffdbf67a);
                    ((LinearLayout)instanceField(p.thisObject,"body")).addView(view,0);
                    statusView=new WeakReference<>(view);statusDialog=new WeakReference<>((Dialog)instanceField(p.thisObject,"dialog"));updateStatus();
                }catch(Exception e){log("status-view-unavailable");}
            }
        });
        installation.install(hooks,()->{loader=hostLoader;contract=resolved;});
    }
    private static void add(List<java.util.concurrent.Callable<Runnable>> hooks,FeishuHostContract resolved,String member,XC_MethodHook callback) {
        hooks.add(()->{XC_MethodHook.Unhook hook=XposedBridge.hookMethod(resolved.member(member),callback);return hook::unhook;});
    }
    private static void initialize(Activity activity) {
        if(activity==null)return;
        hostActivity=activity;
        if(initialized&&channel!=null&&!channel.isClosed()&&channel.failure().isEmpty())return;
        if(channel!=null&&(channel.isClosed()||!channel.failure().isEmpty())){
            channel.close();channel=null;initialized=false;
        }
        if(initialized)return;
        try {
            call("CardTransport","init",new Class<?>[0]);
            policy=new FeishuDashboardPolicy(ZoneId.systemDefault());
            channel=FeishuAndroidChannel.install(activity.getApplicationContext(),"host",new FeishuChannel.Listener(){
                public void onSource(Source source){main.post(()->{state=FeishuPolicy.apply(state,source);offer();if(backgroundRefresh!=null)backgroundRefresh.received(source.kind);log("received "+source.kind+" count="+source.entries.size()+" complete="+source.complete);});}
                public void onInvalidation(String epoch){main.post(()->{state=FeishuPolicy.invalidate(state,epoch);policy.invalidate(epoch,System.currentTimeMillis(),now());offer();});}
                public void onRefresh(String epoch,String id){}
            });
            initialized=true;hostAttempts=0;hostRetryScheduled=false;offer();refresh();
            if(backgroundRefresh==null){backgroundRefresh=new FeishuBackgroundRefresh(activity.getApplicationContext(),main,FeishuDashboardHook::refresh,FeishuDashboardHook::log);backgroundRefresh.start();}
            if(!tickStarted){tickStarted=true;main.post(tick);}
            log("host-ready");
        }catch(Exception|LinkageError e){status="飞书接口未加载："+e.getClass().getSimpleName();updateStatus();log("host-initialization-failed "+e.getClass().getSimpleName());}
        if(!initialized)scheduleHostRetry();
    }
    private static void scheduleHostRetry(){
        if(hostRetryScheduled||hostActivity==null||main==null)return;
        hostRetryScheduled=true;
        final int attempt=hostAttempts++;
        main.postDelayed(()->{hostRetryScheduled=false;initialize(hostActivity);},FeishuRetryPolicy.delayMillis(attempt));
        log("host-retry-scheduled attempt="+attempt);
    }
    private static void offer() {
        long wall=System.currentTimeMillis();documents=FeishuCards.render(state,wall,ZoneId.systemDefault());
        policy.offer(state,wall,now());updateStatus();
    }
    private static final Runnable tick=new Runnable(){public void run(){
        try {
            if(hostActivity!=null&&(channel==null||channel.isClosed()||!channel.failure().isEmpty()))initialize(hostActivity);
            long wall=System.currentTimeMillis();
            documents=FeishuCards.render(state,wall,ZoneId.systemDefault());
            policy.advanceTime(wall);
            String peer=String.valueOf(call("NativeTransfer","connected",new Class<?>[0]));
            boolean busy=Boolean.TRUE.equals(call("NativeTransfer","busy",new Class<?>[0]))||Boolean.TRUE.equals(call("CardTransport","busy",new Class<?>[0]));
            Action action=policy.tick(now(),!peer.isEmpty(),busy,peer);
            if(action.kind!=ActionKind.NONE)begin(action);
            updateStatus();
        }catch(Exception|LinkageError e){log("transport-check-failed");}
        finally{if(main!=null)main.postDelayed(this,1000);}
    }};
    private static void begin(Action action) {
        active=action;lease="";inspected=null;session=null;rejected=false;
        try {
            if(action.kind==ActionKind.PUBLISH)session=new FeishuTransportSession(action.cardId,expected(action.document));
            starting=true;
            if(action.kind==ActionKind.INSPECT)call("CardTransport","inspect",new Class<?>[0]);
            else call("CardTransport","publish",new Class<?>[]{Map.class,boolean.class},action.document,false);
            if(active==action&&lease.isEmpty())failed(action,Outcome.FAILED);
        }catch(Exception|LinkageError e){if(active==action)failed(action,lease.isEmpty()?Outcome.FAILED:Outcome.UNKNOWN);}
        finally{starting=false;}
    }
    @SuppressWarnings("unchecked") private static void observe(String peer,byte[] bytes) {
        if(active==null||lease.isEmpty())return;
        try {
            if(!lease.equals(field("CardTransport","owner"))||!active.peer.equals(peer))return;
            Object reply=call("CardEnvelope","reply",new Class<?>[]{byte[].class},bytes);if(reply==null)return;
            long sequence=((Number)instanceField(reply,"sequence")).longValue();
            long current=((Number)field("CardTransport","sequence")).longValue();
            if(sequence!=current||!peer.equals(call("NativeTransfer","connected",new Class<?>[0])))return;
            if(session!=null){session.expect(current);if(!session.accepts(lease,peer,sequence))return;}
            Map<String,Object> json=(Map<String,Object>)instanceField(reply,"json");String step=(String)field("CardTransport","step");
            if("before".equals(step)) {
                Map<String,Object> config=normalize((Map<String,Object>)call("CardTransport","config",new Class<?>[]{Map.class},json));
                if(active.kind==ActionKind.INSPECT)inspected=config;else session.before(config);
            }else if("install".equals(step)&&session!=null) {
                Object code=json.get("code");if(!(code instanceof Number))return;
                int value=((Number)code).intValue();session.ack(value);rejected=value!=0;
            }else if("verify-install".equals(step)&&session!=null) {
                session.after(normalize((Map<String,Object>)call("CardTransport","config",new Class<?>[]{Map.class},json)));
            }
        }catch(Exception|LinkageError e){log("reply-not-verified");}
    }
    private static void finishOwned() {
        if(active==null||lease.isEmpty())return;
        try {
            if(!lease.equals(field("CardTransport","owner")))return;
            Action done=active;FeishuTransportSession evidence=session;Map<String,Object> read=inspected;
            boolean mutated=Boolean.TRUE.equals(field("CardTransport","mutated"));
            clear();
            // Original end releases the lease first; completion cannot race its cleanup.
            if(done.kind==ActionKind.INSPECT&&read!=null) {
                Map<String,String> matched=new HashMap<>();
                Set<String> metadata=new HashSet<>();
                for(Map<String,Object> doc:documents) {
                    Map<String,Object> row=expected(doc);String id=(String)doc.get("id");
                    if(FeishuTransportSession.matches(read,row))matched.put(id,FeishuDashboardPolicy.fingerprint(doc));
                    if(FeishuCardEvidence.metadataMatches(read,row))metadata.add(id);
                }
                main.post(()->{policy.reconcile(done,matched,metadata,true,now());status=matched.size()==2?"飞书卡片已回读确认":"已回读目录，镜片正文待确认";
                    updateStatus();log("inspect-directory metadata="+metadata.size()+" content="+matched.size());});
            }else if(evidence!=null&&evidence.verified()) {
                main.post(()->{policy.complete(done,Outcome.VERIFIED,new Proof(done.token,done.peer,done.cardId,true,true,true),now());
                    status="飞书卡片已安装并回读确认";updateStatus();log("installed-verified "+done.cardId);});
            }else if(evidence!=null&&evidence.installed()) {
                main.post(()->{policy.complete(done,Outcome.INSTALLED,new Proof(done.token,done.peer,done.cardId,true,false,true,true),now());
                    status="已安装，镜片正文待确认";updateStatus();log("installed-directory "+done.cardId);});
            }else {
                Outcome outcome=mutated&&!rejected?Outcome.UNKNOWN:Outcome.FAILED;
                main.post(()->{policy.complete(done,outcome,null,now());status=outcome==Outcome.UNKNOWN?"修改结果待回读确认":"等待空闲后发送";updateStatus();log("transport-"+outcome);});
            }
        }catch(Exception|LinkageError e){Action done=active;if(done!=null){clear();main.post(()->policy.complete(done,Outcome.UNKNOWN,null,now()));}log("end-evidence-failed");}
    }
    private static void failed(Action action,Outcome outcome){clear();policy.complete(action,outcome,null,now());status="等待眼镜连接或传输空闲";log("acquire-failed");}
    private static void clear(){active=null;session=null;lease="";inspected=null;}
    @SuppressWarnings("unchecked") private static Map<String,Object> expected(Map<String,Object> document)throws Exception {
        Class<?> icons=Class.forName(PREFIX+"CardCodec$Icons",false,loader);
        Object textOnly=Proxy.newProxyInstance(loader,new Class<?>[]{icons},(p,m,args)->{throw new IllegalArgumentException("text-only card");});
        Map<String,Object> install=(Map<String,Object>)call("CardCodec","install",new Class<?>[]{Map.class,icons},document,textOnly);
        return normalizeRow((Map<String,Object>)((Map<?,?>)install.get("payload")).get("data"));
    }
    @SuppressWarnings("unchecked") private static Map<String,Object> normalize(Map<String,Object> config)throws Exception {
        Map<String,Object> copy=new TreeMap<>(config);List<Object> rows=new ArrayList<>();
        for(Object row:(List<?>)config.get("widgets_v2"))rows.add(normalizeRow((Map<String,Object>)row));copy.put("widgets_v2",rows);return copy;
    }
    private static Map<String,Object> normalizeRow(Map<String,Object> row)throws Exception {
        return FeishuDashboardConfig.normalizeRow(row,text->{
            try {return call("BoundedJson","read",new Class<?>[]{byte[].class},text.getBytes(StandardCharsets.UTF_8));}
            catch(Exception e){throw new IllegalArgumentException("invalid A2UI extras",e);}
        });
    }
    private static void refresh(){if(channel!=null)channel.requestRefresh(state.epoch,UUID.randomUUID().toString());}
    private static void updateStatus() {
        TextView view=statusView.get();Dialog dialog=statusDialog.get();if(view==null||dialog==null||!dialog.isShowing())return;
        view.setText("飞书日程 · "+sourceStatus(state.calendar)+"\n飞书待办 · "+sourceStatus(state.tasks)+"\n"+status+
            (policy!=null&&policy.needsAccountClear()?"\n旧账号镜片内容尚待清除":""));
    }
    private static String sourceStatus(Source source) {
        if(source==null)return "未同步";
        String time=source.obtainedAtMillis>0?DateTimeFormatter.ofPattern("MM-dd HH:mm").format(Instant.ofEpochMilli(source.obtainedAtMillis).atZone(ZoneId.systemDefault())):"";
        return source.entries.size()+" 条 · "+time+(source.error.isEmpty()?"":" · "+source.error)+(source.needsRefresh?" · 待刷新":"");
    }
    private static long now(){return SystemClock.elapsedRealtime();}
    private static Method method(String type,String name,Class<?>... args)throws Exception {return (Method)contract.member(type+"."+name);}
    private static Object call(String type,String name,Class<?>[] args,Object... values)throws Exception{return method(type,name,args).invoke(null,values);}
    private static Object field(String type,String name)throws Exception {return ((Field)contract.member(type+"."+name)).get(null);}
    private static Object instanceField(Object value,String name)throws Exception {
        String type=name.equals("sequence")||name.equals("json")?"CardEnvelope$Reply":"EditorialUI$Screen";
        return ((Field)contract.member(type+"."+name)).get(value);
    }
    private static void log(String text){XposedBridge.log("FeishuDashboard: "+text);}
}
