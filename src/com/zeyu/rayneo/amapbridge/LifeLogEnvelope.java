package com.zeyu.rayneo.amapbridge;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.nio.charset.StandardCharsets;

/** Vendor business envelope v1, type 20 request / 21 switch report. */
final class LifeLogEnvelope {
    static byte[] request(boolean enabled){
        byte[] body=("{\"cmd\":\"life_log_switch\",\"payload\":{\"value\":"+(enabled?1:0)
            +",\"mode\":0,\"data\":\""+(enabled?"{\\\"delay\\\":2}":"")+"\"}}")
            .getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        out.write(8);out.write(1);out.write(16);out.write(20);out.write(26);put(out,body.length);out.write(body,0,body.length);
        return out.toByteArray();
    }
    private static void put(ByteArrayOutputStream out,int n){while(n>=128){out.write((n&127)|128);n>>>=7;}out.write(n);}
    private static long var(byte[] b,int[] p){long n=0;for(int i=0;i<5;i++){
        if(p[0]>=b.length)throw new IllegalArgumentException();int v=b[p[0]++]&255;
        if(i==4&&(v&240)!=0)throw new IllegalArgumentException();n|=(long)(v&127)<<(i*7);
        if((v&128)==0)return n;
    }throw new IllegalArgumentException();}
    static byte[] json(byte[] bytes,int expectedType){try{
        if(bytes==null||bytes.length>8192)return null;
        int[] p={0};int seen=0;long version=0,type=0;byte[] body=null;
        while(p[0]<bytes.length){long key=var(bytes,p);int tag=(int)(key>>>3);
            if(tag<1||tag>6||(seen&(1<<tag))!=0)return null;seen|=1<<tag;
            if(tag==3||tag==4){if((key&7)!=2)return null;long n=var(bytes,p);
                if(n>bytes.length-p[0]||(tag==4&&n!=0))return null;
                if(tag==3)body=Arrays.copyOfRange(bytes,p[0],p[0]+(int)n);p[0]+=(int)n;
            }else{if((key&7)!=0)return null;long n=var(bytes,p);if(tag==1)version=n;if(tag==2)type=n;}
        }
        return version==1&&type==expectedType?body:null;
    }catch(RuntimeException e){return null;}}
}
