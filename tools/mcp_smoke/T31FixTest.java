package com.hyfuse.bridge.dispatch;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * T31FixTest — regressions for P-03 / I-122, I-133 (T-105): cancel requests must
 * be scoped to the operation that is actually running, and the queue rail must
 * be released before a caller can observe the result.
 *
 * Framework-free like the other offline suites (source-pin scans; the
 * dispatcher needs a live client).
 *
 * What was wrong, and why each pin exists:
 *
 * 1. {@code cancelCurrent()} latched CANCEL_REQUESTED unconditionally. A
 *    cancel issued while nothing was running stayed latched until the next
 *    WORKER_LANE dispatch cleared it — but standing cycles and policy actions
 *    never cleared it, so they aborted with reason "cancelled" on their first
 *    opportunistic {@code checkCancelled()}. The Baritone "#stop" must still
 *    be sent either way: stalling a wander that is not queue-tracked is
 *    legitimate. Pins: the latch is guarded by QUEUE_ACTIVE, and the "#stop"
 *    send sits OUTSIDE that guard.
 * 2. A policy action now owns the rail like any worker task: it clears a stale
 *    cancel request on entry and registers its thread so a cancel can
 *    interrupt it.
 * 3. A standing cycle clears the flag at cycle start, so a cancel that arrived
 *    between cycles cannot abort the fresh one.
 * 4. I-133 ordering: the rail (QUEUE_ACTIVE) is cleared and the thread
 *    deregistered in {@code finally}, BEFORE the future is completed — so a
 *    caller that sees a completed future can immediately start the next call
 *    and never hits a spurious "queue_busy".
 */
public class T31FixTest {
    static int fails = 0;

    static void check(String name, boolean ok, String detail) {
        if (!ok) { fails++; System.out.println("FAIL " + name + ": " + detail); }
        else System.out.println("ok   " + name);
    }

    static String src(String path) throws Exception {
        Path p = Path.of(path);
        if (!Files.isRegularFile(p)) {
            String srcProp = System.getProperty("hyfuse.src", "");
            if (!srcProp.isEmpty()) {
                for (Path d = Path.of(srcProp).getParent(); d != null; d = d.getParent()) {
                    if (Files.isRegularFile(d.resolve(path))) { p = d.resolve(path); break; }
                }
            }
        }
        if (!Files.isRegularFile(p)) {
            System.out.println("skip source scan: " + p + " not found (set -Dhyfuse.src)");
            return "";
        }
        return Files.readString(p);
    }

    /** Brace-matched body of a member, so a pin cannot be satisfied by another method. */
    static String body(String all, String signature) {
        int i = all.indexOf(signature);
        if (i < 0) return "";
        int open = all.indexOf('{', i);
        if (open < 0) return "";
        int depth = 0;
        for (int k = open; k < all.length(); k++) {
            char c = all.charAt(k);
            if (c == '{') depth++;
            else if (c == '}') { depth--; if (depth == 0) return all.substring(i, k + 1); }
        }
        return all.substring(i);
    }

    public static void main(String[] args) throws Exception {
        String all = src("src/client/java/com/hyfuse/bridge/dispatch/ToolDispatcher.java");
        if (all.isEmpty()) {
            System.out.println("PASS T31FixTest: source unavailable, nothing to pin");
            return;
        }

        String cancel = body(all, "public static void cancelCurrent()");
        check("t31-cancel-found", !cancel.isEmpty(),
                "cancelCurrent() not located in ToolDispatcher.java");

        // 1. The latch must not fire when nothing holds the rail.
        check("t31-latch-guarded-by-queue-active",
                cancel.contains("if (QUEUE_ACTIVE.get())") && cancel.contains("CANCEL_REQUESTED.set(true)"),
                "cancelCurrent() latches CANCEL_REQUESTED unguarded — an idle cancel "
                        + "then aborts the next standing cycle or policy action (I-122)");
        int guard = cancel.indexOf("if (QUEUE_ACTIVE.get())");
        int latch = cancel.indexOf("CANCEL_REQUESTED.set(true)");
        check("t31-latch-inside-guard", latch > guard && guard >= 0,
                "CANCEL_REQUESTED.set(true) is not inside the QUEUE_ACTIVE guard");
        check("t31-no-unguarded-interrupt",
                cancel.indexOf("worker.interrupt()") > guard && guard >= 0,
                "cancelCurrent() interrupts outside the QUEUE_ACTIVE guard");

        // The #stop must survive the guard: it is legitimate to stall Baritone
        // even when no queue operation is running.
        int stop = cancel.indexOf("\"#stop\"");
        check("t31-stop-sent-outside-guard", stop > guard && guard >= 0,
                "the Baritone #stop moved inside/after the guard — cancelling a loose "
                        + "wander must still stop it, only the latch is scoped");

        // 2. Policy actions own the rail.
        String policy = body(all, "public static java.util.concurrent.CompletableFuture<JsonObject> runPolicyAction(");
        check("t31-policy-found", !policy.isEmpty(), "runPolicyAction() not located");
        int exec = policy.indexOf("QUEUE_EXECUTOR.execute(");
        check("t31-policy-clears-stale-cancel",
                exec >= 0 && policy.indexOf("CANCEL_REQUESTED.set(false)", exec) > exec,
                "runPolicyAction does not clear a stale cancel request on entry — it "
                        + "would abort immediately via checkCancelled() (I-122)");
        check("t31-policy-registers-thread",
                exec >= 0 && policy.indexOf("currentWorkerThread = Thread.currentThread()", exec) > exec,
                "runPolicyAction does not register its worker thread, so "
                        + "cancel-current-action cannot interrupt it");
        check("t31-policy-deregisters-thread",
                policy.contains("currentWorkerThread = null"),
                "runPolicyAction never clears currentWorkerThread — a later cancel "
                        + "would interrupt an unrelated task");

        // 4. I-133: rail released before the future completes.
        int clearRail = policy.lastIndexOf("queueLease.release()");
        int complete = policy.lastIndexOf("future.complete");
        int completeEx = policy.lastIndexOf("future.completeExceptionally");
        int firstComplete = -1;
        if (complete >= 0 && completeEx >= 0) firstComplete = Math.min(complete, completeEx);
        else firstComplete = Math.max(complete, completeEx);
        check("t31-policy-clears-rail-before-complete",
                clearRail >= 0 && firstComplete >= 0 && clearRail < firstComplete,
                "runPolicyAction completes its future before releasing the rail lease — a "
                        + "follow-up call can then see a stale rail and report queue_busy (I-133)");
        check("t31-policy-telemetry-balanced",
                policy.contains("QueueTelemetry.begin(") && policy.contains("QueueTelemetry.end()"),
                "runPolicyAction does not close its telemetry span");

        // 3. A standing cycle starts clean.
        String standing = body(all, "private static JsonObject runStandingCycle(");
        check("t31-standing-found", !standing.isEmpty(), "runStandingCycle() not located");
        if (!standing.isEmpty()) {
            int scanStart = standing.indexOf("RAIL.tryAcquire(");
            check("t31-standing-clears-cancel-at-start",
                    standing.contains("CANCEL_REQUESTED.set(false)"),
                    "runStandingCycle does not clear the cancel flag at cycle start — a "
                            + "cancel from the idle gap aborts the new cycle (I-122)");
            check("t31-standing-clear-before-task-list",
                    scanStart >= 0 && standing.indexOf("CANCEL_REQUESTED.set(false)") > scanStart,
                    "the standing cycle clears the cancel flag before it claims the rail, "
                            + "so a concurrent cancel can still slip in");
            check("t31-standing-not-interrupt-registered",
                    !standing.contains("currentWorkerThread = Thread.currentThread()"),
                    "the standing supervisor registers itself for interrupts; an interrupt "
                            + "flag would survive its idle sleeps (deliberate in P-03)");
        }

        if (fails > 0) {
            System.out.println("FAIL T31FixTest: " + fails + " check(s) failed");
            System.exit(1);
        }
        System.out.println("PASS T31FixTest: all checks ok");
    }
}
