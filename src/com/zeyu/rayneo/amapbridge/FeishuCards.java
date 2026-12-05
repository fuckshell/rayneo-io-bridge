package com.zeyu.rayneo.amapbridge;

import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import static com.zeyu.rayneo.amapbridge.FeishuSnapshot.*;

/** Documents only; the installed host codec remains the authority for encoding. */
public final class FeishuCards {
    private static final DateTimeFormatter DATE=DateTimeFormatter.ofPattern("MM-dd",Locale.ROOT);
    private static final DateTimeFormatter TIME=DateTimeFormatter.ofPattern("HH:mm",Locale.ROOT);
    private static final DateTimeFormatter STAMP=DateTimeFormatter.ofPattern("MM-dd HH:mm",Locale.ROOT);
    private FeishuCards() {}
    public static List<Map<String,Object>> render(State state,long nowMillis,ZoneId zone) {
        if(nowMillis<0)throw new IllegalArgumentException("negative render time");
        Objects.requireNonNull(state);Objects.requireNonNull(zone);
        return Arrays.asList(card(state.calendar,Kind.CALENDAR,nowMillis,zone),card(state.tasks,Kind.TASKS,nowMillis,zone));
    }
    private static Map<String,Object> card(Source source,Kind kind,long now,ZoneId zone) {
        boolean calendar=kind==Kind.CALENDAR;
        LocalDate day=at(now,zone).toLocalDate();
        boolean oldDay=calendar&&source!=null&&source.obtainedAtMillis>0&&!at(source.obtainedAtMillis,zone).toLocalDate().equals(day);
        boolean stale=source!=null&&(source.needsRefresh||!source.error.isEmpty()||oldDay||now-source.obtainedAtMillis>=600000);
        List<Entry> rows=new ArrayList<>();
        if(source!=null)for(Entry e:source.entries){
            if(!calendar||overlaps(e,day,zone)&&(e.allDay||e.endMillis>now))rows.add(e);
        }
        if(calendar)rows.sort(Comparator.comparingInt((Entry e)->priority(e,now))
            .thenComparing(e->!e.allDay).thenComparingLong(e->e.startMillis).thenComparing(e->e.identity));
        else rows.sort(Comparator.comparing((Entry e)->e.dueMillis==0)
            .thenComparingLong(e->e.dueMillis).thenComparing(e->e.identity));
        List<Object> components=new ArrayList<>();
        components.add(text("heading",calendar?"今日日程":"我的待办",6,24));
        int shown=Math.min(2,rows.size());
        for(int i=0;i<shown;i++){
            Entry e=rows.get(i);int rowFont=calendar?20:16;int y=calendar?44+i*60:42+i*58;
            components.add(text("time"+i,calendar?eventTime(e,zone):dueTime(e,now,zone),y,rowFont));
            components.add(text("title"+i,e.title,y+(calendar?26:22),rowFont));
        }
        if(shown==0){
            String status=source==null?"尚未同步":!source.complete?(source.error.isEmpty()?"尚未同步":"暂不可用"):
                stale?"数据待刷新":calendar?"今日剩余无日程":"暂无待办";
            components.add(text("status",status,70,20));
        }
        String footer=source==null?"尚未同步":source.obtainedAtMillis==0?"暂不可用":
            STAMP.format(at(source.obtainedAtMillis,zone))+(stale?" 待刷新":" 更新");
        if(rows.size()>shown){
            if(!stale&&source!=null&&source.obtainedAtMillis>0)footer=STAMP.format(at(source.obtainedAtMillis,zone))+" 另"+(rows.size()-shown)+"条";
            else footer+=" +"+(rows.size()-shown);
        }
        components.add(text("footer",footer,166,16));
        return object("schema",1,"id",calendar?"turbo_ui_card_feishu_schedule":"turbo_ui_card_feishu_tasks",
            "name",calendar?"飞书日程":"飞书待办","components",components);
    }
    private static boolean overlaps(Entry e,LocalDate day,ZoneId zone){
        long lo=day.atStartOfDay(zone).toInstant().toEpochMilli(),hi=day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli();
        return e.startMillis<hi&&(e.endMillis>lo||(e.startMillis==e.endMillis&&e.startMillis>=lo));
    }
    private static int priority(Entry e,long now){return e.endMillis<=now?2:e.startMillis<=now?0:1;}
    private static String eventTime(Entry e,ZoneId zone){return e.allDay?"全天":TIME.format(at(e.startMillis,zone))+"-"+TIME.format(at(e.endMillis,zone));}
    private static String dueTime(Entry e,long now,ZoneId zone){
        if(e.dueMillis==0)return "无截止日期";
        ZonedDateTime due=at(e.dueMillis,zone);
        boolean overdue=e.allDay?due.toLocalDate().isBefore(at(now,zone).toLocalDate()):e.dueMillis<now;
        return (overdue?"逾期 ":"")+(e.allDay?DATE.format(due):STAMP.format(due));
    }
    private static ZonedDateTime at(long ms,ZoneId zone){return Instant.ofEpochMilli(ms).atZone(zone);}
    private static Map<String,Object> text(String id,String value,int y,int font){
        String clean=fit(value,96,238,font);
        if(clean.isEmpty())clean="未命名";
        return object("id",id,"kind","text","x",6,"y",y,"w",238,"h",font+4,"text",clean,"font",font,"align","left");
    }
    private static Map<String,Object> object(Object... pairs){Map<String,Object> m=new TreeMap<>();for(int i=0;i<pairs.length;i+=2)m.put((String)pairs[i],pairs[i+1]);return m;}
    public static String utf8Fit(String text,int maxBytes){
        if(maxBytes<0)throw new IllegalArgumentException("negative text budget");
        return fit(text,maxBytes,Integer.MAX_VALUE,0);
    }
    private static String fit(String value,int maxBytes,int maxWidth,int font){
        String clean=sanitize(value);List<String> clusters=clusters(clean);
        StringBuilder out=new StringBuilder();int used=0,width=0;
        for(String cluster:clusters){
            int bytes=cluster.getBytes(StandardCharsets.UTF_8).length,pixels=width(cluster,font);
            if(bytes>maxBytes-used||pixels>maxWidth-width)break;
            out.append(cluster);used+=bytes;width+=pixels;
        }
        // Reserve an explicit truncation marker only for visual fitting, not the byte utility.
        if(font>0&&out.length()<clean.length()){
            while(out.length()>0&&(used+3>maxBytes||width+3*asciiWidth(font)>maxWidth)){
                List<String> kept=clusters(out.toString());String last=kept.get(kept.size()-1);
                out.setLength(out.length()-last.length());used-=last.getBytes(StandardCharsets.UTF_8).length;width-=width(last,font);
            }
            if(maxBytes>=3&&maxWidth>=3*asciiWidth(font))out.append("...");
        }
        return out.toString();
    }
    private static String sanitize(String value){
        if(value==null)return "";
        StringBuilder out=new StringBuilder();
        for(int i=0;i<value.length();){
            char c=value.charAt(i);int cp=value.codePointAt(i);
            if(Character.isSurrogate(c)&&Character.charCount(cp)==1){out.append('?');i++;continue;}
            i+=Character.charCount(cp);
            if(cp<32||(cp>=127&&cp<=159)||Character.isWhitespace(cp)){
                if(out.length()>0&&out.charAt(out.length()-1)!=' ')out.append(' ');
            }else if(Character.getType(cp)!=Character.FORMAT||cp==0x200D)out.appendCodePoint(cp);
        }
        return out.toString().trim();
    }
    private static List<String> clusters(String s){
        List<String> result=new ArrayList<>();
        for(int i=0;i<s.length();){
            int start=i,cp=s.codePointAt(i);i+=Character.charCount(cp);
            if(regional(cp)&&i<s.length()&&regional(s.codePointAt(i)))i+=Character.charCount(s.codePointAt(i));
            while(i<s.length()){
                cp=s.codePointAt(i);
                if(extension(cp)){i+=Character.charCount(cp);continue;}
                if(cp==0x200D&&i+1<s.length()){i++;i+=Character.charCount(s.codePointAt(i));continue;}
                break;
            }
            result.add(s.substring(start,i));
        }
        return result;
    }
    private static boolean regional(int cp){return cp>=0x1F1E6&&cp<=0x1F1FF;}
    private static boolean extension(int cp){int t=Character.getType(cp);return t==Character.NON_SPACING_MARK||t==Character.COMBINING_SPACING_MARK||t==Character.ENCLOSING_MARK||cp==0xFE0F||cp>=0x1F3FB&&cp<=0x1F3FF;}
    private static int asciiWidth(int font){return (font*7+9)/10;}
    private static int width(String cluster,int font){
        if(font==0)return 0;
        int pixels=0;
        for(int i=0;i<cluster.length();){int cp=cluster.codePointAt(i);i+=Character.charCount(cp);if(!extension(cp)&&cp!=0x200D)pixels+=cp<128?asciiWidth(font):font;}
        return pixels;
    }
}
