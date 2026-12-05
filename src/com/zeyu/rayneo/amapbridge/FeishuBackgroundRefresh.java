package com.zeyu.rayneo.amapbridge;

import android.app.AlarmManager;
import android.content.Context;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;

/** Owned by the existing Turbo IO foreground host, never starts or opens Feishu. */
final class FeishuBackgroundRefresh implements AutoCloseable {
    static final long PERIOD=300000, WAKE_TIMEOUT=15000;
    private final AlarmManager alarms;
    private final PowerManager.WakeLock wake;
    private final Handler handler;
    private final Runnable refresh;
    private final java.util.function.Consumer<String> log;
    private final AlarmManager.OnAlarmListener alarm=this::fire;
    private final Runnable fallback=this::fire;
    private boolean closed;
    private int waiting;

    FeishuBackgroundRefresh(Context context,Handler handler,Runnable refresh,java.util.function.Consumer<String> log) {
        alarms=(AlarmManager)context.getSystemService(Context.ALARM_SERVICE);
        PowerManager power=(PowerManager)context.getSystemService(Context.POWER_SERVICE);
        wake=power==null?null:power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"rayneo:feishu-refresh");
        this.handler=handler;this.refresh=refresh;this.log=log;
    }
    void start(){if(!closed)schedule();}
    private void schedule(){
        handler.removeCallbacks(fallback);
        if(alarms!=null)try {
            alarms.cancel(alarm);
            // Listener alarms require no exact-alarm permission. The existing host
            // foreground service keeps this listener outside cached-app lifecycle.
            alarms.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP,SystemClock.elapsedRealtime()+PERIOD,
                "rayneo-feishu-refresh",alarm,handler);
            log.accept("background-refresh-armed");return;
        }catch(RuntimeException e){log.accept("background-refresh-alarm-unavailable "+e.getClass().getSimpleName());}
        handler.postDelayed(fallback,PERIOD);
    }
    private void fire(){
        if(closed)return;
        try {
            waiting=3;
            if(wake!=null){if(wake.isHeld())wake.release();wake.acquire(WAKE_TIMEOUT);}
            log.accept("background-refresh-fired");refresh.run();
        }catch(RuntimeException e){release();log.accept("background-refresh-failed "+e.getClass().getSimpleName());}
        finally{if(!closed)schedule();}
    }
    void received(FeishuSnapshot.Kind kind){
        waiting&=kind==FeishuSnapshot.Kind.CALENDAR?~1:~2;
        if(waiting==0)release();
    }
    private void release(){waiting=0;if(wake!=null&&wake.isHeld())wake.release();}
    public void close(){
        closed=true;handler.removeCallbacks(fallback);
        if(alarms!=null)alarms.cancel(alarm);release();
    }
}
