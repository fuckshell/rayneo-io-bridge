package com.zeyu.rayneo.amapbridge;

import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.Executor;

/** Connects real app-owned services to the serial acquisition lifecycle. */
public final class FeishuBinding {
    private final ClassLoader loader;
    private final Executor serial;
    private final FeishuLifecycle lifecycle;
    private final Set<Object> registered=Collections.newSetFromMap(new IdentityHashMap<Object,Boolean>());
    private Object dependency,calendar;
    public FeishuBinding(ClassLoader loader,FeishuAcquisition.Clock clock,FeishuAcquisition.Sink sink,Executor serial,boolean verifiedTasks) {
        this(loader,clock,sink,serial,(user,tenant)->verifiedTasks);
    }
    public FeishuBinding(ClassLoader loader,FeishuAcquisition.Clock clock,FeishuAcquisition.Sink sink,Executor serial,java.util.function.BiPredicate<String,String> verifiedTasks) {
        this.loader=loader;this.serial=serial;
        FeishuReadPort port=new FeishuReadPort(loader,this::account,this::tasks,()->calendar,serial,verifiedTasks);
        lifecycle=new FeishuLifecycle(clock,port,sink,UUID.randomUUID().toString());
    }
    private FeishuReadPort.Account account(){return lifecycle.current();}
    public FeishuReadPort.Account current(){return account();}
    private Object tasks() {
        try {Class<?> type=Class.forName("com.ss.android.lark.todo.impl.rustadapter.service.a",false,loader);
            Field field=type.getDeclaredField("a");field.setAccessible(true);return field.get(null);
        }catch(ReflectiveOperationException e){throw new IllegalStateException("task service unavailable");}
    }
    public void bind(Object value)throws ReflectiveOperationException {
        if(value==null)return;
        Object changes=FeishuReadPort.invoke(value,"accountChangeDependency",new Class<?>[0]);
        if(!registered.contains(changes)) {
            Method register=null;
            for(Method m:changes.getClass().getMethods())if(m.getName().equals("a")&&m.getReturnType()==void.class
                &&m.getParameterTypes().length==1&&m.getParameterTypes()[0].isInterface()) {
                try {m.getParameterTypes()[0].getMethod("onAccountChange");register=m;break;}
                catch(NoSuchMethodException ignored){}
            }
            if(register==null)throw new NoSuchMethodException("account callback");
            Object callback=Proxy.newProxyInstance(loader,new Class<?>[]{register.getParameterTypes()[0]},(p,m,args)->{
                if(m.getDeclaringClass()==Object.class){if(m.getName().equals("hashCode"))return System.identityHashCode(p);
                    if(m.getName().equals("equals"))return p==args[0];return "FeishuAccountCallback";}
                if(m.getName().equals("onAccountChange"))serial.execute(()->{if(dependency==value)updateAccount();});
                return null;
            });
            register.setAccessible(true);register.invoke(changes,callback);registered.add(changes);
        }
        if(dependency!=null&&dependency!=value)calendar=null;
        dependency=value;updateAccount();
    }
    private void updateAccount() {
        FeishuReadPort.Account before=lifecycle.current();
        try {Object login=FeishuReadPort.invoke(dependency,"loginDependency",new Class<?>[0]);
            Object user=FeishuReadPort.invoke(login,"getUserId",new Class<?>[0]);
            Object tenant=FeishuReadPort.invoke(login,"getTenantId",new Class<?>[0]);
            String nextUser=user instanceof String?(String)user:"";
            String nextTenant=tenant instanceof String?(String)tenant:"";
            if(before!=null&&(!before.user.equals(nextUser)||!before.tenant.equals(nextTenant)))calendar=null;
            lifecycle.account(nextUser,nextTenant);
        }catch(Exception e){calendar=null;lifecycle.account("","");}
    }
    public void calendar(Object value){if(value!=null&&value!=calendar){calendar=value;lifecycle.refresh("");}}
    public void changed(){lifecycle.changed();}
    public void refresh(String epoch){lifecycle.refresh(epoch);}
    public void stop(){lifecycle.stop();}
}
