package com.hyfuse.bridge.mind;

/**
 * Who asked for an action. The guard and the rail treat callers differently, so
 * every dispatch names one.
 */
public enum Driver {
    /** A person, through the keyboard or the operator token. Logged, not blocked. */
    OPERATOR(false),
    /** An outside agent that connects with the agent token (Nudge, for example). */
    AGENT(true),
    /** The embedded loop working a goal. */
    LOOP(true),
    /** A survival or policy row reacting to an event. */
    REFLEX(false),
    /** A standing process that the operator or an agent started earlier. */
    ROUTINE(true);

    private final boolean unattended;

    Driver(boolean unattended) {
        this.unattended = unattended;
    }

    /** True when nobody is watching each call, so the guard's full rules apply. */
    public boolean unattended() {
        return unattended;
    }

    private static final ThreadLocal<Driver> CURRENT = ThreadLocal.withInitial(() -> OPERATOR);

    /** The driver whose handler is running on this thread. */
    public static Driver current() {
        return CURRENT.get();
    }

    /** Set the driver for this thread; returns the previous one so it can be restored. */
    public static Driver enter(Driver driver) {
        Driver before = CURRENT.get();
        CURRENT.set(driver == null ? OPERATOR : driver);
        return before;
    }
}
