package com.zeyu.rayneo.amapbridge;

import android.content.Context;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import org.json.JSONObject;
import de.robv.android.xposed.*;

/** Observe only the two original weather commands, without another BLE receiver. */
final class WeatherHook {
    private static volatile Context context;
    private static final ExecutorService io=Executors.newSingleThreadExecutor(r->{Thread t=new Thread(r,"rayneo-weather");t.setDaemon(true);return t;});
    static void init(Context c){context=c.getApplicationContext();WeatherRuntime.init(c);}
    static void install(ClassLoader loader)throws Exception {
        WeatherRuntime.install(loader);
        Class<?> message=Class.forName("E3.Q",false,loader);
        XposedBridge.hookAllConstructors(message,new XC_MethodHook(){
            protected void beforeHookedMethod(MethodHookParam p){
                for(Object arg:p.args)if(arg instanceof byte[])observe((byte[])arg);
            }
        });
        XposedBridge.log("RayNeoWeather: original weather observer installed");
    }
    private static void observe(byte[] bytes){
        if(bytes.length<8||bytes.length>8192)return;
        try{
            int[] pos={0};String json=null;
            while(pos[0]<bytes.length){long key=var(bytes,pos);int wire=(int)(key&7),tag=(int)(key>>>3);
                if(wire==0)var(bytes,pos);
                else if(wire==2){long n=var(bytes,pos);if(n<0||n>bytes.length-pos[0])return;
                    if(tag==3)json=new String(bytes,pos[0],(int)n,StandardCharsets.UTF_8);pos[0]+=(int)n;
                }else return;
            }
            if(json==null)return;
            JSONObject value=new JSONObject(json);String cmd=value.optString("cmd");
            if(!cmd.equals("current_weather_update")&&!cmd.equals("weather_update"))return;
            JSONObject payload=value.optJSONObject("payload");
            if(payload==null||!payload.has("data"))return;
            final String saved=value.toString();final Context c=context;if(c==null)return;
            io.execute(()->{try(FileOutputStream out=new FileOutputStream(new File(c.getFilesDir(),"rayneo-"+cmd+".json"))){
                out.write(saved.getBytes(StandardCharsets.UTF_8));
            }catch(IOException ignored){}});
            XposedBridge.log("RayNeoWeather: observed "+cmd+" bytes="+bytes.length);
        }catch(Exception ignored){}
    }
    private static long var(byte[] b,int[] p){long n=0;for(int i=0;i<5;i++){if(p[0]>=b.length)throw new IllegalArgumentException();int v=b[p[0]++]&255;n|=(long)(v&127)<<(7*i);if((v&128)==0)return n;}throw new IllegalArgumentException();}
}
