package com.zeyu.rayneo.amapbridge;

import android.app.Activity;
import android.app.Dialog;
import android.widget.LinearLayout;
import java.lang.reflect.*;
import java.util.*;

/** Resolves every host dependency without initializing host classes or mounting hooks. */
public final class FeishuHostContract {
    public interface Resolver {Class<?> load(String name)throws ClassNotFoundException;}
    private static final String PREFIX="com.turboio.addon.";
    private final Map<String,Member> members=new HashMap<>();
    private FeishuHostContract(){}
    public Member member(String name) {
        Member value=members.get(name);if(value==null)throw new IllegalArgumentException("unresolved member: "+name);return value;
    }
    public static FeishuHostContract resolve(ClassLoader loader)throws ReflectiveOperationException {
        return resolve(name->Class.forName(name,false,loader));
    }
    public static FeishuHostContract resolve(Resolver resolver)throws ReflectiveOperationException {
        FeishuHostContract c=new FeishuHostContract();
        Class<?> transport=resolver.load(PREFIX+"CardTransport"),nativeType=resolver.load(PREFIX+"NativeTransfer");
        Class<?> envelope=resolver.load(PREFIX+"CardEnvelope"),reply=resolver.load(PREFIX+"CardEnvelope$Reply");
        Class<?> codec=resolver.load(PREFIX+"CardCodec"),icons=resolver.load(PREFIX+"CardCodec$Icons");
        if(!icons.isInterface())throw new NoSuchMethodException("CardCodec.Icons is not an interface");
        c.method("CardCodec$Icons.pixels",icons,"pixels",byte[].class,false,int.class,int.class);
        c.method("CardTransport.init",transport,"init",void.class,true);
        c.method("CardTransport.busy",transport,"busy",boolean.class,true);
        c.method("CardTransport.inspect",transport,"inspect",void.class,true);
        c.method("CardTransport.publish",transport,"publish",void.class,true,Map.class,boolean.class);
        c.method("CardTransport.config",transport,"config",Map.class,true,Map.class);
        c.method("CardTransport.query",transport,"query",void.class,true,String.class);
        c.method("CardTransport.event",transport,"event",void.class,true,String.class,byte[].class);
        c.method("CardTransport.end",transport,"end",void.class,true,String.class);
        for(String field:Arrays.asList("owner","peer","step"))c.field("CardTransport."+field,transport,field,String.class,true);
        c.field("CardTransport.sequence",transport,"sequence",long.class,true);
        c.field("CardTransport.mutated",transport,"mutated",boolean.class,true);
        c.method("NativeTransfer.connected",nativeType,"connected",String.class,true);
        c.method("NativeTransfer.busy",nativeType,"busy",boolean.class,true);
        c.method("CardEnvelope.reply",envelope,"reply",reply,true,byte[].class);
        c.field("CardEnvelope$Reply.sequence",reply,"sequence",long.class,false);
        c.field("CardEnvelope$Reply.json",reply,"json",Map.class,false);
        c.method("CardCodec.install",codec,"install",Map.class,true,Map.class,icons);
        c.method("BoundedJson.read",resolver.load(PREFIX+"BoundedJson"),"read",Object.class,true,byte[].class);
        c.method("TurboAddon.install",resolver.load(PREFIX+"TurboAddon"),"install",void.class,true,Activity.class);
        c.method("CardUI.show",resolver.load(PREFIX+"CardUI"),"show",void.class,true,Activity.class);
        Class<?> screen=resolver.load(PREFIX+"EditorialUI$Screen");
        Constructor<?> constructor=screen.getDeclaredConstructor(Activity.class,String.class);constructor.setAccessible(true);
        c.members.put("EditorialUI$Screen.new",constructor);
        c.field("EditorialUI$Screen.body",screen,"body",LinearLayout.class,false);
        c.field("EditorialUI$Screen.dialog",screen,"dialog",Dialog.class,false);
        return c;
    }
    private void method(String key,Class<?> owner,String name,Class<?> result,boolean isStatic,Class<?>... args)throws ReflectiveOperationException {
        Method m=owner.getDeclaredMethod(name,args);
        if(m.getReturnType()!=result||Modifier.isStatic(m.getModifiers())!=isStatic)throw new NoSuchMethodException(key+" shape drift");
        m.setAccessible(true);members.put(key,m);
    }
    private void field(String key,Class<?> owner,String name,Class<?> type,boolean isStatic)throws ReflectiveOperationException {
        Field f=owner.getDeclaredField(name);
        if(f.getType()!=type||Modifier.isStatic(f.getModifiers())!=isStatic)throw new NoSuchFieldException(key+" shape drift");
        f.setAccessible(true);members.put(key,f);
    }
}
