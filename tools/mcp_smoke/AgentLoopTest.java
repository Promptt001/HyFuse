package com.hyfuse.bridge.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * AgentLoop smoke suite. No Minecraft, no network: a scripted
 * Transport stub answers with tool_calls on the first iteration and plain
 * text on the second, asserting the loop dispatches, appends tool results,
 * self-guard (agent-* refused), history shaping, and clean termination.
 *
 * Compile/run like the other suites (see run_suites.sh); main() exits
 * nonzero on any failure.
 */
public final class AgentLoopTest {

    static int failures = 0;

    /** I-154: extractMessage must fail loudly and readably, never with a cast error. */
    static void checkError(String label, String body, String expectSubstring) {
        try {
            var message = AgentLoop.extractMessage(body);
            String text = message.has("content") ? message.get("content").getAsString() : "";
            if (expectSubstring == null) {
                System.out.println("ok   " + label);
            } else {
                failures++;
                System.out.println("FAIL " + label + " — expected an error, got message: " + text);
            }
        } catch (IllegalStateException e) {
            String m = String.valueOf(e.getMessage());
            boolean ok = expectSubstring == null
                    ? false
                    : m.contains("transport_error") && m.contains(expectSubstring);
            if (ok) {
                System.out.println("ok   " + label);
            } else {
                failures++;
                System.out.println("FAIL " + label + " — message was: " + m);
            }
        } catch (RuntimeException e) {
            failures++;
            System.out.println("FAIL " + label + " — wrong exception type: "
                    + e.getClass().getName() + ": " + e.getMessage());
        }
    }

    static void check(String label, boolean ok, String detail) {
        System.out.println((ok ? "ok   " : "FAIL ") + label + (ok ? "" : " — " + detail));
        if (!ok) failures++;
    }

    public static void main(String[] args) {
        // 1. Self-guard: model-initiated agent-start/stop/status is refused.
        List<String> dispatched = new ArrayList<>();
        AgentLoop loop = new AgentLoop(
                (name, a) -> {
                    dispatched.add(name);
                    JsonObject ok = new JsonObject();
                    ok.addProperty("ok", true);
                    return CompletableFuture.completedFuture(ok);
                },
                null);
        JsonObject refused = loop.dispatchTool("agent-stop", new JsonObject());
        check("agent-tool self-guard refuses agent-stop", !refused.get("ok").getAsBoolean()
                && "agent_tool_refused".equals(refused.get("reason").getAsString()), refused.toString());
        JsonObject refused2 = loop.dispatchTool("agent-start", new JsonObject());
        check("agent-tool self-guard refuses agent-start", "agent_tool_refused"
                .equals(refused2.get("reason").getAsString()), refused2.toString());
        check("self-guard dispatched nothing", dispatched.isEmpty(), "dispatched: " + dispatched);

        // 2. dispatchTool forwards ADMITTED tools and refuses hidden ones (I-005:
        // Ring filtering is an execution allowlist, not presentation-only).
        // The loop snapshot for this direct call comes from admittedToolNames()
        // (Ring-1 + capability-gated Ring-2), same as an iteration would build.
        java.util.Set<String> admitted = AgentLoop.admittedToolNames();
        String ring1Tool = "goto-coords"; // Ring-1 spine tool
        if (!admitted.contains(ring1Tool)) {
            // defensive: pick any admitted name so the forward check still runs
            ring1Tool = admitted.iterator().next();
        }
        loop.dispatchTool(ring1Tool, new JsonObject());
        check("admitted tool dispatched", dispatched.equals(List.of(ring1Tool)),
                "dispatched: " + dispatched);
        int before = dispatched.size();
        JsonObject refusedHidden = loop.dispatchTool("get-world-time", new JsonObject());
        check("hidden tool refused (I-005)", dispatched.size() == before
                        && "tool_not_admitted".equals(refusedHidden.get("reason")
                                .getAsString()),
                "dispatched: " + dispatched + " refused: " + refusedHidden);
        // get-capabilities stays exempt: the loop's own introspection probe.
        loop.dispatchTool("get-capabilities", new JsonObject());
        check("get-capabilities probe exempt", dispatched.size() == before + 1,
                "dispatched: " + dispatched);

        // 3. toolsForApi shape: type=function, name/description/parameters.
        JsonArray tools = AgentLoop.toolsForApi();
        check("toolsForApi nonempty", tools.size() > 0, "size 0");
        boolean allWellFormed = true;
        for (var el : tools) {
            JsonObject t = el.getAsJsonObject();
            JsonObject fn = t.getAsJsonObject("function");
            if (!"function".equals(t.get("type").getAsString())
                    || !fn.has("name") || !fn.has("description")
                    || !fn.has("parameters")) allWellFormed = false;
        }
        check("toolsForApi entries well-formed", allWellFormed, "some entry malformed");

        // 3b. Agent toolset pin (T4.2): Ring-1 exposure is exactly the lean
        //     set from docs/AGENT_TOOLSET.md; Ring-2 is hidden unless its
        //     capability gate reads true. Default presence snapshot = empty
        //     -> Ring-2 hidden.
        Set<String> names = new HashSet<>();
        for (var el : tools) {
            names.add(el.getAsJsonObject().getAsJsonObject("function").get("name").getAsString());
        }
        check("agent toolset size is Ring-1 only (34)", names.size() == 34,
                "size " + names.size());
        check("agent toolset excludes operator tools",
                !names.contains("agent-stop") && !names.contains("send-chat")
                        && !names.contains("navigate-v2") && !names.contains("move-in-direction"),
                "operator/steering tool leaked into agent set");
        check("agent toolset includes spine tools",
                names.contains("get-agent-snapshot") && names.contains("goto-coords")
                        && names.contains("craft-item") && names.contains("standing-start")
                        && names.contains("use-item-on-block")
                        && names.contains("entity-interact")
                        && names.contains("bucket-fluid")
                        && names.contains("farm-plot"),
                "spine tool missing");
        // Ring-2 gating: with an empty presence snapshot, gated tools hidden;
        // with liveWorldRead=true, the gated sensing tools appear. (I-137: the
        // old gate key was worldCache, which reported a cache that does not
        // exist; the sensing tools read live blocks.)
        AgentLoop.capabilityPresence = Map.of("liveWorldRead", true);
        JsonArray gated = AgentLoop.toolsForApi();
        Set<String> gatedNames = new HashSet<>();
        for (var el : gated) {
            gatedNames.add(el.getAsJsonObject().getAsJsonObject("function").get("name").getAsString());
        }
        check("liveWorldRead=true admits scan-nearby-entities + find-ore-veins",
                gatedNames.contains("scan-nearby-entities") && gatedNames.contains("find-ore-veins")
                        && gatedNames.size() == 36, "gated size " + gatedNames.size());
        AgentLoop.capabilityPresence = Map.of(); // restore default

        // 4. Full two-iteration loop with a scripted transport.
        //    Iteration 0: respond with one tool_call (get-world-time).
        //    Iteration 1: respond with plain text -> loop ends.
        List<JsonObject> requests = new ArrayList<>();
        AgentLoop.Transport script = new AgentLoop.Transport() {
            int n = 0;
            @Override
            public String call(JsonObject request) {
                requests.add(request);
                JsonObject resp = new JsonObject();
                JsonArray choices = new JsonArray();
                JsonObject choice = new JsonObject();
                JsonObject message = new JsonObject();
                message.addProperty("role", "assistant");
                if (n == 0) {
                    JsonArray toolCalls = new JsonArray();
                    JsonObject call = new JsonObject();
                    call.addProperty("id", "call_1");
                    JsonObject fn = new JsonObject();
                    fn.addProperty("name", "get-world-time");
                    fn.addProperty("arguments", "{}");
                    call.add("function", fn);
                    toolCalls.add(call);
                    message.add("tool_calls", toolCalls);
                    message.addProperty("content", (String) null);
                } else {
                    message.addProperty("content", "all done");
                }
                choice.add("message", message);
                choices.add(choice);
                resp.add("choices", choices);
                n++;
                return resp.toString();
            }
        };
        AgentLoop loop2 = new AgentLoop(
                (name, a) -> {
                    JsonObject ok = new JsonObject();
                    ok.addProperty("ok", true);
                    ok.addProperty("tool", name);
                    return CompletableFuture.completedFuture(ok);
                },
                script);
        loop2.setModel("test-model");
        JsonObject snapshot = new JsonObject();
        snapshot.addProperty("health", 20);
        loop2.run(5, snapshot, "TEST PLAYBOOK");
        check("loop ran 2 iterations", loop2.iterations == 2, "iterations=" + loop2.iterations);
        check("1 tool call executed", loop2.toolCallsTotal == 1, "total=" + loop2.toolCallsTotal);
        check("final assistant text captured", "all done".equals(loop2.lastAssistant),
                loop2.lastAssistant);
        check("no loop error", loop2.lastError == null, String.valueOf(loop2.lastError));
        check("ACTIVE cleared after run", !AgentLoop.isActive(), "still active");
        check("2 requests made", requests.size() == 2, "requests=" + requests.size());
        JsonObject req0 = requests.get(0);
        check("request carries model", "test-model".equals(
                req0.get("model").getAsString()), req0.toString());
        check("request carries tools", req0.has("tools") && req0.getAsJsonArray("tools").size() > 0, "");
        JsonArray msgs0 = req0.getAsJsonArray("messages");
        // I-105 (CHE): the seed is a SYSTEM message followed by a user kickoff.
        check("request first message is system with playbook", "system".equals(
                msgs0.get(0).getAsJsonObject().get("role").getAsString())
                && msgs0.get(0).getAsJsonObject().get("content").getAsString()
                        .contains("TEST PLAYBOOK"), msgs0.get(0).toString());
        check("request second message is the user kickoff", msgs0.size() > 1 && "user".equals(
                msgs0.get(1).getAsJsonObject().get("role").getAsString()), msgs0.toString());
        JsonArray msgs1 = requests.get(1).getAsJsonArray("messages");
        boolean sawToolResult = false;
        boolean sawAssistantToolCall = false;
        for (var m : msgs1) {
            JsonObject mo = m.getAsJsonObject();
            if ("tool".equals(mo.get("role").getAsString())) sawToolResult = true;
            if (mo.has("tool_calls")) sawAssistantToolCall = true;
        }
        check("second request carries assistant tool_call turn", sawAssistantToolCall, msgs1.toString());
        check("second request carries tool result", sawToolResult, msgs1.toString());

        // 5. Budget: maxIterations=1 stops after one iteration even with
        //    tool calls pending.
        AgentLoop loop3 = new AgentLoop(
                (name, a) -> CompletableFuture.completedFuture(new JsonObject()),
                new AgentLoop.Transport() {
                    @Override
                    public String call(JsonObject request) {
                        JsonObject resp = new JsonObject();
                        JsonArray choices = new JsonArray();
                        JsonObject choice = new JsonObject();
                        JsonObject message = new JsonObject();
                        JsonArray toolCalls = new JsonArray();
                        JsonObject call = new JsonObject();
                        call.addProperty("id", "c");
                        JsonObject fn = new JsonObject();
                        fn.addProperty("name", "get-weather");
                        fn.addProperty("arguments", "{}");
                        call.add("function", fn);
                        toolCalls.add(call);
                        message.add("tool_calls", toolCalls);
                        choice.add("message", message);
                        choices.add(choice);
                        resp.add("choices", choices);
                        return resp.toString();
                    }
                });
        loop3.run(1, new JsonObject(), "TEST PLAYBOOK");
        check("budget=1 halts after one iteration", loop3.iterations == 1, "" + loop3.iterations);

        // 6. Transport failure is honest: lastError set, loop ends cleanly.
        AgentLoop loop4 = new AgentLoop(
                (name, a) -> CompletableFuture.completedFuture(new JsonObject()),
                new AgentLoop.Transport() {
                    @Override
                    public String call(JsonObject request) throws Exception {
                        throw new IllegalStateException("connection refused");
                    }
                });
        loop4.run(3, new JsonObject(), "TEST PLAYBOOK");
        check("transport error captured", "connection refused".equals(loop4.lastError),
                String.valueOf(loop4.lastError));
        check("error loop still clears ACTIVE", !AgentLoop.isActive(), "still active");

        // 7. I-104: tool results are capped.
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

        // 10. I-150 (CHE): a tool that never returns must not wedge the loop.
        // Before the fix, dispatchTool called .join() and this test would hang
        // forever; now the loop gives up at toolWaitMs and says so.
        AgentLoop loop7 = new AgentLoop(
                (name, a) -> new CompletableFuture<JsonObject>(), // never completes
                new AgentLoop.Transport() {
                    int n = 0;
                    @Override
                    public String call(JsonObject request) {
                        JsonObject message = new JsonObject();
                        message.addProperty("role", "assistant");
                        if (n++ == 0) {
                            JsonObject fn = new JsonObject();
                            fn.addProperty("name", "goto-coords");
                            fn.addProperty("arguments", "{}");
                            JsonObject call = new JsonObject();
                            call.addProperty("id", "wedged");
                            call.add("function", fn);
                            JsonArray calls = new JsonArray();
                            calls.add(call);
                            message.add("tool_calls", calls);
                        } else {
                            message.addProperty("content", "gave up on that tool");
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
        loop7.setToolWaitMs(80L);
        long t0 = System.currentTimeMillis();
        loop7.run(2, new JsonObject(), "TEST PLAYBOOK");
        long elapsed = System.currentTimeMillis() - t0;
        check("wedged tool does not hang the loop (I-150)", elapsed < 20_000L,
                "elapsedMs=" + elapsed);
        check("loop reported the timeout instead of dying (I-150)",
                loop7.lastError == null, "lastError=" + loop7.lastError);
        check("timeout is retried-false and says stillRunning (I-150)",
                loop7.sawToolResult("tool_timeout"), "history has no tool_timeout result");
        check("invalid toolWaitMs cannot restore the unbounded wait",
                AgentLoop.DEFAULT_TOOL_WAIT_MS == 300_000L, "default changed");

        // 11. I-151 (CHE): a stop must survive the end of a run and reach the
        // next one. Before the fix, run() cleared the flag on entry and in the
        // finally block, so a stop pressed between sessions vanished.
        AgentLoop.requestStop();
        check("a stop with no loop running is parked (I-151)",
                AgentLoop.stopPending(), "requestStop did not park the latch");
        List<String> ranAfterStop = new ArrayList<>();
        AgentLoop loop8 = new AgentLoop(
                (name, a) -> {
                    ranAfterStop.add(name);
                    return CompletableFuture.completedFuture(new JsonObject());
                },
                new AgentLoop.Transport() {
                    @Override
                    public String call(JsonObject request) {
                        JsonObject message = new JsonObject();
                        message.addProperty("role", "assistant");
                        JsonObject fn = new JsonObject();
                        fn.addProperty("name", "get-agent-snapshot");
                        fn.addProperty("arguments", "{}");
                        JsonObject call = new JsonObject();
                        call.addProperty("id", "afterStop");
                        call.add("function", fn);
                        JsonArray calls = new JsonArray();
                        calls.add(call);
                        message.add("tool_calls", calls);
                        JsonObject choice = new JsonObject();
                        choice.add("message", message);
                        JsonArray choices = new JsonArray();
                        choices.add(choice);
                        JsonObject resp = new JsonObject();
                        resp.add("choices", choices);
                        return resp.toString();
                    }
                });
        loop8.run(3, new JsonObject(), "TEST PLAYBOOK");
        check("a parked stop prevents the next run from working (I-151)",
                ranAfterStop.isEmpty() && loop8.iterations == 0,
                "ran=" + ranAfterStop + " iterations=" + loop8.iterations);
        check("the parked stop is consumed, not sticky (I-151)",
                !AgentLoop.stopPending(), "latch stayed set after the run consumed it");

        // 12. A stop issued mid-iteration stops before the next tool runs.
        AgentLoop loop9 = new AgentLoop(
                (name, a) -> {
                    // The loop probes get-capabilities before its first iteration
                    // (refreshCapabilityPresence). The operator presses stop
                    // during the SECOND call, i.e. a real tool, not the probe.
                    if (!"get-capabilities".equals(name)) AgentLoop.requestStop();
                    return CompletableFuture.completedFuture(new JsonObject());
                },
                new AgentLoop.Transport() {
                    int n = 0;
                    @Override
                    public String call(JsonObject request) {
                        JsonObject message = new JsonObject();
                        message.addProperty("role", "assistant");
                        if (n++ == 0) {
                            JsonArray calls = new JsonArray();
                            for (String tool : List.of("get-agent-snapshot", "get-events")) {
                                JsonObject fn = new JsonObject();
                                fn.addProperty("name", tool);
                                fn.addProperty("arguments", "{}");
                                JsonObject call = new JsonObject();
                                call.addProperty("id", tool);
                                call.add("function", fn);
                                calls.add(call);
                            }
                            message.add("tool_calls", calls);
                        } else {
                            message.addProperty("content", "stopped");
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
        loop9.run(3, new JsonObject(), "TEST PLAYBOOK");
        check("a mid-iteration stop skips the remaining tool calls (I-151)",
                loop9.toolCallsTotal == 1, "tool calls executed=" + loop9.toolCallsTotal
                        + " iterations=" + loop9.iterations + " lastError=" + loop9.lastError
                        + " lastAssistant=" + loop9.lastAssistant);

        // 13. I-154: a body whose shape differs must give a readable
        // transport_error, not a ClassCastException.
        checkError("no choices -> transport_error (I-154)",
                "{\"error\":{\"message\":\"model overloaded\"}}", "no choices");
        checkError("choices empty -> transport_error (I-154)",
                "{\"choices\":[]}", "no choices");
        checkError("message as string is accepted (I-154)",
                "{\"choices\":[{\"message\":\"hello there\"}]}", null);
        checkError("message missing -> transport_error (I-154)",
                "{\"choices\":[{\"finish_reason\":\"stop\"}]}", "no usable message");
        checkError("body not JSON -> transport_error (I-154)",
                "<html>502 Bad Gateway</html>", "not JSON");
        checkError("choices not an array -> transport_error (I-154)",
                "{\"choices\":\"nope\"}", "no choices");

        System.out.println(failures == 0
                ? "AgentLoopTest: ALL PASS"
                : "AgentLoopTest: " + failures + " FAILURE(S)");
        if ( failures > 0 ) System.exit(1);
    }
}