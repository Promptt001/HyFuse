package com.hyfuse.bridge.mind;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What "done" means for one goal, as checks the game can answer.
 *
 * <p>Simple goals ("get me 10 iron ingots", "craft 2 torches and mine 20 stone") are
 * read here without a model. Others are turned into the same JSON by one model call
 * and validated by {@link #fromJson}. A goal that fits no check gets
 * {@code operator_confirms}: only the operator can call it done.
 */
public final class GoalSpec {

    public enum Type { GAINED, HOLDS, EQUIPPED, WITHIN, SURVIVED, OPERATOR_CONFIRMS }

    /** One check. Unused fields are empty or zero. */
    public record Check(Type type, List<String> items, int count,
                        int x, int y, int z, int radius, String dimension, String text) {
        public Check {
            items = List.copyOf(items);
        }

        JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("type", type.name().toLowerCase(Locale.ROOT));
            switch (type) {
                case GAINED, HOLDS, EQUIPPED -> {
                    JsonArray a = new JsonArray();
                    items.forEach(a::add);
                    o.add("items", a);
                    if (type != Type.EQUIPPED) o.addProperty("count", count);
                }
                case WITHIN -> {
                    o.addProperty("x", x);
                    o.addProperty("y", y);
                    o.addProperty("z", z);
                    o.addProperty("radius", radius);
                    o.addProperty("dimension", dimension);
                }
                case SURVIVED -> o.addProperty("minutes", count);
                case OPERATOR_CONFIRMS -> o.addProperty("question", text);
            }
            return o;
        }
    }

    /** The answer for one check: {@code have} of {@code want}, in words. */
    public record Result(boolean met, int have, int want, String text) { }

    private final List<Check> checks;

    public GoalSpec(List<Check> checks) {
        if (checks.isEmpty()) throw new IllegalArgumentException("a goal needs at least one check");
        this.checks = List.copyOf(checks);
    }

    public List<Check> checks() {
        return checks;
    }

    public boolean needsOperator() {
        return checks.stream().anyMatch(c -> c.type() == Type.OPERATOR_CONFIRMS);
    }

    public static GoalSpec operatorConfirms(String goal) {
        return new GoalSpec(List.of(new Check(Type.OPERATOR_CONFIRMS, List.of(), 0, 0, 0, 0, 0, "",
                "Is this done: " + goal + "?")));
    }

    // ── evaluation ──────────────────────────────────────────────────────

    /**
     * @param banked net items put into containers during this goal, so that storing the
     *               iron does not undo "get 10 iron"
     */
    public List<Result> evaluate(WorldFacts start, WorldFacts now, Map<String, Integer> banked,
                                 long activeMs, boolean operatorSaidYes) {
        List<Result> out = new ArrayList<>();
        for (Check c : checks) {
            out.add(switch (c.type()) {
                case GAINED -> {
                    int stored = 0;
                    for (var e : banked.entrySet()) {
                        if (WorldFacts.matchesAny(e.getKey(), c.items())) stored += e.getValue();
                    }
                    int have = Math.max(0, now.count(c.items()) + stored - start.count(c.items()));
                    yield new Result(have >= c.count(), have, c.count(),
                            "gained " + have + "/" + c.count() + " " + String.join(" or ", c.items()));
                }
                case HOLDS -> {
                    int have = now.count(c.items());
                    yield new Result(have >= c.count(), have, c.count(),
                            "holding " + have + "/" + c.count() + " " + String.join(" or ", c.items()));
                }
                case EQUIPPED -> {
                    boolean on = now.equipped().stream().anyMatch(i -> WorldFacts.matchesAny(i, c.items()));
                    yield new Result(on, on ? 1 : 0, 1,
                            (on ? "wearing or holding " : "not wearing or holding ") + String.join(" or ", c.items()));
                }
                case WITHIN -> {
                    boolean dim = c.dimension().isEmpty() || c.dimension().equals(now.dimension());
                    int away = (int) Math.round(now.distanceTo(c.x(), c.y(), c.z()));
                    boolean there = dim && away <= c.radius();
                    yield new Result(there, there ? 1 : 0, 1, there ? "at the target place"
                            : dim ? away + " blocks from the target place" : "in the wrong dimension");
                }
                case SURVIVED -> {
                    int minutes = (int) (activeMs / 60_000L);
                    yield new Result(minutes >= c.count(), Math.min(minutes, c.count()), c.count(),
                            "survived " + minutes + "/" + c.count() + " minutes");
                }
                case OPERATOR_CONFIRMS -> new Result(operatorSaidYes, operatorSaidYes ? 1 : 0, 1,
                        operatorSaidYes ? "confirmed by the operator" : "waiting for the operator to confirm");
            });
        }
        return out;
    }

    // ── JSON ────────────────────────────────────────────────────────────

    public JsonArray toJson() {
        JsonArray a = new JsonArray();
        checks.forEach(c -> a.add(c.toJson()));
        return a;
    }

    /** Strict reader: throws with a plain reason, so a bad model answer is never half used. */
    public static GoalSpec fromJson(JsonArray arr, Predicate<String> itemExists) {
        if (arr == null || arr.isEmpty() || arr.size() > 6) {
            throw new IllegalArgumentException("expected 1 to 6 checks");
        }
        List<Check> out = new ArrayList<>();
        for (JsonElement el : arr) {
            JsonObject o = el.getAsJsonObject();
            Type type;
            try {
                type = Type.valueOf(o.get("type").getAsString().toUpperCase(Locale.ROOT));
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("unknown check type in " + o);
            }
            List<String> items = new ArrayList<>();
            if (o.has("items")) for (JsonElement i : o.getAsJsonArray("items")) items.add(WorldFacts.bare(i.getAsString()));
            else if (o.has("item")) items.add(WorldFacts.bare(o.get("item").getAsString()));
            int count = intOf(o, type == Type.SURVIVED ? "minutes" : "count", 1);
            switch (type) {
                case GAINED, HOLDS, EQUIPPED -> {
                    if (items.isEmpty()) throw new IllegalArgumentException("a check names no item");
                    for (String i : items) {
                        if (i.equals("*") || !i.matches("\\*?[a-z0-9_]+\\*?")) {
                            throw new IllegalArgumentException("bad item name '" + i + "'");
                        }
                        if (!i.contains("*") && !itemExists.test(i)) {
                            throw new IllegalArgumentException("no such item '" + i + "'");
                        }
                    }
                    if (count < 1 || count > 10_000) throw new IllegalArgumentException("bad count " + count);
                }
                case WITHIN -> {
                    for (String k : new String[] {"x", "y", "z"}) {
                        if (!o.has(k)) throw new IllegalArgumentException("a place needs " + k);
                    }
                }
                case SURVIVED -> {
                    if (count < 1 || count > 600) throw new IllegalArgumentException("bad minutes " + count);
                }
                case OPERATOR_CONFIRMS -> { }
            }
            out.add(new Check(type, items, count, intOf(o, "x", 0), intOf(o, "y", 0), intOf(o, "z", 0),
                    Math.max(1, Math.min(64, intOf(o, "radius", 4))),
                    o.has("dimension") ? o.get("dimension").getAsString() : "",
                    o.has("question") ? o.get("question").getAsString() : ""));
        }
        return new GoalSpec(out);
    }

    private static int intOf(JsonObject o, String k, int d) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? (int) Math.round(o.get(k).getAsDouble()) : d;
    }

    // ── plain sentences ─────────────────────────────────────────────────

    private static final Pattern CLAUSE = Pattern.compile(
            "(?:please )?(?:go )?(?:and )?(get|collect|gather|mine|dig|chop|craft|make|smelt|obtain|bring|find|fetch)"
            + "(?: me| us)?(?: up)?(?: to)?(?: (\\d{1,4}|an?|some))? ([a-z_ ]+?)(?: for me)?");

    /** Words people use, mapped to what the inventory calls them. */
    private static final Map<String, List<String>> ALIASES = Map.ofEntries(
            Map.entry("wood", List.of("*_log")), Map.entry("log", List.of("*_log")),
            Map.entry("plank", List.of("*_planks")), Map.entry("iron", List.of("raw_iron", "iron_ingot")),
            Map.entry("iron ore", List.of("raw_iron", "iron_ore", "deepslate_iron_ore")),
            Map.entry("gold", List.of("raw_gold", "gold_ingot")),
            Map.entry("gold ore", List.of("raw_gold", "gold_ore", "deepslate_gold_ore")),
            Map.entry("copper", List.of("raw_copper", "copper_ingot")),
            Map.entry("stone", List.of("cobblestone", "stone", "cobbled_deepslate")),
            Map.entry("cobble", List.of("cobblestone")), Map.entry("wool", List.of("*_wool")),
            Map.entry("bed", List.of("*_bed")), Map.entry("seed", List.of("wheat_seeds")));

    /**
     * Read a goal sentence. Returns null unless every clause was understood, because a
     * half-read goal would be called done too early.
     */
    public static GoalSpec fromText(String goal, Predicate<String> itemExists) {
        if (goal == null) return null;
        String text = goal.toLowerCase(Locale.ROOT).trim().replaceAll("[.!]+$", "").replaceAll("\\s+", " ");
        List<Check> out = new ArrayList<>();
        String verb = null;
        for (String part : text.split("\\s*(?:,\\s*(?:and\\s+|then\\s+)?|;\\s*|\\s+and\\s+then\\s+|\\s+then\\s+|\\s+and\\s+)")) {
            Matcher m = CLAUSE.matcher(part);
            if (!m.matches() && verb != null) m = CLAUSE.matcher(verb + " " + part); // "get 3 coal and 5 iron"
            if (!m.matches()) return null;
            verb = m.group(1);
            List<String> items = itemsFor(m.group(3).trim(), itemExists);
            if (items == null) return null;
            // Raw iron does not count when the player asked for something smelted.
            if (verb.equals("smelt")) items = items.stream().filter(i -> !i.startsWith("raw_")).toList();
            if (items.isEmpty()) return null;
            String n = m.group(2);
            int count = n == null || n.startsWith("a") || n.equals("some") ? 1 : Integer.parseInt(n);
            if (count < 1) return null;
            out.add(new Check(Type.GAINED, items, count, 0, 0, 0, 0, "", ""));
        }
        return out.isEmpty() || out.size() > 6 ? null : new GoalSpec(out);
    }

    private static List<String> itemsFor(String phrase, Predicate<String> itemExists) {
        for (String p : new String[] {phrase, singular(phrase)}) {
            List<String> alias = ALIASES.get(p);
            if (alias != null) return alias;
            String id = p.replace(' ', '_');
            if (itemExists.test(id)) return List.of(id);
        }
        return null;
    }

    private static String singular(String s) {
        if (s.endsWith("ves")) return s.substring(0, s.length() - 3) + "f";
        if (s.endsWith("ches") || s.endsWith("shes") || s.endsWith("xes")) return s.substring(0, s.length() - 2);
        if (s.endsWith("s") && !s.endsWith("ss")) return s.substring(0, s.length() - 1);
        return s;
    }

    /** Asked once, without tools, when {@link #fromText} cannot read the goal. */
    public static final String COMPILE_PROMPT = "Turn the Minecraft goal below into checks that the game can answer."
            + " Reply with one JSON array and nothing else. Allowed checks:\n"
            + "{\"type\":\"gained\",\"items\":[\"iron_ingot\"],\"count\":10}  items newly obtained\n"
            + "{\"type\":\"holds\",\"items\":[\"torch\"],\"count\":8}  items in the inventory now\n"
            + "{\"type\":\"equipped\",\"items\":[\"iron_chestplate\"]}  worn or in hand\n"
            + "{\"type\":\"within\",\"x\":0,\"y\":64,\"z\":0,\"radius\":4,\"dimension\":\"minecraft:overworld\"}"
            + "  only if the goal gives the coordinates\n"
            + "{\"type\":\"survived\",\"minutes\":10}\n"
            + "{\"type\":\"operator_confirms\",\"question\":\"Does the house look finished?\"}"
            + "  for anything the checks above cannot prove, such as a building\n"
            + "Use Minecraft item ids. \"*_log\" matches every log. Cover every part of the goal.\n\nGoal: ";
}
