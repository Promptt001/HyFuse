package com.hyfuse.bridge.sense;

import com.google.gson.JsonObject;

/**
 * Offline pins for the safety decision path (ROADMAP-1.0.4 R4, PLAN §D).
 *
 * <p>The roadmap names this test to prove two things: a reflex is assessed on the
 * event's own level rather than firing on any event, and the priority label that
 * lets a reflex be treated as safety is read from the row, not guessed from the
 * tool name. Both are checked against source, because running an assessment needs
 * a live client and live work is paused (C-118).
 *
 * <p>Runs with no client and no network: exit 0 = pass, 1 = fail.
 */
public final class SafetyAssessTest {

    private static int checks = 0;
    private static int failures = 0;

    public static void main(String[] args) {
        oxygenReflexHasAThreshold();
        priorityDefaultsToWork();
        priorityIsCarriedToTheSink();
        safetyPreemptIsValved();

        if (failures > 0) {
            System.out.println("FAIL SafetyAssessTest: " + failures + " of " + checks + " checks failed");
            System.exit(1);
        }
        System.out.println("OK SafetyAssessTest (" + checks + " checks)");
    }

    /** The agent-mode oxygen row must share the seed's constant, not fire on any loss. */
    private static void oxygenReflexHasAThreshold() {
        String mode = src("src/client/java/com/hyfuse/bridge/agent/AgentMode.java");
        check("the agent-mode oxygen row uses the shared escape threshold",
                mode.contains("case \"reflect:escape-water\" ->\n                    com.hyfuse.bridge.HyFuseClient.OXYGEN_ESCAPE_THRESHOLD;"));
        check("the stale 'oxygen events carry no level' note is gone",
                !mode.contains("oxygen events carry no level"));
    }

    /** A row with no priority must stay work; otherwise every old row becomes safety. */
    private static void priorityDefaultsToWork() {
        String engine = src("src/client/java/com/hyfuse/bridge/sense/PolicyEngine.java");
        check("the action record carries a priority",
                engine.contains("record Action(String policyId, String tool, JsonObject args, String priority)"));
        check("a three-argument action still compiles as work",
                engine.contains("this(policyId, tool, args, \"work\");"));
        check("a row without a priority is work",
                engine.contains("priority == null ? \"work\" : priority.toLowerCase()"));
    }

    /** The engine must hand the label to the sink, or the dispatcher cannot use it. */
    private static void priorityIsCarriedToTheSink() {
        String engine = src("src/client/java/com/hyfuse/bridge/sense/PolicyEngine.java");
        check("fire() reads the row's priority",
                engine.contains("String priority = stringOf(row, \"priority\");"));
        check("fire() passes the priority to the sink",
                engine.contains("new Action(id, action, substituted,"));
    }

    /** Q-110: the mechanism exists, but the shipped default must not preempt. */
    private static void safetyPreemptIsValved() {
        String dispatcher = src("src/client/java/com/hyfuse/bridge/dispatch/ToolDispatcher.java");
        check("a safety action only preempts when the valve is on",
                dispatcher.contains("safety && RAIL.allowSafetyPreempt()"));
        check("a non-safety action never reaches the preempt branch",
                dispatcher.contains("boolean safety = \"safety\".equalsIgnoreCase(action.priority());"));
        String lease = src("src/client/java/com/hyfuse/bridge/dispatch/RailLease.java");
        check("the valve defaults to false",
                lease.contains("allowSafetyPreempt = false")
                        || lease.contains("private volatile boolean allowSafetyPreempt;"));
    }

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

    private static void check(String label, boolean ok) {
        checks++;
        if (ok) {
            System.out.println("ok   " + label);
        } else {
            failures++;
            System.out.println("FAIL " + label);
        }
    }
}
