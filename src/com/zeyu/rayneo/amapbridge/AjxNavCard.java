package com.zeyu.rayneo.amapbridge;

import android.view.View;
import android.view.ViewGroup;
import java.util.ArrayList;
import de.robv.android.xposed.XposedHelpers;

/** Read sibling labels beside a maneuver image, never the route summary panel. */
final class AjxNavCard {
    static NavInstruction read(View root) {
        return find(root,0,new int[]{0});
    }
    private static NavInstruction find(View v,int depth,int[] count) {
        if(v==null || depth>40 || ++count[0]>2000 || v.getVisibility()!=View.VISIBLE) return null;
        CharSequence description=v.getContentDescription();
        if(description!=null) {
            NavInstruction described=NavInstruction.parse(description.toString());
            if(described!=null)return described;
        }
        if("com.autonavi.minimap.ajx3.widget.view.Image".equals(v.getClass().getName())) {
            try {
                Object src=XposedHelpers.callMethod(v,"getAttribute","src");
                if(src instanceof String && ((String)src).contains("/amap_bundle_lib_drivecommon/src/img/sou")) {
                    View parent=v;
                    for(int i=0;i<3;i++) {
                        if(!(parent.getParent() instanceof View)) return null;
                        parent=(View)parent.getParent();
                    }
                    ArrayList<String> labels=new ArrayList<>();
                    if(!collect(parent,0,labels,new int[]{0}))return null;
                    String amount=null,unit=null;
                    for(String s:labels) {
                        if(s.matches("\\d+(?:\\.\\d+)?")){if(amount!=null)return null;amount=s;}
                        if(s.matches("m|km|米|公里|千米")){if(unit!=null)return null;unit=s;}
                    }
                    return NavInstruction.fromAjxCard((String)src,amount,unit);
                }
            }catch(Throwable ignored){ }
        }
        if(v instanceof ViewGroup) {
            ViewGroup g=(ViewGroup)v;
            for(int i=0;i<g.getChildCount();i++) {
                NavInstruction frame=find(g.getChildAt(i),depth+1,count);if(frame!=null)return frame;
            }
        }
        return null;
    }
    private static boolean collect(View v,int depth,ArrayList<String> labels,int[] count) {
        if(v.getVisibility()!=View.VISIBLE)return true;
        if(depth>8 || ++count[0]>200 || labels.size()>=30)return false;
        if("com.autonavi.minimap.ajx3.widget.view.Label".equals(v.getClass().getName())) {
            try{labels.add(String.valueOf(XposedHelpers.callMethod(v,"getText")).trim());}catch(Throwable ignored){return false;}
        }
        if(v instanceof ViewGroup) {
            ViewGroup g=(ViewGroup)v;
            for(int i=0;i<g.getChildCount();i++)if(!collect(g.getChildAt(i),depth+1,labels,count))return false;
        }
        return true;
    }
}
