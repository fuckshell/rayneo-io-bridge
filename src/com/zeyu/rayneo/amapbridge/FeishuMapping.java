package com.zeyu.rayneo.amapbridge;

import java.util.*;
import static com.zeyu.rayneo.amapbridge.FeishuSnapshot.*;

/** Conversion boundary for verified raw Feishu units, separate from normalized policy. */
public final class FeishuMapping {
    private FeishuMapping() {}
    public static CalendarInput calendar(Object row, Set<String> visibleCalendars) {
        try {
            String calendar = identity(field(row, "calendar_id"));
            String key = identity(field(row, "key"));
            String display = enumName(field(row, "display_type"), "INVISIBLE");
            String status = enumName(field(row, "status"), "TENTATIVE");
            String attendee = enumName(field(row, "self_attendee_status"), "NEEDS_ACTION");
            Object summary = field(row, "summary");
            return new CalendarInput(calendar, key, secondsToMillis(number(field(row, "original_time"), false)),
                secondsToMillis(number(field(row, "start_time"), false)),
                secondsToMillis(number(field(row, "end_time"), false)), bool(field(row, "is_all_day"), false),
                visibleCalendars.contains(calendar) && !"INVISIBLE".equals(display),
                "CANCELED".equals(status) || "DELETED".equals(status), "DECLINE".equals(attendee),
                summary == null ? Collections.<TitleNode>emptyList() : Collections.singletonList(
                    new TitleNode("text", (String)summary, Collections.<TitleNode>emptyList())));
        } catch (ReflectiveOperationException | ClassCastException | NullPointerException error) {
            throw new IllegalArgumentException("invalid calendar row", error);
        }
    }
    public static TaskInput task(Object row) {
        try {
            Object assignees = field(row, "assignees");
            if (!(assignees instanceof List<?>) || ((List<?>)assignees).size() > 10000)
                throw new IllegalArgumentException("invalid assignment list");
            List<String> ids = new ArrayList<>();
            for (Object assignee : (List<?>)assignees) ids.add(identity(field(assignee, "assignee_id")));
            return new TaskInput(identity(field(row, "guid")), secondsToMillis(number(field(row, "due_time"), true)),
                bool(field(row, "is_all_day"), true), ids,
                number(field(row, "display_completed_milli_time"), true) != 0,
                number(field(row, "deleted_milli_time"), true) != 0,
                number(field(row, "hidden_milli_time"), true) != 0, richTitle(field(row, "rich_summary")));
        } catch (ReflectiveOperationException | ClassCastException | NullPointerException error) {
            throw new IllegalArgumentException("invalid task row", error);
        }
    }
    private static String identity(Object value) {
        if (!(value instanceof String)) throw new IllegalArgumentException("missing identity");
        return FeishuSnapshot.required((String)value);
    }
    private static long number(Object value, boolean optional) {
        if (value == null && optional) return 0;
        if (!(value instanceof Long) || (Long)value < 0) throw new IllegalArgumentException("invalid timestamp");
        return (Long)value;
    }
    private static boolean bool(Object value, boolean optional) {
        if (value == null && optional) return false;
        if (!(value instanceof Boolean)) throw new IllegalArgumentException("invalid all-day flag");
        return (Boolean)value;
    }
    private static String enumName(Object value, String fallback) {
        if (value == null) return fallback;
        if (value instanceof Enum<?>) return ((Enum<?>)value).name();
        if (value instanceof String) return (String)value;
        throw new IllegalArgumentException("invalid status");
    }
    public static List<TitleNode> richTitle(Object content) {
        try {
            Object rich = field(content, "rich_text");
            Map<?, ?> elements = (Map<?, ?>) field(rich, "elements");
            return titles((List<?>) field(rich, "element_ids"), elements,
                new HashSet<String>(), new int[] {512, 2048}, 0);
        } catch (ReflectiveOperationException | IllegalArgumentException | ClassCastException | NullPointerException failure) {
            return Collections.emptyList();
        }
    }
    private static List<TitleNode> titles(List<?> ids, Map<?, ?> elements, Set<String> active,
            int[] budget, int depth) throws ReflectiveOperationException {
        if (depth > 16 || ids == null || elements == null) throw new IllegalArgumentException("invalid title graph");
        List<TitleNode> result = new ArrayList<>();
        for (Object rawId : ids) {
            if (--budget[0] < 0 || !(rawId instanceof String)) throw new IllegalArgumentException("title node limit");
            String id = (String) rawId;
            if (!active.add(id)) throw new IllegalArgumentException("title cycle");
            Object node = elements.get(id);
            Object rawTag = field(node, "tag");
            String tag = rawTag instanceof Enum<?> ? ((Enum<?>) rawTag).name() : (String) rawTag;
            String labelField;
            switch (tag) {
                case "TEXT": labelField = "text"; break;
                case "A": labelField = "anchor"; break;
                case "AT": labelField = "at"; break;
                case "MENTION": labelField = "mention"; break;
                case "P": case "DIV": case "B": case "I": case "U": case "LINK":
                case "H1": case "H2": case "H3": case "H4": case "H5": case "H6":
                case "UL": case "OL": case "LI": case "QUOTE":
                    result.add(new TitleNode("group", "", titles((List<?>) field(node, "child_ids"),
                        elements, active, budget, depth+1)));
                    active.remove(id);
                    continue;
                default: throw new IllegalArgumentException("unsupported title node");
            }
            // Only display labels: never read inner_text, href, preview, or body fields.
            Object label = field(field(node, "property"), labelField);
            Object value = field(label, "content");
            if (!(value instanceof String)) throw new IllegalArgumentException("missing title label");
            String text = (String) value;
            budget[1] -= text.length();
            if (budget[1] < 0) throw new IllegalArgumentException("title text limit");
            result.add(new TitleNode("A".equals(tag) ? "link" : "TEXT".equals(tag) ? "text" : "mention",
                text, Collections.<TitleNode>emptyList()));
            active.remove(id);
        }
        return result;
    }
    private static Object field(Object object, String name) throws ReflectiveOperationException {
        return object.getClass().getField(name).get(object);
    }
    public static long secondsToMillis(long seconds) {
        if (seconds < 0 || seconds > Long.MAX_VALUE / 1000)
            throw new IllegalArgumentException("timestamp outside milliseconds range");
        return seconds * 1000;
    }
}
