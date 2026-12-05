package com.zeyu.rayneo.amapbridge;
import java.util.*;

/** Evidence belongs to one original CardTransport lease, never to its UI captions. */
public final class FeishuTransportSession {
    private String owner="",peer="";
    private long sequence;
    private final FeishuCardEvidence evidence;
    private Map<String,Object> after;
    public FeishuTransportSession(String id,Map<String,Object> expected) {evidence=new FeishuCardEvidence(id,expected);}
    public void bind(String owner,String peer) {
        if(owner==null||owner.isEmpty()||peer==null||peer.isEmpty()||!this.owner.isEmpty())throw new IllegalArgumentException("lease");
        this.owner=owner;this.peer=peer;
    }
    public void expect(long sequence) {if(sequence<=0)throw new IllegalArgumentException("sequence");this.sequence=sequence;}
    public boolean accepts(String owner,String peer,long sequence) {
        return !this.owner.isEmpty()&&this.sequence>0&&this.owner.equals(owner)&&this.peer.equals(peer)&&this.sequence==sequence;
    }
    public void before(Map<String,Object> config){evidence.before(config);}
    public void ack(int code){evidence.ack(code);}
    public void after(Map<String,Object> config){after=config;}
    public boolean verified(){return after!=null&&evidence.verified(after);}
    public boolean installed(){return after!=null&&evidence.installed(after);}
    public static boolean matches(Map<String,Object> config,Map<String,Object> expected) {
        Object rows=config.get("widgets_v2");if(!(rows instanceof List))return false;
        for(Object raw:(List<?>)rows)if(raw instanceof Map) {
            Map<?,?> row=(Map<?,?>)raw;
            if(Objects.equals(row.get("id"),expected.get("id")))
                return "a2ui".equals(row.get("type"))&&Objects.equals(row.get("name"),expected.get("name"))
                    &&Objects.equals(row.get("extras"),expected.get("extras"));
        }
        return false;
    }
}
