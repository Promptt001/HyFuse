import sys, os
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from patchlib import Tree

t = Tree("P-07-agent-loop-hardening")
A = "src/client/java/com/hyfuse/bridge/agent/AgentLoop.java"
G = "src/client/java/com/hyfuse/bridge/agent/GoalSession.java"
C = "src/client/java/com/hyfuse/bridge/agent/HyFuseCommandCore.java"
B = "src/client/java/com/hyfuse/bridge/chat/HyFuseCommands.java"
D = "src/client/java/com/hyfuse/bridge/dispatch/ToolDispatcher.java"
T = "tools/mcp_smoke/AgentLoopTest.java"

# ── AgentLoop: seed roles (I-105) ──
t.rep(A, """        if (goal != null && !goal.isBlank()) {
            // Goal mode — the seed message carries the decomposition
            // directive; the loop works the goal across the session budget.
            history.add(userMessage(goalSeed(playbook, snapshot, goal, carryOver)));
        } else {
            history.add(userMessage(systemish(playbook, snapshot)));
        }""",
"""        // Goal mode — the seed carries the decomposition directive; the loop
        // works the goal across the session budget.
        String seed = (goal != null && !goal.isBlank())
                ? goalSeed(playbook, snapshot, goal, carryOver)
                : systemish(playbook, snapshot);
        if (systemRole) {
            // I-105 (CHE): rules + state travel as the SYSTEM message (models
            // weight it above user text, and in-game text quoted later in
            // tool results cannot pose as the rules). A short user turn
            // follows because some chat templates require one.
            history.add(roleMessage("system", seed));
            history.add(userMessage(KICKOFF));
        } else {
            history.add(userMessage(seed)); // agent.json "systemRole": false
        }""")

# ── AgentLoop: budget summary (I-103) ──
t.rep(A, """            for (int i = 0; i < maxIterations && !stopRequested; i++) {
                Iteration it = oneIteration(i);
                iterations = i + 1;
                if (!it.hadToolCalls) {
                    lastAssistant = it.assistantText();
                    break;
                }
            }""",
"""            boolean endedOnToolResults = false;
            for (int i = 0; i < maxIterations && !stopRequested; i++) {
                Iteration it = oneIteration(i);
                iterations = i + 1;
                if (!it.hadToolCalls) {
                    lastAssistant = it.assistantText();
                    endedOnToolResults = false;
                    break;
                }
                endedOnToolResults = true;
            }
            // I-103 (CHE): the budget ran out while the model was still
            // calling tools — ask once, without tools, for a progress summary
            // so the goal session has a carry-over and the operator a report.
            // A forced summary never confirms a goal (see goalConfirmed).
            if (endedOnToolResults && !stopRequested) {
                String summary = budgetSummary();
                if (summary != null) {
                    lastAssistant = summary;
                    budgetSummaryUsed = true;
                }
            }""")

# ── AgentLoop: goalSeed movement text (I-110) ──
t.rep(A, """                + " burns iterations. Issue ONE goto, then poll get-agent-snapshot"
                + " or get-events to track progress, never step-by-step."
                + " never step-by-step.\"""",
"""                + " burns iterations. Issue ONE goto-coords: it returns when the player"
                + " arrives or the attempt fails; then re-sense with get-agent-snapshot."
                + "\\nRESULTS: read every tool result; ok:false or a reason field means it"
                + " did not happen. Never repeat an identical failing call more than twice.\"""")

# ── AgentLoop: arguments object (I-106) + result cap (I-104) ──
t.rep(A, """            String argsJson = fn.has("arguments") ? fn.get("arguments").getAsString(): "{}";
            JsonObject args;
            boolean malformed = false;
            try {
                args = JsonParser.parseString(argsJson).getAsJsonObject();""",
"""            // I-106 (CHE): some OpenAI-compatible servers send `arguments` as a
            // JSON object instead of a string; getAsString() threw and ended
            // the whole loop.
            com.google.gson.JsonElement argsEl = fn.has("arguments") ? fn.get("arguments") : null;
            String argsJson = argsEl == null || argsEl.isJsonNull() ? "{}"
                    : (argsEl.isJsonPrimitive() ? argsEl.getAsString() : argsEl.toString());
            JsonObject args;
            boolean malformed = false;
            try {
                args = argsJson.isBlank() ? new JsonObject()
                        : JsonParser.parseString(argsJson).getAsJsonObject();""")
t.rep(A, """            toolMsg.addProperty("content", GSON.toJson(result));""",
"""            toolMsg.addProperty("content", capToolResult(GSON.toJson(result))); // I-104""")

# ── AgentLoop: keep refusal codes (I-108) ──
t.rep(A, """        try {
            return dispatch.apply(name, args).join();
        } catch (Throwable t) {
            JsonObject err = new JsonObject();
            err.addProperty("ok", false);
            err.addProperty("reason", "dispatch_error");
            err.addProperty("message", String.valueOf(t.getMessage()));
            return err;
        }""",
"""        try {
            return dispatch.apply(name, args).join();
        } catch (Throwable t) {
            Throwable cause = t;
            while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
            JsonObject err = new JsonObject();
            err.addProperty("ok", false);
            // I-108 (CHE): keep the machine code of a dispatch refusal
            // (QUEUE_BUSY, CLIENT_NOT_READY, CHAT_REJECTED...) so the model
            // can branch on it, same shape as the HTTP doors.
            if (cause instanceof com.hyfuse.bridge.dispatch.ToolDispatcher.ToolException te) {
                err.addProperty("error", te.code());
                err.addProperty("reason", te.code().toLowerCase(java.util.Locale.ROOT));
            } else {
                err.addProperty("reason", "dispatch_error");
            }
            err.addProperty("message", String.valueOf(cause.getMessage()));
            return err;
        }""")

# ── AgentLoop: helpers + fields ──
t.rep(A, """    static JsonObject userMessage(String content) {
        JsonObject m = new JsonObject();
        m.addProperty("role", "user");
        m.addProperty("content", content);
        return m;
    }""",
"""    static JsonObject userMessage(String content) {
        return roleMessage("user", content);
    }

    static JsonObject roleMessage(String role, String content) {
        JsonObject m = new JsonObject();
        m.addProperty("role", role);
        m.addProperty("content", content);
        return m;
    }

    /** I-105: user turn that follows the system seed. */
    static final String KICKOFF = "Begin now. Work from the rules and state in the system message.";

    /** I-105: seed role; agent.json "systemRole": false restores the legacy user-role seed. */
    private boolean systemRole = true;

    public void setSystemRole(boolean systemRole) {
        this.systemRole = systemRole;
    }

    /** I-104: per-tool-message cap so the history cannot grow without bound. */
    static final int MAX_TOOL_RESULT_CHARS = 6000;

    static String capToolResult(String json) {
        if (json == null || json.length() <= MAX_TOOL_RESULT_CHARS) return json;
        // Keep room for the marker so the capped text never exceeds the cap.
        int keep = MAX_TOOL_RESULT_CHARS - 120;
        return json.substring(0, keep) + " …[truncated " + (json.length() - keep)
                + " chars; call again with narrower arguments if you need the rest]";
    }

    /** I-103: true when lastAssistant came from the forced budget summary. */
    boolean budgetSummaryUsed = false;

    static final String BUDGET_SUMMARY_PROMPT = "Your iteration budget for this session is spent."
            + " Do not call tools. In at most 8 lines: what was achieved (with the numbers"
            + " from tool results), what is left, the exact next step, and the player's"
            + " safety state. Do not write the completion token.";

    /** I-103: one tools-free request for a progress summary; null on any failure. */
    String budgetSummary() {
        try {
            JsonObject request = new JsonObject();
            request.addProperty("model", model);
            JsonArray messages = messagesForApi(history);
            messages.add(userMessage(BUDGET_SUMMARY_PROMPT));
            request.add("messages", messages);
            JsonObject response = JsonParser.parseString(transport.call(request)).getAsJsonObject();
            JsonArray choices = response.has("choices") ? response.getAsJsonArray("choices") : new JsonArray();
            if (choices.isEmpty()) return null;
            JsonObject message = choices.get(0).getAsJsonObject().getAsJsonObject("message");
            if (message == null || !message.has("content") || message.get("content").isJsonNull()) return null;
            String text = message.get("content").getAsString();
            return text.isBlank() ? null : text;
        } catch (Exception e) {
            return null; // best-effort: never turn a summary failure into a loop error
        }
    }""")

# ── AgentLoop: HTTP retries (I-107) ──
t.rep(A, """            HttpResponse<String> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                throw new IllegalStateException("LLM endpoint HTTP " + resp.statusCode());
            }
            return resp.body();""",
"""            // I-107 (CHE): two retries with backoff on 429 / 5xx / I/O errors.
            HttpRequest req = b.build();
            long[] backoffMs = {2000L, 5000L};
            for (int attempt = 0; ; attempt++) {
                try {
                    HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
                    int code = resp.statusCode();
                    if (code / 100 == 2) return resp.body();
                    boolean retryable = code == 429 || code / 100 == 5;
                    if (!retryable || attempt >= backoffMs.length) {
                        throw new IllegalStateException("LLM endpoint HTTP " + code);
                    }
                } catch (java.io.IOException io) {
                    if (attempt >= backoffMs.length) throw io;
                }
                Thread.sleep(backoffMs[attempt]);
            }""")

# ── GoalSession: activity flag, stop, systemRole, forced-summary guard ──
t.rep(G, """                loop.setModel(model());
                // I-006: the carry-over""",
"""                loop.setModel(model());
                loop.setSystemRole(systemRole());
                // I-101 (CHE): hold the loop's ACTIVE flag for the session so
                // agent-status is truthful and agent-start cannot launch a
                // second loop on the same player (run() clears it on exit).
                if (!AgentLoop.start()) {
                    gs.statusText = "agent loop busy or unconfigured — session " + (s + 1) + " not started";
                    break;
                }
                // I-006: the carry-over""")
t.rep(G, """    boolean isDone() { return done; }""",
"""    boolean isDone() { return done; }

    /** I-101: true while a goal session supervisor is alive. */
    public static boolean isRunning() {
        GoalSession gs = CURRENT.get();
        return gs != null && !gs.done;
    }""")
t.rep(G, """    static int maxIterations() {""",
"""    /** I-105: agent.json "systemRole" (default true). */
    static boolean systemRole() {
        JsonObject cfg = AgentLoop.loadConfig();
        return cfg == null || !cfg.has("systemRole") || cfg.get("systemRole").getAsBoolean();
    }

    static int maxIterations() {""")
t.rep(G, """        return loop.lastAssistant != null && loop.iterations > 0
                && loop.lastError == null
                && loop.lastAssistant.contains("GOAL_MET");""",
"""        return loop.lastAssistant != null && loop.iterations > 0
                && loop.lastError == null
                && !loop.budgetSummaryUsed // I-103: a forced summary never confirms
                && loop.lastAssistant.contains("GOAL_MET");""")

# ── /hyfuse stop (I-102) ──
t.rep(C, """            case "status": return status();""",
"""            case "status": return status();
            case "stop": return stop();""")
t.rep(C, """    // ── set ──────────────────────────────────────────────────────────────""",
"""    // ── stop (I-102) ─────────────────────────────────────────────────────

    /** /hyfuse stop — end the goal session and the agent loop (keyboard only). */
    static String stop() {
        boolean goal = GoalSession.isRunning();
        boolean loop = AgentLoop.isActive();
        GoalSession.requestStop();
        AgentLoop.requestStop();
        if (!goal && !loop) {
            return "Nothing to stop: no goal session or agent loop is running.";
        }
        return "Stop requested (" + (goal ? "goal session" : "") + (goal && loop ? " + " : "")
                + (loop ? "agent loop" : "") + "); it ends after the current iteration."
                + " Standing processes keep running (standing-stop).";
    }

    // ── set ──────────────────────────────────────────────────────────────""")
t.rep(C, """                + "/hyfuse status\\n\"""",
"""                + "/hyfuse status\\n"
                + "/hyfuse stop\\n\"""")
t.rep(B, """.then(literal("status").executes(ctx -> {
                        reply(ctx.getSource(), com.hyfuse.bridge.agent.HyFuseCommandCore.execute("status"));
                        return 1;
                    }))""",
""".then(literal("status").executes(ctx -> {
                        reply(ctx.getSource(), com.hyfuse.bridge.agent.HyFuseCommandCore.execute("status"));
                        return 1;
                    }))
.then(literal("stop").executes(ctx -> { // I-102 (CHE)
                        reply(ctx.getSource(), com.hyfuse.bridge.agent.HyFuseCommandCore.execute("stop"));
                        return 1;
                    }))""")

# ── ToolDispatcher: agent-start / agent-stop ──
t.rep(D, """        if (!AgentLoop.start()) {
            out.addProperty("ok", false);
            out.addProperty("reason", "agent_busy");""",
"""        if (com.hyfuse.bridge.agent.GoalSession.isRunning()) {
            // I-101 (CHE): one brain at a time.
            out.addProperty("ok", false);
            out.addProperty("reason", "goal_session_active");
            out.addProperty("message", "A goal session is running; agent-stop (or /hyfuse stop) first.");
            return out;
        }
        if (!AgentLoop.start()) {
            out.addProperty("ok", false);
            out.addProperty("reason", "agent_busy");""")
t.rep(D, """        String apiKey = cfg.has("apiKey") ? cfg.get("apiKey").getAsString(): "";""",
"""        String apiKey = cfg.has("apiKey") ? cfg.get("apiKey").getAsString(): "";
        boolean systemRole = !cfg.has("systemRole") || cfg.get("systemRole").getAsBoolean();""")
t.rep(D, """            loop.setModel(model);
            try {""",
"""            loop.setModel(model);
            loop.setSystemRole(systemRole); // I-105
            try {""")
t.rep(D, """    private static JsonObject agentStop(Minecraft client, JsonObject args) {
        AgentLoop.requestStop();""",
"""    private static JsonObject agentStop(Minecraft client, JsonObject args) {
        AgentLoop.requestStop();
        // I-102 (CHE): also end the goal session, or its supervisor starts
        // the next of its 5 sessions right after this one stops.
        com.hyfuse.bridge.agent.GoalSession.requestStop();""")

# ── AgentLoopTest updates ──
t.rep(T, """        check("request first message is user with playbook", "user".equals(
                msgs0.get(0).getAsJsonObject().get("role").getAsString())
                && msgs0.get(0).getAsJsonObject().get("content").getAsString()
                        .contains("TEST PLAYBOOK"), msgs0.get(0).toString());""",
"""        // I-105 (CHE): the seed is a SYSTEM message followed by a user kickoff.
        check("request first message is system with playbook", "system".equals(
                msgs0.get(0).getAsJsonObject().get("role").getAsString())
                && msgs0.get(0).getAsJsonObject().get("content").getAsString()
                        .contains("TEST PLAYBOOK"), msgs0.get(0).toString());
        check("request second message is the user kickoff", msgs0.size() > 1 && "user".equals(
                msgs0.get(1).getAsJsonObject().get("role").getAsString()), msgs0.toString());""")
t.rep(T, """        System.out.println(failures == 0
                ? "AgentLoopTest: ALL PASS\"""",
"""        // 7. I-104: tool results are capped.
        String big = "x".repeat(AgentLoop.MAX_TOOL_RESULT_CHARS + 50);
        String capped = AgentLoop.capToolResult(big);
        check("tool result capped", capped.length() <= AgentLoop.MAX_TOOL_RESULT_CHARS
                && capped.contains("…[truncated 170 chars"), "len " + capped.length());
        check("short tool result untouched", "tiny".equals(AgentLoop.capToolResult("tiny")), "");

        // 8. I-106: arguments delivered as a JSON object are accepted.
        List<JsonObject> seenArgs = new ArrayList<>();
        AgentLoop loop5 = new AgentLoop(
                (name, a) -> {
                    if ("goto-coords".equals(name)) seenArgs.add(a);
                    JsonObject ok = new JsonObject();
                    ok.addProperty("ok", true);
                    return CompletableFuture.completedFuture(ok);
                },
                new AgentLoop.Transport() {
                    int n = 0;
                    @Override
                    public String call(JsonObject request) {
                        JsonObject message = new JsonObject();
                        message.addProperty("role", "assistant");
                        if (n++ == 0) {
                            JsonObject objArgs = new JsonObject();
                            objArgs.addProperty("x", 1);
                            objArgs.addProperty("y", 64);
                            objArgs.addProperty("z", 2);
                            JsonObject fn = new JsonObject();
                            fn.addProperty("name", "goto-coords");
                            fn.add("arguments", objArgs);
                            JsonObject call = new JsonObject();
                            call.addProperty("id", "c1");
                            call.add("function", fn);
                            JsonArray calls = new JsonArray();
                            calls.add(call);
                            message.add("tool_calls", calls);
                        } else {
                            message.addProperty("content", "done");
                        }
                        JsonObject choice = new JsonObject();
                        choice.add("message", message);
                        JsonArray choices = new JsonArray();
                        choices.add(choice);
                        JsonObject resp = new JsonObject();
                        resp.add("choices", choices);
                        return resp.toString();
                    }
                });
        loop5.run(3, new JsonObject(), "TEST PLAYBOOK");
        check("object arguments dispatched (I-106)", loop5.lastError == null && seenArgs.size() == 1
                && seenArgs.get(0).get("x").getAsInt() == 1, "err=" + loop5.lastError + " seen=" + seenArgs);

        // 9. I-103: budget spent mid-work -> one tools-free summary request.
        List<JsonObject> reqs6 = new ArrayList<>();
        AgentLoop loop6 = new AgentLoop(
                (name, a) -> CompletableFuture.completedFuture(new JsonObject()),
                new AgentLoop.Transport() {
                    @Override
                    public String call(JsonObject request) {
                        reqs6.add(request);
                        JsonObject message = new JsonObject();
                        message.addProperty("role", "assistant");
                        if (request.has("tools")) {
                            JsonObject fn = new JsonObject();
                            fn.addProperty("name", "get-agent-snapshot");
                            fn.addProperty("arguments", "{}");
                            JsonObject call = new JsonObject();
                            call.addProperty("id", "c");
                            call.add("function", fn);
                            JsonArray calls = new JsonArray();
                            calls.add(call);
                            message.add("tool_calls", calls);
                        } else {
                            message.addProperty("content", "Mined 3 logs; next: craft planks. GOAL_MET");
                        }
                        JsonObject choice = new JsonObject();
                        choice.add("message", message);
                        JsonArray choices = new JsonArray();
                        choices.add(choice);
                        JsonObject resp = new JsonObject();
                        resp.add("choices", choices);
                        return resp.toString();
                    }
                });
        loop6.run(1, new JsonObject(), "TEST PLAYBOOK");
        check("budget summary requested once without tools (I-103)", reqs6.size() == 2
                && !reqs6.get(1).has("tools"), "requests=" + reqs6.size());
        check("budget summary captured", loop6.budgetSummaryUsed
                && loop6.lastAssistant != null && loop6.lastAssistant.startsWith("Mined 3 logs"),
                String.valueOf(loop6.lastAssistant));
        check("forced summary never confirms a goal", !GoalSession.goalConfirmed(loop6),
                "summary with token counted as GOAL_MET");

        System.out.println(failures == 0
                ? "AgentLoopTest: ALL PASS\"""")

t.diff("""# P-07 — embedded agent loop and goal-session hardening (CHE I-101..I-108, I-110, T-109)
#
# Status: PROPOSED, UNBUILT. Generated 2026-10-24 against upstream
# HyFuse-main.zip (sha256 1de23adb...f40e). Apply with patch -p1 from the
# repo root, then build + 21 suites (AgentLoopTest gains checks 7-9).
#
# AgentLoop:
# - seed sent as a SYSTEM message + short user kickoff (I-105); agent.json
#   "systemRole": false restores the legacy single user message;
# - budget spent mid-tool-calls -> one tools-free summary request (I-103);
#   a forced summary can never confirm GOAL_MET;
# - tool arguments accepted as JSON object or string (I-106);
# - each tool message capped at 6000 chars (I-104);
# - dispatch refusals keep their code (error: QUEUE_BUSY...) (I-108);
# - HTTP retries: 2 attempts with 2 s / 5 s backoff on 429/5xx/IOException (I-107);
# - goalSeed movement text fixed; RESULTS rule added (I-110). Pinned seed
#   phrases are unchanged (AgentGoalTest).
# GoalSession: holds AgentLoop.ACTIVE per session (I-101); isRunning();
#   systemRole from agent.json.
# ToolDispatcher: agent-start refuses while a goal session runs (I-101);
#   agent-stop also stops the goal session (I-102).
# /hyfuse stop: new keyboard command (I-102). Still keyboard-only; no MCP
#   tool is added (84-tool pin intact).
""")
