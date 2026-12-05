package com.zeyu.rayneo.amapbridge;

import java.util.*;

/** Installation proof, independent of transport captions and phone receipt ACKs. */
public final class FeishuCardEvidence {
    private final String id;
    private final Map<String,Object> expected;
    private Map<String,Object> original;
    private boolean acknowledged;
    public FeishuCardEvidence(String id,Map<String,Object> expected) {
        this.id=Objects.requireNonNull(id);this.expected=copy(expected);
        if(!id.equals(expected.get("id"))||!"a2ui".equals(expected.get("type")))throw new IllegalArgumentException("card identity");
    }
    public void before(Map<String,Object> config) {rows(config);original=copy(config);}
    public void ack(int code) {acknowledged=code==0;}
    /** ACK plus directory preservation proves installation, not returned body content. */
    public boolean installed(Map<String,Object> config) {
        if(!acknowledged||original==null)return false;
        try {return metadataMatches(config,expected)&&unrelated(original).equals(unrelated(config));}
        catch(IllegalArgumentException e){return false;}
    }
    public static boolean metadataMatches(Map<String,Object> config,Map<String,Object> expected) {
        try {
            for(Map<String,Object> row:rows(config))if(Objects.equals(expected.get("id"),row.get("id")))
                return "a2ui".equals(row.get("type"))&&Objects.equals(expected.get("name"),row.get("name"))
                    &&(row.get("extras")==null||Objects.equals(expected.get("extras"),row.get("extras")));
        }catch(IllegalArgumentException e){return false;}
        return false;
    }
    public boolean verified(Map<String,Object> config) {
        if(!acknowledged||original==null)return false;
        try {
            Map<String,Object> own=null;
            for(Map<String,Object> row:rows(config))if(id.equals(row.get("id")))own=row;
            if(own==null||!"a2ui".equals(own.get("type"))||!Objects.equals(expected.get("name"),own.get("name"))
                ||!Objects.equals(expected.get("extras"),own.get("extras")))return false;
            return unrelated(original).equals(unrelated(config));
        }catch(IllegalArgumentException e){return false;}
    }
    private Map<String,Object> unrelated(Map<String,Object> config) {
        Map<String,Object> result=copy(config);List<Object> keep=new ArrayList<>();
        for(Map<String,Object> row:rows(config))if(!id.equals(row.get("id")))keep.add(copy(row));
        result.put("widgets_v2",keep);return result;
    }
    @SuppressWarnings("unchecked") private static List<Map<String,Object>> rows(Map<String,Object> config) {
        Object raw=config.get("widgets_v2");if(!(raw instanceof List)||((List<?>)raw).size()>32)throw new IllegalArgumentException("rows");
        List<Map<String,Object>> rows=new ArrayList<>();Set<String> ids=new HashSet<>();
        for(Object item:(List<?>)raw) {
            if(!(item instanceof Map))throw new IllegalArgumentException("row");Map<String,Object> row=(Map<String,Object>)item;
            if(!(row.get("id") instanceof String)||!(row.get("type") instanceof String)||!ids.add((String)row.get("id")))throw new IllegalArgumentException("identity");
            rows.add(row);
        }
        return rows;
    }
    private static Map<String,Object> copy(Map<String,Object> value) {
        Map<String,Object> result=new TreeMap<>();for(Map.Entry<String,Object> e:value.entrySet())result.put(e.getKey(),freeze(e.getValue()));return result;
    }
    @SuppressWarnings("unchecked") private static Object freeze(Object value) {
        if(value instanceof Map)return copy((Map<String,Object>)value);
        if(value instanceof List){List<Object> result=new ArrayList<>();for(Object item:(List<?>)value)result.add(freeze(item));return result;}
        return value;
    }
}
