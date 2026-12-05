package com.zeyu.rayneo.amapbridge;

import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import static com.zeyu.rayneo.amapbridge.FeishuSnapshot.*;

/** Serial-executor scheduler. The runtime adapter remains separately evidence-gated. */
public final class FeishuAcquisition {
    public interface Cancel { void cancel(); }
    public interface Clock {
        long monotonicMillis();
        long wallMillis();
        TimeZone timezone();
        Cancel at(long whenMillis, Runnable action);
    }
    public interface Result {
        void page(List<Entry> entries, String nextToken, boolean complete);
        void fail(Error error);
    }
    public interface ReadPort {
        Cancel readCalendar(String epoch, long startSeconds, long endSeconds, TimeZone zone, Result result);
        Cancel readAssignedTasks(String epoch, String token, Result result);
    }
    public interface Sink {
        void source(Source source);
        // The channel invalidation also cancels pending delivery retries for the old epoch.
        void invalidate(String epoch);
    }
    public enum Error { UNAVAILABLE, INCOMPLETE, PAGINATION, BOUNDS, TIMEOUT }
    private static final long PERIOD = 300000, TIMEOUT = 60000, DEBOUNCE = 1000;
    // The glasses timeline shows today plus the coming days, so the read window
    // spans a full week ahead instead of a single day.
    public static final int CALENDAR_PAST_DAYS = 1, CALENDAR_FUTURE_DAYS = 8;
    private final Clock clock;
    private final ReadPort reads;
    private final Sink sink;
    private final EnumMap<Kind, Slot> slots = new EnumMap<>(Kind.class);
    private State state;
    private Cancel alarm;
    private long generation, revision, periodic = Long.MAX_VALUE;
    private boolean ready, stopped;

    public FeishuAcquisition(Clock clock, ReadPort reads, Sink sink) {
        this.clock = Objects.requireNonNull(clock);
        this.reads = Objects.requireNonNull(reads);
        this.sink = Objects.requireNonNull(sink);
        for (Kind kind : Kind.values()) slots.put(kind, new Slot());
    }
    public State state() { return state; }
    public void accountReady(String epoch) {
        FeishuSnapshot.required(epoch);
        if (stopped || ready && state.epoch.equals(epoch)) return;
        reset(epoch);
        ready = true;
        periodic = later(clock.monotonicMillis(), PERIOD);
        refresh();
    }
    public void accountUnavailable(String invalidEpoch) {
        FeishuSnapshot.required(invalidEpoch);
        if (stopped) return;
        if (!ready && state != null && state.epoch.equals(invalidEpoch)) return;
        reset(invalidEpoch);
    }
    private void reset(String epoch) {
        ready = false;
        generation++;
        periodic = Long.MAX_VALUE;
        cancel(alarm); alarm = null;
        for (Slot slot : slots.values()) {
            Session old = slot.active;
            slot.active = null; slot.pending = false; slot.due = Long.MAX_VALUE; slot.changedRevision = 0;
            if (old != null) cancel(old.cancel);
        }
        state = new State(epoch, null, null);
        sink.invalidate(epoch);
    }
    public void refresh() {
        if (!ready || stopped) return;
        for (Kind kind : Kind.values()) request(kind, clock.monotonicMillis());
        reschedule();
    }
    public void changed(Kind kind, Set<String> deletedIds, boolean refreshAll, boolean hasChanges) {
        if (!ready || stopped) return;
        Delta delta = new Delta(state.epoch, kind, nextRevision(), deletedIds, refreshAll, hasChanges);
        slots.get(kind).changedRevision = delta.revision;
        State next = FeishuPolicy.applyDelta(state, delta);
        if (next != state) { state = next; sink.source(state.source(kind)); }
        if (refreshAll || hasChanges || state.source(kind) == null) {
            Slot slot = slots.get(kind);
            slot.pending = true;
            slot.due = Math.min(slot.due, later(clock.monotonicMillis(), DEBOUNCE));
            reschedule();
        }
    }
    public void stop() {
        if (stopped) return;
        stopped = true; ready = false; generation++;
        cancel(alarm); alarm = null;
        for (Slot slot : slots.values()) {
            Session old = slot.active; slot.active = null;
            if (old != null) cancel(old.cancel);
            slot.pending = false;
        }
    }
    private void request(Kind kind, long now) {
        Slot slot = slots.get(kind);
        slot.pending = true; slot.due = Math.min(slot.due, now);
        if (slot.active == null) start(kind);
    }
    private void start(Kind kind) {
        Slot slot = slots.get(kind);
        if (!ready || stopped || !slot.pending || slot.due > clock.monotonicMillis()) return;
        slot.pending = false; slot.due = Long.MAX_VALUE;
        Session session = new Session(kind, generation, nextRevision(), later(clock.monotonicMillis(), TIMEOUT));
        slot.active = session;
        read(session, "");
    }
    private boolean active(Session session) {
        return ready && !stopped && session.generation == generation && slots.get(session.kind).active == session;
    }
    private void read(Session session, String token) {
        if (!active(session)) return;
        int page = ++session.page;
        if (page > 64) { finish(session, Error.BOUNDS); return; }
        Result callback = new Result() {
            boolean called;
            public void page(List<Entry> entries, String nextToken, boolean complete) {
                if (called || !active(session) || session.page != page) return;
                called = true;
                accept(session, entries, nextToken, complete);
            }
            public void fail(Error error) {
                if (called || !active(session) || session.page != page) return;
                called = true;
                finish(session, error == null ? Error.UNAVAILABLE : error);
            }
        };
        try {
            Cancel handle;
            if (session.kind == Kind.CALENDAR) {
                TimeZone zone = clock.timezone();
                ZoneId id = zone.toZoneId();
                LocalDate day = Instant.ofEpochMilli(clock.wallMillis()).atZone(id).toLocalDate();
                LocalDate from = day.minusDays(CALENDAR_PAST_DAYS);
                LocalDate to = day.plusDays(CALENDAR_FUTURE_DAYS);
                session.day = day; session.zone = id;
                handle = reads.readCalendar(state.epoch, from.atStartOfDay(id).toEpochSecond(),
                    to.atStartOfDay(id).toEpochSecond(), zone, callback);
            } else handle = reads.readAssignedTasks(state.epoch, token, callback);
            if (active(session) && session.page == page) session.cancel = handle;
            else cancel(handle);
        } catch (RuntimeException | LinkageError error) { callback.fail(Error.UNAVAILABLE); }
    }
    private void accept(Session session, List<Entry> entries, String token, boolean complete) {
        boolean hasNext = token != null && !token.isEmpty();
        if (session.kind == Kind.CALENDAR && (!complete || hasNext)) { finish(session, Error.INCOMPLETE); return; }
        if (complete && hasNext) { finish(session, Error.PAGINATION); return; }
        if (!complete && !hasNext) { finish(session, Error.INCOMPLETE); return; }
        if (hasNext && (token.getBytes(StandardCharsets.UTF_8).length > 1024 || !session.tokens.add(token))) {
            finish(session, Error.PAGINATION); return;
        }
        if (entries == null || entries.size() > 10000) { finish(session, Error.BOUNDS); return; }
        for (Entry entry : entries) {
            if (entry == null) { finish(session, Error.INCOMPLETE); return; }
            Entry old = session.entries.get(entry.identity);
            if (old != null && !same(old, entry)) { finish(session, Error.PAGINATION); return; }
            session.entries.put(entry.identity, entry);
            if (session.entries.size() > 10000) { finish(session, Error.BOUNDS); return; }
        }
        if (hasNext) read(session, token);
        else finish(session, null);
    }
    private void finish(Session session, Error error) {
        if (!active(session)) return;
        Slot slot = slots.get(session.kind);
        slot.active = null; cancel(session.cancel);
        boolean oldCalendarBounds = session.kind == Kind.CALENDAR && session.day != null
            && (!session.zone.equals(clock.timezone().toZoneId())
                || !session.day.equals(Instant.ofEpochMilli(clock.wallMillis()).atZone(clock.timezone().toZoneId()).toLocalDate()));
        if (session.revision < slot.changedRevision || oldCalendarBounds) {
            slot.pending = true;
            slot.due = oldCalendarBounds ? clock.monotonicMillis() : Math.min(slot.due, later(clock.monotonicMillis(), DEBOUNCE));
            start(session.kind); reschedule(); return;
        }
        Source incoming = new Source(state.epoch, session.kind, "read-" + generation + "-" + session.revision,
            session.revision, error == null ? clock.wallMillis() : 0, error == null,
            error == null ? new ArrayList<>(session.entries.values()) : Collections.<Entry>emptyList(),
            error == null ? "" : error.name().toLowerCase(Locale.ROOT), error != null);
        State next = FeishuPolicy.apply(state, incoming);
        if (next != state) { state = next; sink.source(incoming); }
        else if (state.source(session.kind) != null && session.revision < state.source(session.kind).lastChangeRevision) {
            slot.pending = true; slot.due = Math.min(slot.due, later(clock.monotonicMillis(), DEBOUNCE));
        }
        if (slot.pending) start(session.kind);
        reschedule();
    }
    private void tick() {
        alarm = null;
        if (!ready || stopped) return;
        long now = clock.monotonicMillis();
        if (now >= periodic) {
            periodic = later(now, PERIOD);
            for (Kind kind : Kind.values()) request(kind, now);
        }
        for (Kind kind : Kind.values()) {
            Slot slot = slots.get(kind);
            if (slot.active != null && now >= slot.active.deadline) finish(slot.active, Error.TIMEOUT);
            if (slot.active == null && slot.pending) start(kind);
        }
        reschedule();
    }
    private void reschedule() {
        cancel(alarm); alarm = null;
        if (!ready || stopped) return;
        long when = periodic;
        for (Slot slot : slots.values()) {
            if (slot.active != null) when = Math.min(when, slot.active.deadline);
            else if (slot.pending) when = Math.min(when, slot.due);
        }
        if (when != Long.MAX_VALUE) {
            long expectedGeneration = generation;
            alarm = clock.at(when, () -> { if (generation == expectedGeneration) tick(); });
        }
    }
    private long nextRevision() {
        if (revision == Long.MAX_VALUE) throw new IllegalStateException("revision exhausted");
        return ++revision;
    }
    private static long later(long now, long delay) { return now > Long.MAX_VALUE - delay ? Long.MAX_VALUE : now + delay; }
    private static void cancel(Cancel handle) { if (handle != null) handle.cancel(); }
    private static boolean same(Entry a, Entry b) {
        return a.id.equals(b.id) && a.title.equals(b.title) && a.startMillis == b.startMillis
            && a.endMillis == b.endMillis && a.dueMillis == b.dueMillis && a.allDay == b.allDay;
    }
    private static final class Slot {
        Session active; boolean pending; long due = Long.MAX_VALUE, changedRevision;
    }
    private static final class Session {
        final Kind kind; final long generation, revision, deadline;
        final Set<String> tokens = new HashSet<>();
        final Map<String, Entry> entries = new LinkedHashMap<>();
        int page; Cancel cancel; LocalDate day; ZoneId zone;
        Session(Kind kind, long generation, long revision, long deadline) {
            this.kind = kind; this.generation = generation; this.revision = revision; this.deadline = deadline;
        }
    }
}
