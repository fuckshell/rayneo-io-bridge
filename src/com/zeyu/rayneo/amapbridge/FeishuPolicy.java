package com.zeyu.rayneo.amapbridge;

import java.time.*;
import java.util.*;
import static com.zeyu.rayneo.amapbridge.FeishuSnapshot.*;

public final class FeishuPolicy {
    private FeishuPolicy() {}
    public static List<Entry> calendar(String accountId, List<CalendarInput> rows, ZoneId zone, LocalDate day) {
        return calendar(accountId, rows, zone, day, day.plusDays(1));
    }
    /** [from, to) day range in the given zone; one entry per occurrence in the window. */
    public static List<Entry> calendar(String accountId, List<CalendarInput> rows, ZoneId zone, LocalDate from, LocalDate to) {
        if (accountId == null || accountId.isEmpty()) return Collections.emptyList();
        long lo = from.atStartOfDay(zone).toInstant().toEpochMilli();
        long hi = to.atStartOfDay(zone).toInstant().toEpochMilli();
        Map<String, Entry> result = new LinkedHashMap<>();
        for (CalendarInput row : rows) {
            if (!row.visible || row.cancelled || row.declined || row.calendarId.isEmpty() || row.eventId.isEmpty()
                    || row.endMillis < row.startMillis || row.startMillis >= hi
                    || (row.startMillis == row.endMillis ? row.startMillis < lo : row.endMillis <= lo)) continue;
            String key = key(accountId, row.calendarId, row.eventId, Long.toString(row.originalMillis));
            result.put(key, new Entry(row.eventId, key, title(row.title), row.startMillis, row.endMillis, 0, row.allDay));
        }
        List<Entry> entries = new ArrayList<>(result.values());
        entries.sort(Comparator.comparing((Entry e) -> !e.allDay).thenComparingLong(e -> e.startMillis).thenComparing(e -> e.identity));
        return Collections.unmodifiableList(entries);
    }
    public static List<Entry> tasks(String accountId, List<TaskInput> rows) {
        if (accountId == null || accountId.isEmpty()) return Collections.emptyList();
        Map<String, Entry> result = new LinkedHashMap<>();
        for (TaskInput row : rows) {
            if (row.id.isEmpty() || row.completed || row.deleted || row.hidden || !row.assigneeIds.contains(accountId)) continue;
            String identity = key(accountId, row.id);
            result.put(identity,new Entry(row.id,identity,title(row.title),0,0,Math.max(0,row.dueMillis),row.allDay));
        }
        List<Entry> entries = new ArrayList<>(result.values());
        entries.sort(Comparator.comparing((Entry e) -> e.dueMillis == 0).thenComparingLong(e -> e.dueMillis).thenComparing(e -> e.identity));
        return Collections.unmodifiableList(entries);
    }
    public static String title(List<TitleNode> nodes) {
        StringBuilder text = new StringBuilder();
        int[] remaining = {512};
        if (!append(nodes,text,remaining,0)) return "Untitled";
        for (int i=0;i<text.length();i++) {
            char c=text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (++i>=text.length() || !Character.isLowSurrogate(text.charAt(i))) return "Untitled";
            } else if (Character.isLowSurrogate(c)) return "Untitled";
        }
        String clean = text.toString().replaceAll("[\\p{Cntrl}\\s]+", " ").trim();
        return clean.isEmpty() ? "Untitled" : clean;
    }
    private static boolean append(List<TitleNode> nodes, StringBuilder out, int[] remaining, int depth) {
        if (depth > 16) return false;
        for (TitleNode node : nodes) {
            if (--remaining[0] < 0) return false;
            if ("text".equals(node.kind) || "link".equals(node.kind) || "mention".equals(node.kind)) {
                if (out.length()+node.text.length() > 2048) return false;
                out.append(node.text);
            } else if ("group".equals(node.kind)) {
                if (!append(node.children,out,remaining,depth+1)) return false;
            }
        }
        return true;
    }
    public static State apply(State previous, Source incoming) {
        if (!previous.epoch.equals(incoming.epoch)) return previous;
        Source old = previous.source(incoming.kind);
        if (old != null && (incoming.revision <= old.revision || incoming.revision < old.lastChangeRevision)) return previous;
        if (!incoming.complete || !incoming.error.isEmpty()) {
            if (old == null) return previous.with(new Source(incoming.epoch,incoming.kind,incoming.snapshotId,
                0,0,false,Collections.<Entry>emptyList(),incoming.error.isEmpty()?"incomplete":incoming.error,true));
            return previous.with(new Source(old.epoch,old.kind,old.snapshotId,old.revision,old.obtainedAtMillis,
                old.complete,old.entries,incoming.error.isEmpty()?"incomplete":incoming.error,true,old.lastChangeRevision));
        }
        return previous.with(incoming);
    }
    public static State invalidate(State previous, String nextEpoch) {
        return new State(nextEpoch,null,null);
    }
    public static State applyDelta(State previous, Delta delta) {
        Source old = previous.source(delta.kind);
        if (!previous.epoch.equals(delta.epoch) || old == null || delta.revision <= old.lastChangeRevision) return previous;
        List<Entry> retained = new ArrayList<>();
        for (Entry entry : old.entries) if (!delta.deletedIds.contains(entry.id)) retained.add(entry);
        boolean needsRefresh = old.needsRefresh || delta.refreshAll || delta.hasChanges;
        return previous.with(new Source(old.epoch,old.kind,old.snapshotId,old.revision,old.obtainedAtMillis,
            old.complete && !delta.refreshAll,retained,old.error,needsRefresh,delta.revision));
    }
    private static String key(String... parts) {
        StringBuilder key = new StringBuilder();
        for (String part : parts) key.append(part.length()).append(':').append(part);
        return key.toString();
    }
}
