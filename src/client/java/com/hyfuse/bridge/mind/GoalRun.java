package com.hyfuse.bridge.mind;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One goal from start to its stated ending. It owns the checks, the budgets and the
 * stall rule, and decides after every model turn whether to go on. It holds no game or
 * network code, so every rule here is tested offline.
 *
 * <p>The model can say it is finished; only {@link GoalSpec#evaluate} can agree.
 */
public final class GoalRun {

    public enum Ending { MET, BLOCKED, STALLED, OUT_OF_BUDGET, STOPPED, NEEDS_OPERATOR, ERROR }

    /** Limits for one goal. A limit of 0 is off, except turns. */
    public record Budget(int turns, int minutes, long tokens, int deaths) {
        public static final Budget DEFAULT = new Budget(40, 60, 500_000L, 2);
    }

    /** {@code ending} null means go on; {@code say} is a message for the model, or null. */
    public record Verdict(Ending ending, String say) { }

    /** Turns without progress before the model is told to change its approach. */
    static final int REPLAN_AFTER = 3;
    /** Turns without progress before the goal stops. */
    static final int STALL_AFTER = 6;
    /** Plain replies that finish nothing before the reply is taken as "blocked". */
    static final int IDLE_REPLIES = 3;
    /** Turns allowed to reach a safe place once every check is met. */
    static final int SETTLE_TURNS = 4;
    /** Guard refusals in one goal before it stops and asks. */
    static final int MAX_REFUSALS = 3;

    private static final Pattern ASK = Pattern.compile("(?m)^\\W*(NEED_OPERATOR|BLOCKED)\\b\\W*(.*)$");

    public final String goal;
    public final long generation;
    private GoalSpec spec;
    private final WorldFacts start;
    private final Budget budget;

    private int turns;
    private long tokens;
    private long activeMs;
    private int deaths;
    private int sinceProgress;
    private int idleReplies;
    private int settling;
    private int refusals;
    private String lastRefusal = "";
    private boolean operatorSaidYes;
    private int[] best;
    private final Set<Integer> seenInventories = new HashSet<>();
    private final Set<String> seenPlaces = new HashSet<>();
    private final Map<String, Integer> banked = new HashMap<>();
    private String summary = "";
    private String question = "";
    private Ending ending;
    private String reason = "";

    public GoalRun(String goal, GoalSpec spec, WorldFacts start, Budget budget, long generation) {
        this.goal = goal;
        this.spec = spec;
        this.start = start;
        this.budget = budget;
        this.generation = generation;
        this.best = new int[spec.checks().size()];
        seenInventories.add(start.inventory().hashCode());
        seenPlaces.add(place(start));
    }

    // ── what the loop reports ───────────────────────────────────────────

    /** Call for every tool result, so stored items still count and refusals are noticed. */
    public void onToolResult(String tool, JsonObject args, JsonObject result) {
        if (result == null) return;
        String reasonText = text(result, "reason");
        if ("guard_refused".equals(reasonText)) {
            refusals++;
            lastRefusal = tool + ": " + text(result, "message");
        }
        if ("enqueue-tasks".equals(tool) && result.has("results") && result.get("results").isJsonArray()) {
            var tasks = args != null && args.has("tasks") && args.get("tasks").isJsonArray()
                    ? args.getAsJsonArray("tasks")
                    : result.has("tasks") && result.get("tasks").isJsonArray() ? result.getAsJsonArray("tasks") : null;
            int i = 0;
            for (JsonElement el : result.getAsJsonArray("results")) {
                JsonObject leg = el.isJsonObject() ? el.getAsJsonObject() : new JsonObject();
                JsonObject legArgs = tasks != null && i < tasks.size() && tasks.get(i).isJsonObject()
                        && tasks.get(i).getAsJsonObject().has("args")
                        && tasks.get(i).getAsJsonObject().get("args").isJsonObject()
                        ? tasks.get(i).getAsJsonObject().getAsJsonObject("args") : new JsonObject();
                if (leg.has("result") && leg.get("result").isJsonObject()) {
                    onToolResult(text(leg, "tool"), legArgs, leg.getAsJsonObject("result"));
                }
                i++;
            }
            return;
        }
        boolean deposit = "deposit-items".equals(tool);
        if ((deposit || "withdraw-items".equals(tool)) && result.has("moved")
                && result.get("moved").isJsonPrimitive()) {
            String item = WorldFacts.bare(args == null ? "" : text(args, "name"));
            int moved = Math.max(0, result.get("moved").getAsInt());
            if (!item.isEmpty() && moved > 0) banked.merge(item, deposit ? moved : -moved, Integer::sum);
        }
    }

    public void onDeath() {
        deaths++;
    }

    /**
     * Decide after one model turn.
     *
     * @param usedTools whether the turn called tools
     * @param reply     the model's text, possibly empty
     * @param turnTokens tokens the turn used, measured or estimated
     */
    public Verdict afterTurn(WorldFacts now, boolean usedTools, String reply, long turnTokens, long turnMs) {
        turns++;
        tokens += Math.max(0, turnTokens);
        activeMs += Math.max(0, turnMs);
        if (reply != null && !reply.isBlank()) summary = clip(reply, 1200);

        List<GoalSpec.Result> results = check(now);
        boolean progressed = noteProgress(now, results);
        sinceProgress = progressed ? 0 : sinceProgress + 1;

        if (results.stream().allMatch(GoalSpec.Result::met)) {
            if (now.safe()) return end(Ending.MET, "every check passed and the bot is safe");
            if (++settling > SETTLE_TURNS) return end(Ending.MET, "every check passed; the bot is not in a safe place");
            return new Verdict(null, "The game confirms the goal: " + describe(results)
                    + ". Now get to a safe place: lit, dry, no hostile close by. Then reply without calling tools.");
        }
        settling = 0;

        if (deaths > budget.deaths() && budget.deaths() > 0) {
            return end(Ending.OUT_OF_BUDGET, "died " + deaths + " times (limit " + budget.deaths() + ")");
        }
        if (refusals >= MAX_REFUSALS) {
            question = "The guard refused " + refusals + " actions. Last: " + lastRefusal + ". How should I go on?";
            return end(Ending.NEEDS_OPERATOR, question);
        }
        if (turns >= budget.turns()) return end(Ending.OUT_OF_BUDGET, "used all " + budget.turns() + " turns");
        if (budget.minutes() > 0 && activeMs >= budget.minutes() * 60_000L) {
            return end(Ending.OUT_OF_BUDGET, "used all " + budget.minutes() + " minutes");
        }
        if (budget.tokens() > 0 && tokens >= budget.tokens()) {
            return end(Ending.OUT_OF_BUDGET, "used " + tokens + " tokens (limit " + budget.tokens() + ")");
        }

        if (!usedTools) {
            Matcher m = ASK.matcher(reply == null ? "" : reply);
            if (m.find()) {
                String why = m.group(2).isBlank() ? "no reason given" : clip(m.group(2).trim(), 400);
                if (m.group(1).equals("NEED_OPERATOR")) {
                    question = why;
                    return end(Ending.NEEDS_OPERATOR, why);
                }
                return end(Ending.BLOCKED, why);
            }
            boolean onlyOperatorLeft = true;
            for (int i = 0; i < results.size(); i++) {
                if (!results.get(i).met() && spec.checks().get(i).type() != GoalSpec.Type.OPERATOR_CONFIRMS) {
                    onlyOperatorLeft = false;
                }
            }
            if (onlyOperatorLeft) {
                question = spec.checks().stream().filter(c -> c.type() == GoalSpec.Type.OPERATOR_CONFIRMS)
                        .map(GoalSpec.Check::text).findFirst().orElse("Is this goal done?");
                return end(Ending.NEEDS_OPERATOR, question);
            }
            if (++idleReplies >= IDLE_REPLIES) {
                return end(Ending.BLOCKED, "the model stopped working: " + clip(summary, 300));
            }
            return new Verdict(null, "The goal is not done. The game says: " + describe(results)
                    + ". Continue with tools. If you cannot go on, reply with one line:"
                    + " BLOCKED: <why>, or NEED_OPERATOR: <question and your best guess>.");
        }
        idleReplies = 0;

        if (sinceProgress >= STALL_AFTER) {
            return end(Ending.STALLED, "no measurable progress in " + sinceProgress + " turns");
        }
        if (sinceProgress == REPLAN_AFTER) {
            return new Verdict(null, "Nothing has changed in " + sinceProgress + " turns: " + describe(results)
                    + ". What you are doing is not working. Name the cause in one sentence, then try a different way.");
        }
        return new Verdict(null, null);
    }

    /** End from outside the turn: a stop, or a transport failure. */
    public void close(Ending how, String why) {
        if (ending == null) end(how, why);
    }

    private Verdict end(Ending how, String why) {
        ending = how;
        reason = why;
        return new Verdict(how, null);
    }

    /** A check moved closer, the inventory became something new, or new ground was reached. */
    private boolean noteProgress(WorldFacts now, List<GoalSpec.Result> results) {
        boolean moved = false;
        for (int i = 0; i < best.length; i++) {
            if (results.get(i).have() > best[i]) {
                best[i] = results.get(i).have();
                moved = true;
            }
        }
        // Sets, not "different from last turn": going back and forth is not progress.
        moved |= seenInventories.add(now.inventory().hashCode());
        moved |= seenPlaces.add(place(now));
        return moved;
    }

    private static String place(WorldFacts f) {
        return f.dimension() + ":" + Math.floorDiv(f.x(), 32) + ":" + Math.floorDiv(f.y(), 32)
                + ":" + Math.floorDiv(f.z(), 32);
    }

    public List<GoalSpec.Result> check(WorldFacts now) {
        return spec.evaluate(start, now, banked, activeMs, operatorSaidYes);
    }

    public static String describe(List<GoalSpec.Result> results) {
        return String.join("; ", results.stream().map(GoalSpec.Result::text).toList());
    }

    // ── operator answers and resume ─────────────────────────────────────

    /** Reopen an ended goal. Budgets for turns and time start again; the baseline does not. */
    public void resume() {
        ending = null;
        reason = "";
        question = "";
        turns = 0;
        tokens = 0;
        activeMs = 0;
        deaths = 0;
        sinceProgress = 0;
        idleReplies = 0;
        settling = 0;
        refusals = 0;
    }

    /** The operator's yes to an {@code operator_confirms} check. */
    public void confirm(WorldFacts now) {
        operatorSaidYes = true;
        ending = null;
        if (check(now).stream().allMatch(GoalSpec.Result::met)) end(Ending.MET, "confirmed by the operator");
        else end(Ending.BLOCKED, "confirmed, but other checks are not met: " + describe(check(now)));
    }

    // ── state ───────────────────────────────────────────────────────────

    public GoalSpec spec() { return spec; }
    public Budget budget() { return budget; }
    public int turns() { return turns; }
    public long tokens() { return tokens; }
    public Ending ending() { return ending; }
    public String reason() { return reason; }
    public String question() { return question; }
    public String summary() { return summary; }

    public JsonObject toJson() {
        JsonObject o = new JsonObject();
        o.addProperty("goal", goal);
        o.addProperty("generation", generation);
        o.add("checks", spec.toJson());
        o.add("start", start.toJson());
        JsonObject b = new JsonObject();
        b.addProperty("turns", budget.turns());
        b.addProperty("minutes", budget.minutes());
        b.addProperty("tokens", budget.tokens());
        b.addProperty("deaths", budget.deaths());
        o.add("budget", b);
        JsonObject bank = new JsonObject();
        banked.forEach(bank::addProperty);
        o.add("banked", bank);
        o.addProperty("turnsUsed", turns);
        o.addProperty("tokensUsed", tokens);
        o.addProperty("activeMs", activeMs);
        o.addProperty("deaths", deaths);
        o.addProperty("summary", summary);
        o.addProperty("question", question);
        o.addProperty("ending", ending == null ? "running" : ending.name().toLowerCase(java.util.Locale.ROOT));
        o.addProperty("reason", reason);
        return o;
    }

    /** Restore a saved goal. One that was running when the game closed comes back as stopped. */
    public static GoalRun fromJson(String json, long generation) {
        JsonObject o = JsonParser.parseString(json).getAsJsonObject();
        JsonObject b = o.getAsJsonObject("budget");
        GoalRun run = new GoalRun(o.get("goal").getAsString(),
                GoalSpec.fromJson(o.getAsJsonArray("checks"), i -> true),
                WorldFacts.fromJson(o.getAsJsonObject("start")),
                new Budget(b.get("turns").getAsInt(), b.get("minutes").getAsInt(),
                        b.get("tokens").getAsLong(), b.get("deaths").getAsInt()), generation);
        for (var e : o.getAsJsonObject("banked").entrySet()) run.banked.put(e.getKey(), e.getValue().getAsInt());
        run.turns = o.get("turnsUsed").getAsInt();
        run.tokens = o.get("tokensUsed").getAsLong();
        run.activeMs = o.get("activeMs").getAsLong();
        run.deaths = o.get("deaths").getAsInt();
        run.summary = text(o, "summary");
        run.question = text(o, "question");
        run.reason = text(o, "reason");
        String how = text(o, "ending");
        if (how.equals("running")) {
            run.ending = Ending.STOPPED;
            run.reason = "the game closed while the goal was running";
        } else {
            run.ending = Ending.valueOf(how.toUpperCase(java.util.Locale.ROOT));
        }
        return run;
    }

    private static String text(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }

    static String clip(String s, int max) {
        String one = s == null ? "" : s.trim();
        return one.length() <= max ? one : one.substring(0, max - 1) + "…";
    }
}
