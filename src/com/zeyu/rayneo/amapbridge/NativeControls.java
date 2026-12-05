package com.zeyu.rayneo.amapbridge;

import android.app.Activity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import de.robv.android.xposed.*;

/** Keep the upstream page and protocol; bind external guidance to that page's controls. */
final class NativeControls {
    private static Object current;
    static void install(ClassLoader loader){
        Class<?> ui=XposedHelpers.findClass("com.turboio.addon.NavigationUI",loader);
        XposedHelpers.findAndHookMethod(ui,"open",new XC_MethodHook(){
            protected void afterHookedMethod(MethodHookParam p){
                if(!p.hasThrowable()){current=p.thisObject;bind((View)XposedHelpers.getObjectField(p.thisObject,"box"));}
            }
        });
        // Closing the map page must not stop independently running AMap guidance.
        XposedHelpers.findAndHookMethod(ui,"stopDisplay",new XC_MethodHook(){
            protected void beforeHookedMethod(MethodHookParam p){if(RayNeoHook.ownsNavigation())p.setResult(null);}
        });
        XposedHelpers.findAndHookMethod(Activity.class,"onResume",new XC_MethodHook(){
            protected void afterHookedMethod(MethodHookParam p){
                Activity a=(Activity)p.thisObject;
                if(a.getIntent()!=null && a.getIntent().getBooleanExtra("rayneo_navigation_controls",false)){
                    a.getIntent().removeExtra("rayneo_navigation_controls");
                    a.getWindow().getDecorView().post(()->XposedHelpers.callStaticMethod(ui,"show",a));
                }
            }
        });
        XposedHelpers.findAndHookMethod(Activity.class,"onNewIntent",android.content.Intent.class,new XC_MethodHook(){
            protected void afterHookedMethod(MethodHookParam p){
                android.content.Intent i=(android.content.Intent)p.args[0];
                if(i.getBooleanExtra("rayneo_navigation_controls",false))((Activity)p.thisObject).setIntent(i);
            }
        });
    }
    static void refresh(String instruction,String note){
        if(current==null || Boolean.TRUE.equals(XposedHelpers.getObjectField(current,"closed")))return;
        if(!RayNeoHook.hasAmapRoute())return;
        ((android.widget.TextView)XposedHelpers.getObjectField(current,"hud")).setText(instruction);
        ((android.widget.TextView)XposedHelpers.getObjectField(current,"guidanceState")).setText(note);
    }
    private static void bind(View v){
        if(v instanceof Button){
            Button b=(Button)v;String text=b.getText().toString();
            if(text.equals("开始前台导航并显示到眼镜")){
                View.OnClickListener original=(View.OnClickListener)XposedHelpers.getObjectField(
                    XposedHelpers.callMethod(b,"getListenerInfo"),"mOnClickListener");
                b.setText("开始 / 恢复导航显示");
                b.setOnClickListener(w->{if(RayNeoHook.hasAmapRoute())RayNeoHook.manualSet(true);else if(original!=null)original.onClick(w);});
            }else if(text.equals("停止导航 / 关闭眼镜显示")){
                View.OnClickListener original=(View.OnClickListener)XposedHelpers.getObjectField(
                    XposedHelpers.callMethod(b,"getListenerInfo"),"mOnClickListener");
                b.setOnClickListener(w->{if(RayNeoHook.ownsNavigation()||RayNeoHook.hasAmapRoute())RayNeoHook.manualSet(false);
                    else if(original!=null)original.onClick(w);});
            }
        }
        if(v instanceof ViewGroup){ViewGroup g=(ViewGroup)v;for(int i=0;i<g.getChildCount();i++)bind(g.getChildAt(i));}
    }
}
