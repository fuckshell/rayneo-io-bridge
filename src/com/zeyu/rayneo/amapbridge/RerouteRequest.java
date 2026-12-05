package com.zeyu.rayneo.amapbridge;

import org.json.JSONObject;

/** Keep the trip contract, replacing only origin and obsolete path ranking. */
final class RerouteRequest {
    static JSONObject create(JSONObject original,double lat,double lon) throws Exception {
        if(!Double.isFinite(lat)||!Double.isFinite(lon)||Math.abs(lat)>90||Math.abs(lon)>180)
            throw new IllegalArgumentException("invalid reroute origin");
        JSONObject next=new JSONObject(original.toString());
        next.put("origin",new JSONObject().put("lat",lat).put("lon",lon));
        JSONObject policy=next.optJSONObject("routePolicy");
        if(policy!=null){policy.remove("selectedDistance");policy.remove("selectedSeconds");policy.put("routeIndex",0);}
        return next;
    }
}
