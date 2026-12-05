package com.zeyu.rayneo.amapbridge;

import android.app.BroadcastOptions;
import android.content.Context;
import android.content.Intent;
import org.json.JSONArray;
import org.json.JSONObject;

/** Feishu process side: hand the normalized snapshot to the host process. */
final class FeishuCalendarPush {
    static final String ACTION = "com.zeyu.rayneo.FEISHU_CAL_V1";
    private static final String HOST = "com.rayneo.venus.pub";

    private FeishuCalendarPush() {}

    static void push(Context context, FeishuSnapshot.Source source) {
        if (context == null || source == null) return;
        try {
            JSONArray entries = new JSONArray();
            for (FeishuSnapshot.Entry entry : source.entries) {
                JSONObject item = new JSONObject();
                item.put("id", entry.id);
                item.put("identity", entry.identity);
                item.put("title", entry.title);
                item.put("start", entry.startMillis);
                item.put("end", entry.endMillis);
                item.put("due", entry.dueMillis);
                item.put("allDay", entry.allDay);
                entries.put(item);
            }
            JSONObject body = new JSONObject();
            body.put("kind", source.kind.name());
            body.put("complete", source.complete);
            body.put("revision", source.revision);
            body.put("entries", entries);
            Intent intent = new Intent(ACTION).setPackage(HOST)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra("snapshot", body.toString());
            BroadcastOptions options = BroadcastOptions.makeBasic();
            options.setShareIdentityEnabled(true);
            options.setDeferralPolicy(BroadcastOptions.DEFERRAL_POLICY_NONE);
            context.sendBroadcast(intent, null, options.toBundle());
            android.util.Log.i("FeishuCalendar", "pushed " + source.kind + " count=" + source.entries.size());
        } catch (Throwable error) {
            android.util.Log.w("FeishuCalendar", "push failed " + error.getClass().getSimpleName());
        }
    }
}
