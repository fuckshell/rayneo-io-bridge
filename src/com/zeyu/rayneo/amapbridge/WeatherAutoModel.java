package com.zeyu.rayneo.amapbridge;
import java.util.*;
import java.time.*;

/** Location selection, public forecast validation and original-card payloads. */
final class WeatherAutoModel {
    interface Codec {Object read(String value);String write(Object value);}
    static final class Fix {
        final double lat,lon,accuracy;final String name,adcode;
        Fix(double lat,double lon,double accuracy,String name,String adcode){
            String normalizedAdcode=adcode==null?"":adcode;
            if(!valid(lat,lon,accuracy,normalizedAdcode)||name==null||name.trim().isEmpty()||name.length()>32)throw new IllegalArgumentException("location");
            this.lat=lat;this.lon=lon;this.accuracy=accuracy;this.name=name;this.adcode=normalizedAdcode;
        }
        static boolean valid(double lat,double lon,double accuracy,String adcode){return Double.isFinite(lat)&&Double.isFinite(lon)&&lat>=-90&&lat<=90&&lon>=-180&&lon<=180&&(lat!=0||lon!=0)&&Double.isFinite(accuracy)&&accuracy>=0&&accuracy<=2000&&adcode!=null&&(adcode.isEmpty()||adcode.matches("[0-9]{6}"));}
    }
    static boolean usable(long fetched,long now){return fetched>0&&now>=fetched&&now-fetched<3600000;}
    static boolean shouldFetch(Fix next,Fix previous,long fetched,long now){
        if(next==null)return false;
        if(previous==null||now<fetched||now-fetched>=1800000||!next.adcode.equals(previous.adcode))return true;
        double a=Math.toRadians(next.lat-previous.lat),b=Math.toRadians(next.lon-previous.lon);
        double h=Math.pow(Math.sin(a/2),2)+Math.cos(Math.toRadians(next.lat))*Math.cos(Math.toRadians(previous.lat))*Math.pow(Math.sin(b/2),2);
        return 12742000*Math.asin(Math.min(1,Math.sqrt(h)))>=2000;
    }
    static Map<String,Object> forecast(Map<String,Object> source,Fix fix,long now){
        try{
            ZoneId zone=ZoneId.of(string(source.get("timezone")));
            Map<String,Object> current=map(source.get("current")),daily=map(source.get("daily")),hourly=map(source.get("hourly"));
            long forecastAt=LocalDateTime.parse(string(current.get("time"))).atZone(zone).toInstant().toEpochMilli();
            if(now-forecastAt>7200000||forecastAt-now>1800000)throw new IllegalArgumentException("stale forecast");
            boolean day=number(current.get("is_day")).intValue()==1;int code=number(current.get("weather_code")).intValue();
            Map<String,Object> result=new LinkedHashMap<>();result.put("location",fix.name);result.put("temp",temp(current.get("temperature_2m")));result.put("icon",icon(code,day));result.put("des",description(code));
            String today=Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString();
            int index=list(daily.get("time")).indexOf(today);if(index<0)throw new IllegalArgumentException("missing day");
            result.put("temp_range",temp(list(daily.get("temperature_2m_max")).get(index))+"°/"+temp(list(daily.get("temperature_2m_min")).get(index))+"°");
            Map<String,Object> hours=new LinkedHashMap<>();List<?> times=list(hourly.get("time")),temperatures=list(hourly.get("temperature_2m")),codes=list(hourly.get("weather_code"));
            List<?> daylight=hourly.get("is_day") instanceof List?list(hourly.get("is_day")):null;
            if(times.size()!=temperatures.size()||times.size()!=codes.size())throw new IllegalArgumentException("hourly shape");
            for(int i=0;i<times.size()&&hours.size()<5;i++){
                LocalDateTime time=LocalDateTime.parse(string(times.get(i)));if(time.atZone(zone).toInstant().toEpochMilli()<=now)continue;
                int h=time.getHour();boolean lit=daylight==null?h>=6&&h<18:number(daylight.get(i)).intValue()==1;
                hours.put((h%12==0?12:h%12)+(h<12?"am":"pm"),Arrays.asList(temp(temperatures.get(i)),icon(number(codes.get(i)).intValue(),lit)));
            }
            if(hours.size()!=5)throw new IllegalArgumentException("insufficient forecast");
            result.put("hourly",hours);return result;
        }catch(RuntimeException e){throw new IllegalArgumentException("invalid forecast",e);}
    }
    static Map<String,Object> command(Map<String,Object> original,Map<String,Object> weather,long obtained,Codec codec){
        String cmd=String.valueOf(original.get("cmd"));Map<String,Object> old=map(original.get("payload"));
        if(!old.containsKey("data"))throw new IllegalArgumentException("not weather data");
        Map<String,Object> payload=new LinkedHashMap<>(old),result=new LinkedHashMap<>(original);Object data;
        if("weather_update".equals(cmd)){
            Object raw=old.get("data");List<?> rows=list(raw instanceof String?codec.read((String)raw):raw);
            if(rows.size()!=1)throw new IllegalArgumentException("single weather slot required");
            Object id=map(rows.get(0)).get("location_id");if(!(id instanceof String)||((String)id).isEmpty())throw new IllegalArgumentException("weather slot id");
            Map<String,Object> row=new LinkedHashMap<>(weather);row.put("location_id",id);data=Collections.singletonList(row);
        }else if("current_weather_update".equals(cmd)){
            Map<String,Object> row=new LinkedHashMap<>();row.put("location","我的位置");row.put("icon",weather.get("icon"));row.put("temp",weather.get("temp"));data=row;
        }else throw new IllegalArgumentException("unrelated command");
        payload.put("data",old.get("data") instanceof String?codec.write(data):data);payload.put("value",0);payload.put("ts",Long.toString(obtained/1000));result.put("payload",payload);return result;
    }
    static int icon(int w,boolean day){switch(w){case 0:return day?100:150;case 1:return day?101:151;case 2:return day?102:152;case 3:return 104;case 45:case 48:return 501;case 51:case 53:case 55:return 309;case 56:case 57:case 66:case 67:return 313;case 61:return 305;case 63:return 306;case 65:return 307;case 71:return 400;case 73:return 401;case 75:return 402;case 77:return 404;case 80:return 300;case 81:return 301;case 82:return 310;case 85:return 406;case 86:return 407;case 95:return 302;case 96:case 99:return 304;default:throw new IllegalArgumentException("weather code");}}
    static String description(int w){switch(w){case 0:return "晴";case 1:case 2:return "多云";case 3:return "阴";case 45:case 48:return "雾";case 51:case 53:case 55:return "毛毛雨";case 56:case 57:case 66:case 67:return "冻雨";case 61:return "小雨";case 63:return "中雨";case 65:return "大雨";case 71:return "小雪";case 73:return "中雪";case 75:return "大雪";case 77:return "雪粒";case 80:case 81:case 82:return "阵雨";case 85:case 86:return "阵雪";case 95:return "雷阵雨";case 96:case 99:return "雷雨冰雹";default:throw new IllegalArgumentException("weather code");}}
    @SuppressWarnings("unchecked") static Map<String,Object> map(Object o){if(!(o instanceof Map))throw new IllegalArgumentException("object");return (Map<String,Object>)o;}
    static List<?> list(Object o){if(!(o instanceof List))throw new IllegalArgumentException("array");return (List<?>)o;}
    private static String string(Object o){if(!(o instanceof String))throw new IllegalArgumentException("string");return (String)o;}
    private static Number number(Object o){if(!(o instanceof Number)||!Double.isFinite(((Number)o).doubleValue()))throw new IllegalArgumentException("number");return (Number)o;}
    private static int temp(Object o){double n=number(o).doubleValue();if(n< -100||n>70)throw new IllegalArgumentException("temperature");return (int)Math.round(n);}
}
