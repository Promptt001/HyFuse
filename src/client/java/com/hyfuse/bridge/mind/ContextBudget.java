package com.hyfuse.bridge.mind;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Keeps a long goal inside the model's context window.
 *
 * <p>Nothing changes while the request fits. When it does not, the history is cut well
 * below the limit in one go, and the cuts stay in place. Between cuts every request
 * starts with the same bytes, so a provider can reuse its prompt cache.
 *
 * <p>Order of cuts: snapshots that a newer one replaces, repeated identical results,
 * other old results, then whole old turns. A cut never separates a tool call from its
 * result, which providers reject.
 */
public final class ContextBudget {

    /** After a cut the history is at most this share of the room. */
    static final double LOW_WATER = 0.7;
    /** The newest tool results are never cut by the first passes. */
    static final int KEEP_RECENT = 4;

    private static final Set<String> REPLACED_BY_NEWER =
            Set.of("get-agent-snapshot", "list-inventory", "get-current-action", "standing-status");

    /** What one call to {@link #fit} did. */
    public record Cut(int shortened, int turnsDropped, long charsBefore, long charsAfter) {
        public boolean changed() {
            return shortened > 0 || turnsDropped > 0;
        }
    }

    private ContextBudget() { }

    /** Tokens the reply may need: a fifth of the window, at most 32,000. */
    public static int reserve(int window) {
        return Math.min(window / 5, 32_000);
    }

    /**
     * Cut {@code history} in place when it no longer fits.
     *
     * @param window       context window in tokens; 0 means unknown, so nothing is cut
     * @param fixedChars   characters of the request outside the history (the tool list)
     * @param charsPerToken measured ratio, or 4 when unknown
     * @param recap        text that stands in for dropped turns
     */
    public static Cut fit(List<JsonObject> history, int window, long fixedChars, double charsPerToken, String recap) {
        long before = size(history);
        if (window <= 0) return new Cut(0, 0, before, before);
        long room = (long) ((window - reserve(window)) * charsPerToken) - fixedChars;
        // Even with an oversized tool list, leave enough to act on.
        room = Math.max(room, (long) (window * charsPerToken / 10));
        if (before <= room) return new Cut(0, 0, before, before);
        long target = (long) (room * LOW_WATER);

        int shortened = 0;
        Map<String, String> names = callNames(history);
        Set<String> seenNewer = new HashSet<>();
        Map<String, Boolean> seenText = new HashMap<>();
        int results = 0;
        for (int i = history.size() - 1; i >= 0; i--) {
            JsonObject m = history.get(i);
            if (!isTool(m)) continue;
            results++;
            String name = names.getOrDefault(id(m), "tool");
            String text = content(m);
            boolean stale = REPLACED_BY_NEWER.contains(name) && !seenNewer.add(name);
            boolean repeat = text.length() > 200 && seenText.put(text, true) != null;
            if (results > 1 && (stale || repeat) && text.length() > 160) {
                replace(m, "[older " + name + " result removed: " + (stale ? "a newer one follows" : "same as a later one") + "]");
                shortened++;
            }
        }
        long now = size(history);
        for (int i = 0; i < history.size() && now > target; i++) {
            JsonObject m = history.get(i);
            if (!isTool(m) || toolsAfter(history, i) < KEEP_RECENT) continue;
            String text = content(m);
            if (text.length() <= 300) continue;
            replace(m, text.substring(0, 200) + " …[" + (text.length() - 200) + " more characters removed to save space]");
            shortened++;
            now = size(history);
        }
        int dropped = 0;
        int head = headLength(history);
        while (now > target) {
            int cut = nextTurnStart(history, head + 1);
            if (cut < 0) break;
            history.subList(head, cut).clear();
            dropped++;
            now = size(history);
        }
        if (dropped > 0) {
            JsonObject note = new JsonObject();
            note.addProperty("role", "user");
            note.addProperty("content", "[Earlier turns were removed to save space.]\n" + recap);
            // One recap only: an older one would describe an older state.
            history.removeIf(m -> "user".equals(role(m)) && content(m).startsWith("[Earlier turns were removed"));
            history.add(headLength(history), note);
        }
        return new Cut(shortened, dropped, before, size(history));
    }

    /** Messages before the first assistant turn: the rules, the state and the kickoff. */
    private static int headLength(List<JsonObject> h) {
        int i = 0;
        while (i < h.size() && !"assistant".equals(role(h.get(i)))
                && !content(h.get(i)).startsWith("[Earlier turns were removed")) i++;
        return i;
    }

    /** Index of the next assistant message at or after {@code from}, never the last turn. */
    private static int nextTurnStart(List<JsonObject> h, int from) {
        int last = -1;
        for (int i = h.size() - 1; i >= 0; i--) {
            if ("assistant".equals(role(h.get(i)))) {
                last = i;
                break;
            }
        }
        for (int i = from; i <= last; i++) if ("assistant".equals(role(h.get(i)))) return i;
        return -1;
    }

    private static int toolsAfter(List<JsonObject> h, int index) {
        int n = 0;
        for (int i = index + 1; i < h.size(); i++) if (isTool(h.get(i))) n++;
        return n;
    }

    private static Map<String, String> callNames(List<JsonObject> h) {
        Map<String, String> names = new HashMap<>();
        for (JsonObject m : h) {
            if (!m.has("tool_calls") || !m.get("tool_calls").isJsonArray()) continue;
            for (JsonElement el : m.getAsJsonArray("tool_calls")) {
                if (!el.isJsonObject()) continue;
                JsonObject c = el.getAsJsonObject();
                if (c.has("id") && c.has("function") && c.get("function").isJsonObject()
                        && c.getAsJsonObject("function").has("name")) {
                    names.put(c.get("id").getAsString(), c.getAsJsonObject("function").get("name").getAsString());
                }
            }
        }
        return names;
    }

    public static long size(List<JsonObject> history) {
        long n = 0;
        for (JsonObject m : history) n += m.toString().length();
        return n;
    }

    public static long size(JsonArray a) {
        return a == null ? 0 : a.toString().length();
    }

    private static boolean isTool(JsonObject m) {
        return "tool".equals(role(m));
    }

    private static String role(JsonObject m) {
        return m.has("role") && m.get("role").isJsonPrimitive() ? m.get("role").getAsString() : "";
    }

    private static String id(JsonObject m) {
        return m.has("tool_call_id") && m.get("tool_call_id").isJsonPrimitive() ? m.get("tool_call_id").getAsString() : "";
    }

    private static String content(JsonObject m) {
        return m.has("content") && m.get("content").isJsonPrimitive() ? m.get("content").getAsString() : "";
    }

    private static void replace(JsonObject m, String text) {
        m.addProperty("content", text);
    }
}
