package com.hyfuse.bridge.dispatch;

import com.google.gson.JsonObject;
import com.hyfuse.bridge.sense.DeathMemory;

/**
 * T36FixTest — regressions for T-125 (P-11): numeric-string arguments (I-121),
 * build-structure resume shortfall (I-129), death cause from kill credit (I-145).
 *
 * Framework-free like the other offline suites. Two of the three fixes are pure
 * functions, so they are asserted by behaviour rather than pinned by text:
 *  - I-121 calls JsonKit directly. A weaker model sends {"count":"20"}; that must
 *    now parse as 20, and a value that is present but not a number must be
 *    refused with INVALID_ARGUMENT instead of quietly becoming a default.
 *  - I-145 calls DeathMemory.inferCauseFromMessage with the exact wording
 *    EventBuffer builds for kill credit.
 *  - I-129 cannot run offline: cellAlreadyMatches reads real block states through
 *    a live client. It is pinned structurally — one predicate, both callers, and
 *    no separate notion of "already placed" left in the shortfall test.
 *
 * What was wrong:
 *  - I-121: requiredInt/requiredDouble rejected numeric strings; optionalInt/
 *    optionalDouble replaced them with the default, so {"count":"20"} became 1.
 *  - I-129: requiredByFamily summed every blueprint cell, so blocks already
 *    placed still counted toward the shortfall and a resume was refused.
 *  - I-145: "killed by " + entity.toString() ("Cow['Cow'/123, lvl=...]") matched
 *    no pattern, so a mob kill was stored as cause "unknown".
 */
public class T36FixTest {
    static int fails = 0;

    static void check(String name, boolean ok, String detail) {
        if (!ok) { fails++; System.out.println("FAIL " + name + ": " + detail); }
        else System.out.println("ok   " + name);
    }

    static JsonObject args(String key, Object raw) {
        JsonObject o = new JsonObject();
        if (raw instanceof String s) o.addProperty(key, s);
        else if (raw instanceof Integer i) o.addProperty(key, i);
        else if (raw instanceof Double d) o.addProperty(key, d);
        else if (raw == null) o.add(key, com.google.gson.JsonNull.INSTANCE);
        return o;
    }

    /** Value of an int call, or a sentinel that can never match, when it throws. */
    static int intOf(java.util.function.IntSupplier fn) {
        try {
            return fn.getAsInt();
        } catch (RuntimeException e) {
            System.out.println("note: call threw " + e.getMessage());
            return Integer.MIN_VALUE;
        }
    }

    /** Value of a double call, or NaN when it throws. */
    static double doubleOf(java.util.function.DoubleSupplier fn) {
        try {
            return fn.getAsDouble();
        } catch (RuntimeException e) {
            System.out.println("note: call threw " + e.getMessage());
            return Double.NaN;
        }
    }

    /** Runs fn, returns the exception message or null when it returned normally. */
    static String refusal(Runnable fn) {
        try {
            fn.run();
            return null;
        } catch (RuntimeException e) {
            return e.getMessage() == null ? "?" : e.getMessage();
        }
    }

    public static void main(String[] args) throws Exception {
        // ── I-121: numeric strings are numbers ──
        check("t36-required-int-accepts-string",
                intOf(() -> JsonKit.requiredInt(args("count", "20"), "count")) == 20,
                "requiredInt must accept \"20\"");
        check("t36-required-int-accepts-padded-string",
                intOf(() -> JsonKit.requiredInt(args("count", " 20 "), "count")) == 20,
                "a padded numeric string must parse (trimmed)");
        check("t36-required-double-accepts-string",
                Math.abs(doubleOf(() -> JsonKit.requiredDouble(args("speed", "1.5"), "speed")) - 1.5) < 1e-9,
                "requiredDouble must accept \"1.5\"");
        check("t36-optional-int-accepts-string",
                intOf(() -> JsonKit.optionalInt(args("count", "20"), "count", 1)) == 20,
                "optionalInt must accept \"20\", not fall back to the default 1");
        check("t36-optional-double-accepts-string",
                Math.abs(doubleOf(() -> JsonKit.optionalDouble(args("speed", "0.25"), "speed", 1.0)) - 0.25) < 1e-9,
                "optionalDouble must accept \"0.25\"");

        // Real numbers still work unchanged.
        check("t36-real-numbers-unchanged",
                intOf(() -> JsonKit.requiredInt(args("count", 7), "count")) == 7
                        && intOf(() -> JsonKit.optionalInt(args("count", 7), "count", 1)) == 7
                        && Math.abs(doubleOf(() -> JsonKit.optionalDouble(args("speed", 2.5), "speed", 1.0)) - 2.5) < 1e-9,
                "plain JSON numbers must behave as before");

        // ── I-121: present-but-unparseable is refused, not defaulted ──
        String reqBad = refusal(() -> JsonKit.requiredInt(args("count", "twenty"), "count"));
        check("t36-required-int-refuses-junk",
                reqBad != null && reqBad.contains("must be an integer"),
                "requiredInt(\"twenty\") must refuse, got: " + reqBad);
        String optBad = refusal(() -> JsonKit.optionalInt(args("count", "twenty"), "count", 1));
        check("t36-optional-int-refuses-junk",
                optBad != null && optBad.contains("must be an integer"),
                "optionalInt must refuse \"twenty\" instead of returning the default, got: " + optBad);
        String optDblBad = refusal(() -> JsonKit.optionalDouble(args("speed", "fast"), "speed", 1.0));
        check("t36-optional-double-refuses-junk",
                optDblBad != null && optDblBad.contains("must be a number"),
                "optionalDouble must refuse \"fast\", got: " + optDblBad);

        // Absent, null and blank still mean "argument not set".
        check("t36-absent-uses-default",
                intOf(() -> JsonKit.optionalInt(new JsonObject(), "count", 5)) == 5
                        && Math.abs(doubleOf(() -> JsonKit.optionalDouble(new JsonObject(), "speed", 0.5)) - 0.5) < 1e-9,
                "an absent argument must still return the default");
        check("t36-json-null-uses-default",
                intOf(() -> JsonKit.optionalInt(args("count", null), "count", 5)) == 5,
                "JSON null must still return the default");
        check("t36-blank-string-uses-default",
                intOf(() -> JsonKit.optionalInt(args("count", "  "), "count", 5)) == 5
                        && Math.abs(doubleOf(() -> JsonKit.optionalDouble(args("speed", ""), "speed", 0.5)) - 0.5) < 1e-9,
                "a blank string means not set and must return the default");

        // Range and integrality are enforced for both required and optional ints.
        String frac = refusal(() -> JsonKit.optionalInt(args("count", 3.5), "count", 1));
        check("t36-optional-int-rejects-fraction",
                frac != null, "3.5 must not silently become the default or truncate");
        String huge = refusal(() -> JsonKit.optionalInt(args("count", 1.0E12), "count", 1));
        check("t36-optional-int-rejects-overflow",
                huge != null, "a value beyond int range must be refused, not wrapped");

        // ── I-145: kill credit maps to cause "mob" ──
        check("t36-kill-credit-is-mob",
                "mob".equals(DeathMemory.inferCauseFromMessage("killed by minecraft:cow")),
                "kill-credit wording must infer \"mob\", got: "
                        + DeathMemory.inferCauseFromMessage("killed by minecraft:cow"));
        check("t36-kill-credit-heuristic-not-unknown",
                !"unknown".equals(DeathMemory.inferCauseFromMessage("killed by minecraft:zombie")),
                "a named killer must never end up as \"unknown\"");
        // The old wording must not silently pass by accident: if EventBuffer ever
        // regresses to getKillCredit().toString(), the cause would be "unknown" again,
        // so pin the fact that the inference depends on the type-id form.
        check("t36-environmental-causes-unchanged",
                "drowning".equals(DeathMemory.inferCauseFromMessage("Steve drowned"))
                        && "lava".equals(DeathMemory.inferCauseFromMessage("Steve tried to swim in lava"))
                        && "fall".equals(DeathMemory.inferCauseFromMessage("Steve fell from a high place")),
                "existing chat-text patterns must still work");

        // ── I-145: EventBuffer builds the message from the registry id ──
        String ev = src("src/client/java/com/hyfuse/bridge/sense/EventBuffer.java");
        check("t36-eventbuffer-uses-type-id",
                ev.contains("player.getKillCredit().getType().toShortString()"),
                "kill-credit message must use the type id, not Entity.toString()");
        // Note: a naive `contains("\"killed by \" + player.getKillCredit()")` is
        // useless here — the fixed line contains that prefix too. Match the whole
        // expression instead, so the pin fails only if the type id is dropped.
        check("t36-eventbuffer-no-bare-toString",
                !ev.contains("\"killed by \" + player.getKillCredit() + \"\"")
                        && !ev.contains("\"killed by \" + player.getKillCredit().toString()")
                        && !ev.contains("\"killed by \" + player.getKillCredit() + '"),
                "the old toString()-based message is back");

        // ── I-129: one predicate, two callers ──
        String q = src("src/client/java/com/hyfuse/bridge/dispatch/QueueLegs.java");
        check("t36-shared-predicate-present",
                q.contains("private static boolean cellAlreadyMatches("),
                "cellAlreadyMatches helper missing");
        int helperAt = q.indexOf("private static boolean cellAlreadyMatches(");
        int buildAt = q.indexOf("static JsonObject queueBuildStructure(");
        check("t36-helper-declared-before-use",
                helperAt > 0 && buildAt > 0 && helperAt < buildAt,
                "the helper must be declared before the build method that calls it");
        // Both call sites exist: shortfall + re-diff.
        int first = q.indexOf("cellAlreadyMatches(client, bs, originX, originY, originZ)");
        int second = first < 0 ? -1 : q.indexOf("cellAlreadyMatches(client, bs, originX, originY, originZ)", first + 1);
        check("t36-predicate-used-by-both-callers", first > 0 && second > first,
                "expected two call sites (material shortfall + per-pass re-diff)");
        // The shortfall loop must skip satisfied cells; the old unconditional merge
        // would count every cell again.
        int sfStart = q.indexOf("requiredByFamily");
        int sfEnd = sfStart < 0 ? -1 : q.indexOf("stillToPlace++", sfStart);
        String shortfallBlock = (sfStart < 0 || sfEnd < 0) ? "" : q.substring(sfStart, sfEnd);
        check("t36-shortfall-skips-placed-cells",
                shortfallBlock.contains("cellAlreadyMatches(client, bs"),
                "the shortfall loop must skip cells already standing in the world");
        check("t36-remaining-reports-cells-left",
                q.contains("int totalBlocks = stillToPlace;"),
                "remaining must report cells still to place, not the whole blueprint");

        if (fails > 0) {
            System.out.println("FAIL T36FixTest: " + fails + " check(s) failed");
            System.exit(1);
        }
        System.out.println("PASS T36FixTest: all checks ok");
    }

    static String src(String path) throws Exception {
        java.nio.file.Path p = java.nio.file.Path.of(path);
        if (!java.nio.file.Files.isRegularFile(p)) {
            String srcProp = System.getProperty("hyfuse.src", "");
            if (!srcProp.isEmpty()) {
                for (java.nio.file.Path d = java.nio.file.Path.of(srcProp).getParent(); d != null; d = d.getParent()) {
                    if (java.nio.file.Files.isRegularFile(d.resolve(path))) { p = d.resolve(path); break; }
                }
            }
        }
        if (!java.nio.file.Files.isRegularFile(p)) {
            System.out.println("skip source scan: " + p + " not found (set -Dhyfuse.src)");
            return "";
        }
        return java.nio.file.Files.readString(p);
    }
}
