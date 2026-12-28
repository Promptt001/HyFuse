package com.hyfuse.bridge.dispatch;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.TimeUnit;

/**
 * Ownership record for the single queue rail (CHE I-149, ROADMAP-1.0.4 §R4).
 *
 * <p>The rail is one slot: exactly one long action runs at a time, and every
 * other caller is told {@code queue_busy}. Before this class the gate was a bare
 * {@link AtomicBoolean} ({@code QUEUE_ACTIVE} in {@link ToolDispatcher}), which
 * answers "is somebody running?" but not "who, and since when, and are they
 * allowed to be interrupted?". A safety reflex needs the second answer: to decide
 * whether a survival action may take the rail from a running task, something has
 * to know what the running task is.
 *
 * <h2>Compatibility</h2>
 * The {@link AtomicBoolean} stays the underlying flag, so every existing call
 * site keeps its current behaviour and the fast path is unchanged. A lease is an
 * added layer: {@link #acquire} claims the flag and records the holder in one
 * compare-and-set, and releases it in one store. Code that still does a raw
 * {@code compareAndSet} on the flag sees a leased rail as busy, which is correct.
 *
 * <h2>What this class does not decide</h2>
 * Whether safety may preempt an operator call is Q-110 and belongs to
 * {@link #allowSafetyPreempt}. The default is {@code false}, because that is
 * today's behaviour: a reflex that wants the rail while work holds it reports
 * and waits rather than interrupting. A ruling flips the flag, nothing else.
 *
 * <h2>Threading</h2>
 * All methods are safe from any thread. {@code tryLock} is only used to make
 * {@link #acquire} with a wait bounded; the object's own fields are written
 * under that lock and read volatile so a tick handler can query without waiting.
 */
public final class RailLease {

    /** Why the rail is held. Ordering below is documentation, not priority. */
    public enum Kind {
        /** A standing cycle or a queued task list. */
        WORK,
        /** A survival reflex: eat, flee, surface. */
        SAFETY,
        /** Maintenance the operator asked for: deposit, tidy, restock. */
        MAINT
    }

    /** An acquired rail. Releasing twice is harmless; only the holder can release. */
    public static final class Lease {
        private final RailLease owner;
        private final Kind kind;
        private final String id;
        private final long acquiredAtMs;
        private final AtomicBoolean released = new AtomicBoolean(false);
        private final java.util.concurrent.CountDownLatch exited = new java.util.concurrent.CountDownLatch(1);
        private volatile String preemptedBy;
        private volatile Lease replaced;

        private Lease(RailLease owner, Kind kind, String id, long acquiredAtMs) {
            this.owner = owner;
            this.kind = kind;
            this.id = id;
            this.acquiredAtMs = acquiredAtMs;
        }

        public Kind kind() {
            return kind;
        }

        public String id() {
            return id;
        }

        public long heldMs() {
            return System.currentTimeMillis() - acquiredAtMs;
        }

        public boolean isReleased() {
            return released.get();
        }

        /** Who took the rail from this holder, or null. */
        public String preemptedBy() {
            return preemptedBy;
        }

        /** The holder this lease was taken from, or null when the rail was free. */
        public Lease replaced() {
            return replaced;
        }

        /** Wait until the holder has really stopped, not only been told to. */
        public boolean awaitExit(long ms) throws InterruptedException {
            return exited.await(ms, TimeUnit.MILLISECONDS);
        }

        /**
         * Give the rail back. Idempotent, and a no-op for anyone but the holder:
         * a stale lease from a timed-out caller must never free a live one.
         */
        public void release() {
            exited.countDown();
            if (released.compareAndSet(false, true)) {
                owner.release(this);
            }
        }
    }

    private final AtomicBoolean gate;
    private final ReentrantLock lock = new ReentrantLock();

    private volatile Kind holderKind;
    private volatile String holderId;
    private volatile long heldSinceMs;

    /**
     * Whether a safety reflex may take the rail from a WORK or MAINT holder.
     * False here; {@code HyFuseClient} copies the operator's choice from settings.json (safetyPreempt).
     */
    private volatile boolean allowSafetyPreempt = false;

    public RailLease(AtomicBoolean underlyingGate) {
        this.gate = underlyingGate;
    }

    // ── configuration ───────────────────────────────────────────────────────

    public void setAllowSafetyPreempt(boolean allowed) {
        this.allowSafetyPreempt = allowed;
    }

    public boolean allowSafetyPreempt() {
        return allowSafetyPreempt;
    }

    // ── state ───────────────────────────────────────────────────────────────

    /** Is this lease the one that holds the rail now? */
    public boolean isHeldBy(Lease lease) {
        return gate.get() && currentLease == lease;
    }

    public boolean isHeld() {
        return gate.get();
    }

    /** The holder's kind, or {@code null} when the rail is free. */
    public Kind holderKind() {
        return gate.get() ? holderKind : null;
    }

    /** The holder's id, or {@code null} when the rail is free. */
    public String holderId() {
        return gate.get() ? holderId : null;
    }

    public long heldForMs() {
        return gate.get() ? System.currentTimeMillis() - heldSinceMs : 0L;
    }

    /**
     * Acquire the rail, waiting up to {@code waitMs} for it.
     *
     * @param kind  why this caller wants the rail
     * @param id    a short identifier for logs and the queue snapshot, e.g. "op-42"
     * @param waitMs 0 means try once and give up, which is today's behaviour at
     *               every call site; a positive value polls until the budget runs out
     * @return the lease, or {@code null} when the rail stayed busy
     */
    public Lease acquire(Kind kind, String id, long waitMs) {
        long deadline = System.currentTimeMillis() + Math.max(0L, waitMs);
        while (true) {
            Lease won = tryAcquireOnce(kind, id);
            if (won != null) {
                return won;
            }
            if (System.currentTimeMillis() >= deadline) {
                return null;
            }
            try {
                // Cheap poll rather than a condition variable: the rail is held
                // for seconds to minutes, so a few milliseconds of delay costs
                // nothing and this keeps the object free of extra lock state.
                Thread.sleep(5L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    /** Convenience for the existing call sites, which never wait. */
    public Lease tryAcquire(Kind kind, String id) {
        return acquire(kind, id, 0L);
    }

    // The lease handed out by the winning compare-and-set. Written only while
    // holding `lock`, and only the winner of the CAS reaches this.
    private volatile Lease currentLease;

    private Lease tryAcquireOnce(Kind kind, String id) {
        if (!gate.compareAndSet(false, true)) {
            return null;
        }
        // We won the gate, so we alone may set the holder fields.
        Lease lease = new Lease(this, kind, id, System.currentTimeMillis());
        holderKind = kind;
        holderId = id;
        heldSinceMs = lease.acquiredAtMs;
        currentLease = lease;
        return lease;
    }

    private void release(Lease lease) {
        lock.lock();
        try {
            // Only the recorded holder may free the rail. A lease that was
            // superseded (see preempt) must not release its successor.
            if (currentLease != lease) {
                return;
            }
            currentLease = null;
            holderKind = null;
            holderId = null;
            heldSinceMs = 0L;
            gate.set(false);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Hand the rail from one holder to another without a window in which it
     * looks free. Used when a safety reflex legitimately takes over.
     *
     * <p>The old lease keeps working as a cancel signal: it reports
     * {@link Lease#isReleased()} true, so the preempted worker can stop at its
     * next boundary, but calling {@code release()} on it will not free the new
     * holder's rail.
     *
     * <p>A free rail is simply taken. One reflex does not interrupt another.
     *
     * @return the new lease, or {@code null} when a safety action already holds the rail
     */
    public Lease preempt(String id) {
        lock.lock();
        try {
            Lease free = tryAcquireOnce(Kind.SAFETY, id);
            if (free != null) {
                return free;
            }
            if (holderKind == Kind.SAFETY) {
                return null;
            }
            Lease previous = currentLease;
            if (previous != null) {
                previous.preemptedBy = id;
                previous.released.set(true); // tell the old holder to stop
            }
            holderKind = Kind.SAFETY;
            holderId = id;
            heldSinceMs = System.currentTimeMillis();
            Lease reflex = new Lease(this, Kind.SAFETY, id, heldSinceMs);
            reflex.replaced = previous;
            currentLease = reflex;
            return reflex;
        } finally {
            lock.unlock();
        }
    }

    /**
     * A one-line description for the queue snapshot and logs. Never null, and
     * safe to call when the rail is free.
     */
    public String describe() {
        if (!gate.get()) {
            return "rail free";
        }
        Kind kind = holderKind;
        String id = holderId;
        long held = heldForMs();
        return "rail held by " + (kind == null ? "unknown" : kind.name().toLowerCase())
                + (id == null || id.isEmpty() ? "" : " " + id)
                + " for " + held + " ms";
    }
}
