package com.hyfuse.bridge.mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.*;
import java.util.*;

/**
 * TransportContractTest — I-007 regressions for the MCP HTTP transport.
 *
 * 1. JSON-RPC ids keep their original primitive: numeric stays numeric,
 *    string stays string, on success AND error paths (previously every id
 *    was stringified).
 * 2. Request bodies are capped (MAX_BODY_BYTES): oversize -> 413 on both the
 *    JSON-RPC surface and the OpenAPI tool-call surface.
 * 3. Browser Origin policy: no Origin (non-browser clients) passes; same-host
 *    and loopback origins pass while bound to loopback; foreign origins 403.
 * 4. Dispatch results that report failure in-band (ok:false) map to
 *    isError:true MCP tool-call content (tested via dispatchFailed directly —
 *    a real ok:false dispatch needs a live Minecraft client).
 * 5. OpenAPI spec: every operation declares responses; bearer security
 *    scheme is declared and referenced (validator-clean shape, I-007).
 */
public class TransportContractTest {
    static final int PORT = 25597;
    static HttpClient http = HttpClient.newHttpClient();
    static int failures = 0;

    static void check(String label, boolean ok, String detail) {
        System.out.println((ok ? "PASS " : "FAIL ") + label + (ok ? "" : " — " + detail));
        if (!ok) failures++;
    }

    static HttpResponse<String> send(String method, String path, String body,
                                     String auth, String origin) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + PORT + path))
                .header("Content-Type", "application/json");
        if (auth != null) b.header("Authorization", auth);
        if (origin != null) b.header("Origin", origin);
        if (body != null) {
            b.method(method, HttpRequest.BodyPublishers.ofString(body));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    static JsonObject parse(HttpResponse<String> r) {
        return JsonParser.parseString(r.body()).getAsJsonObject();
    }

    public static void main(String[] a) throws Exception {
        try (McpHttpServer s = new McpHttpServer(java.net.InetAddress.getLoopbackAddress(),
                PORT, null, "")) {
            s.start();

            // ── 1. id primitive preservation ─────────────────────────────
            JsonObject num = parse(send("POST", "/mcp",
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}", null, null));
            check("numeric id stays numeric on success",
                    num.has("id") && num.get("id").isJsonPrimitive()
                            && num.get("id").getAsJsonPrimitive().isNumber()
                            && num.get("id").getAsInt() == 1, num.toString());

            JsonObject str = parse(send("POST", "/mcp",
                    "{\"jsonrpc\":\"2.0\",\"id\":\"abc\",\"method\":\"ping\"}", null, null));
            check("string id stays string on success",
                    str.has("id") && str.get("id").isJsonPrimitive()
                            && str.get("id").getAsJsonPrimitive().isString()
                            && "abc".equals(str.get("id").getAsString()), str.toString());

            JsonObject numErr = parse(send("POST", "/mcp",
                    "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"no/such/method\"}", null, null));
            check("numeric id stays numeric on JSON-RPC error",
                    numErr.has("id") && numErr.get("id").isJsonPrimitive()
                            && numErr.get("id").getAsJsonPrimitive().isNumber()
                            && numErr.get("id").getAsInt() == 7
                            && numErr.getAsJsonObject("error").get("code").getAsInt() == -32601,
                    numErr.toString());

            JsonObject strErr = parse(send("POST", "/mcp",
                    "{\"jsonrpc\":\"2.0\",\"id\":\"xyz\",\"method\":\"tools/call\","
                            + "\"params\":{\"name\":\"nope\",\"arguments\":{}}}", null, null));
            check("string id stays string on tool error",
                    strErr.has("id") && strErr.get("id").isJsonPrimitive()
                            && strErr.get("id").getAsJsonPrimitive().isString()
                            && "xyz".equals(strErr.get("id").getAsString())
                            && strErr.getAsJsonObject("error").get("code").getAsInt() == -32602,
                    strErr.toString());

            // notification (no id) still 204
            HttpResponse<String> note = send("POST", "/mcp",
                    "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}", null, null);
            check("notification without id still 204", note.statusCode() == 204,
                    "got " + note.statusCode());

            // ── 2. bounded body ──────────────────────────────────────────
            String pad = "x".repeat((1 << 20) + 4096);
            HttpResponse<String> big = send("POST", "/mcp",
                    "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\",\"params\":{\"pad\":\"" + pad + "\"}}",
                    null, null);
            check("oversize body -> 413 on JSON-RPC surface", big.statusCode() == 413,
                    "got " + big.statusCode());
            check("413 body is a JSON-RPC error", parse(big).has("error"), big.body());

            HttpResponse<String> bigTool = send("POST", "/mcp/tools/get-agent-snapshot",
                    "{\"pad\":\"" + pad + "\"}", null, null);
            check("oversize body -> 413 on OpenAPI tool surface", bigTool.statusCode() == 413,
                    "got " + bigTool.statusCode());

            HttpResponse<String> small = send("POST", "/mcp",
                    "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"ping\"}", null, null);
            check("normal-size body still 200 after cap enforcement", small.statusCode() == 200,
                    "got " + small.statusCode());

            // ── 3. Origin policy ─────────────────────────────────────────
            HttpResponse<String> noOrigin = send("POST", "/mcp",
                    "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"ping\"}", null, null);
            check("no Origin header (non-browser client) passes",
                    noOrigin.statusCode() == 200, "got " + noOrigin.statusCode());

            HttpResponse<String> evil = send("POST", "/mcp",
                    "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"ping\"}", null, "http://evil.example:8080");
            check("foreign browser Origin -> 403", evil.statusCode() == 403,
                    "got " + evil.statusCode());
            JsonObject evilBody = parse(evil);
            check("403 origin body carries JSON-RPC error + numeric id",
                    evilBody.has("error") && evilBody.has("id")
                            && evilBody.get("id").getAsJsonPrimitive().isNumber(),
                    evilBody.toString());

            HttpResponse<String> sameHost = send("POST", "/mcp",
                    "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"ping\"}", null,
                    "http://127.0.0.1:" + PORT);
            check("loopback Origin with matching port passes while bound to loopback",
                    sameHost.statusCode() == 200, "got " + sameHost.statusCode());

            HttpResponse<String> evilSpec = send("GET", "/mcp/openapi.json", null, null,
                    "http://evil.example:8080");
            check("spec GET with foreign Origin -> 403", evilSpec.statusCode() == 403,
                    "got " + evilSpec.statusCode());

            // ── 4. in-band ok:false -> isError:true ──────────────────────
            JsonObject failed = new JsonObject();
            failed.addProperty("ok", false);
            failed.addProperty("error", "CLIENT_NOT_READY");
            check("dispatchFailed(ok:false) is true", McpHttpServer.dispatchFailed(failed), "");

            JsonObject okResult = new JsonObject();
            okResult.addProperty("ok", true);
            check("dispatchFailed(ok:true) is false", !McpHttpServer.dispatchFailed(okResult), "");

            JsonObject noFlag = new JsonObject();
            noFlag.addProperty("status", "queued");
            check("dispatchFailed(no ok field) is false (non-conforming results untouched)",
                    !McpHttpServer.dispatchFailed(noFlag), "");

            check("dispatchFailed(null) is false", !McpHttpServer.dispatchFailed(null), "");

            // ── 5. OpenAPI responses + security ──────────────────────────
            HttpResponse<String> specResp = send("GET", "/mcp/openapi.json", null, null, null);
            check("spec GET without Origin passes", specResp.statusCode() == 200,
                    "got " + specResp.statusCode());
            JsonObject spec = parse(specResp);
            JsonObject paths = spec.getAsJsonObject("paths");
            int withResponses = 0;
            Set<String> missing = new LinkedHashSet<>();
            for (var e : paths.entrySet()) {
                JsonObject op = e.getValue().getAsJsonObject().getAsJsonObject("post");
                if (op.has("responses") && op.getAsJsonObject("responses").has("200")
                        && op.getAsJsonObject("responses").has("404")
                        && op.getAsJsonObject("responses").has("500")) {
                    withResponses++;
                } else {
                    missing.add(e.getKey());
                }
            }
            check("every spec operation declares responses (200/404/500)",
                    paths.size() == 84 && withResponses == 84,
                    "paths " + paths.size() + " withResponses " + withResponses + " missing " + missing);
            check("spec declares bearer security scheme",
                    spec.has("components")
                            && spec.getAsJsonObject("components").has("securitySchemes")
                            && spec.getAsJsonObject("components").getAsJsonObject("securitySchemes")
                                    .has("bearerAuth"),
                    spec.toString().substring(0, 200));
            check("spec top-level security references the scheme",
                    spec.has("security") && spec.getAsJsonArray("security").size() > 0,
                    spec.toString().substring(0, 200));
        }
        System.out.println(failures == 0 ? "ALL CHECKS PASSED" : failures + " CHECKS FAILED");
        if (failures > 0) System.exit(1);
    }
}
