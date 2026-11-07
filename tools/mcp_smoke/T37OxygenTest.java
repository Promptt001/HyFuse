package com.hyfuse.bridge.dispatch;

import com.google.gson.JsonObject;
import com.google.gson.JsonElement;

/**
 * T37OxygenTest — regression for I-144 (P-12): the survival:oxygen policy had no
 * threshold and oxygen events carried no level, so escape-water fired on the
 * first lost air bubble.
 *
 * The subtle part, and the reason this suite is worth writing: the two halves of
 * the fix are coupled. PolicyEngine treats a threshold on an event with no
 * numeric payload as "skip honestly" (audit no_payload). So shipping the seed
 * threshold *without* the payload would turn the reflex off completely — a
 * silent failure that looks like a fix. And shipping the payload alone changes
 * nothing, because the seed still carries no threshold. Each half is pinned, and
 * so is the pairing.
 *
 * Nothing here needs a live client: the payload is a pure producer decision, the
 * threshold semantics are pure, and PolicyEngine.onEvent's branch table can be
 * read. What cannot be run offline is the sampler firing on a real dive, so the
 * EventBuffer pin is structural.
 */
public class T37OxygenTest {
    static int fails = 0;

    static void check(String name, boolean ok, String detail) {
        if (!ok) { fails++; System.out.println("FAIL " + name + ": " + detail); }
        else System.out.println("ok   " + name);
    }

    /**
     * Reads a source file, normalising line endings so pins are CRLF-agnostic.
     * The runner passes -Dhyfuse.src=<root>/src/client/java/com/hyfuse/bridge/dispatch,
     * so a bare relative path only works when the CWD happens to be the repo
     * root. Walk up from that property to find the repo root first.
     */
    static String src(String rel) {
        java.nio.file.Path p = java.nio.file.Path.of(rel);
        if (!java.nio.file.Files.isRegularFile(p)) {
            String srcProp = System.getProperty("hyfuse.src", "");
            if (!srcProp.isEmpty()) {
                for (java.nio.file.Path d = java.nio.file.Path.of(srcProp).getParent();
                        d != null; d = d.getParent()) {
                    if (java.nio.file.Files.isRegularFile(d.resolve(rel))) {
                        p = d.resolve(rel);
                        break;
                    }
                }
            }
        }
        try {
            return new String(java.nio.file.Files.readAllBytes(p)).replace("\r\n", "\n");
        } catch (java.io.IOException e) {
            throw new IllegalStateException("cannot read " + rel + " from " + p.toAbsolutePath(), e);
        }
    }

    static int intOf(java.util.function.IntSupplier fn) {
        try {
            return fn.getAsInt();
        } catch (RuntimeException e) {
            System.out.println("note: call threw " + e.getMessage());
            return Integer.MIN_VALUE;
        }
    }

    public static void main(String[] args) {
        String eventBuffer = src("src/client/java/com/hyfuse/bridge/sense/EventBuffer.java");
        String policyEngine = src("src/client/java/com/hyfuse/bridge/sense/PolicyEngine.java");
        String client = src("src/client/java/com/hyfuse/bridge/HyFuseClient.java");
        String moveTools = src("src/client/java/com/hyfuse/bridge/dispatch/MoveTools.java");

        // ── 1. The producer carries the air level ──────────────────────────
        check("t37-oxygen-event-carries-air",
                eventBuffer.contains("add(\"oxygen\", \"self\", null,\n")
                        && eventBuffer.contains("(double) player.getAirSupply(), null, null, null);"),
                "the oxygen event must put getAirSupply() in the payload field");

        check("t37-oxygen-no-bare-null-payload",
                !eventBuffer.contains("add(\"oxygen\", \"self\", null, null, null, null, null);"),
                "the pre-fix all-null oxygen payload must be gone");

        // ── 2. The engine treats oxygen as a numeric-level trigger ─────────
        check("t37-engine-documents-oxygen-threshold",
                policyEngine.contains("entityHurt/oxygen) fire at-or-below"),
                "the threshold contract must name oxygen as a level trigger");

        // The branch that decides it: health != null -> compare, else
        // entitySpawn -> sighting, else no_payload skip. Oxygen works only
        // because it now supplies health.
        check("t37-engine-compares-health-branch",
                policyEngine.contains("if (event.health != null) {\n")
                        && policyEngine.contains("if (event.health > threshold) {"),
                "the at-or-below comparison must still read event.health");

        check("t37-engine-still-skips-payloadless-thresholds",
                policyEngine.contains("auditSkip(event.type, id, \"no_payload\");"),
                "a threshold on a payloadless event must still skip honestly, not fire");

        // ── 3. The seed supplies a threshold (C-104) ──────────────────────
        check("t37-seed-has-threshold",
                client.contains("seedPolicy(store, \"survival:oxygen\", \"oxygen\", OXYGEN_ESCAPE_THRESHOLD,"),
                "survival:oxygen must pass a threshold, not null");

        check("t37-seed-threshold-is-not-one-bubble",
                intOf(() -> {
                    java.util.regex.Matcher m = java.util.regex.Pattern
                            .compile("OXYGEN_ESCAPE_THRESHOLD = (\\d+);")
                            .matcher(client);
                    if (!m.find()) throw new IllegalStateException("no constant");
                    return Integer.parseInt(m.group(1));
                }) > 0,
                "the threshold must be a positive air level, not 0 or absent");

        check("t37-seed-note-explains-it",
                client.contains("one lost bubble is not drowning"),
                "the seed note should say why the threshold exists");

        // ── 4. The reflex acts on the level it was given ──────────────────
        check("t37-escape-water-uses-its-threshold",
                moveTools.contains("if (startOxygen > oxygenThreshold) {"),
                "oxygenThreshold was parsed and ignored; it must gate the reflex");

        check("t37-escape-water-refuses-honestly",
                moveTools.contains("result.addProperty(\"reason\", \"air sufficient\");"),
                "a call with plenty of air must refuse with a reason, not swim");

        // ── 5. The coupling: payload and threshold must travel together ───
        // A threshold with no payload = policy silently disabled (no_payload).
        // No threshold = original bug. So the two must be present together.
        boolean hasPayload = eventBuffer.contains("(double) player.getAirSupply(), null, null, null);");
        boolean hasThreshold = client.contains(
                "seedPolicy(store, \"survival:oxygen\", \"oxygen\", OXYGEN_ESCAPE_THRESHOLD,");
        check("t37-both-halves-present",
                hasPayload == hasThreshold,
                "payload=" + hasPayload + " threshold=" + hasThreshold
                        + " — either both or neither, else the policy is dead or the bug is back");

        System.out.println(fails == 0 ? "OK T37OxygenTest" : "FAILURES " + fails);
        if (fails > 0) System.exit(1);
    }
}
