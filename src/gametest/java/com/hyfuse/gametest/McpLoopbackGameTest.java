package com.hyfuse.gametest;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Second client game test: talks to HyFuse's own MCP server over real HTTP on
 * loopback, inside a running client.
 *
 * <p>Every other transport test in this repo stands the server up on a bare
 * JVM or stubs the handler. This one uses the server the client actually
 * started, at the address it actually bound, with the JSON-RPC the operator's
 * tooling actually sends. It is the closest thing to a live client that exists
 * while live work is paused (C-118).
 *
 * <p>Read-only by design: it calls {@code initialize}, {@code tools/list} and
 * {@code tools/call} on a status tool. Nothing in the world changes.
 */
public class McpLoopbackGameTest implements FabricClientGameTest {

    private static int checks = 0;
    private static int failures = 0;

    private static void check(String what, boolean ok) {
        checks++;
        if (ok) {
            System.out.println("PASS " + what);
        } else {
            failures++;
            System.out.println("FAIL " + what);
        }
    }

    private static JsonObject post(HttpClient http, String url, String body, String sessionId)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (sessionId != null) {
            request.header("Mcp-Session-Id", sessionId);
        }
        HttpResponse<String> response = http.send(request.build(),
                HttpResponse.BodyHandlers.ofString());
        String text = response.body();
        // Streamable HTTP may answer as SSE; take the JSON on the data line.
        if (text != null && text.startsWith("event:") || (text != null && text.contains("\ndata:"))) {
            StringBuilder joined = new StringBuilder();
            for (String line : text.split("\n")) {
                if (line.startsWith("data:")) {
                    joined.append(line.substring(5).trim());
                }
            }
            text = joined.toString();
        }
        JsonObject out = JsonParser.parseString(text).getAsJsonObject();
        out.addProperty("__status", response.statusCode());
        String session = response.headers().firstValue("Mcp-Session-Id").orElse(null);
        if (session != null) {
            out.addProperty("__session", session);
        }
        return out;
    }

    private interface ThrowingSupplier {
        JsonObject get() throws Exception;
    }

    /**
     * Run the HTTP conversation on a worker while the client keeps ticking.
     *
     * <p>The handler marshals the tool onto the client thread, so blocking this
     * thread on the future starves the very thread the answer needs. Pump ticks
     * instead: waitTicks() lets the client run, and the future completes in
     * between.
     */
    private static JsonObject onWorker(ClientGameTestContext ctx, ThrowingSupplier body)
            throws Exception {
        java.util.concurrent.CompletableFuture<JsonObject> done = new java.util.concurrent.CompletableFuture<>();
        Thread worker = new Thread(() -> {
            try {
                done.complete(body.get());
            } catch (Throwable error) {
                done.completeExceptionally(error);
            }
        }, "gametest-http");
        worker.setDaemon(true);
        worker.start();

        for (int tick = 0; tick < 400 && !done.isDone(); tick++) {
            ctx.waitTicks(1);
        }
        if (!done.isDone()) {
            throw new IllegalStateException("no answer after 400 ticks");
        }
        try {
            return done.get();
        } catch (java.util.concurrent.ExecutionException error) {
            throw new RuntimeException(error.getCause());
        }
    }

    @Override
    public void runTest(ClientGameTestContext ctx) {
        checks = 0;
        failures = 0;

        int port = Integer.getInteger("hyfuse.mcp.port",
                Integer.getInteger("hyfuse.port", 25581));
        String url = "http://127.0.0.1:" + port + "/mcp";
        System.out.println("using " + url);

        try {
            HttpClient http = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(10)).build();

            // ── initialize ──
            JsonObject init = post(http, url,
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                            + "\"params\":{\"protocolVersion\":\"2025-06-18\","
                            + "\"capabilities\":{},\"clientInfo\":{\"name\":\"gametest\",\"version\":\"1\"}}}",
                    null);
            check("initialize returns HTTP 200", init.get("__status").getAsInt() == 200);
            check("initialize names the server", init.has("result")
                    && init.getAsJsonObject("result").has("serverInfo"));

            String session = init.has("__session") ? init.get("__session").getAsString() : null;
            check("initialize advertises a session id", session != null && !session.isBlank());

            // ── tools/list, the registry the operator's client sees ──
            JsonObject list = post(http, url,
                    "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}", session);
            check("tools/list returns HTTP 200", list.get("__status").getAsInt() == 200);
            JsonArray tools = list.has("result")
                    ? list.getAsJsonObject("result").getAsJsonArray("tools") : null;
            check("tools/list returns a non-empty tool set", tools != null && tools.size() > 20);

            boolean hasStatus = false;
            if (tools != null) {
                for (var element : tools) {
                    if ("agent-status".equals(element.getAsJsonObject().get("name").getAsString())) {
                        hasStatus = true;
                        break;
                    }
                }
            }
            check("the registry the server advertises contains agent-status", hasStatus);

            // ── tools/call on a read-only tool ──
            // The HTTP handler marshals handler work onto the client thread, so
            // the request must be issued from somewhere other than the client
            // thread. This test thread is not the client thread, but it does
            // block the whole test while it waits, so use a plain worker.
            JsonObject call = onWorker(ctx, () -> post(http, url,
                    "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
                            + "\"params\":{\"name\":\"agent-status\",\"arguments\":{}}}", session));
            check("tools/call returns HTTP 200", call.get("__status").getAsInt() == 200);
            check("tools/call answers without a JSON-RPC error",
                    call.has("result") && !call.has("error"));

            // ── an unknown tool must be refused, not silently accepted ──
            final String s2 = session;
            JsonObject unknown = onWorker(ctx, () -> post(http, url,
                    "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\","
                            + "\"params\":{\"name\":\"no-such-tool\",\"arguments\":{}}}", s2));
            check("an unknown tool is refused", unknown.has("error")
                    || (unknown.has("result") && unknown.getAsJsonObject("result")
                        .has("isError")));
        } catch (Exception error) {
            check("the loopback MCP conversation completed (threw " + error + ")", false);
        }

        System.out.println("GAMETEST " + (failures == 0 ? "ok" : "failed") + ": "
                + (checks - failures) + " of " + checks + " checks passed");
        if (failures > 0) {
            throw new AssertionError(failures + " of " + checks + " checks failed");
        }
    }
}
