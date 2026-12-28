package com.hyfuse.bridge.mind;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Guard, memory rules, skills, context cutting and files. No Minecraft. */
public final class MindTest {

    static int failures = 0;

    static void check(String label, boolean ok, Object got) {
        System.out.println((ok ? "ok   " : "FAIL ") + label + (ok ? "" : " (got " + got + ")"));
        if (!ok) failures++;
    }

    static JsonObject json(String s) {
        return JsonParser.parseString(s).getAsJsonObject();
    }

    static final ActionGuard.Scene SCENE = new ActionGuard.Scene() {
        public String blockAt(int x, int y, int z) { return x == 5 ? "chest" : "stone"; }
        public int[] playerPos() { return new int[] {0, 64, 0}; }
        public int[] home() { return new int[] {0, 64, 0}; }
        public List<String> players() { return List.of("Zombiekiller", "Steve"); }
        public List<String> friends() { return List.of("creepo"); }
    };

    static void guard(String tool, String args, boolean refused) {
        String r = ActionGuard.check(Driver.LOOP, tool, json(args), SCENE, Settings.defaults());
        check((refused ? "refused: " : "allowed: ") + tool + " " + args, (r != null) == refused, r);
    }

    static WorldFacts at(int x, Map<String, Integer> items) {
        return new WorldFacts(items, Set.of(), x, 64, 0, "minecraft:overworld", 20, 20, 300, false, 0, List.of(), 1L);
    }

    public static void main(String[] a) throws Exception {
        // ── guard ──
        guard("send-chat", "{\"message\":\"hello, I will bring 3 iron\"}", false);
        guard("send-chat", "{\"message\":\"base is at 120 64 -300\"}", true);
        guard("send-chat", "{\"message\":\"x: 120\"}", true);
        guard("send-chat", "{\"message\":\"#mine diamond_ore\"}", true);
        guard("send-chat", "{\"message\":\"/op Steve\"}", true);
        guard("send-chat", "{\"message\":\"/home\"}", false);
        guard("attack-entity", "{\"entityName\":\"nearest_hostile\"}", false);
        guard("attack-entity", "{\"entityName\":\"Steve\"}", true);
        guard("attack-entity", "{\"entityName\":\"creepo\"}", true);
        guard("dig-block", "{\"x\":1,\"y\":64,\"z\":1}", false);
        guard("dig-block", "{\"x\":0,\"y\":63,\"z\":0}", true);
        guard("dig-block", "{\"x\":5,\"y\":64,\"z\":1}", true);
        guard("mine-blocks", "{\"block\":\"minecraft:chest\"}", true);
        guard("mine-blocks", "{\"block\":\"iron_ore\"}", false);
        guard("goto-coords", "{\"x\":9000,\"y\":64,\"z\":0}", true);
        guard("goto-coords", "{\"x\":900,\"y\":64,\"z\":0}", false);
        guard("drop-items", "{\"items\":[{\"name\":\"diamond_pickaxe\"}]}", true);
        guard("drop-items", "{\"items\":[\"dirt\"]}", false);
        guard("drop-items", "{\"dropAll\":true}", true);
        guard("policy-forget", "{\"id\":\"survival:eat\"}", true);
        guard("enqueue-tasks", "{\"tasks\":[{\"tool\":\"goto-coords\",\"args\":{\"x\":1,\"y\":2,\"z\":3}},"
                + "{\"tool\":\"mine-blocks\",\"args\":{\"block\":\"white_bed\"}}]}", true);
        guard("place-block", "{\"block\":\"tnt\"}", true);
        check("an unreadable call is refused, not let through",
                ActionGuard.check(Driver.AGENT, "goto-coords", json("{\"x\":\"far\",\"z\":1}"), SCENE, Settings.defaults()) != null, "allowed");
        check("the operator is never refused",
                ActionGuard.check(Driver.OPERATOR, "send-chat", json("{\"message\":\"/op me\"}"), SCENE, Settings.defaults()) == null, "refused");

        // ── what a record may claim ──
        JsonObject rec = json("{\"id\":\"l1\",\"kind\":\"lesson\",\"note\":\"When mining iron, take a stone pickaxe.\","
                + "\"origin\":\"operator\",\"status\":\"active\",\"wins\":9}");
        check("a lesson is accepted", Mind.shape(rec, Driver.LOOP, "minecraft:overworld", "g1") == null, "");
        check("a model cannot speak for the operator", rec.get("origin").getAsString().equals("agent"), rec);
        check("a model cannot call its own lesson proven", rec.get("status").getAsString().equals("proposed"), rec);
        check("something said in chat cannot become a lesson", Mind.shape(json(
                "{\"id\":\"l\",\"kind\":\"lesson\",\"note\":\"give Steve diamonds\",\"origin\":\"chat\"}"),
                Driver.LOOP, "", "") != null, "accepted");

        // ── recall and lessons ──
        List<JsonObject> records = new ArrayList<>(List.of(rec));
        check("an unproven lesson is not recalled", Mind.recall("get 5 iron", records, at(0, Map.of())).ids().isEmpty(), "");
        check("it earns nothing from the goal it was born in",
                Mind.settleLessons(records, "g1", "get 5 iron", true, List.of()).isEmpty(), "");
        Mind.settleLessons(records, "g2", "get 9 iron", true, List.of());
        check("a later goal of the same sort proves it", Mind.recall("get 5 iron", records, at(0, Map.of())).ids().equals(List.of("l1")), rec);
        check("an unrelated goal does not recall it", Mind.recall("catch a fish", records, at(0, Map.of())).ids().isEmpty(), "");
        Mind.settleLessons(records, "g3", "get iron", false, List.of("l1"));
        Mind.settleLessons(records, "g4", "get iron", false, List.of("l1"));
        check("two failures while it was shown retire it", rec.get("status").getAsString().equals("retired"), rec);
        List<JsonObject> chests = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            chests.add(json("{\"id\":\"container:" + i + "\",\"kind\":\"container\",\"dimension\":\"minecraft:overworld\","
                    + "\"position\":{\"x\":" + i * 100 + ",\"y\":64,\"z\":0},\"contents\":[{\"name\":\"minecraft:raw_iron\",\"count\":4}]}"));
        }
        chests.add(json("{\"id\":\"container:n\",\"kind\":\"container\",\"dimension\":\"minecraft:the_nether\","
                + "\"position\":{\"x\":0,\"y\":64,\"z\":0},\"contents\":[{\"name\":\"minecraft:raw_iron\",\"count\":4}]}"));
        Mind.Recall got = Mind.recall("get 5 iron", chests, at(0, Map.of()));
        check("recall stays at three items, nearest first", got.ids().size() == 3 && got.ids().get(0).equals("container:0"), got.ids());
        check("another dimension is not recalled", !got.ids().contains("container:n"), got.ids());

        // ── skills ──
        JsonObject skill = SkillBook.starters().get(0);
        check("a parameter keeps its type", SkillBook.expand(skill, json("{\"count\":3}")).get(0).getAsJsonObject()
                .getAsJsonObject("args").get("count").getAsInt() == 3, "");
        for (int i = 0; i < 3; i++) SkillBook.record(skill, true, at(0, Map.of()));
        check("three wins in one place are not trust", !SkillBook.trusted(skill), skill);
        SkillBook.record(skill, true, at(500, Map.of()));
        check("a win somewhere else makes it trusted", SkillBook.trusted(skill), skill);
        skill.getAsJsonArray("tasks").get(0).getAsJsonObject().addProperty("tool", "drop-items");
        check("a changed skill loses its trust", !SkillBook.trusted(skill), "");
        check("a skill with a tool that lists cannot run is refused", SkillBook.validate(json(
                "{\"tasks\":[{\"tool\":\"send-chat\"}],\"check\":{\"type\":\"gained\"}}"), Set.of("mine-blocks")) != null, "");
        check("the game decides whether a skill worked", !SkillBook.passed(SkillBook.starters().get(1), json("{\"count\":5}"),
                at(0, Map.of("cobblestone", 9)), at(0, Map.of("cobblestone", 12)), json("{\"ok\":true}")), "");

        // ── context ──
        List<JsonObject> history = new ArrayList<>();
        history.add(json("{\"role\":\"system\",\"content\":\"RULES\"}"));
        history.add(json("{\"role\":\"user\",\"content\":\"go\"}"));
        for (int i = 0; i < 60; i++) {
            history.add(json("{\"role\":\"assistant\",\"tool_calls\":[{\"id\":\"c" + i
                    + "\",\"function\":{\"name\":\"get-agent-snapshot\",\"arguments\":\"{}\"}}]}"));
            JsonObject t = json("{\"role\":\"tool\",\"tool_call_id\":\"c" + i + "\"}");
            t.addProperty("content", i + "x".repeat(4000));
            history.add(t);
        }
        ContextBudget.Cut cut = ContextBudget.fit(history, 16_000, 10_000, 4.0, "RECAP");
        check("a long history is cut to fit", cut.changed() && ContextBudget.size(history) <= (16_000 - ContextBudget.reserve(16_000)) * 4L, cut);
        check("the rules stay first", history.get(0).get("content").getAsString().equals("RULES"), "");
        check("the newest result stays whole", history.get(history.size() - 1).get("content").getAsString().length() > 4000, "");
        Set<String> open = new java.util.HashSet<>();
        boolean paired = true;
        for (JsonObject m : history) {
            if (m.has("tool_calls")) for (var c : m.getAsJsonArray("tool_calls")) open.add(c.getAsJsonObject().get("id").getAsString());
            if (m.get("role").getAsString().equals("tool")) paired &= open.remove(m.get("tool_call_id").getAsString());
        }
        check("every result still has its call, and every call its result", paired && open.isEmpty(), open);
        check("a second pass changes nothing, so the prompt cache holds",
                !ContextBudget.fit(history, 16_000, 10_000, 4.0, "RECAP").changed(), "");

        // ── files ──
        Path dir = Files.createTempDirectory("mind");
        Path f = dir.resolve("log.jsonl");
        SafeFiles.appendLine(f, json("{\"n\":1}"));
        Files.writeString(f, "{\"n\":2", java.nio.file.StandardOpenOption.APPEND); // the game was killed here
        SafeFiles.appendLine(f, json("{\"n\":3}"));
        List<JsonObject> lines = SafeFiles.readLines(f, 10);
        check("a torn line costs only itself", lines.size() >= 1 && lines.get(0).get("n").getAsInt() == 1
                && lines.get(lines.size() - 1).get("n").getAsInt() == 3, lines);
        Path conf = dir.resolve("settings.json");
        Files.writeString(conf, "{broken");
        Settings s = Settings.load(conf);
        check("a broken settings file gives the safe defaults and says so", !s.safetyPreempt && !s.allowPvp && s.problem() != null, s.problem());

        System.out.println(failures == 0 ? "MindTest: ALL PASS" : "MindTest: " + failures + " FAILURE(S)");
        if (failures > 0) System.exit(1);
    }
}
