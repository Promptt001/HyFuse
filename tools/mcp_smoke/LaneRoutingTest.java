package com.hyfuse.bridge.dispatch;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Regression test (T-012, I-001/I-002/I-009): execution-lane routing.
 *
 * Pins that every tool whose handler sleeps is declared in WORKER_LANE or
 * STANDING_LANE, that standing-stop is NOT behind the queue gate, and that
 * the specific tools audited as client-thread freezers are routed off it.
 *
 * Part 1 is reflective and needs only the compiled ToolDispatcher class.
 * Part 2 is a static source scan: for every entry("name", ToolDispatcher::m)
 * it walks the handler's transitive static call graph and reports any
 * Thread.sleep reachable from a tool that is not in a wait lane. It is a
 * heuristic (identifier-level call graph, comments stripped), not a
 * scheduler simulation; the fake-client-scheduler regression that I-001
 * asks for still needs a Minecraft stub and is NOT provided here.
 *
 * Written in the 2026-09-16 static revision and not yet executed
 * (no JDK/build on the revising host) — see CHE work.md T-012.
 */
public class LaneRoutingTest {
    static int fails = 0;

    static void check(String name, boolean ok, String detail) {
        if (!ok) { fails++; System.out.println("FAIL " + name + ": " + detail); }
        else System.out.println("ok   " + name);
    }

    @SuppressWarnings("unchecked")
    static Set<String> lane(String field) throws Exception {
        Field f = ToolDispatcher.class.getDeclaredField(field);
        f.setAccessible(true);
        return (Set<String>) f.get(null);
    }

    public static void main(String[] args) throws Exception {
        Set<String> worker = lane("WORKER_LANE");
        Set<String> standing = lane("STANDING_LANE");

        // Part 1: audited tools are routed off the client thread.
        String[] i001 = { "villager-trade", "use-item-on-block", "entity-interact", "bucket-fluid", "place-block" };
        String[] i009 = { "move-in-direction", "recover-stuck", "escape-water", "set-movement-profile",
                          "sleep-in-bed", "place-torch", "move-item", "organize-inventory", "fly-to",
                          "equip-item", "auto-equip-best-gear" };
        for (String t : i001) check("I-001 worker:" + t, worker.contains(t), "not in WORKER_LANE");
        for (String t : i009) check("I-009 worker:" + t, worker.contains(t), "not in WORKER_LANE");
        check("I-002 standing-stop in STANDING_LANE", standing.contains("standing-stop"), "missing");
        check("I-002 standing-stop not queue-gated", !worker.contains("standing-stop"), "in WORKER_LANE");
        check("lanes disjoint", java.util.Collections.disjoint(worker, standing), "overlap");
        Set<String> registered = ToolDispatcher.handlerNames();
        for (String t : worker) if (!"enqueue-tasks".equals(t))
            check("lane entry registered:" + t, registered.contains(t), "no handler");
        for (String t : standing)
            check("lane entry registered:" + t, registered.contains(t), "no handler");

        // Part 2: source scan (skipped with a note if the source is not found).
        // hyfuse.src is the dispatch package DIRECTORY (post-split: handler
        // bodies live in sibling classes). Concatenate every .java in it.
        Path srcDir = Path.of(System.getProperty("hyfuse.src",
                "src/client/java/com/hyfuse/bridge/dispatch"));
        String universe = "";
        if (Files.isDirectory(srcDir)) {
            StringBuilder sb = new StringBuilder();
            try (var stream = Files.list(srcDir)) {
                for (Path f : stream.filter(f -> f.toString().endsWith(".java")).sorted().toList()) {
                    sb.append(Files.readString(f)).append("\n");
                }
            }
            universe = sb.toString();
        } else if (Files.isRegularFile(srcDir)) {
            universe = Files.readString(srcDir); // legacy single-file form
        }
        if (universe.isEmpty()) {
            System.out.println("skip source scan: " + srcDir + " not found (set -Dhyfuse.src)");
        } else {
            List<String> offenders = clientThreadSleepers(universe, worker, standing);
            check("no client-thread tool reaches Thread.sleep", offenders.isEmpty(), String.valueOf(offenders));
        }

        System.out.println(fails == 0 ? "LaneRoutingTest: ALL PASS" : "LaneRoutingTest: " + fails + " FAIL");
        System.exit(fails == 0 ? 0 : 1);
    }

    /**
     * Heuristic transitive Thread.sleep reachability per registered tool.
     *
     * Boundary fix (first executed run, 2026-09-17): the original span regex
     * matched ONLY static method declarations, so the one instance method in
     * ToolDispatcher (dispatch(), which legitimately mentions enqueueTasks)
     * was never a boundary and its body bled into the preceding static
     * method's span — manufacturing a phantom craft-with-deps -> enqueueTasks
     * edge. The regex now treats any 4-space-indented method/constructor
     * declaration (instance or static) as a span boundary, so dispatch() ends
     * the smeltingRecipesFor span instead of joining it.
     */
    static List<String> clientThreadSleepers(String source, Set<String> worker, Set<String> standing) {
        String code = stripComments(source);
        java.util.Map<String, String> bodies = new java.util.LinkedHashMap<>();
        // Boundary: a method/constructor declaration starts with an access or
        // static/final/synchronized modifier at 4-space indent, then a return
        // type (optionally generic), then the name. Modifier anchoring keeps
        // ordinary call lines (new RuntimeException(...), callOnClient(...))
        // from acting as boundaries, and the optional modifier form also
        // covers dispatch(), the class's one instance method.
        Matcher decl = Pattern.compile("(?m)^    (?:(?:public|private|protected)\\s+)?(?:static\\s+)?(?:final\\s+)?(?:synchronized\\s+)?(?:<[\\w<>\\[\\], .?]+>\\s+)?[A-Za-z_][\\w<>\\[\\],.]*(?:\\[\\])?\\s+(?:[A-Za-z_][\\w<>\\[\\], .?]*\\s+)?([A-Za-z_]\\w*)\\s*\\(").matcher(code);
        List<int[]> spans = new ArrayList<>(); List<String> names = new ArrayList<>();
        while (decl.find()) { spans.add(new int[] { decl.start() }); names.add(decl.group(1)); }
        for (int i = 0; i < spans.size(); i++) {
            int end = i + 1 < spans.size() ? spans.get(i + 1)[0] : code.length();
            bodies.merge(names.get(i), code.substring(spans.get(i)[0], end), String::concat);
        }
        java.util.Map<String, String> tools = new java.util.LinkedHashMap<>();
        // Regex widened after the ToolDispatcher maintainability split:
        // handler refs are now <SiblingClass>::m (entry("name", MoveTools::navigate)).
        Matcher e = Pattern.compile("entry\\(\"([a-z0-9-]+)\",\\s*\\w+::(\\w+)").matcher(code);
        while (e.find()) tools.put(e.group(1), e.group(2));
        List<String> out = new ArrayList<>();
        for (var t : tools.entrySet()) {
            if (worker.contains(t.getKey()) || standing.contains(t.getKey())) continue;
            if (reaches(t.getValue(), bodies, new java.util.HashSet<>())) out.add(t.getKey());
        }
        return out;
    }

    static boolean reaches(String m, java.util.Map<String, String> bodies, Set<String> seen) {
        String b = bodies.get(m);
        if (b == null || !seen.add(m)) return false;
        // Lambda fix (first executed run, 2026-09-17): a Thread.sleep inside a
        // lambda body does not run when the enclosing method calls it — it runs
        // only if/when the lambda is executed on another thread (the standing
        // engine's supervisor). The original test flagged standing-start/status
        // because wireStandingEngine registers runStandingCycle in a lambda the
        // handler itself never executes. Strip lambda bodies before scanning a
        // method for sleeps and callees; handlers here do not sleep inside
        // lambdas, so this drops only phantom edges (the flag remains for the
        // rare future case where a handler's own lambda sleeps inline).
        String plain = stripLambdas(b);
        if (plain.contains("Thread.sleep(")) return true;
        Matcher c = Pattern.compile("\\b(\\w+)\\(").matcher(plain);
        while (c.find()) {
            String callee = c.group(1);
            if (!callee.equals(m) && bodies.containsKey(callee) && reaches(callee, bodies, seen)) return true;
        }
        return false;
    }

    /**
     * Strip lambda bodies: `params -> { ... }` becomes `params NO_LAMBDA`.
     * Walks each arrow in the body, locates the parameter start (backwards
     * from the arrow over an identifier or a balanced (...) group) and the
     * body end (brace-matched for block lambdas; up to ; or end-of-line for
     * expression lambdas). Skips arrows that are not lambda introducers.
     */
    static String stripLambdas(String body) {
        StringBuilder out = new StringBuilder();
        int i = 0, n = body.length();
        while (i < n) {
            int j = body.indexOf("->", i);
            if (j < 0) { out.append(body, i, n); break; }
            int k = j - 1;
            // isWhitespace covers \r too - sources with CRLF endings would
            // otherwise fail the delimiter check below and never strip.
            while (k >= 0 && Character.isWhitespace(body.charAt(k))) k--;
            int paramStart;
            if (k >= 0 && body.charAt(k) == ')') {
                int depth = 0, p = k;
                while (p >= 0) {
                    char ch = body.charAt(p);
                    if (ch == ')') depth++;
                    else if (ch == '(') { depth--; if (depth == 0) break; }
                    p--;
                }
                paramStart = p;
            } else if (k >= 0 && (Character.isLetterOrDigit(body.charAt(k)) || body.charAt(k) == '$' || body.charAt(k) == '_')) {
                int p = k;
                while (p >= 0 && (Character.isLetterOrDigit(body.charAt(p)) || body.charAt(p) == '$' || body.charAt(p) == '_')) p--;
                paramStart = p + 1;
            } else {
                paramStart = -1;
            }
            boolean ok = paramStart >= 0;
            if (ok) {
                int q = paramStart - 1;
                while (q >= 0 && Character.isWhitespace(body.charAt(q))) q--;
                ok = q < 0 || "(,=;{}".indexOf(body.charAt(q)) >= 0;
            }
            if (!ok) { out.append(body, i, j + 2); i = j + 2; continue; }
            int bstart = j + 2;
            while (bstart < n && Character.isWhitespace(body.charAt(bstart))) bstart++;
            int end;
            if (bstart < n && body.charAt(bstart) == '{') {
                int depth = 0, p = bstart;
                while (p < n) {
                    char ch = body.charAt(p);
                    if (ch == '{') depth++;
                    else if (ch == '}') { depth--; if (depth == 0) break; }
                    p++;
                }
                end = p + 1;
            } else {
                int e1 = body.indexOf(';', bstart);
                int e2 = body.indexOf('\n', bstart);
                if (e1 < 0 && e2 < 0) end = n;
                else if (e1 < 0) end = e2;
                else if (e2 < 0) end = e1;
                else end = Math.min(e1, e2);
            }
            out.append(body, i, paramStart);
            out.append("NO_LAMBDA");
            i = end;
        }
        return out.toString();
    }

    /**
     * Comment stripping that respects string and char literals, so tool-name
     * strings (entry("villager-trade", ...)) survive and // or /* markers
     * inside strings do not eat real code. Block comments become a space.
     */
    static String stripComments(String source) {
        StringBuilder out = new StringBuilder(source.length());
        int i = 0, n = source.length();
        while (i < n) {
            char c = source.charAt(i);
            if (c == '"' || c == '\'') {
                out.append(c);
                i++;
                while (i < n) {
                    out.append(source.charAt(i));
                    if (source.charAt(i) == '\\') { if (i + 1 < n) out.append(source.charAt(i + 1)); i += 2; continue; }
                    if (source.charAt(i) == c) { i++; break; }
                    i++;
                }
                continue;
            }
            if (c == '/' && i + 1 < n && source.charAt(i + 1) == '/') {
                while (i < n && source.charAt(i) != '\n') i++;
                continue;
            }
            if (c == '/' && i + 1 < n && source.charAt(i + 1) == '*') {
                int close = source.indexOf("*/", i + 2);
                i = close < 0 ? n : close + 2;
                out.append(' ');
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }
}
