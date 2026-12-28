package com.hyfuse.bridge.mind;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Skills: saved task lists that run without a model. {@code enqueue-tasks
 * {"skill":"collect-wood","params":{"count":8}}} runs one.
 *
 * <p>A skill has a check, and the game answers it. After three checked successes in at
 * least two places it is trusted. The trust belongs to the exact steps: editing them
 * changes the digest and starts again from draft.
 */
public final class SkillBook {

    static final int TRUST_WINS = 3;
    static final int TRUST_PLACES = 2;
    static final int MAX_STEPS = 12;

    private static final Pattern PARAM = Pattern.compile("\\{\\{([a-zA-Z][a-zA-Z0-9]*)}}");

    private SkillBook() { }

    public static String id(String name) {
        String n = name.trim().toLowerCase(java.util.Locale.ROOT);
        return n.startsWith("skill:") ? n : "skill:" + n;
    }

    /** Shipped skills. They start as drafts like any other. */
    public static List<JsonObject> starters() {
        return List.of(
            skill("collect-wood", "Chop the nearest trees.", "{\"count\":8}",
                "[{\"tool\":\"mine-blocks\",\"args\":{\"mode\":\"chop-tree\",\"filter\":[\"oak_log\",\"birch_log\",\"spruce_log\","
                + "\"jungle_log\",\"acacia_log\",\"dark_oak_log\",\"cherry_log\",\"mangrove_log\"],\"count\":\"{{count}}\"}}]",
                "{\"type\":\"gained\",\"items\":[\"*_log\"],\"count\":\"{{count}}\"}"),
            skill("collect-stone", "Mine cobblestone. Needs a pickaxe.", "{\"count\":16}",
                "[{\"tool\":\"mine-blocks\",\"args\":{\"block\":\"stone\",\"count\":\"{{count}}\"}}]",
                "{\"type\":\"gained\",\"items\":[\"cobblestone\"],\"count\":\"{{count}}\"}"),
            skill("mine-ore", "Mine one kind of ore and collect what it drops. Needs the right pickaxe.",
                "{\"ore\":\"iron_ore\",\"drop\":\"raw_iron\",\"count\":8}",
                "[{\"tool\":\"mine-blocks\",\"args\":{\"filter\":[\"{{ore}}\",\"deepslate_{{ore}}\"],\"count\":\"{{count}}\"}}]",
                "{\"type\":\"gained\",\"items\":[\"{{drop}}\"],\"count\":\"{{count}}\"}"),
            skill("bank-item", "Walk to a chest and store one kind of item. Also needs x, y and z of the chest.",
                "{\"item\":\"cobblestone\",\"count\":64}",
                "[{\"tool\":\"goto-coords\",\"args\":{\"x\":\"{{x}}\",\"y\":\"{{y}}\",\"z\":\"{{z}}\"},\"onFail\":\"abort\"},"
                + "{\"tool\":\"deposit-items\",\"args\":{\"name\":\"{{item}}\",\"count\":\"{{count}}\",\"x\":\"{{x}}\",\"y\":\"{{y}}\",\"z\":\"{{z}}\"}}]",
                "{\"type\":\"moved\",\"count\":1}"));
    }

    private static JsonObject skill(String name, String note, String params, String tasks, String check) {
        JsonObject r = new JsonObject();
        r.addProperty("id", id(name));
        r.addProperty("kind", "skill");
        r.addProperty("note", note);
        r.add("params", JsonParser.parseString(params));
        r.add("tasks", JsonParser.parseString(tasks));
        r.add("check", JsonParser.parseString(check));
        r.addProperty("origin", "operator");
        r.addProperty("evidence", "unverified");
        reset(r);
        return r;
    }

    private static void reset(JsonObject r) {
        r.addProperty("status", "draft");
        r.addProperty("wins", 0);
        r.addProperty("runs", 0);
        r.add("places", new JsonArray());
        r.addProperty("digest", digest(r));
    }

    /** Check a skill somebody wants to save. Null when it is usable; sets draft state. */
    public static String validate(JsonObject r, Set<String> legTools) {
        if (!r.has("tasks") || !r.get("tasks").isJsonArray() || r.getAsJsonArray("tasks").isEmpty()) {
            return "a skill needs a 'tasks' array";
        }
        if (r.getAsJsonArray("tasks").size() > MAX_STEPS) return "a skill has at most " + MAX_STEPS + " tasks";
        for (JsonElement e : r.getAsJsonArray("tasks")) {
            if (!e.isJsonObject() || !legTools.contains(Mind.text(e.getAsJsonObject(), "tool"))) {
                return "a task names a tool that a task list cannot run: " + e;
            }
        }
        if (!r.has("check") || !r.get("check").isJsonObject()) return "a skill needs a 'check' the game can answer";
        String type = Mind.text(r.getAsJsonObject("check"), "type");
        if (!type.equals("gained") && !type.equals("moved")) return "a skill's check is 'gained' or 'moved'";
        reset(r);
        return null;
    }

    /** The task list with every parameter filled in. Throws when one is missing. */
    public static JsonArray expand(JsonObject skill, JsonObject given) {
        return fill(skill.get("tasks"), values(skill, given)).getAsJsonArray();
    }

    private static JsonObject values(JsonObject skill, JsonObject given) {
        JsonObject v = skill.has("params") && skill.get("params").isJsonObject()
                ? skill.getAsJsonObject("params").deepCopy() : new JsonObject();
        if (given != null) for (var e : given.entrySet()) v.add(e.getKey(), e.getValue());
        return v;
    }

    private static JsonElement fill(JsonElement e, JsonObject v) {
        if (e.isJsonObject()) {
            JsonObject o = new JsonObject();
            for (var x : e.getAsJsonObject().entrySet()) o.add(x.getKey(), fill(x.getValue(), v));
            return o;
        }
        if (e.isJsonArray()) {
            JsonArray a = new JsonArray();
            for (JsonElement x : e.getAsJsonArray()) a.add(fill(x, v));
            return a;
        }
        if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) return e;
        String s = e.getAsString();
        Matcher whole = PARAM.matcher(s);
        if (whole.matches()) return need(v, whole.group(1)); // keeps a number a number
        StringBuilder sb = new StringBuilder();
        Matcher m = PARAM.matcher(s);
        while (m.find()) m.appendReplacement(sb, Matcher.quoteReplacement(need(v, m.group(1)).getAsString()));
        m.appendTail(sb);
        return new com.google.gson.JsonPrimitive(sb.toString());
    }

    private static JsonElement need(JsonObject v, String k) {
        if (!v.has(k) || !v.get(k).isJsonPrimitive()) throw new IllegalArgumentException("the skill needs the parameter '" + k + "'");
        return v.get(k);
    }

    /** Did the run do what the skill promises? */
    public static boolean passed(JsonObject skill, JsonObject given, WorldFacts before, WorldFacts after, JsonObject result) {
        JsonObject check = fill(skill.get("check"), values(skill, given)).getAsJsonObject();
        int want = check.has("count") ? (int) Double.parseDouble(check.get("count").getAsString()) : 1;
        if (Mind.text(check, "type").equals("moved")) {
            int moved = 0;
            if (result.has("results")) for (JsonElement e : result.getAsJsonArray("results")) {
                JsonObject leg = e.getAsJsonObject();
                if (Mind.text(leg, "tool").equals("deposit-items") && leg.has("result") && leg.get("result").isJsonObject()) {
                    moved += Mind.num(leg.getAsJsonObject("result"), "moved");
                }
            }
            return moved >= want;
        }
        List<String> items = new ArrayList<>();
        for (JsonElement i : check.getAsJsonArray("items")) items.add(i.getAsString());
        return after.count(items) - before.count(items) >= want;
    }

    /** Record one run. A failure after trust sends the skill back to draft. */
    public static void record(JsonObject skill, boolean passed, WorldFacts at) {
        skill.addProperty("runs", Mind.num(skill, "runs") + 1);
        if (!digest(skill).equals(Mind.text(skill, "digest"))) reset(skill); // edited by hand since it was saved
        if (!passed) {
            skill.addProperty("losses", Mind.num(skill, "losses") + 1);
            skill.addProperty("wins", 0);
            skill.add("places", new JsonArray());
            skill.addProperty("status", "draft");
            return;
        }
        skill.addProperty("wins", Mind.num(skill, "wins") + 1);
        String cell = at.dimension() + ":" + Math.floorDiv(at.x(), 64) + ":" + Math.floorDiv(at.z(), 64);
        Set<String> places = new HashSet<>();
        for (JsonElement p : skill.getAsJsonArray("places")) places.add(p.getAsString());
        if (places.add(cell) && places.size() <= 8) skill.getAsJsonArray("places").add(cell);
        if (Mind.num(skill, "wins") >= TRUST_WINS && places.size() >= TRUST_PLACES) {
            skill.addProperty("status", "trusted");
            skill.addProperty("evidence", "observed");
        }
    }

    public static boolean trusted(JsonObject skill) {
        return Mind.text(skill, "status").equals("trusted") && digest(skill).equals(Mind.text(skill, "digest"));
    }

    static String digest(JsonObject r) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(
                    (r.get("tasks") + "|" + r.get("check")).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", h[i]));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** One line per skill for the prompt: name, parameters, state. */
    public static String list(List<JsonObject> records) {
        StringBuilder sb = new StringBuilder();
        for (JsonObject r : records) {
            if (!Mind.text(r, "kind").equals("skill")) continue;
            JsonObject p = r.has("params") && r.get("params").isJsonObject() ? r.getAsJsonObject("params") : new JsonObject();
            sb.append("- ").append(Mind.text(r, "id").substring("skill:".length())).append(' ').append(p)
              .append(trusted(r) ? " (trusted): " : " (draft): ").append(GoalRun.clip(Mind.text(r, "note"), 120)).append('\n');
        }
        return sb.toString().trim();
    }

    static Map<String, Integer> limits() {
        return Map.of("wins", TRUST_WINS, "places", TRUST_PLACES);
    }
}
