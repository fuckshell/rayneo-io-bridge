package com.zeyu.rayneo.amapbridge;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.Charset;

/**
 * Host process side: newest Feishu to-do snapshot, formatted for the glasses wire.
 * Two shapes are kept in step: the full item list (frame type 6) and the id index
 * the glasses use to ask for details (frame type 7).
 */
final class FeishuTodoFeed {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static volatile String items = "[]";
    private static volatile String ids = "[]";
    private static volatile int count;

    private FeishuTodoFeed() {}

    static synchronized void update(JSONArray list) {
        JSONArray index = new JSONArray();
        int size = list == null ? 0 : list.length();
        for (int i = 0; i < size; i++) {
            JSONObject item = list.optJSONObject(i);
            if (item == null) continue;
            index.put(item.optLong("eventID", 0L));
        }
        items = size == 0 ? "[]" : list.toString();
        ids = index.toString();
        count = size;
    }

    static String items() { return items; }
    static String ids() { return ids; }
    static int count() { return count; }
}
