package com.zeyu.rayneo.amapbridge;

import java.lang.reflect.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.function.BiPredicate;
import static com.zeyu.rayneo.amapbridge.FeishuSnapshot.*;

/** Read-only suspend/reflection adapter; all result delivery is serialized by the caller. */
public final class FeishuReadPort implements FeishuAcquisition.ReadPort {
    public static final class Account {
        public final String epoch,user,tenant;
        public Account(String epoch,String user,String tenant){this.epoch=required(epoch);this.user=required(user);this.tenant=required(tenant);}
    }
    private final ClassLoader loader;
    private final Supplier<Account> accounts;
    private final Supplier<Object> tasks,calendars;
    private final Executor executor;
    private final BiPredicate<String,String> verifiedTasks;
    public FeishuReadPort(ClassLoader loader,Supplier<Account> accounts,Supplier<Object> tasks,
            Supplier<Object> calendars,Executor executor,boolean verifiedTasks) {
        this(loader,accounts,tasks,calendars,executor,(user,tenant)->verifiedTasks);
    }
    public FeishuReadPort(ClassLoader loader,Supplier<Account> accounts,Supplier<Object> tasks,
            Supplier<Object> calendars,Executor executor,BiPredicate<String,String> verifiedTasks) {
        this.loader=Objects.requireNonNull(loader);this.accounts=Objects.requireNonNull(accounts);
        this.tasks=Objects.requireNonNull(tasks);this.calendars=Objects.requireNonNull(calendars);
        this.executor=Objects.requireNonNull(executor);this.verifiedTasks=Objects.requireNonNull(verifiedTasks);
    }
    public FeishuAcquisition.Cancel readAssignedTasks(String epoch,String token,FeishuAcquisition.Result result) {
        Read read=new Read(epoch,result);
        if(token==null||!token.isEmpty()){read.fail(FeishuAcquisition.Error.PAGINATION);return read;}
        try {
            read.checkAccount();
            if(!verifiedTasks.test(read.account.user,read.account.tenant)){read.fail(FeishuAcquisition.Error.INCOMPLETE);return read;}
            Class<?> continuation=type("kotlin.coroutines.Continuation");
            Object context=type("kotlin.coroutines.EmptyCoroutineContext").getField("INSTANCE").get(null);
            Object proxy=Proxy.newProxyInstance(loader,new Class<?>[]{continuation},(p,m,args)->{
                if(m.getDeclaringClass()==Object.class)return objectMethod(p,m,args);
                if("getContext".equals(m.getName()))return context;
                if("resumeWith".equals(m.getName())){taskResult(read,args[0]);return null;}
                throw new UnsupportedOperationException();
            });
            Object returned=invoke(tasks.get(),"b",new Class<?>[]{continuation},proxy);
            Object suspended=type("kotlin.coroutines.intrinsics.IntrinsicsKt").getMethod("getCOROUTINE_SUSPENDED").invoke(null);
            if(returned!=suspended)taskResult(read,returned);
        }catch(Exception|LinkageError failure){read.fail(FeishuAcquisition.Error.UNAVAILABLE);}
        return read;
    }
    private void taskResult(Read read,Object returned) {
        read.finish(()->{
            if(!verifiedTasks.test(read.account.user,read.account.tenant))throw new IllegalStateException("task scope revoked");
            if(returned==null||returned.getClass().getName().equals("kotlin.Result$Failure"))throw new IllegalArgumentException("failed task read");
            Object response=invoke(returned,"a",new Class<?>[0]);
            List<?> rows=rows(field(response,"tasks"));List<TaskInput> inputs=new ArrayList<>();
            for(Object row:rows)inputs.add(FeishuMapping.task(row));
            return FeishuPolicy.tasks(read.account.user,inputs);
        });
    }
    public FeishuAcquisition.Cancel readCalendar(String epoch,long start,long end,TimeZone zone,FeishuAcquisition.Result result) {
        Read read=new Read(epoch,result);
        try {
            read.checkAccount();Object model=calendars.get();
            if(model==null||zone==null||start<0||end<=start)throw new IllegalArgumentException("calendar unavailable");
            Object service=declaredField(model,"b");
            AtomicBoolean visibilityDone=new AtomicBoolean();
            Object success=function(response->{
                if(!visibilityDone.compareAndSet(false,true))return;
                executor.execute(()->{
                    if(read.canceled.get()||read.done.get())return;
                    try {
                        read.checkAccount();
                        Object value=field(response,"calendars");
                        if(!(value instanceof Map)||((Map<?,?>)value).size()>10000)throw new IllegalArgumentException("calendar scope");
                        Set<String> visible=new HashSet<>();
                        for(Map.Entry<?,?> entry:((Map<?,?>)value).entrySet()) {
                            if(!(entry.getKey() instanceof String))throw new IllegalArgumentException("calendar identity");
                            if(Boolean.TRUE.equals(field(entry.getValue(),"is_visible")))visible.add((String)entry.getKey());
                        }
                        Object request=invoke(service,"j",new Class<?>[]{long.class,long.class,TimeZone.class},start,end,zone);
                        Object ok=function(data->read.finish(()->{
                            List<CalendarInput> inputs=new ArrayList<>();
                            for(Object row:rows(field(data,"instances")))inputs.add(FeishuMapping.calendar(row,visible));
                            ZoneId id=zone.toZoneId();
                            LocalDate from=Instant.ofEpochSecond(start).atZone(id).toLocalDate();
                            LocalDate to=Instant.ofEpochSecond(end).atZone(id).toLocalDate();
                            return FeishuPolicy.calendar(read.account.user,inputs,id,from,to);
                        }));
                        Object error=function(ignored->read.fail(FeishuAcquisition.Error.UNAVAILABLE));
                        Object disposable=invoke(request,"m",new Class<?>[]{type("kotlin.jvm.functions.Function1"),type("kotlin.jvm.functions.Function1")},ok,error);
                        read.track(disposable);
                    }catch(Exception|LinkageError e){read.fail(FeishuAcquisition.Error.UNAVAILABLE);}
                });
            });
            Object error=function(value->{if(visibilityDone.compareAndSet(false,true))read.fail(FeishuAcquisition.Error.UNAVAILABLE);});
            // s0 launches in CalendarAppLifecycle's coroutine scope. A canceled
            // scope never invokes either callback after the app backgrounds.
            // d() is the same read-only GET_ALL_CALENDARS request without that scope.
            Object membership=invoke(service,"d",new Class<?>[0]);
            read.track(invoke(membership,"m",new Class<?>[]{type("kotlin.jvm.functions.Function1"),type("kotlin.jvm.functions.Function1")},success,error));
        }catch(Exception|LinkageError failure){read.fail(FeishuAcquisition.Error.UNAVAILABLE);}
        return read;
    }
    private interface Value {void accept(Object value);}
    private Object function(Value callback)throws ReflectiveOperationException {
        Object unit=type("kotlin.Unit").getField("INSTANCE").get(null);
        return Proxy.newProxyInstance(loader,new Class<?>[]{type("kotlin.jvm.functions.Function1")},(p,m,args)->{
            if(m.getDeclaringClass()==Object.class)return objectMethod(p,m,args);
            if(!"invoke".equals(m.getName()))throw new UnsupportedOperationException();
            callback.accept(args[0]);return unit;
        });
    }
    private Class<?> type(String name)throws ClassNotFoundException{return Class.forName(name,false,loader);}
    static Object invoke(Object target,String name,Class<?>[] args,Object... values)throws ReflectiveOperationException {
        if(target==null)throw new IllegalArgumentException("missing runtime service");
        Method method=target.getClass().getMethod(name,args);method.setAccessible(true);return method.invoke(target,values);
    }
    static Object declaredField(Object target,String name)throws ReflectiveOperationException {
        Field field=target.getClass().getDeclaredField(name);field.setAccessible(true);return field.get(target);
    }
    private static Object field(Object target,String name)throws ReflectiveOperationException{return target.getClass().getField(name).get(target);}
    private static List<?> rows(Object value){if(!(value instanceof List)||((List<?>)value).size()>10000)throw new IllegalArgumentException("row bounds");return (List<?>)value;}
    private static Object objectMethod(Object proxy,Method method,Object[] args) {
        switch(method.getName()){case "equals":return proxy==args[0];case "hashCode":return System.identityHashCode(proxy);default:return "FeishuReadCallback";}
    }
    private interface Entries {List<Entry> get()throws Exception;}
    private final class Read implements FeishuAcquisition.Cancel {
        final String epoch;final FeishuAcquisition.Result result;
        final AtomicBoolean done=new AtomicBoolean(),canceled=new AtomicBoolean();
        Account account;final java.util.concurrent.ConcurrentLinkedQueue<Object> disposables=new java.util.concurrent.ConcurrentLinkedQueue<>();
        Read(String epoch,FeishuAcquisition.Result result){this.epoch=epoch;this.result=Objects.requireNonNull(result);}
        void checkAccount() {
            Account current=accounts.get();
            if(current==null||!current.epoch.equals(epoch)||account!=null&&(!account.user.equals(current.user)||!account.tenant.equals(current.tenant)))
                throw new IllegalStateException("account changed");
            if(account==null)account=current;
        }
        void finish(Entries entries) {
            if(!done.compareAndSet(false,true))return;
            executor.execute(()->{
                if(canceled.get())return;
                try {checkAccount();List<Entry> data=entries.get();checkAccount();result.page(data,"",true);}
                catch(Exception|LinkageError e){result.fail(FeishuAcquisition.Error.UNAVAILABLE);}
            });
        }
        void fail(FeishuAcquisition.Error error){if(!done.compareAndSet(false,true))return;executor.execute(()->{if(!canceled.get())result.fail(error);});}
        public void cancel(){canceled.set(true);dispose();}
        void track(Object value){if(value!=null)disposables.add(value);if(canceled.get())dispose();}
        void dispose(){Object value;while((value=disposables.poll())!=null)try{invoke(value,"dispose",new Class<?>[0]);}catch(Exception ignored){}}
    }
}
