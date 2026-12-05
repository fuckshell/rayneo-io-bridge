package com.zeyu.rayneo.amapbridge;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;

/** Exact structural gate; structural success does not enable live reads. */
public final class FeishuHook {
    private FeishuHook() {}
    private static final String CAL = "com.ss.android.lark.calendar.impl.";
    private static final String TODO = "com.ss.android.lark.todo.";
    private static final String REQUEST = CAL + "rustadapter.utils.RustClientRequest";
    private static final String FUNCTION = "kotlin.jvm.functions.Function1";
    private static final String CONTINUATION = "kotlin.coroutines.Continuation";
    private static FeishuBinding binding;
    private static android.os.Handler serial;
    private static FeishuAndroidChannel channel;
    private static Object calendar;
    private static boolean installed;
    private static boolean retryScheduled;
    private static int attempts;
    private static boolean calendarGlobalHooked;
    private static Class<?> calendarModelType;
    private static Runnable accountProbe;
    public static void install(ClassLoader loader) {
        de.robv.android.xposed.XposedHelpers.findAndHookMethod(android.app.Application.class,"attach",android.content.Context.class,
            new de.robv.android.xposed.XC_MethodHook(){protected void afterHookedMethod(MethodHookParam p){
                try {start((android.content.Context)p.args[0],loader);}catch(Throwable e){
                    log("initialization-failed "+e.getClass().getSimpleName());
                    scheduleRetry((android.content.Context)p.args[0],loader);
                }
            }});
    }
    private static synchronized void start(android.content.Context context,ClassLoader loader)throws Exception {
        if(installed&&channel!=null&&!channel.isClosed()&&channel.failure().isEmpty())return;
        clearRuntime();
        try {startOnce(context,loader);}catch(Throwable failure){
            clearRuntime();
            if(failure instanceof Exception)throw (Exception)failure;
            if(failure instanceof Error)throw (Error)failure;
            throw new Exception(failure);
        }
    }
    private static void startOnce(android.content.Context context,ClassLoader loader)throws Exception {
        int version=context.getPackageManager().getPackageInfo(context.getPackageName(),0).versionCode;
        if(!supports(version,loader)){log("unsupported-contract");scheduleRetry(context,loader);return;}
        ensureSerial();
        channel=FeishuAndroidChannel.install(context,"producer",new FeishuChannel.Listener(){
            public void onSource(FeishuSnapshot.Source s){} public void onInvalidation(String e){}
            public void onRefresh(String e,String id){serial.post(()->{if(binding!=null)binding.refresh(e);});}
        });
        FeishuAcquisition.Clock clock=new FeishuAcquisition.Clock(){
            public long monotonicMillis(){return android.os.SystemClock.elapsedRealtime();}
            public long wallMillis(){return System.currentTimeMillis();}
            public java.util.TimeZone timezone(){return java.util.TimeZone.getDefault();}
            public FeishuAcquisition.Cancel at(long when,Runnable action){serial.postDelayed(action,Math.max(0,when-monotonicMillis()));return ()->serial.removeCallbacks(action);}
        };
        // Task completeness is provisioned only after the independent scoped-ID comparison.
        FeishuTaskScope scope=new FeishuTaskScope(new java.io.File(context.getFilesDir(),"feishu-task-scope-v1"),version);
        binding=new FeishuBinding(loader,clock,new FeishuAcquisition.Sink(){
            public void source(FeishuSnapshot.Source s){
                if(channel==null||channel.isClosed()||!channel.failure().isEmpty()){
                    recover(context,loader);return;
                }
                channel.send(s);log("read "+s.kind+" count="+s.entries.size()+" complete="+s.complete+" error="+s.error);
                FeishuCalendarPush.push(context,s);
                for(FeishuSnapshot.Entry entry:s.entries)log("entry "+s.kind+" id="+entry.id+" start="+entry.startMillis+" end="+entry.endMillis+" title="+entry.title);
                if(!channel.failure().isEmpty())recover(context,loader);
            }
            public void invalidate(String e){
                if(channel==null||channel.isClosed()||!channel.failure().isEmpty()){recover(context,loader);return;}
                channel.invalidate(e);log("account-invalidation");
                if(!channel.failure().isEmpty())recover(context,loader);
            }
        },r->serial.post(r),scope::allows);
        Class<?> model=Class.forName(CAL+"servicemodel.CalendarServiceModelImpl",false,loader);
        calendarModelType=model;
        de.robv.android.xposed.XC_MethodHook capture=new de.robv.android.xposed.XC_MethodHook(){protected void afterHookedMethod(MethodHookParam p){
            if(p.hasThrowable())return;Object value=p.thisObject;serial.post(()->{calendar=value;binding.calendar(value);});
        }};
        de.robv.android.xposed.XposedBridge.hookAllConstructors(model,capture);
        de.robv.android.xposed.XposedBridge.hookAllMethods(model,"j",capture);
        hookCalendarGlobal(loader);
        de.robv.android.xposed.XposedHelpers.findAndHookMethod(TODO+"impl.rustadapter.push.TodoPushProcess",loader,"k",byte[].class,
            new de.robv.android.xposed.XC_MethodHook(){protected void afterHookedMethod(MethodHookParam p){if(!p.hasThrowable())serial.post(()->binding.changed());}});
        installed=true;
        attempts=0;
        accountProbe=new Runnable(){int attempts;public void run(){
            try {
                if(calendar==null)bindGlobalCalendar(loader);
                Class<?> holder=Class.forName(TODO+"dependency.TodoDependencyHolder",false,loader);
                Object singleton=holder.getField("a").get(null);
                binding.bind(FeishuReadPort.invoke(singleton,"a",new Class<?>[0]));
            }catch(Exception|LinkageError e){if(attempts==0)log("account-not-ready");}
            serial.postDelayed(this,++attempts<60?1000:300000);
        }};
        serial.post(accountProbe);
        log("runtime-installed task-scope-account-bound");
    }
    private static synchronized void recover(android.content.Context context,ClassLoader loader){
        clearRuntime();
        scheduleRetry(context,loader);
    }
    private static void clearRuntime() {
        installed=false;
        if(serial!=null&&accountProbe!=null)serial.removeCallbacks(accountProbe);
        accountProbe=null;
        if(binding!=null)try {binding.stop();}catch(RuntimeException ignored){}
        if(channel!=null)channel.close();
        channel=null;binding=null;calendar=null;calendarModelType=null;
    }
    private static void ensureSerial() {
        if(serial!=null)return;
        android.os.HandlerThread thread=new android.os.HandlerThread("feishu-read-only");
        thread.start();serial=new android.os.Handler(thread.getLooper());
    }
    private static synchronized void scheduleRetry(android.content.Context context,ClassLoader loader) {
        if(installed||retryScheduled)return;
        ensureSerial();
        retryScheduled=true;
        final int attempt=attempts++;
        serial.postDelayed(()->{
            synchronized(FeishuHook.class){retryScheduled=false;}
            try {start(context,loader);}catch(Throwable e){
                log("retry-failed "+e.getClass().getSimpleName());
                scheduleRetry(context,loader);
            }
        },FeishuRetryPolicy.delayMillis(attempt));
        log("retry-scheduled attempt="+attempt);
    }
    private static void log(String stage){de.robv.android.xposed.XposedBridge.log("FeishuDashboard: "+stage);}
    /**
     * Calendar pages construct the model lazily. CalendarGlobalModule.b() exposes
     * the app-owned singleton without requiring the user to open the calendar UI.
     * This is an optional entrypoint: older builds simply return null.
     */
    private static void hookCalendarGlobal(ClassLoader loader) {
        if(calendarGlobalHooked)return;
        try {
            Class<?> global=calendarGlobalType(loader);
            Method getter=globalGetter(global,loader);
            if(getter==null)return;
            getter.setAccessible(true);
            java.util.Set<de.robv.android.xposed.XC_MethodHook.Unhook> hooks=
                de.robv.android.xposed.XposedBridge.hookAllMethods(global,"b",new de.robv.android.xposed.XC_MethodHook(){
                protected void afterHookedMethod(MethodHookParam p){
                    if(p.hasThrowable()||p.getResult()==null)return;
                    Object value=p.getResult();
                    serial.post(()->acceptGlobalCalendar(value));
                }
            });
            if(hooks==null||hooks.isEmpty())return;
            calendarGlobalHooked=true;
            log("calendar-global-hooked");
        }catch(ReflectiveOperationException|LinkageError|SecurityException ignored){
            log("calendar-global-unavailable");
        }
    }
    private static void bindGlobalCalendar(ClassLoader loader) {
        Object value=globalCalendar(loader);
        if(value!=null)acceptGlobalCalendar(value);
    }
    /** Package-visible for the JVM contract test; live reads remain read-only. */
    static Object globalCalendar(ClassLoader loader) {
        try {
            Class<?> model=Class.forName(CAL+"servicemodel.CalendarServiceModelImpl",false,loader);
            Class<?> global=calendarGlobalType(loader);
            Method getter=globalGetter(global,loader);
            if(getter==null)return null;
            getter.setAccessible(true);
            Object value=getter.invoke(null);
            return value!=null&&isCalendarModel(value,loader,model)?value:null;
        }catch(ReflectiveOperationException|LinkageError|SecurityException ignored){return null;}
    }
    private static void acceptGlobalCalendar(Object value) {
        if(value==null||binding==null)return;
        if(!isCalendarModel(value,null,calendarModelType))return;
        if(calendar==value)return;
        calendar=value;
        binding.calendar(value);
        log("calendar-global-bound");
    }
    /** The Kotlin object is emitted as `j` in the runtime DEX; JADX may show the metadata name. */
    private static Class<?> calendarGlobalType(ClassLoader loader)throws ClassNotFoundException {
        try {return Class.forName(CAL+"framework.usercomponent.CalendarGlobalModule",false,loader);}
        catch(ClassNotFoundException ignored){return Class.forName(CAL+"framework.usercomponent.j",false,loader);}
    }
    private static Method globalGetter(Class<?> global,ClassLoader loader) {
        Class<?> model=calendarModelType;
        if(model==null)try {model=Class.forName(CAL+"servicemodel.CalendarServiceModelImpl",false,loader);}catch(Throwable ignored){}
        for(Method method:global.getDeclaredMethods()) {
            if(!method.getName().equals("b")||!Modifier.isStatic(method.getModifiers())||method.getParameterTypes().length!=0)
                continue;
            if(model!=null&&method.getReturnType()!=Object.class&&method.getReturnType().isAssignableFrom(model))return method;
            try {
                Class<?> api=Class.forName(CAL+"servicemodel.CalendarServiceModel",false,loader);
                if(api.isAssignableFrom(method.getReturnType())||method.getReturnType().isAssignableFrom(api))return method;
            }catch(Throwable ignored){}
        }
        return null;
    }
    private static boolean isCalendarModel(Object value,ClassLoader loader,Class<?> implementation) {
        if(value==null)return false;
        if(implementation!=null&&implementation.isInstance(value))return true;
        try {
            Class<?> api=Class.forName(CAL+"servicemodel.CalendarServiceModel",false,
                loader==null?value.getClass().getClassLoader():loader);
            return api.isInstance(value);
        }catch(Throwable ignored){return false;}
    }
    private static final Contract[] REQUIRED = {
        c(TODO+"dependency.TodoDependencyHolder", "a", TODO+"dependency.a", false, false),
        c(TODO+"dependency.a", "loginDependency", "j17.m", false, false),
        c(TODO+"dependency.a", "accountChangeDependency", "j17.a", false, false),
        c("j17.m", "getUserId", "java.lang.String", false, false),
        c("j17.m", "getTenantId", "java.lang.String", false, false),
        c("j17.a", "a", "void", false, false, "j17.a$a"),
        c("j17.a$a", "onAccountChange", "void", false, false),
        c(CAL+"rustadapter.service.CalendarViewService", "j", REQUEST, false, true, "long", "long", "java.util.TimeZone"),
        c(CAL+"rustadapter.service.CalendarViewService", "d", REQUEST, false, true),
        c(REQUEST, "m", "io.reactivex.disposables.Disposable", false, true, FUNCTION, FUNCTION),
        c(CAL+"servicemodel.CalendarServiceModelImpl", "S2", "java.util.Map", false, true),
        c(CAL+"servicemodel.CalendarServiceModelImpl", "s0", "void", false, true, FUNCTION, FUNCTION),
        c(TODO+"impl.rustadapter.service.a", "b", "java.lang.Object", false, true, CONTINUATION)
    };
    public static boolean supports(int versionCode, ClassLoader loader) {
        if (versionCode != 7751750 || loader == null) return false;
        try {
            for (Contract contract : REQUIRED) {
                Class<?> owner = Class.forName(contract.owner, false, loader);
                if (!contract.matches(owner)) return false;
            }
            return true;
        } catch (ReflectiveOperationException | LinkageError | SecurityException error) {
            return false;
        }
    }
    static boolean matches(Class<?> owner, String method, String result, String... arguments) {
        try {
            for (Method candidate : owner.getDeclaredMethods())
                if (shape(candidate,method,result,arguments)) return true;
        } catch (LinkageError | SecurityException error) { return false; }
        return false;
    }
    static boolean allowsRead(Method method) {
        if (method == null) return false;
        for (Contract contract : REQUIRED)
            if (contract.read && contract.owner.equals(method.getDeclaringClass().getName()) && contract.matches(method)) return true;
        return false;
    }
    private static boolean shape(Method method, String name, String result, String[] arguments) {
        if (!method.getName().equals(name) || !method.getReturnType().getName().equals(result)) return false;
        Class<?>[] parameters=method.getParameterTypes();
        if (parameters.length!=arguments.length) return false;
        for(int i=0;i<parameters.length;i++) if(!parameters[i].getName().equals(arguments[i])) return false;
        return true;
    }
    private static Contract c(String owner,String name,String result,boolean isStatic,boolean read,String... args) {
        return new Contract(owner,name,result,isStatic,read,args);
    }
    private static final class Contract {
        final String owner,name,result;
        final boolean isStatic,read;
        final String[] args;
        Contract(String owner,String name,String result,boolean isStatic,boolean read,String[] args) {
            this.owner=owner;this.name=name;this.result=result;this.isStatic=isStatic;this.read=read;this.args=Arrays.copyOf(args,args.length);
        }
        boolean matches(Method method) {
            return Modifier.isPublic(method.getModifiers()) && Modifier.isStatic(method.getModifiers())==isStatic
                && shape(method,name,result,args);
        }
        boolean matches(Class<?> type) {
            for(Method method:type.getDeclaredMethods()) if(matches(method)) return true;
            return false;
        }
    }
}
