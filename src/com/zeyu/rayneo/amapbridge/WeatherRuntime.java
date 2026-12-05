package com.zeyu.rayneo.amapbridge;

import android.app.*;
import android.content.*;
import android.location.*;
import android.os.*;
import android.widget.*;
import java.io.*;
import java.lang.ref.WeakReference;
import java.lang.reflect.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;
import de.robv.android.xposed.*;

/** Original weather-card payloads, one owned location client, shared transport. */
final class WeatherRuntime {
    private static final Handler main=new Handler(Looper.getMainLooper());
    private static final ExecutorService io=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<Runnable>(4),r->{Thread t=new Thread(r,"rayneo-weather-fetch");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
    private static final ThreadLocal<Integer> nesting=new ThreadLocal<>();
    private static final ThreadLocal<Boolean> own=new ThreadLocal<>();
    private static final WeatherAutoModel.Codec codec=new WeatherAutoModel.Codec(){
        public Object read(String value){try{return unpack(new JSONTokener(value).nextValue(),0);}catch(JSONException e){throw new IllegalArgumentException(e);}}
        public String write(Object value){if(value instanceof Map)return new JSONObject((Map<?,?>)value).toString();if(value instanceof List)return new JSONArray((List<?>)value).toString();throw new IllegalArgumentException("JSON document");}
    };
    private static ClassLoader loader;
    private static Context context;
    private static SharedPreferences prefs;
    private static volatile Map<String,Object> weather,manual;
    private static volatile long fetched;
    private static volatile boolean enabled=true;
    private static WeatherAutoModel.Fix previous;
    private static boolean locating,sending;
    private static long generation,sequence,lastConfirmed,sendVersion,checked;
    private static Object client,receiver;
    private static LocationManager systemLocation;
    private static LocationListener systemListener;
    private static boolean systemLocating;
    private static final Runnable systemLocationTimeout=()->{
        if(systemLocating){
            removeSystemLocationListener();
            failed("系统定位超时，保留上次天气");
        }
    };
    private static String lease="",sentPeer="",status="等待定位",receipt="尚未投递";
    private static WeakReference<TextView> view=new WeakReference<>(null);
    private static AlarmManager alarms;
    private static PowerManager.WakeLock wake;
    private static final AlarmManager.OnAlarmListener alarm=WeatherRuntime::refresh;
    private static final Runnable fallback=WeatherRuntime::refresh;
    private static final Runnable publishRetry=WeatherRuntime::publish;

    static void install(ClassLoader cl)throws Exception {
        loader=cl;
        XposedBridge.hookAllConstructors(Class.forName("E3.Q",false,cl),new XC_MethodHook(){
            protected void beforeHookedMethod(MethodHookParam p){
                Integer depth=nesting.get();nesting.set(depth==null?1:depth+1);
                if(depth!=null&&depth>0||Boolean.TRUE.equals(own.get()))return;
                for(int i=0;i<p.args.length;i++)if(p.args[i] instanceof byte[])p.args[i]=rewrite((byte[])p.args[i]);
            }
            protected void afterHookedMethod(MethodHookParam p){Integer depth=nesting.get();if(depth==null||depth<=1)nesting.remove();else nesting.set(depth-1);}
        });
        XposedBridge.hookAllConstructors(Class.forName("com.turboio.addon.EditorialUI$Screen",false,cl),new XC_MethodHook(){
            protected void afterHookedMethod(MethodHookParam p){
                if(p.hasThrowable()||p.args.length!=2||!"仪表盘".equals(p.args[1]))return;
                try{
                    Activity activity=(Activity)p.args[0];TextView text=new TextView(activity);text.setTextColor(0xffdbf67a);text.setTextSize(15);text.setPadding(20,24,20,24);
                    ((LinearLayout)XposedHelpers.getObjectField(p.thisObject,"body")).addView(text,0);view=new WeakReference<>(text);updateView();
                    text.setOnClickListener(v->new AlertDialog.Builder(activity).setTitle("天气城市")
                        .setMessage("自动：跟随手机区县定位，约5分钟检查一次，天气最长30分钟更新。\n天气来源 Open-Meteo；仅发送约1公里精度的位置。定位失败保留上次有效数据，最多1小时。\n\n"+status+"\n定位检查 "+stamp(checked)+" · 天气获取 "+stamp(fetched)+"\n"+receipt)
                        .setPositiveButton(enabled?"改为手动城市":"开启跟随定位",(d,w)->setEnabled(!enabled))
                        .setNeutralButton("立即刷新",(d,w)->{if(enabled){previous=null;refresh();}}).setNegativeButton("关闭",null).show());
                }catch(Throwable e){log("settings-unavailable "+e.getClass().getSimpleName());}
            }
        });
        log("installed");
    }
    static void init(Context c){
        if(context!=null)return;context=c.getApplicationContext();prefs=context.getSharedPreferences("rayneo_auto_weather",0);enabled=prefs.getBoolean("enabled",true);
        alarms=(AlarmManager)context.getSystemService(Context.ALARM_SERVICE);systemLocation=(LocationManager)context.getSystemService(Context.LOCATION_SERVICE);PowerManager power=(PowerManager)context.getSystemService(Context.POWER_SERVICE);
        if(power!=null)wake=power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"rayneo:auto-weather");
        try{
            String cache=prefs.getString("cache","");long time=prefs.getLong("fetched",0);
            if(!cache.isEmpty()&&WeatherAutoModel.usable(time,System.currentTimeMillis())){weather=WeatherAutoModel.map(codec.read(cache));fetched=time;}
            String template=prefs.getString("manual","");if(!template.isEmpty())manual=WeatherAutoModel.map(codec.read(template));
            Class<?> iface=Class.forName("com.turboio.addon.NativeTransfer$Receiver",false,loader);
            receiver=Proxy.newProxyInstance(loader,new Class<?>[]{iface},(proxy,method,args)->{
                if(method.getDeclaringClass()==Object.class)return objectMethod(proxy,method,args);
                if(method.getName().equals("message")&&args!=null&&args.length==2)onReply(String.valueOf(args[0]),(byte[])args[1]);return null;
            });
            call("NativeTransfer","receive",new Class<?>[]{iface},receiver);
        }catch(Throwable e){log("cache-or-receiver-unavailable "+e.getClass().getSimpleName());}
        main.postDelayed(WeatherRuntime::refresh,5000);
    }
    private static byte[] rewrite(byte[] bytes){
        WeatherEnvelope packet=WeatherEnvelope.read(bytes);if(packet==null)return bytes;
        try{
            Map<String,Object> command=WeatherAutoModel.map(codec.read(new String(packet.json,StandardCharsets.UTF_8)));
            String cmd=String.valueOf(command.get("cmd"));if(!cmd.equals("weather_update")&&!cmd.equals("current_weather_update"))return bytes;
            Map<String,Object> payload=WeatherAutoModel.map(command.get("payload"));if(!payload.containsKey("data"))return bytes;
            if(!packet.request){log("original-envelope "+packet.header);return bytes;}
            if(cmd.equals("weather_update")){
                manual=command;if(prefs!=null)prefs.edit().putString("manual",codec.write(command)).apply();log("manual-slot-observed");
            }
            Map<String,Object> current=weather;long time=fetched;
            if(!enabled||current==null||!WeatherAutoModel.usable(time,System.currentTimeMillis()))return bytes;
            Map<String,Object> next=WeatherAutoModel.command(command,current,time,codec);
            log("original-weather-following-location");return packet.replace(codec.write(next).getBytes(StandardCharsets.UTF_8));
        }catch(RuntimeException e){return bytes;}
    }
    private static void setEnabled(boolean value){
        enabled=value;generation++;prefs.edit().putBoolean("enabled",value).apply();cleanupClient();locating=false;releaseWake();
        lastConfirmed=0;status=value?"等待定位":"手动城市（使用原天气设置）";
        if(value){previous=null;refresh();}else{main.removeCallbacks(fallback);if(alarms!=null)alarms.cancel(alarm);publish();}updateView();
    }
    private static void schedule(){
        main.removeCallbacks(fallback);if(!enabled)return;
        try{if(alarms!=null){alarms.cancel(alarm);alarms.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP,SystemClock.elapsedRealtime()+300000,"rayneo-weather",alarm,main);log("location-check-armed");return;}}
        catch(RuntimeException e){log("alarm-unavailable "+e.getClass().getSimpleName());}
        main.postDelayed(fallback,300000);
    }
    private static void refresh(){
        if(context==null||!enabled)return;schedule();if(locating)return;locating=true;final long run=++generation;
        if(wake!=null)wake.acquire(45000);status="正在定位";updateView();
        main.postDelayed(()->{if(run==generation&&locating){generation++;failed("定位或天气请求超时，保留上次天气");}},40000);
        try{locateWithSystem(run);}catch(Throwable e){failed("系统定位未就绪："+root(e).getClass().getSimpleName());}
    }
    private static void locateWithSystem(long run){
        if(systemLocation==null)throw new IllegalStateException("location service missing");
        Location best=null;
        for(String provider:new String[]{LocationManager.GPS_PROVIDER,LocationManager.NETWORK_PROVIDER,LocationManager.PASSIVE_PROVIDER}){
            try{
                if(!systemLocation.isProviderEnabled(provider))continue;
                Location candidate=systemLocation.getLastKnownLocation(provider);
                if(candidate!=null&&(best==null||candidate.getTime()>best.getTime()||candidate.getAccuracy()<best.getAccuracy()))best=candidate;
            }catch(SecurityException ignored){}
        }
        if(best!=null){final Location cached=best;log("system-location-cache provider="+cached.getProvider());main.post(()->locatedSystem(run,cached));return;}
        systemLocating=true;
        systemListener=new LocationListener(){
            public void onLocationChanged(Location location){
                if(!systemLocating)return;
                systemLocating=false;removeSystemLocationListener();main.post(()->locatedSystem(run,location));
            }
            public void onProviderEnabled(String provider){}
            public void onProviderDisabled(String provider){}
            public void onStatusChanged(String provider,int status,Bundle extras){}
        };
        boolean requested=false;
        for(String provider:new String[]{LocationManager.GPS_PROVIDER,LocationManager.NETWORK_PROVIDER,LocationManager.PASSIVE_PROVIDER}){
            try{
                if(systemLocation.isProviderEnabled(provider)){systemLocation.requestLocationUpdates(provider,0L,0f,systemListener,Looper.getMainLooper());requested=true;}
            }catch(SecurityException ignored){}
        }
        if(!requested){systemLocating=false;throw new IllegalStateException("no enabled provider");}
        main.removeCallbacks(systemLocationTimeout);main.postDelayed(systemLocationTimeout,20000);log("system-location-started");
    }
    private static void removeSystemLocationListener(){
        main.removeCallbacks(systemLocationTimeout);LocationListener listener=systemListener;systemListener=null;
        if(listener!=null&&systemLocation!=null)try{systemLocation.removeUpdates(listener);}catch(Throwable ignored){}
    }
    private static void locatedSystem(long run,Location location){
        if(run!=generation||!enabled||!locating||location==null)return;
        final double lat=location.getLatitude(),lon=location.getLongitude(),accuracy=location.hasAccuracy()?location.getAccuracy():0;
        io.execute(()->{
            String district="当前位置";
            try{
                Geocoder geocoder=new Geocoder(context,Locale.CHINA);List<Address> addresses=geocoder.getFromLocation(lat,lon,1);
                if(addresses!=null&&!addresses.isEmpty()){
                    Address address=addresses.get(0);String value=address.getSubLocality();
                    if(value==null||value.isEmpty())value=address.getLocality();if(value!=null&&!value.isEmpty())district=value;
                }
            }catch(Throwable ignored){}
            WeatherAutoModel.Fix fix=new WeatherAutoModel.Fix(lat,lon,accuracy,district,"");
            main.post(()->readyFix(run,fix));
        });
    }
    private static void located(long run,Object location){
        if(run!=generation||!enabled||!locating||client==null)return;
        try{
            if(location==null||((Number)invoke(location,"getErrorCode",new Class<?>[0])).intValue()!=0)throw new IllegalArgumentException("location rejected");
            String district=String.valueOf(invoke(location,"getDistrict",new Class<?>[0]));if(district.isEmpty()||district.equals("市辖区"))district=String.valueOf(invoke(location,"getCity",new Class<?>[0]));
            WeatherAutoModel.Fix fix=new WeatherAutoModel.Fix(((Number)invoke(location,"getLatitude",new Class<?>[0])).doubleValue(),((Number)invoke(location,"getLongitude",new Class<?>[0])).doubleValue(),((Number)invoke(location,"getAccuracy",new Class<?>[0])).doubleValue(),district,String.valueOf(invoke(location,"getAdCode",new Class<?>[0])));
            readyFix(run,fix);
        }catch(Throwable e){failed("定位不可用，保留上次天气");}
    }
    private static void readyFix(long run,WeatherAutoModel.Fix fix){
        if(run!=generation||!enabled||!locating)return;
        cleanupClient();removeSystemLocationListener();checked=System.currentTimeMillis();log("location-ready district="+fix.name);
        if(weather!=null&&!WeatherAutoModel.shouldFetch(fix,previous,fetched,System.currentTimeMillis())){locating=false;status="跟随定位 · "+fix.name;releaseWake();log("forecast-cache-reused");publish();updateView();return;}
        io.execute(()->fetch(run,fix));
    }
    private static void fetch(long run,WeatherAutoModel.Fix fix){
        HttpURLConnection connection=null;
        try{
            double lat=Math.round(fix.lat*100)/100.0,lon=Math.round(fix.lon*100)/100.0;
            String url="https://api.open-meteo.com/v1/forecast?latitude="+lat+"&longitude="+lon+"&current=temperature_2m,weather_code,is_day&hourly=temperature_2m,weather_code,is_day&daily=temperature_2m_max,temperature_2m_min&forecast_days=2&timezone=auto";
            connection=(HttpURLConnection)new URL(url).openConnection();connection.setConnectTimeout(12000);connection.setReadTimeout(12000);connection.setInstanceFollowRedirects(false);
            if(connection.getResponseCode()!=200)throw new IOException("weather HTTP "+connection.getResponseCode());
            ByteArrayOutputStream buffer=new ByteArrayOutputStream();try(InputStream in=connection.getInputStream()){byte[] chunk=new byte[4096];int n;while((n=in.read(chunk))!=-1){if(buffer.size()+n>65536)throw new IOException("weather budget");buffer.write(chunk,0,n);}}
            long now=System.currentTimeMillis();Map<String,Object> value=WeatherAutoModel.forecast(WeatherAutoModel.map(codec.read(new String(buffer.toByteArray(),StandardCharsets.UTF_8))),fix,now);
            main.post(()->{if(run!=generation||!enabled)return;locating=false;weather=value;fetched=now;previous=fix;lastConfirmed=0;status="跟随定位 · "+fix.name;
                prefs.edit().putString("cache",codec.write(value)).putLong("fetched",now).apply();log("forecast-ready district="+fix.name);releaseWake();publish();updateView();});
        }catch(Throwable e){String kind=root(e).getClass().getSimpleName();main.post(()->{if(run==generation)failed("天气请求失败（"+kind+"），保留上次数据");});}
        finally{if(connection!=null)connection.disconnect();}
    }
    private static void failed(String note){cleanupClient();removeSystemLocationListener();locating=false;status=note;releaseWake();updateView();log("refresh-failed "+note);publish();}
    private static void cleanupClient(){Object owned=client;client=null;if(owned!=null){try{invoke(owned,"stopLocation",new Class<?>[0]);}catch(Throwable ignored){}try{invoke(owned,"onDestroy",new Class<?>[0]);}catch(Throwable ignored){}}}
    private static void releaseWake(){if(wake!=null&&wake.isHeld())wake.release();}
    private static void publish(){
        if(context==null||manual==null||sending)return;
        try{
            String peer=String.valueOf(call("NativeTransfer","connected",new Class<?>[0]));if(peer.isEmpty()){receipt="眼镜未连接，等待重连";updateView();return;}
            long version=enabled?fetched:-1;if(enabled&&(weather==null||!WeatherAutoModel.usable(fetched,System.currentTimeMillis())))return;
            if(lastConfirmed==version&&peer.equals(sentPeer))return;
            String owner="weather-"+UUID.randomUUID();if(!Boolean.TRUE.equals(call("NativeTransfer","acquireMessages",new Class<?>[]{String.class},owner))){receipt="等待其他显示/传输结束";schedulePublish(15000);updateView();return;}
            lease=owner;sending=true;sentPeer=peer;sendVersion=version;long seq=0x30000000L+new java.security.SecureRandom().nextInt(0xfffffff);sequence=seq;
            Map<String,Object> command=enabled?WeatherAutoModel.command(manual,weather,fetched,codec):manual;
            Class<?> jsonClass=Class.forName("com.turboio.addon.BoundedJson",true,loader);Map<String,Object> encoded=WeatherAutoModel.map(jsonClass.getMethod("read",byte[].class).invoke(null,(Object)codec.write(command).getBytes(StandardCharsets.UTF_8)));
            byte[] packet=(byte[])call("CardEnvelope","request",new Class<?>[]{long.class,Map.class},seq,encoded);
            own.set(true);try{call("NativeTransfer","sendMessage",new Class<?>[]{String.class,String.class,byte[].class,Runnable.class},owner,peer,packet,(Runnable)()->{if(seq==sequence)finish(false,"天气发送失败");});}finally{own.remove();}
            receipt="已发送，等待眼镜确认";updateView();log("weather-sent");
            main.postDelayed(()->{if(sending&&seq==sequence)finish(false,"眼镜未确认天气，稍后重试");},10000);
        }catch(Throwable e){finish(false,"天气发送失败："+root(e).getClass().getSimpleName());}
    }
    private static void onReply(String peer,byte[] data){
        if(!sending||!sentPeer.equals(peer))return;
        try{
            WeatherEnvelope packet=WeatherEnvelope.read(data);if(packet==null||!packet.response)return;
            if(packet.sequence>0&&packet.sequence!=sequence)return;
            Map<String,Object> json=WeatherAutoModel.map(codec.read(new String(packet.json,StandardCharsets.UTF_8)));if(!"weather_update".equals(json.get("cmd")))return;
            Object code=WeatherAutoModel.map(json.get("payload")).get("value");boolean accepted=code instanceof Number&&((Number)code).intValue()==0;
            boolean correlated=packet.sequence==sequence;
            if(!correlated)log("weather-ack-legacy-no-sequence");
            finish(accepted,accepted?(correlated?"眼镜已确认天气更新":"眼镜返回天气成功回执（旧协议无序号）"):"眼镜拒绝天气更新");
        }catch(Throwable ignored){}
    }
    private static void finish(boolean success,String note){
        String old=lease;lease="";sending=false;sequence=0;receipt=note;if(success)lastConfirmed=sendVersion;
        if(!old.isEmpty())try{call("NativeTransfer","releaseMessages",new Class<?>[]{String.class},old);}catch(Throwable ignored){}
        updateView();log(success?"weather-confirmed":"weather-unconfirmed");
        main.removeCallbacks(publishRetry);
        if(!success&&enabled)schedulePublish(60000);
        else if(success&&lastConfirmed!=(enabled?fetched:-1))schedulePublish(0);
    }
    private static void updateView(){
        TextView text=view.get();if(text!=null)text.setText("天气 · "+(enabled?"跟随定位":"手动城市")+"\n"+status+"\n定位检查 "+stamp(checked)+" · 天气获取 "+stamp(fetched)+"\n"+receipt+" · 点此设置");
        if(prefs!=null)prefs.edit().putString("status",status).putString("receipt",receipt).putLong("confirmed",lastConfirmed).putLong("checked",checked).apply();
    }
    private static Object unpack(Object o,int depth)throws JSONException{
        if(depth>16)throw new IllegalArgumentException("JSON depth");if(o==JSONObject.NULL)return null;
        if(o instanceof JSONObject){JSONObject obj=(JSONObject)o;Map<String,Object> map=new LinkedHashMap<>();Iterator<String> keys=obj.keys();while(keys.hasNext()){String key=keys.next();map.put(key,unpack(obj.get(key),depth+1));}return map;}
        if(o instanceof JSONArray){JSONArray array=(JSONArray)o;List<Object> list=new ArrayList<>();for(int i=0;i<array.length();i++)list.add(unpack(array.get(i),depth+1));return list;}return o;
    }
    private static Object call(String type,String method,Class<?>[] types,Object... args)throws Exception{Class<?> c=Class.forName("com.turboio.addon."+type,true,loader);Method m=c.getDeclaredMethod(method,types);m.setAccessible(true);return m.invoke(null,args);}
    private static Object invoke(Object target,String method,Class<?>[] types,Object... args)throws Exception{return target.getClass().getMethod(method,types).invoke(target,args);}
    private static Throwable root(Throwable t){while(t.getCause()!=null&&t.getCause()!=t)t=t.getCause();return t;}
    private static Object objectMethod(Object proxy,Method method,Object[] args){switch(method.getName()){case "equals":return args!=null&&args.length==1&&proxy==args[0];case "hashCode":return System.identityHashCode(proxy);case "toString":return "RayNeoWeatherCallback";default:return null;}}
    private static void schedulePublish(long delay){main.removeCallbacks(publishRetry);main.postDelayed(publishRetry,delay);}
    private static String stamp(long time){return time<=0?"尚无":new java.text.SimpleDateFormat("HH:mm",Locale.CHINA).format(new Date(time));}
    private static void log(String s){XposedBridge.log("RayNeoWeather: "+s);}
}
