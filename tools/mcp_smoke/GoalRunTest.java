package com.hyfuse.bridge.mind;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/** The rules that decide when a goal ends. No Minecraft, no network. */
public final class GoalRunTest {

    static int failures = 0;

    static void check(String label, boolean ok, Object got) {
        System.out.println((ok ? "ok   " : "FAIL ") + label + (ok ? "" : " (got " + got + ")"));
        if (!ok) failures++;
    }

    static final Predicate<String> ITEMS = Set.of("coal", "iron_ingot", "raw_iron", "cobblestone", "torch",
            "crafting_table", "diamond", "bread", "stick")::contains;

    static WorldFacts at(int x, Map<String, Integer> items) {
        return new WorldFacts(items, Set.of(), x, 64, 0, "minecraft:overworld", 20, 20, 300, false, 0, List.of(), 1L);
    }

    static JsonObject json(String s) {
        return JsonParser.parseString(s).getAsJsonObject();
    }

    static GoalRun run(String goal, WorldFacts start) {
        return new GoalRun(goal, GoalSpec.fromText(goal, ITEMS), start, GoalRun.Budget.DEFAULT, 1);
    }

    public static void main(String[] args) {
        // Reading a sentence
        GoalSpec s = GoalSpec.fromText("Get 3 coal and 5 iron ingots.", ITEMS);
        check("two clauses are read", s != null && s.checks().size() == 2 && s.checks().get(1).count() == 5, s);
        check("a goal that is only half understood is not read", GoalSpec.fromText("get 3 coal and build a house", ITEMS) == null, "");
        check("an unknown item is not read", GoalSpec.fromText("get 3 flibbers", ITEMS) == null, "");
        check("wood means any log", GoalSpec.fromText("collect 8 wood", ITEMS).checks().get(0).items().equals(List.of("*_log")), "");
        for (String bad : new String[] {"[]", "[{\"type\":\"win\"}]", "[{\"type\":\"gained\",\"items\":[\"*\"],\"count\":1}]",
                "[{\"type\":\"gained\",\"items\":[\"nonsense\"],\"count\":1}]", "[{\"type\":\"within\",\"x\":1}]"}) {
            boolean threw = false;
            try {
                GoalSpec.fromJson(JsonParser.parseString(bad).getAsJsonArray(), ITEMS);
            } catch (IllegalArgumentException expected) {
                threw = true;
            }
            check("a bad check list is refused: " + bad, threw, "accepted");
        }

        // The claim of the model counts for nothing
        GoalRun r = run("get 3 coal", at(0, Map.of("coal", 10)));
        GoalRun.Verdict v = r.afterTurn(at(0, Map.of("coal", 10)), false, "All done!\nGOAL_MET", 100, 10);
        check("a false claim does not end the goal", v.ending() == null && v.say().contains("not done"), v);
        v = r.afterTurn(at(0, Map.of("coal", 13)), true, "", 100, 10);
        check("three more coal than at the start ends it, with no claim at all", v.ending() == GoalRun.Ending.MET, v);

        // Items that were stored still count
        r = run("get 3 coal", at(0, Map.of()));
        r.onToolResult("deposit-items", json("{\"name\":\"minecraft:coal\"}"), json("{\"ok\":true,\"moved\":3}"));
        check("stored coal counts", r.afterTurn(at(0, Map.of()), true, "", 1, 1).ending() == GoalRun.Ending.MET, "");
        r = run("get 3 coal", at(0, Map.of()));
        r.onToolResult("enqueue-tasks", json("{\"tasks\":[{\"tool\":\"deposit-items\",\"args\":{\"name\":\"coal\"}}]}"),
                json("{\"ok\":true,\"results\":[{\"tool\":\"deposit-items\",\"ok\":true,\"result\":{\"moved\":3}}]}"));
        check("also when a task list stored it", r.afterTurn(at(0, Map.of()), true, "", 1, 1).ending() == GoalRun.Ending.MET, "");
        r = run("get 3 coal", at(0, Map.of()));
        r.onToolResult("withdraw-items", json("{\"name\":\"coal\"}"), json("{\"ok\":true,\"moved\":3}"));
        check("coal taken out of a chest is not newly obtained",
                r.afterTurn(at(0, Map.of("coal", 3)), true, "", 1, 1).ending() == null, "");

        // Stall
        r = run("get 3 coal", at(0, Map.of()));
        GoalRun.Ending end = null;
        boolean replan = false;
        int turns = 0;
        while (end == null && turns < 50) {
            turns++;
            v = r.afterTurn(at(0, Map.of()), true, "", 1, 1);
            replan |= v.say() != null && v.say().contains("not working");
            end = v.ending();
        }
        check("no change ends as stalled after 6 turns", end == GoalRun.Ending.STALLED && turns == 6, end + " " + turns);
        check("the model was told to change its plan first", replan, "");
        r = run("get 3 coal", at(0, Map.of()));
        end = null;
        turns = 0;
        while (end == null && turns < 50) {
            turns++;
            end = r.afterTurn(at(turns % 2 == 0 ? 0 : 40, Map.of()), true, "", 1, 1).ending();
        }
        check("walking to and fro is not progress", end == GoalRun.Ending.STALLED && turns < 12, end + " " + turns);

        // Honest endings
        r = run("get 3 coal", at(0, Map.of()));
        v = r.afterTurn(at(0, Map.of()), false, "BLOCKED: no coal within 200 blocks", 1, 1);
        check("BLOCKED ends with the cause", v.ending() == GoalRun.Ending.BLOCKED && r.reason().contains("200 blocks"), r.reason());
        r = run("get 3 coal", at(0, Map.of()));
        r.afterTurn(at(0, Map.of()), false, "NEED_OPERATOR: may I use your chest?", 1, 1);
        check("NEED_OPERATOR keeps the question", r.ending() == GoalRun.Ending.NEEDS_OPERATOR
                && r.question().contains("your chest"), r.question());
        r = new GoalRun("build a house", GoalSpec.operatorConfirms("build a house"), at(0, Map.of()), GoalRun.Budget.DEFAULT, 1);
        r.afterTurn(at(0, Map.of()), false, "The house is finished.", 1, 1);
        check("a building waits for the operator", r.ending() == GoalRun.Ending.NEEDS_OPERATOR, r.ending());
        r.confirm(at(0, Map.of()));
        check("a yes ends it as met", r.ending() == GoalRun.Ending.MET, r.ending());

        // Budgets
        GoalRun.Budget small = new GoalRun.Budget(40, 0, 1000, 1);
        r = new GoalRun("get 3 coal", GoalSpec.fromText("get 3 coal", ITEMS), at(0, Map.of()), small, 1);
        check("the token limit ends it", r.afterTurn(at(0, Map.of()), true, "", 1000, 1).ending() == GoalRun.Ending.OUT_OF_BUDGET, "");
        r = new GoalRun("get 3 coal", GoalSpec.fromText("get 3 coal", ITEMS), at(0, Map.of()), small, 1);
        r.onDeath();
        r.onDeath();
        check("too many deaths end it", r.afterTurn(at(0, Map.of()), true, "", 1, 1).ending() == GoalRun.Ending.OUT_OF_BUDGET, "");
        r = run("get 3 coal", at(0, Map.of()));
        for (int i = 0; i < 3; i++) r.onToolResult("send-chat", json("{}"), ActionGuard.refusal("send-chat", "coordinates"));
        check("three refusals stop and ask", r.afterTurn(at(0, Map.of()), true, "", 1, 1).ending() == GoalRun.Ending.NEEDS_OPERATOR, "");

        // Restart
        r = run("get 3 coal", at(0, Map.of("coal", 2)));
        r.onToolResult("deposit-items", json("{\"name\":\"coal\"}"), json("{\"moved\":1}"));
        r.afterTurn(at(0, Map.of("coal", 3)), true, "working", 5, 5);
        GoalRun back = GoalRun.fromJson(r.toJson().toString(), 2);
        check("a goal that was running comes back as stopped", back.ending() == GoalRun.Ending.STOPPED, back.ending());
        back.resume();
        check("the starting inventory and the stored items survive",
                back.afterTurn(at(0, Map.of("coal", 4)), true, "", 1, 1).ending() == GoalRun.Ending.MET, back.check(at(0, Map.of("coal", 4))));

        System.out.println(failures == 0 ? "GoalRunTest: ALL PASS" : "GoalRunTest: " + failures + " FAILURE(S)");
        if (failures > 0) System.exit(1);
    }
}
