package com.zeyu.rayneo.amapbridge;

import java.util.*;

/** Normalized data only: raw proto units and account services belong to the adapter. */
public final class FeishuSnapshot {
    private FeishuSnapshot() {}
    public enum Kind { CALENDAR, TASKS }

    public static final class TitleNode {
        public final String kind, text;
        public final List<TitleNode> children;
        public TitleNode(String kind, String text, List<TitleNode> children) {
            this.kind = nonNull(kind); this.text = nonNull(text); this.children = immutable(children);
        }
    }
    public static final class CalendarInput {
        public final String calendarId, eventId;
        public final long originalMillis, startMillis, endMillis;
        public final boolean allDay, visible, cancelled, declined;
        public final List<TitleNode> title;
        public CalendarInput(String calendarId, String eventId, long originalMillis, long startMillis,
                long endMillis, boolean allDay, boolean visible, boolean cancelled, boolean declined,
                List<TitleNode> title) {
            this.calendarId = nonNull(calendarId); this.eventId = nonNull(eventId);
            this.originalMillis = originalMillis; this.startMillis = startMillis; this.endMillis = endMillis;
            this.allDay = allDay; this.visible = visible; this.cancelled = cancelled; this.declined = declined;
            this.title = immutable(title);
        }
    }
    public static final class TaskInput {
        public final String id;
        public final long dueMillis;
        public final boolean allDay, completed, deleted, hidden;
        public final List<String> assigneeIds;
        public final List<TitleNode> title;
        public TaskInput(String id, long dueMillis, boolean allDay, List<String> assigneeIds,
                boolean completed, boolean deleted, boolean hidden, List<TitleNode> title) {
            this.id = nonNull(id); this.dueMillis = dueMillis; this.allDay = allDay;
            this.assigneeIds = immutable(assigneeIds); this.completed = completed;
            this.deleted = deleted; this.hidden = hidden; this.title = immutable(title);
        }
    }
    public static final class Entry {
        public final String id, identity, title;
        public final long startMillis, endMillis, dueMillis;
        public final boolean allDay;
        public Entry(String id, String identity, String title, long startMillis, long endMillis,
                long dueMillis, boolean allDay) {
            this.id = required(id); this.identity = required(identity); this.title = nonNull(title);
            this.startMillis = startMillis; this.endMillis = endMillis;
            this.dueMillis = dueMillis; this.allDay = allDay;
        }
    }
    public static final class Source {
        public final String epoch, snapshotId, error;
        public final Kind kind;
        public final long revision, obtainedAtMillis, lastChangeRevision;
        public final boolean complete, needsRefresh;
        public final List<Entry> entries;
        public Source(String epoch, Kind kind, String snapshotId, long revision, long obtainedAtMillis,
                boolean complete, List<Entry> entries, String error, boolean needsRefresh) {
            this(epoch, kind, snapshotId, revision, obtainedAtMillis, complete, entries, error, needsRefresh, revision);
        }
        Source(String epoch, Kind kind, String snapshotId, long revision, long obtainedAtMillis,
                boolean complete, List<Entry> entries, String error, boolean needsRefresh, long lastChangeRevision) {
            this.epoch = required(epoch); this.kind = Objects.requireNonNull(kind);
            this.snapshotId = required(snapshotId);
            if (revision < 0 || obtainedAtMillis < 0 || lastChangeRevision < revision || entries.size() > 10000)
                throw new IllegalArgumentException("invalid source bounds");
            this.revision = revision; this.obtainedAtMillis = obtainedAtMillis;
            this.complete = complete; this.entries = immutable(entries); this.error = nonNull(error);
            this.needsRefresh = needsRefresh; this.lastChangeRevision = lastChangeRevision;
        }
    }
    public static final class State {
        public final String epoch;
        public final Source calendar, tasks;
        public State(String epoch, Source calendar, Source tasks) {
            this.epoch = required(epoch);
            validate(calendar, Kind.CALENDAR, epoch); validate(tasks, Kind.TASKS, epoch);
            this.calendar = calendar; this.tasks = tasks;
        }
        public Source source(Kind kind) { return kind == Kind.CALENDAR ? calendar : tasks; }
        State with(Source source) {
            return new State(epoch, source.kind == Kind.CALENDAR ? source : calendar,
                source.kind == Kind.TASKS ? source : tasks);
        }
    }
    public static final class Delta {
        public final String epoch;
        public final Kind kind;
        public final long revision;
        public final Set<String> deletedIds;
        public final boolean refreshAll, hasChanges;
        public Delta(String epoch, Kind kind, long revision, Set<String> deletedIds,
                boolean refreshAll, boolean hasChanges) {
            this.epoch = required(epoch); this.kind = Objects.requireNonNull(kind);
            if (revision < 0 || deletedIds.size() > 10000) throw new IllegalArgumentException("invalid delta");
            this.revision = revision; this.deletedIds = Collections.unmodifiableSet(new HashSet<>(deletedIds));
            this.refreshAll = refreshAll; this.hasChanges = hasChanges;
        }
    }
    private static void validate(Source source, Kind kind, String epoch) {
        if (source != null && (source.kind != kind || !source.epoch.equals(epoch)))
            throw new IllegalArgumentException("source account/kind mismatch");
    }
    static String nonNull(String text) { return text == null ? "" : text; }
    static String required(String text) {
        if (text == null || text.isEmpty()) throw new IllegalArgumentException("missing identity");
        return text;
    }
    private static <T> List<T> immutable(List<T> input) {
        Objects.requireNonNull(input);
        List<T> copy = new ArrayList<>(input);
        for (T item : copy) Objects.requireNonNull(item);
        return Collections.unmodifiableList(copy);
    }
}
