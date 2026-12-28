package com.hyfuse.bridge.dispatch;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.hyfuse.bridge.HyFuseClient;
import com.hyfuse.bridge.agent.GoalScript;
import com.hyfuse.bridge.agent.GoalSession;
import com.hyfuse.bridge.agent.HyFuseCommandCore;
import com.hyfuse.bridge.mcp.McpHttpServer;
import com.hyfuse.bridge.mind.Driver;
import com.hyfuse.bridge.mind.SafeFiles;
import com.hyfuse.bridge.sense.PolicyEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * The real mod classes with a stand-in game client. This is the only place where threads,
 * the rail, the reflexes, the goal loop and the MCP server run together without Minecraft.
 */
public final class ClientBodyTest {

    static int failures = 0;
    static final Minecraft MC = Minecraft.getInstance();
    static final ToolDispatcher TOOLS = new ToolDispatcher();

    static void check(String label, boolean ok, Object got) {
        System.out.println((ok ? "ok   " : "FAIL ") + label + (ok ? "" : " (got " + got + ")"));
        if (!ok) failures++;
    }

    static JsonObject json(String s) {
        return JsonParser.parseString(s).getAsJsonObject();
    }

    static JsonObject reply(CompletableFuture<JsonObject> f, long seconds) throws Exception {
        try {
            return f.get(seconds, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable c = e.getCause();
            JsonObject o = new JsonObject();
            o.addProperty("ok", false);
            o.addProperty("reason", c instanceof ToolDispatcher.ToolException t ? t.code() : c.toString());
            return o;
        }
    }

    static String reason(JsonObject o) {
        return o.has("reason") ? o.get("reason").getAsString() : "";
    }

    static void fresh() {
        MC.player = new LocalPlayer();
        MC.player.py = 64;
        MC.level = new ClientLevel();
        ClientPacketListener.SENT.clear();
    }

    static CompletableFuture<JsonObject> reflex(String tool, String args) {
        return ToolDispatcher.runPolicyAction(new PolicyEngine.Action("survival:x", tool, json(args), "safety"));
    }

    static void until(java.util.function.BooleanSupplier done) throws Exception {
        for (int i = 0; i < 400 && !done.getAsBoolean(); i++) Thread.sleep(10);
    }

    public static void main(String[] args) throws Exception {
        fresh();
        HyFuseClient.reloadSettings();
        try {
            baritone();
            reflexes();
            guardAndAudit();
            cooldown();
            blocks();
            standing();
            goals();
            server();
        } catch (Throwable t) {
            t.printStackTrace(System.out);
            check("the test ran to its end", false, t);
        }
        System.out.println(failures == 0 ? "ClientBodyTest: ALL PASS" : "ClientBodyTest: " + failures + " FAILURE(S)");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void baritone() throws Exception {
        Baritone.presentForTests(false);
        JsonObject r = reply(TOOLS.dispatch("goto-coords", json("{\"x\":120,\"y\":64,\"z\":-300,\"timeoutMs\":1000}")), 20);
        check("without Baritone the action says so", reason(r).equals("BARITONE_MISSING"), r);
        check("and the coordinates do not go to public chat", ClientPacketListener.SENT.isEmpty(), ClientPacketListener.SENT);
        Baritone.presentForTests(true);
    }

    static void reflexes() throws Exception {
        fresh();
        check("interrupting is off until the operator turns it on (Q-110)", !ToolDispatcher.rail().allowSafetyPreempt(), "on");
        HyFuseCommandCore.execute("set preempt on");
        CompletableFuture<JsonObject> walk = TOOLS.dispatch("goto-coords", json("{\"x\":120,\"y\":64,\"z\":0}"));
        until(() -> ClientPacketListener.SENT.contains("#goto 120 64 0"));
        // Hurt by a fall, nobody near: not a reason to stop.
        JsonObject r = reply(reflex("flee-from", "{\"minDistance\":8}"), 5);
        check("a fall does not interrupt work", reason(r).equals("queue_busy") && !walk.isDone(), r);
        MC.player.food.f = 14;
        r = reply(reflex("eat-food", "{\"minCount\":18}"), 5);
        check("being a little hungry does not interrupt work", reason(r).equals("queue_busy") && !walk.isDone(), r);

        Monster zombie = new Monster();
        zombie.id = 7;
        zombie.px = 3;
        zombie.py = 64;
        MC.level.ents.add(zombie);
        long t0 = System.currentTimeMillis();
        CompletableFuture<JsonObject> flee = reflex("flee-from", "{\"minDistance\":8,\"timeoutMs\":600}");
        JsonObject stopped = reply(walk, 10);
        check("a monster interrupts the walk", reason(stopped).equals("preempted_by_safety"), stopped);
        r = reply(flee, 10);
        check("the reflex then runs", r.get("fled").getAsBoolean() && System.currentTimeMillis() - t0 < 5000, r);
        List<String> sent = List.copyOf(ClientPacketListener.SENT);
        int stop = sent.indexOf("#stop"), run = -1;
        for (int i = 0; i < sent.size(); i++) if (sent.get(i).startsWith("#goto") && !sent.get(i).equals("#goto 120 64 0")) run = run < 0 ? i : run;
        check("the walk's own #stop comes before the flight, not after it", stop >= 0 && stop < run, sent);
        until(() -> !ToolDispatcher.rail().isHeld());
        check("the rail is free afterwards", !ToolDispatcher.rail().isHeld()
                && !QueueTelemetry.snapshot().get("active").getAsBoolean(), QueueTelemetry.snapshot());
        MC.level.ents.clear();
        r = reply(TOOLS.dispatch("collect-drops", json("{\"timeoutMs\":300}")), 10);
        check("the next action is not hit by an old cancel", !reason(r).equals("CANCELLED") && !reason(r).equals("PREEMPTED"), r);

        // The switch
        HyFuseCommandCore.execute("set preempt off");
        walk = TOOLS.dispatch("goto-coords", json("{\"x\":121,\"y\":64,\"z\":0}"));
        until(() -> ClientPacketListener.SENT.contains("#goto 121 64 0"));
        MC.level.ents.add(zombie);
        r = reply(reflex("flee-from", "{\"minDistance\":8}"), 5);
        check("/hyfuse set preempt off is respected", reason(r).equals("queue_busy") && !walk.isDone(), r);
        HyFuseCommandCore.execute("set preempt on");
        MC.level.ents.clear();
        TOOLS.cancel(new CompletableFuture<>());
        check("cancelling some other call leaves the walk alone", !walk.isDone(), "");
        TOOLS.cancel(walk);
        r = reply(walk, 10);
        check("cancelling the walk stops it", !reason(r).isEmpty() || !r.get("ok").getAsBoolean(), r);
    }

    static void guardAndAudit() throws Exception {
        fresh();
        JsonObject r = reply(TOOLS.dispatch(Driver.AGENT, "send-chat", json("{\"message\":\"base at 120 64 -300\"}")), 5);
        check("an agent may not say where the base is", reason(r).equals("guard_refused") && ClientPacketListener.SENT.isEmpty(), r);
        MC.level.blocks.put(new BlockPos(2, 64, 0), BlockState.of("minecraft:chest"));
        r = reply(TOOLS.dispatch(Driver.LOOP, "dig-block", json("{\"x\":2,\"y\":64,\"z\":0}")), 5);
        check("the loop may not break a chest", reason(r).equals("guard_refused"), r);
        r = reply(TOOLS.dispatch("send-chat", json("{\"message\":\"base at 120 64 -300\"}")), 5);
        check("a person may", ClientPacketListener.SENT.contains("base at 120 64 -300"), r);
        Path audit = HyFuseClient.worldDir().resolve("audit.jsonl");
        until(() -> SafeFiles.readLines(audit, 50).stream().anyMatch(l -> l.toString().contains("guard_refused")));
        check("refusals are in the audit file with the driver", SafeFiles.readLines(audit, 50).stream()
                .anyMatch(l -> l.get("driver").getAsString().equals("agent")), SafeFiles.readLines(audit, 3));
    }

    static void cooldown() throws Exception {
        PolicyEngine engine = new PolicyEngine();
        int[] fired = {0};
        engine.setSink(a -> {
            fired[0]++;
            return CompletableFuture.completedFuture(json("{\"ok\":true}"));
        });
        HyFuseClient.memoryStore().upsert(json("{\"id\":\"t:cool\",\"kind\":\"policy\",\"trigger\":\"weatherUpdate\","
                + "\"action\":\"place-torch\",\"cooldownMs\":150,\"enabled\":true}"));
        com.hyfuse.bridge.sense.EventBuffer events = new com.hyfuse.bridge.sense.EventBuffer();
        events.addEventConsumer(engine::onEvent);
        for (int i = 0; i < 12; i++) {
            events.add("weatherUpdate", null, null, null, null, "rain", null);
            Thread.sleep(50);
        }
        check("a cooldown works more than once", fired[0] >= 2 && fired[0] <= 5, fired[0] + " of 12");
        HyFuseClient.memoryStore().forget("t:cool");
    }

    static void blocks() throws Exception {
        fresh();
        MC.player.inv.it[0] = ItemStack.of("minecraft:dirt", 5);
        for (int[] d : new int[][] {{0, -1, 0}, {1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}}) {
            MC.level.blocks.put(new BlockPos(1 + d[0], 64 + d[1], 1 + d[2]), BlockState.of("minecraft:stone"));
        }
        long[] longest = {0};
        CompletableFuture<JsonObject> f = TOOLS.dispatch("enqueue-tasks", json("{\"returnToOrigin\":false,\"tasks\":"
                + "[{\"tool\":\"place-block\",\"args\":{\"x\":1,\"y\":64,\"z\":1}}]}"));
        while (!f.isDone()) {
            long t = System.nanoTime();
            CompletableFuture<Void> tick = new CompletableFuture<>();
            MC.execute(() -> tick.complete(null));
            tick.get(30, TimeUnit.SECONDS);
            longest[0] = Math.max(longest[0], (System.nanoTime() - t) / 1_000_000);
            Thread.sleep(5);
        }
        check("the leg reached the click", f.join().toString().contains("\"status\":\"failed\""), f.join());
        check("placing a block from a list does not freeze the game", longest[0] < 70, longest[0] + " ms");
    }

    static void standing() throws Exception {
        fresh();
        JsonObject r = reply(TOOLS.dispatch("standing-start", json("{\"name\":\"dig\",\"type\":\"mine-and-deposit\","
                + "\"args\":{\"block\":\"dirt\",\"countPerCycle\":1},\"intervalMs\":100000}")), 5);
        until(() -> ClientPacketListener.SENT.stream().anyMatch(s -> s.startsWith("#mine")));
        check("with no chest known it does not walk to 0 -1 0",
                ClientPacketListener.SENT.stream().noneMatch(s -> s.startsWith("#goto 0 -1 0")), ClientPacketListener.SENT);
        String world = MC.save;
        MC.save = "Another World";
        r = reply(TOOLS.dispatch("standing-status", json("{}")), 5);
        check("another world has its own standing processes", r.get("count").getAsInt() == 0, r);
        MC.save = world;
        r = reply(TOOLS.dispatch("standing-status", json("{}")), 5);
        check("the first world's process is still there, paused", r.toString().contains("INTERRUPTED"), r);
        ToolDispatcher.cancelCurrent();
        until(() -> !ToolDispatcher.rail().isHeld());

        fresh();
        ContainerTools.recordContainerBaseline(new BlockPos(1, 2, 3), "minecraft:chest", new JsonArray());
        MC.level.dim = "minecraft:the_nether";
        ContainerTools.recordContainerBaseline(new BlockPos(1, 2, 3), "minecraft:chest", new JsonArray());
        check("chests are saved in the world's store, one per dimension",
                HyFuseClient.worldStore().query("container", null, 1, 2, 3).size() == 2
                && HyFuseClient.memoryStore().query("container", null, 1, 2, 3).isEmpty(), "");
        MC.level.dim = "minecraft:overworld";
    }

    static void goals() throws Exception {
        fresh();
        HyFuseCommandCore.execute("set api-url http://127.0.0.1:1/none");
        HyFuseCommandCore.execute("set model scripted");
        MC.player.inv.it[1] = ItemStack.of("minecraft:coal", 10);
        com.hyfuse.bridge.agent.AgentLoop.requestStop(); // arrived just after a loop had ended
        HyFuseCommandCore.execute("stop"); // nothing runs; this used to end the next goal
        reply(TOOLS.dispatch("agent-stop", json("{}")), 5);

        GoalScript script = new GoalScript(turn -> switch (turn) {
            case 0 -> GoalScript.call("list-inventory", "{}");
            case 1 -> GoalScript.say("Done.\nGOAL_MET");
            case 2 -> {
                MC.player.inv.it[1] = ItemStack.of("minecraft:coal", 13);
                yield GoalScript.call("list-inventory", "{}");
            }
            default -> GoalScript.say("finished");
        });
        String text = HyFuseCommandCore.execute("set goal get 3 coal");
        check("the goal starts after an old stop", text.startsWith("Goal session started"), text);
        until(() -> !GoalSession.isRunning());
        String status = GoalSession.current().statusText();
        check("it ends as met, by the inventory", status.startsWith("met:"), status);
        check("the false claim cost one more turn, nothing else", script.requests.size() == 3, script.requests.size());
        String third = script.requests.get(2).toString();
        check("its tools really ran", script.requests.get(1).toString().contains("\"role\":\"tool\""), script.requests.get(1).get("messages"));
        check("the model was told that the goal is not done", third.contains("The goal is not done"), "");
        check("the rules it gets name no hidden tool", !script.requests.get(0).getAsJsonArray("messages")
                .toString().contains("navigate-v2"), "");

        // A stop, a restart of the game, and a resume
        MC.player.inv.it[1] = ItemStack.of("minecraft:coal", 13);
        script = new GoalScript(turn -> {
            if (turn == 1) GoalSession.requestStop();
            return GoalScript.call("list-inventory", "{}");
        });
        HyFuseCommandCore.execute("set goal get 5 coal");
        until(() -> !GoalSession.isRunning());
        check("a stop ends it", GoalSession.current().statusText().startsWith("stopped"), GoalSession.current().statusText());
        GoalScript.forgetSession();
        MC.player.inv.it[1] = ItemStack.of("minecraft:coal", 18);
        script = new GoalScript(turn -> GoalScript.call("list-inventory", "{}"));
        text = HyFuseCommandCore.execute("resume");
        until(() -> !GoalSession.isRunning());
        check("resume counts from the first start, also after a restart",
                GoalSession.current() != null && GoalSession.current().statusText().startsWith("met:"), text);

        // Nothing happens at all
        script = new GoalScript(turn -> GoalScript.call("list-inventory", "{}"));
        HyFuseCommandCore.execute("set goal get 5 diamonds");
        until(() -> !GoalSession.isRunning());
        check("a goal that goes nowhere stops itself", GoalSession.current().statusText().startsWith("stalled")
                && script.requests.size() == 6, GoalSession.current().statusText());

        // A goal that no number can prove
        script = new GoalScript(turn -> turn == 0
                ? GoalScript.say("[{\"type\":\"operator_confirms\",\"question\":\"Is the house finished?\"}]")
                : GoalScript.say("The house stands."));
        HyFuseCommandCore.execute("set goal build me a small house");
        until(() -> !GoalSession.isRunning());
        check("a house waits for the operator", GoalSession.current().statusText().contains("Is the house finished?"),
                GoalSession.current().statusText());
        text = HyFuseCommandCore.execute("confirm yes");
        check("confirm yes ends it", text.startsWith("met:"), text);
    }

    static void server() throws Exception {
        fresh();
        System.setProperty("hyfuse.mcp.waitMs", "1000");
        int port;
        try (java.net.ServerSocket s = new java.net.ServerSocket(0)) {
            port = s.getLocalPort();
        }
        McpHttpServer server = new McpHttpServer(InetAddress.getLoopbackAddress(), port, TOOLS, "person", "robot");
        server.start();
        JsonObject r = post(port, "/mcp", "person", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}");
        check("the server tells clients how to use it", r.toString().contains("still_running"), r);
        int all = post(port, "/mcp", "person", "{\"id\":1,\"method\":\"tools/list\"}").getAsJsonObject("result").getAsJsonArray("tools").size();
        int lean = post(port, "/mcp/lean", "person", "{\"id\":1,\"method\":\"tools/list\"}").getAsJsonObject("result").getAsJsonArray("tools").size();
        check("the full list has 84 tools and the short one about 40", all == 84 && lean > 30 && lean < 45, all + " / " + lean);
        check("a wrong token is refused", post(port, "/mcp", "nobody", "{\"id\":1,\"method\":\"ping\"}").toString().contains("unauthorized"), "");
        String chat = "{\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"send-chat\",\"arguments\":{\"message\":\"at 120 64 -300\"}}}";
        check("the agent token is guarded", post(port, "/mcp", "robot", chat).toString().contains("guard_refused"), "");

        r = post(port, "/mcp", "person", "{\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"goto-coords\","
                + "\"arguments\":{\"x\":50,\"y\":64,\"z\":0}}}");
        JsonObject body = json(r.getAsJsonObject("result").getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString());
        check("a long action goes on after the wait", reason(body).equals("still_running") && ToolDispatcher.rail().isHeld(), body);
        String ask = "{\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"get-current-action\",\"arguments\":{\"operationId\":\""
                + body.get("operationId").getAsString() + "\"}}}";
        check("its result can be asked for", post(port, "/mcp", "person", ask).toString().contains("\\\"done\\\":false"), "");
        MC.player.px = 50.5;
        until(() -> !ToolDispatcher.rail().isHeld());
        r = post(port, "/mcp", "person", ask);
        check("and arrives", r.toString().contains("\\\"done\\\":true"), r);
        server.close();
    }

    static JsonObject post(int port, String path, String token, String body) throws Exception {
        HttpResponse<String> r = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + path)).header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        return json(r.body());
    }
}
