package com.hyfuse.bridge.agent;

import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;

import java.util.concurrent.atomic.AtomicReference;

/**
 * — agent-mode increment 2, the goal session supervisor.
 *
 * `/hyfuse set goal <text>` starts a bounded goal session: up to
 * MAX_SESSIONS AgentLoop runs (each maxIterations from agent.json, default
 * 8), working the goal with the decomposition directive seed. Between
 * sessions the loop's final assistant text is folded into the next session's
 * seed so progress carries over. When the budget is spent or the model
 * declares the goal met, the session ends and reports.
 *
 * The goal text is user-authored at the bot keyboard (playbook §2: the
 * model can never start a goal session; agent-start/stop stay refused
 * loop-side as pinned by AgentLoopTest).
 */
public final class GoalSession {

    /** Bounded sessions per goal. */
    static final int SESSION_CAP = 5;

    private static final AtomicReference<GoalSession> CURRENT = new AtomicReference<>();

    private final String goal;
    private final long startedAt;
    private int sessionsCompleted = 0;
    private String lastSummary = null;
    private volatile boolean goalMet = false;
    private volatile boolean stopRequested = false;
    private String statusText = "starting";

    private GoalSession(String goal) {
        this.goal = goal;
        this.startedAt = System.currentTimeMillis();
    }

    public static GoalSession current() {
        return CURRENT.get();
    }

    public String goal() { return goal; }
    public int session() { return sessionsCompleted + 1; }
    public static int MAX_SESSIONS() { return SESSION_CAP; }

    /**
     * Start a goal session. Returns ok:false (with reason) when agent.json
     * is absent/blank, a loop is already active, or a session is already
     * running. On success the supervisor thread runs the bounded sessions.
     */
    public static JsonObject start(Minecraft client, String goal,
                                   BiFunctionSupplier dispatchSupplier) {
        JsonObject out = new JsonObject();
        GoalSession existing = CURRENT.get();
        if (existing != null && !existing.isDone()) {
            out.addProperty("ok", false);
            out.addProperty("reason", "goal_session_active");
            out.addProperty("message", "A goal session is already running: \""
                    + truncate(existing.goal, 60) + "\". Wait for it to finish or re-issue"
                    + " after it reports (bounded to " + SESSION_CAP + " sessions).");
            return out;
        }
        if (!AgentLoop.isConfigured()) {
            out.addProperty("ok", false);
            out.addProperty("reason", "agent_disabled");
            out.addProperty("message", "config/hyfuse/agent.json is absent or has a blank url — "
                    + "set it first: /hyfuse set api-url <url> (then api-key and model).");
            return out;
        }
        if (AgentLoop.isActive()) {
            out.addProperty("ok", false);
            out.addProperty("reason", "agent_busy");
            out.addProperty("message", "An agent loop is already running. Wait or agent-stop it.");
            return out;
        }
        GoalSession gs = new GoalSession(goal);
        if (!CURRENT.compareAndSet(existing, gs)) {
            out.addProperty("ok", false);
            out.addProperty("reason", "goal_session_active");
            return out;
        }
        out.addProperty("ok", true);
        out.addProperty("message", "Goal session started: \"" + truncate(goal, 80) + "\" "
                + "(up to " + SESSION_CAP + " sessions × maxIterations from agent.json)");
        Thread t = new Thread(() -> runSessions(client, gs, dispatchSupplier), "hyfuse-goal-session");
        t.setDaemon(true);
        t.start();
        return out;
   }

    /** The bounded session supervisor (runs on its own daemon thread). */
    private static void runSessions(Minecraft client, GoalSession gs, BiFunctionSupplier dispatchSupplier) {
        try {
            for (int s = 0; s < SESSION_CAP && !gs.stopRequested && !gs.goalMet; s++) {
                // I-151 (CHE): a stop that arrived while the previous session's
                // loop was shutting down is parked in AgentLoop, not in this
                // object. Without this check the next session started anyway.
                if (AgentLoop.stopPending()) {
                    gs.stopRequested = true;
                    break;
                }
                gs.sessionsCompleted = s;
                gs.statusText = "session " + (s + 1) + "/" + SESSION_CAP;
                JsonObject snapshot = com.hyfuse.bridge.dispatch.ToolDispatcher.getAgentSnapshotPublic(client);
                String playbook = com.hyfuse.bridge.HyFuseClient.brainStore().readPlaybook();
                AgentLoop loop = new AgentLoop(
                        dispatchSupplier.get(),
                        new AgentLoop.HttpTransport(url(), apiKey()));
                loop.setModel(model());
                loop.setSystemRole(systemRole());
                loop.setToolWaitMs(toolWaitMs());
                // I-101 (CHE): hold the loop's ACTIVE flag for the session so
                // agent-status is truthful and agent-start cannot launch a
                // second loop on the same player (run() clears it on exit).
                if (!AgentLoop.start()) {
                    gs.statusText = "agent loop busy or unconfigured — session " + (s + 1) + " not started";
                    break;
                }
                // I-006: the carry-over is passed INTO the loop's seed (was:
                // composed locally, then discarded — loop.run got the raw goal
                // and rebuilt the prompt without the previous summary).
                String carryOver = gs.lastSummary;
                loop.run(maxIterations(), snapshot, playbook, gs.goal, carryOver);
                if (loop.lastAssistant != null && !loop.lastAssistant.isBlank()) {
                    gs.lastSummary = loop.lastAssistant;
                }
                // I-006: goal met ONLY on the explicit GOAL_MET completion token
                // (the directive's completion protocol). "I could not do it"
                // without the token is incomplete/blocked, never success; the
                // old heuristic (any non-blank final text) counted inability
                // reports as goal met.
                gs.goalMet = goalConfirmed(loop);
                if (gs.goalMet) break;
                if (loop.lastError != null) {
                    gs.statusText = "error: " + loop.lastError;
                    break;
                }
                // No token => not confirmed met; continue to the next session
                // (or fall out of the loop into the budget-spent report).
            }
            if (gs.goalMet) {
                gs.statusText = "goal met: " + truncate(gs.lastSummary, 200);
            } else if (gs.stopRequested) {
                gs.statusText = "stopped locally (/hyfuse)";
            } else {
                gs.statusText = "budget spent (" + SESSION_CAP + " sessions) — goal not confirmed met; "
                        + "re-issue /hyfuse set goal to continue";
            }
        } catch (Throwable t) {
            gs.statusText = "supervisor error: " + t;
        } finally {
            // Keep the record for the status read; a new start replaces it.
            gs.done = true;
        }
    }

    boolean isDone() { return done; }

    /** I-101: true while a goal session supervisor is alive. */
    public static boolean isRunning() {
        GoalSession gs = CURRENT.get();
        return gs != null && !gs.done;
    }
    volatile boolean done = false;

    public String statusText() { return statusText; }

    public static void requestStop() {
        GoalSession gs = CURRENT.get();
        if (gs != null) {
            gs.stopRequested = true;
            AgentLoop.requestStop();
        }
    }

    // ── agent.json reads (static convenience for the supervisor) ─────────

    static String url() {
        JsonObject cfg = AgentLoop.loadConfig();
        return cfg != null && cfg.has("url") ? cfg.get("url").getAsString(): "";
    }

    static String apiKey() {
        JsonObject cfg = AgentLoop.loadConfig();
        return cfg != null && cfg.has("apiKey") ? cfg.get("apiKey").getAsString(): "";
    }

    static String model() {
        JsonObject cfg = AgentLoop.loadConfig();
        return cfg != null && cfg.has("model") ? cfg.get("model").getAsString(): "default";
    }

    /** I-105: agent.json "systemRole" (default true). */
    static boolean systemRole() {
        JsonObject cfg = AgentLoop.loadConfig();
        return cfg == null || !cfg.has("systemRole") || cfg.get("systemRole").getAsBoolean();
    }

    static int maxIterations() {
        JsonObject cfg = AgentLoop.loadConfig();
        return cfg != null && cfg.has("maxIterations") ? cfg.get("maxIterations").getAsInt(): 8;
    }

    /** I-150 (CHE): agent.json "toolWaitMs"; 0 means "use the loop default". */
    static long toolWaitMs() {
        JsonObject cfg = AgentLoop.loadConfig();
        if (cfg == null || !cfg.has("toolWaitMs")) return 0L;
        try {
            return cfg.get("toolWaitMs").getAsLong();
        } catch (RuntimeException bad) {
            return 0L; // a malformed value must never restore the unbounded wait
        }
    }

    /** Supplier of the dispatch BiFunction (ToolDispatcher::dispatch shape). */
    public interface BiFunctionSupplier {
        java.util.function.BiFunction<String, JsonObject,
                java.util.concurrent.CompletableFuture<JsonObject>> get();
    }

    /**
     * I-006 completion classification, extracted for the smoke suite: the
     * goal is met ONLY on the explicit GOAL_MET token in a session that
     * actually ran clean. Any other final text — including inability
     * reports like "I could not do it" — is incomplete/blocked, never
     * success. (The old heuristic counted any non-blank text as met.)
     */
    static boolean goalConfirmed(AgentLoop loop) {
        return loop.lastAssistant != null && loop.iterations > 0
                && loop.lastError == null
                && !loop.budgetSummaryUsed // I-103: a forced summary never confirms
                && claimsGoalMet(loop.lastAssistant);
    }

    /**
     * I-152 (CHE): `contains("GOAL_MET")` counted a goal as met whenever the
     * token appeared anywhere, so "I could not reach GOAL_MET" and a model
     * quoting its own instructions both reported success. The token only
     * counts when it is the last non-empty line of the reply, alone apart
     * from punctuation, and the same reply does not also admit a refusal.
     */
    static boolean claimsGoalMet(String text) {
        if (text == null) return false;
        String[] lines = text.split("\\R");
        String last = null;
        for (int i = lines.length - 1; i >= 0; i--) {
            if (!lines[i].isBlank()) {
                last = lines[i];
                break;
            }
        }
        if (last == null) return false;
        // Strip decoration a model puts round a token: markdown, quotes, punctuation.
        String bare = last.trim()
                .replaceAll("^[\\s*_`#>\\-\"']+", "")
                .replaceAll("[\\s*_`<\"'.!,;:)+-]+$", "")
                .trim();
        if (!bare.equals("GOAL_MET")) return false;
        String whole = text.toLowerCase(java.util.Locale.ROOT);
        for (String refusal : new String[] {"could not", "cannot", "can't",
                "unable to", "unable", "failed to", "not able to"}) {
            if (whole.contains(refusal)) return false;
        }
        return true;
    }

    static String truncate(String s, int max) {
        return s == null ? "": s.length() <= max ? s: s.substring(0, max - 1) + "…";
    }
}
