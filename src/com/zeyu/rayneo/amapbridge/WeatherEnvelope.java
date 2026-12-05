package com.zeyu.rayneo.amapbridge;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;

/** Retains the original vendor envelope and replaces only its JSON field. */
final class WeatherEnvelope {
    final byte[] raw,json;
    final boolean request;
    final boolean response;
    final long sequence;
    final String header;
    private final int start,end;
    private WeatherEnvelope(byte[] raw,byte[] json,int start,int end,boolean request,boolean response,long sequence,String header){this.raw=raw;this.json=json;this.start=start;this.end=end;this.request=request;this.response=response;this.sequence=sequence;this.header=header;}
    static WeatherEnvelope read(byte[] b){
        try{
            if(b==null||b.length>8192)return null;
            int[] p={0};int begin=-1,end=-1,seen=0;long ver=-1,type=-1,mode=-1,sequence=-1;byte[] json=null;
            while(p[0]<b.length){int fieldStart=p[0];long key=var(b,p);int wire=(int)(key&7),tag=(int)(key>>>3);if(tag==0)return null;
                if(tag<=6){if((seen&(1<<tag))!=0)return null;seen|=1<<tag;}
                if(wire==0){long n=var(b,p);if(tag==1)ver=n;else if(tag==2)type=n;else if(tag==5)sequence=n;else if(tag==6)mode=n;}
                else if(wire==2){long n=var(b,p);if(n>b.length-p[0])return null;
                    if(tag==3){if(json!=null)return null;begin=fieldStart;end=p[0]+(int)n;json=Arrays.copyOfRange(b,p[0],end);}p[0]+=(int)n;
                }else if(wire==1)p[0]+=8;else if(wire==5)p[0]+=4;else return null;
                if(p[0]>b.length)return null;
            }
            return json==null?null:new WeatherEnvelope(b.clone(),json,begin,end,ver==1&&type==18&&(mode==-1||mode==0||mode==1),ver==1&&type==19,sequence,"version="+ver+" type="+type+" mode="+mode);
        }catch(RuntimeException e){return null;}
    }
    byte[] replace(byte[] value){
        if(value==null||value.length>7500)throw new IllegalArgumentException("weather payload budget");
        ByteArrayOutputStream out=new ByteArrayOutputStream();out.write(raw,0,start);out.write(26);put(out,value.length);out.write(value,0,value.length);out.write(raw,end,raw.length-end);return out.toByteArray();
    }
    private static long var(byte[] b,int[] p){long n=0;for(int i=0;i<5;i++){if(p[0]>=b.length)throw new IllegalArgumentException();int v=b[p[0]++]&255;if(i==4&&(v&240)!=0)throw new IllegalArgumentException();n|=(long)(v&127)<<(7*i);if((v&128)==0)return n;}throw new IllegalArgumentException();}
    private static void put(ByteArrayOutputStream out,long n){do{int v=(int)(n&127);n>>>=7;out.write(n==0?v:v|128);}while(n!=0);}
}
