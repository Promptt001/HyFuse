package com.hyfuse.bridge.dispatch;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Offline pins for {@link RailLease} (CHE I-149, ROADMAP-1.0.4 §R4).
 *
 * <p>The rail is the one thing every long action shares. These checks pin the
 * three properties a safety reflex depends on: the rail admits exactly one
 * holder, a stale lease cannot free somebody else's rail, and the preemption
 * valve is off unless the operator turns it on (Q-110).
 *
 * <p>Runs with no client and no network: exit 0 = pass, 1 = fail.
 */
public final class RailLeaseTest {

    private static int checks = 0;
    private static int failures = 0;

    public static void main(String[] args) {
        oneHolderAtATime();
        secondHolderIsRefusedNotQueued();
        releaseIsIdempotent();
        staleLeaseCannotFreeTheRail();
        preemptHandsOverWithoutAFreeWindow();
        preemptionIsOffByDefault();
        survivalRowsAreTaggedSafety();
        describeNamesTheHolder();
        boundedWaitGivesUp();

        if (failures > 0) {
            System.out.println("FAIL RailLeaseTest: " + failures + " of " + checks + " checks failed");
            System.exit(1);
        }
        System.out.println("OK RailLeaseTest (" + checks + " checks)");
    }

    private static void oneHolderAtATime() {
        AtomicBoolean flag = new AtomicBoolean(false);
        RailLease rail = new RailLease(flag);
        RailLease.Lease first = rail.tryAcquire(RailLease.Kind.WORK, "op-1");
        check("a free rail admits a holder", first != null);
        check("the flag reflects the lease", flag.get());
        check("the holder kind is reported", rail.holderKind() == RailLease.Kind.WORK);
        check("the holder id is reported", "op-1".equals(rail.holderId()));
        first.release();
    }

    private static void secondHolderIsRefusedNotQueued() {
        AtomicBoolean flag = new AtomicBoolean(false);
        RailLease rail = new RailLease(flag);
        RailLease.Lease first = rail.tryAcquire(RailLease.Kind.WORK, "op-1");
        RailLease.Lease second = rail.tryAcquire(RailLease.Kind.MAINT, "op-2");
        check("a held rail refuses a second holder", second == null);
        check("the refused caller did not displace the holder",
                "op-1".equals(rail.holderId()));
        first.release();
        RailLease.Lease third = rail.tryAcquire(RailLease.Kind.MAINT, "op-2");
        check("the rail admits a caller once freed", third != null);
        third.release();
    }

    private static void releaseIsIdempotent() {
        AtomicBoolean flag = new AtomicBoolean(false);
        RailLease rail = new RailLease(flag);
        RailLease.Lease lease = rail.tryAcquire(RailLease.Kind.WORK, "op-1");
        lease.release();
        lease.release();
        check("releasing twice leaves the rail free", !rail.isHeld() && !flag.get());
        check("a released lease reports itself released", lease.isReleased());
    }

    private static void staleLeaseCannotFreeTheRail() {
        AtomicBoolean flag = new AtomicBoolean(false);
        RailLease rail = new RailLease(flag);
        RailLease.Lease first = rail.tryAcquire(RailLease.Kind.WORK, "op-1");
        first.release();
        RailLease.Lease second = rail.tryAcquire(RailLease.Kind.SAFETY, "reflex");
        // The classic bug: a timed-out caller releases late and frees the next
        // holder's rail, so two tasks run at once.
        first.release();
        check("a stale lease cannot free the current holder's rail", rail.isHeld());
        check("the current holder is still recorded", "reflex".equals(rail.holderId()));
        second.release();
    }

    private static void preemptHandsOverWithoutAFreeWindow() {
        AtomicBoolean flag = new AtomicBoolean(false);
        RailLease rail = new RailLease(flag);
        RailLease.Lease work = rail.tryAcquire(RailLease.Kind.WORK, "op-7");
        RailLease.Lease taken = rail.preempt("reflex:escape-water");
        check("preempt returns a lease for the safety holder", taken != null);
        check("preempt keeps the rail held, with no free window", flag.get());
        check("the safety holder now owns the rail",
                rail.holderKind() == RailLease.Kind.SAFETY
                        && "reflex:escape-water".equals(rail.holderId()));
        check("the preempted lease is told to stop", work.isReleased());
        work.release();
        check("the preempted holder's release cannot free the rail", rail.isHeld());
        taken.release();
        check("the safety holder's release frees the rail", !rail.isHeld());
    }

    private static void preemptionIsOffByDefault() {
        RailLease rail = new RailLease(new AtomicBoolean(false));
        check("safety preemption is off until Q-110 is answered",
                !rail.allowSafetyPreempt());
        rail.setAllowSafetyPreempt(true);
        check("the valve can be turned on", rail.allowSafetyPreempt());
        rail.setAllowSafetyPreempt(false);
    }

    /**
     * D3 / I-149: a reflex can only be treated as safety if the row says so.
     * Source pins, because the seeder needs a live client to run. They check
     * that the tag is written from the id prefix and that the dispatcher reads
     * it before choosing a lease kind — the two halves that must agree.
     */
    private static void survivalRowsAreTaggedSafety() {
        String client = src("src/client/java/com/hyfuse/bridge/HyFuseClient.java");
        check("seed rows are tagged from the survival: id prefix",
                client.contains("id.startsWith(\"survival:\") ? \"safety\" : \"work\""));
        String dispatcher = src("src/client/java/com/hyfuse/bridge/dispatch/ToolDispatcher.java");
        check("the dispatcher reads the action's priority",
                dispatcher.contains("action.priority()"));
        check("a safety action only preempts when the valve is on",
                dispatcher.contains("safety && RAIL.allowSafetyPreempt()"));
    }

    private static String src(String rel) {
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

    private static void describeNamesTheHolder() {
        AtomicBoolean flag = new AtomicBoolean(false);
        RailLease rail = new RailLease(flag);
        check("a free rail describes itself", "rail free".equals(rail.describe()));
        RailLease.Lease lease = rail.tryAcquire(RailLease.Kind.WORK, "mine-blocks");
        String text = rail.describe();
        check("the description names the holder kind and id",
                text.contains("work") && text.contains("mine-blocks"));
        lease.release();
        check("the description returns to free", "rail free".equals(rail.describe()));
    }

    private static void boundedWaitGivesUp() {
        AtomicBoolean flag = new AtomicBoolean(false);
        RailLease rail = new RailLease(flag);
        RailLease.Lease held = rail.tryAcquire(RailLease.Kind.WORK, "op-1");
        long started = System.currentTimeMillis();
        RailLease.Lease waited = rail.acquire(RailLease.Kind.WORK, "op-2", 120L);
        long elapsed = System.currentTimeMillis() - started;
        check("a bounded wait returns null when the rail stays busy", waited == null);
        check("the wait respected its budget (elapsed " + elapsed + " ms)",
                elapsed >= 100L && elapsed < 2000L);
        held.release();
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
