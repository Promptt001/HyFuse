package com.hyfuse.bridge.mind;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Rules for what a memory record must say, which ones come back for a task, and how a
 * lesson earns trust. Records stay plain JSON; this class only reads and shapes them.
 */
public final class Mind {

    /** At most this many recalled items per goal, in at most this many characters. */
    static final int RECALL_ITEMS = 3;
    static final int RECALL_CHARS = 1500;

    private static final Set<String> STOP = Set.of("the", "and", "for", "with", "from", "into", "that", "this",
            "then", "you", "are", "was", "not", "but", "get", "make", "some", "near", "when", "before", "after",
            "never", "always", "use", "any", "all", "have", "has", "its");

    private Mind() { }

    // ── shaping ─────────────────────────────────────────────────────────

    /**
     * Fill in what a record needs, and correct claims the writer may not make.
     * Returns a reason to reject, or null when the record is fine.
     */
    public static String shape(JsonObject rec, Driver driver, String dimension, String goalId) {
        String kind = text(rec, "kind").toLowerCase(Locale.ROOT);
        String origin = text(rec, "origin").toLowerCase(Locale.ROOT);
        if (driver != Driver.OPERATOR && (origin.isEmpty() || origin.equals("operator") || origin.equals("game"))) {
            origin = "agent"; // a model cannot speak for the operator or for the game
        }
        if (origin.isEmpty()) origin = "operator";
        rec.addProperty("origin", origin);
        if (text(rec, "evidence").isEmpty()) rec.addProperty("evidence", origin.equals("operator") ? "stated" : "unverified");
        if (rec.has("position") && rec.get("position").isJsonObject() && text(rec, "dimension").isEmpty()) {
            rec.addProperty("dimension", dimension);
        }
        if (kind.equals("policy")) return "reflexes are saved with policy-save, not memory-save";
        if (kind.equals("process")) return "standing processes keep their own records; use standing-start";
        if (kind.equals("lesson") || kind.equals("skill")) {
            if (origin.equals("chat")) return "something said in game chat cannot become a " + kind;
            if (kind.equals("lesson") && text(rec, "note").isBlank()) return "a lesson needs a note that states the rule";
            // Trust is earned by results; a writer cannot grant it.
            rec.addProperty("status", kind.equals("lesson") ? "proposed" : "draft");
            rec.addProperty("wins", 0);
            rec.addProperty("losses", 0);
            rec.addProperty("bornIn", goalId == null ? "" : goalId);
        }
        if (!rec.has("triggers") || !rec.get("triggers").isJsonArray()) {
            JsonArray t = new JsonArray();
            words(text(rec, "id").replace(':', ' ') + " " + text(rec, "note")).stream().limit(12).forEach(t::add);
            rec.add("triggers", t);
        }
        return null;
    }

    // ── recall ──────────────────────────────────────────────────────────

    /** The recalled text and the ids it came from. */
    public record Recall(String text, List<String> ids) { }

    /**
     * Pick the few records that bear on a task. Lessons must be active, places must be in
     * this dimension unless the task names another, and something must actually match.
     */
    public static Recall recall(String task, List<JsonObject> records, WorldFacts now) {
        Set<String> want = words(task);
        record Scored(int score, String id, String line) { }
        List<Scored> found = new ArrayList<>();
        for (JsonObject r : records) {
            String kind = text(r, "kind");
            if (Set.of("policy", "process", "goal", "death", "skill").contains(kind)) continue;
            if (kind.equals("lesson") && !text(r, "status").equals("active")) continue;
            String dim = text(r, "dimension");
            boolean placed = r.has("position") && r.get("position").isJsonObject();
            if (placed && !dim.isEmpty() && !dim.equals(now.dimension())
                    && !task.toLowerCase(Locale.ROOT).contains(WorldFacts.bare(dim).replace("the_", ""))) continue;
            int hits = 0;
            Set<String> have = new HashSet<>(words(text(r, "id").replace(':', ' ')));
            if (r.has("triggers") && r.get("triggers").isJsonArray()) {
                for (JsonElement t : r.getAsJsonArray("triggers")) have.addAll(words(t.getAsString()));
            }
            if (r.has("contents") && r.get("contents").isJsonArray()) {
                for (JsonElement c : r.getAsJsonArray("contents")) {
                    if (c.isJsonObject()) have.addAll(words(WorldFacts.bare(text(c.getAsJsonObject(), "name")).replace('_', ' ')));
                }
            }
            for (String w : want) for (String h : have) if (alike(w, h)) { hits++; break; }
            if (hits == 0) continue;
            int score = hits * 3 + (kind.equals("lesson") ? 4 : 0);
            if (placed) {
                JsonObject p = r.getAsJsonObject("position");
                if (p.has("x") && p.has("y") && p.has("z")
                        && now.distanceTo(p.get("x").getAsDouble(), p.get("y").getAsDouble(), p.get("z").getAsDouble()) <= 64) score += 3;
            }
            found.add(new Scored(score, text(r, "id"), line(r)));
        }
        found.sort(Comparator.comparingInt((Scored s) -> -s.score()).thenComparing(Scored::id));
        StringBuilder sb = new StringBuilder();
        List<String> ids = new ArrayList<>();
        for (Scored s : found) {
            if (ids.size() == RECALL_ITEMS) break;
            if (sb.length() + s.line().length() + 1 > RECALL_CHARS) continue; // whole items only
            sb.append(s.line()).append('\n');
            ids.add(s.id());
        }
        return new Recall(sb.toString().trim(), ids);
    }

    /** One record in one line, with where it came from. */
    static String line(JsonObject r) {
        StringBuilder sb = new StringBuilder("- ").append(text(r, "id"));
        if (r.has("position") && r.get("position").isJsonObject()) {
            JsonObject p = r.getAsJsonObject("position");
            sb.append(" at ").append(text(p, "x")).append(' ').append(text(p, "y")).append(' ').append(text(p, "z"));
            if (!text(r, "dimension").isEmpty()) sb.append(" (").append(WorldFacts.bare(text(r, "dimension"))).append(')');
        }
        if (r.has("contents") && r.get("contents").isJsonArray()) {
            java.util.Map<String, Integer> sum = new java.util.TreeMap<>();
            for (JsonElement c : r.getAsJsonArray("contents")) {
                if (c.isJsonObject()) sum.merge(WorldFacts.bare(text(c.getAsJsonObject(), "name")),
                        c.getAsJsonObject().get("count").getAsInt(), Integer::sum);
            }
            sb.append(": ").append(sum.isEmpty() ? "empty" : String.join(", ", sum.entrySet().stream()
                    .sorted((a, b) -> b.getValue() - a.getValue()).limit(8)
                    .map(e -> e.getValue() + " " + e.getKey()).toList()));
        }
        if (!text(r, "note").isBlank()) sb.append(": ").append(GoalRun.clip(text(r, "note").replaceAll("\\s+", " "), 400));
        String ev = text(r, "evidence"), or = text(r, "origin");
        if (!ev.isEmpty() || !or.isEmpty()) sb.append(" [").append((or + " " + ev).trim()).append(']');
        return sb.toString();
    }

    // ── lessons ─────────────────────────────────────────────────────────

    /**
     * Update lessons after a goal. A proposed lesson becomes active when a later, separate
     * goal of the same sort succeeds. An active one that was shown twice in goals that
     * failed is retired. Returns the records that changed.
     */
    public static List<JsonObject> settleLessons(List<JsonObject> records, String goalId, String goal,
                                                 boolean met, List<String> shown) {
        List<JsonObject> changed = new ArrayList<>();
        Set<String> about = words(goal);
        for (JsonObject r : records) {
            if (!text(r, "kind").equals("lesson")) continue;
            String status = text(r, "status");
            boolean same = false;
            if (r.has("triggers") && r.get("triggers").isJsonArray()) {
                for (JsonElement t : r.getAsJsonArray("triggers")) {
                    for (String w : words(t.getAsString())) for (String g : about) same |= alike(w, g);
                }
            }
            if (met && same && !text(r, "bornIn").equals(goalId)) {
                r.addProperty("wins", num(r, "wins") + 1);
                if (status.equals("proposed")) {
                    r.addProperty("status", "active");
                    r.addProperty("evidence", "observed");
                }
                changed.add(r);
            } else if (!met && status.equals("active") && shown.contains(text(r, "id"))) {
                r.addProperty("losses", num(r, "losses") + 1);
                if (num(r, "losses") >= 2 && num(r, "losses") >= num(r, "wins")) r.addProperty("status", "retired");
                changed.add(r);
            }
        }
        return changed;
    }

    // ── words ───────────────────────────────────────────────────────────

    static Set<String> words(String s) {
        Set<String> out = new LinkedHashSet<>();
        for (String w : s.toLowerCase(Locale.ROOT).split("[^a-z]+")) if (w.length() > 2 && !STOP.contains(w)) out.add(w);
        return out;
    }

    /** Equal, or one is the start of the other and long enough to mean the same ("torch", "torches"). */
    static boolean alike(String a, String b) {
        return a.equals(b) || (a.length() >= 4 && b.length() >= 4 && (a.startsWith(b) || b.startsWith(a)));
    }

    static String text(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }

    static int num(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsInt() : 0;
    }
}
