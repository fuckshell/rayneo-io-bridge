package com.zeyu.rayneo.amapbridge;

import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.provider.CalendarContract;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TimeZone;

/** Host process side: mirror the Feishu snapshot into the native local calendar. */
final class FeishuCalendarSync {
    private static final String SOURCE_PACKAGE = "com.ss.android.lark";
    private static final String MARK = "feishu:";
    private static Context application;
    private static boolean installed;

    private FeishuCalendarSync() {}

    static synchronized void install(Context context) {
        if (installed || context == null) return;
        Context app = context.getApplicationContext();
        if (app == null) app = context;
        application = app;
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) {
                try {
                    String sender = getSentFromPackage();
                    if (!SOURCE_PACKAGE.equals(sender)) {
                        BridgeDiagnostics.record("feishu_snapshot_rejected sender=" + sender);
                        return;
                    }
                    String body = intent.getStringExtra("snapshot");
                    if (body == null || body.isEmpty() || body.length() > 200000) return;
                    final JSONObject parsed = new JSONObject(body);
                    Thread worker = new Thread(() -> apply(parsed), "feishu-calendar-sync");
                    worker.setDaemon(true);
                    worker.start();
                } catch (Throwable error) {
                    BridgeDiagnostics.record("feishu_snapshot_failed type=" + error.getClass().getSimpleName());
                }
            }
        };
        app.registerReceiver(receiver, new IntentFilter(FeishuCalendarPush.ACTION), null, null,
            Context.RECEIVER_EXPORTED);
        installed = true;
        BridgeDiagnostics.record("feishu_calendar_sync installed");
    }

    private static void apply(JSONObject body) {
        try {
            ContentResolver resolver = application.getContentResolver();
            long calendar = localCalendar(resolver);
            if (calendar < 1) {
                BridgeDiagnostics.record("feishu_calendar_sync no_local_calendar");
                return;
            }
            String kind = body.optString("kind", "CALENDAR");
            JSONArray entries = body.optJSONArray("entries");
            if (!"CALENDAR".equals(kind)) {
                // To-dos belong on the native to-do surface, not the calendar. Any rows
                // an earlier build mirrored there are removed here.
                int stale = prune(resolver, calendar, MARK + "tasks:", Collections.<String>emptySet());
                int fed = feedTodos(entries);
                BridgeDiagnostics.record("feishu_calendar_sync kind=" + kind + " calendar_write=off n="
                    + (entries == null ? 0 : entries.length()) + " fed=" + fed + " purged_legacy=" + stale);
                return;
            }
            int written = 0, removed = 0, skipped = 0;
            Set<String> present = new HashSet<>();
            if (entries != null) {
                for (int i = 0; i < entries.length(); i++) {
                    JSONObject entry = entries.optJSONObject(i);
                    if (entry == null) continue;
                    String identity = entry.optString("identity", "");
                    String title = entry.optString("title", "");
                    long start = entry.optLong("start", 0L);
                    long end = entry.optLong("end", 0L);
                    long due = entry.optLong("due", 0L);
                    if (identity.isEmpty() || identity.length() > 160) { skipped++; continue; }
                    if (start < 1) { skipped++; continue; }
                    String key = MARK + kind.toLowerCase() + ":" + identity;
                    present.add(key);
                    boolean allDay = entry.optBoolean("allDay", false);
                    if (upsert(resolver, calendar, key, title, start, end, allDay)) written++;
                    else skipped++;
                }
            }
            if (body.optBoolean("complete", false)) {
                removed = prune(resolver, calendar, MARK + kind.toLowerCase() + ":", present);
            }
            BridgeDiagnostics.record("feishu_calendar_sync kind=" + kind + " n="
                + (entries == null ? 0 : entries.length()) + " wrote=" + written
                + " skipped=" + skipped + " pruned=" + removed + " calendar=" + calendar);
        } catch (Throwable error) {
            BridgeDiagnostics.record("feishu_calendar_sync failed type=" + error.getClass().getSimpleName()
                + " msg=" + error.getMessage());
        }
    }

    /** Converts the Feishu to-do snapshot into the glasses wire item shape. */
    private static int feedTodos(JSONArray entries) {
        try {
            JSONArray items = new JSONArray();
            long now = System.currentTimeMillis();
            if (entries != null) {
                for (int i = 0; i < entries.length() && items.length() < 20; i++) {
                    JSONObject entry = entries.optJSONObject(i);
                    if (entry == null) continue;
                    String identity = entry.optString("identity", "");
                    String title = entry.optString("title", "");
                    if (identity.isEmpty() || title.isEmpty()) continue;
                    JSONObject item = new JSONObject();
                    item.put("eventType", 1);
                    item.put("eventID", wireId(identity));
                    item.put("createTime", now);
                    item.put("title", title);
                    item.put("isImportant", false);
                    item.put("status", 0);
                    item.put("lastModifiedTime", now / 1000L);
                    item.put("eventSource", 0);
                    items.put(item);
                }
            }
            FeishuTodoFeed.update(items);
            TodoFrame.notifyFeedChanged();
            return items.length();
        } catch (Throwable error) {
            BridgeDiagnostics.record("feishu_todo_feed_failed type=" + error.getClass().getSimpleName());
            return 0;
        }
    }

    /** Stable non-negative 63-bit id for a Feishu identity, in the range the app uses. */
    private static long wireId(String identity) {
        long hash = 0xcbf29ce484222325L;
        for (int i = 0; i < identity.length(); i++) {
            hash ^= identity.charAt(i);
            hash *= 0x100000001b3L;
        }
        long id = hash & 0x1fffffffffffffffL;
        return id < 1L ? 1L : id;
    }

    private static boolean upsert(ContentResolver resolver, long calendar, String key, String title,
            long start, long end, boolean allDay) {
        try {
            if (end <= start) end = start + (allDay ? 86400000L : 3600000L);
            ContentValues values = new ContentValues();
            values.put(CalendarContract.Events.TITLE, title);
            values.put(CalendarContract.Events.DTSTART, start);
            values.put(CalendarContract.Events.DTEND, end);
            values.put(CalendarContract.Events.ALL_DAY, allDay ? 1 : 0);
            values.put(CalendarContract.Events.EVENT_TIMEZONE, allDay ? "UTC" : TimeZone.getDefault().getID());
            if (allDay) values.put(CalendarContract.Events.EVENT_END_TIMEZONE, "UTC");
            long existing = find(resolver, key);
            if (existing > 0) {
                int rows = resolver.update(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, existing),
                    values, null, null);
                return rows > 0;
            }
            values.put(CalendarContract.Events.CALENDAR_ID, calendar);
            values.put(CalendarContract.Events.DESCRIPTION, key);
            values.put(CalendarContract.Events.HAS_ALARM, 0);
            return resolver.insert(CalendarContract.Events.CONTENT_URI, values) != null;
        } catch (Throwable error) {
            BridgeDiagnostics.record("feishu_calendar_write_failed type=" + error.getClass().getSimpleName());
            return false;
        }
    }

    private static long find(ContentResolver resolver, String key) {
        Cursor cursor = null;
        try {
            cursor = resolver.query(CalendarContract.Events.CONTENT_URI, new String[]{"_id"},
                CalendarContract.Events.DESCRIPTION + "=?", new String[]{key}, null);
            if (cursor != null && cursor.moveToFirst()) return cursor.getLong(0);
        } catch (Throwable ignored) {
        } finally {
            if (cursor != null) try { cursor.close(); } catch (Throwable ignored) {}
        }
        return -1L;
    }

    private static int prune(ContentResolver resolver, long calendar, String prefix, Set<String> keep) {
        Cursor cursor = null;
        List<Long> doomed = new ArrayList<>();
        try {
            cursor = resolver.query(CalendarContract.Events.CONTENT_URI, new String[]{"_id", "description"},
                CalendarContract.Events.CALENDAR_ID + "=? AND " + CalendarContract.Events.DESCRIPTION + " LIKE ?",
                new String[]{String.valueOf(calendar), prefix + "%"}, null);
            while (cursor != null && cursor.moveToNext()) {
                String key = cursor.getString(1);
                if (key == null || keep.contains(key)) continue;
                doomed.add(cursor.getLong(0));
            }
        } catch (Throwable ignored) {
        } finally {
            if (cursor != null) try { cursor.close(); } catch (Throwable ignored) {}
        }
        int removed = 0;
        for (Long id : doomed) {
            try {
                removed += resolver.delete(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id), null, null);
            } catch (Throwable ignored) {}
        }
        return removed;
    }

    private static long localCalendar(ContentResolver resolver) {
        Cursor cursor = null;
        long first = -1L;
        try {
            cursor = resolver.query(CalendarContract.Calendars.CONTENT_URI,
                new String[]{"_id", "account_name", "calendar_access_level"},
                "account_type=?", new String[]{"LOCAL"}, "_id ASC");
            while (cursor != null && cursor.moveToNext()) {
                long id = cursor.getLong(0);
                String name = cursor.getString(1);
                int level = cursor.getInt(2);
                if (level < 500) continue;
                if (name != null && name.toLowerCase().contains("lenovo")) return id;
                if (first < 1) first = id;
            }
        } catch (Throwable ignored) {
        } finally {
            if (cursor != null) try { cursor.close(); } catch (Throwable ignored) {}
        }
        return first;
    }
}
