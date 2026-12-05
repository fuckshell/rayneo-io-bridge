package com.zeyu.rayneo.amapbridge;

import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;

/** Only A2UI cards encode their extras as a JSON object. */
public final class FeishuDashboardConfig {
    private FeishuDashboardConfig() {}
    public static Map<String,Object> normalizeRow(Map<String,Object> row,Function<String,Object> parser) {
        Map<String,Object> copy=new TreeMap<>(row);
        if(!"a2ui".equals(row.get("type")))return copy;
        Object extras=row.get("extras");
        // Some firmware returns directory metadata only; absence is not content proof.
        if(extras==null)return copy;
        if(extras instanceof String)extras=parser.apply((String)extras);
        if(!(extras instanceof Map))throw new IllegalArgumentException("A2UI extras must be an object");
        copy.put("extras",extras);
        return copy;
    }
}
