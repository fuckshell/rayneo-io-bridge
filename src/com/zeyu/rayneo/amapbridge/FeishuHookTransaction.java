package com.zeyu.rayneo.amapbridge;

import java.util.*;
import java.util.concurrent.Callable;

/** Failed registration removes only the hooks mounted by this attempt. */
public final class FeishuHookTransaction {
    private FeishuHookTransaction(){}
    /** Volatile readiness publishes dependencies only after every hook is mounted. */
    public static final class Gate {
        private volatile boolean ready;
        public boolean ready(){return ready;}
        public synchronized void install(List<Callable<Runnable>> registrations,Runnable publish)throws Exception {
            if(ready)return;
            List<Callable<Runnable>> transaction=new ArrayList<>(registrations);
            transaction.add(()->{publish.run();return ()->{};});
            FeishuHookTransaction.install(transaction);
            ready=true;
        }
    }
    public static void install(List<Callable<Runnable>> registrations)throws Exception {
        List<Runnable> undo=new ArrayList<>();
        try {for(Callable<Runnable> registration:registrations)undo.add(Objects.requireNonNull(registration.call()));}
        catch(Exception|LinkageError failure) {
            Collections.reverse(undo);
            for(Runnable remove:undo)try {remove.run();}catch(RuntimeException|LinkageError e){failure.addSuppressed(e);}
            throw failure;
        }
    }
}
