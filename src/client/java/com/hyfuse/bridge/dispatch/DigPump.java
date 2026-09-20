package com.hyfuse.bridge.dispatch;

import static com.hyfuse.bridge.dispatch.ToolDispatcher.*;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;

import static com.hyfuse.bridge.dispatch.AimKit.*;
import static com.hyfuse.bridge.dispatch.ClientGate.*;
import static com.hyfuse.bridge.dispatch.InteractTools.*;

/** Tick-event dig pump: one active block dig at a time. The dig is serviced once per client tick by an END_CLIENT_TICK listener (N22, T-026/T-029) instead of the worker thread hammering continueDestroyBlock from the wrong thread; destroyBlockLoop drives the worker side of that pairing, including the window-focus honesty and the D-006 a'' wall-clock stall concession. Extracted from ToolDispatcher with bodies kept byte-identical. */
final class DigPump {

    // N19 (T-024, live 4): bounded-hop stall discipline for poll loops —
    // a wedged client thread left mine/goto legs running past every
    // deadline (s4-durcap: 15s cap ran 44s; heartbeats frozen ~25-32s)
    // because the loops' UNBOUNDED callOnClient joins could never return
    // and Thread.interrupt() cannot break a join. destroyBlockLoop got
    // bounded hops + a 3-stall escape in T-022; the mine/goto/deposit poll
    // loops now use the same discipline: hop through callOnClientBounded,
    // count consecutive stalled hops (CLIENT_STALL_HOP_LIMIT), concede
    // client_stalled when the limit is reached.
    static final int CLIENT_STALL_HOP_LIMIT = 3;

    // ── N22 (T-026, live 5): tick-event dig pump ───────────────────
    /**
     * Shared lock for the dig pump's single active-dig slot. All handle
     * field reads/writes happen under this lock (volatile-visible across
     * the worker/client-tick pairing is guaranteed by the monitor).
     */
    static final Object DIG_PUMP_LOCK = new Object();

    /** The single active dig (single-rail discipline: one dig at a time). */
    static DigPumpHandle DIG_PUMP_ACTIVE;

    /** Worker-side poll interval while a dig runs under the tick pump. */
    static final long DIG_PUMP_POLL_MS = 100L;

    /**
     * N22 (T-029, D-006 a″): wall-clock stall concession threshold. The
     * pump only has to SERVICE the dig (send a continue) within this window
     * — a client tick catch-up burst after a minimized/unfocused frame gap
     * still counts as serviced. Only a tick loop that stops entirely for
     * this long (pause menu, hard freeze) concedes. Minimized frame gaps
     * are 500-1000ms (MC 26.2 evidence, T-029 phase 3); server break
     * progress is time-based and does NOT reset on continue gaps, so
     * waiting through them preserves real server progress instead of
     * discarding it (the N11 3×100ms hop concession aborted on routine
     * frame gaps — self-inflicted).
     */
    static final long DIG_STALL_CONCEDE_MS = 2000L;

    /** Registered-once flag for the ClientTickEvents dig pump. */
    static volatile boolean DIG_PUMP_REGISTERED = false;

    /**
     * One active dig's tick-side state, written only from the client tick
     * thread (under DIG_PUMP_LOCK for the cross-thread reads) and polled by
     * the WORKER-side deadline loop in destroyBlockLoop.
     */
    static final class DigPumpHandle {
        final BlockPos pos;
        final Direction face;
        boolean air;             // target became air (break landed)
        boolean interrupted;     // worker interrupted mid-dig
        long lastServicedAtMs;   // monotonic-ish wall clock of the last pump hit

        DigPumpHandle(BlockPos pos, Direction face) {
            this.pos = pos;
            this.face = face;
        }
    }

    /**
     * Registers the END_CLIENT_TICK dig pump exactly once (first dig).
     * The pump is deliberately ALWAYS-ON after registration: when no dig is
     * active it takes one null-check and returns, which is free on a 20 Hz
     * tick — no registration lifecycle to get wrong across digs.
     */
    static void ensureDigPumpRegistered() {
        if (DIG_PUMP_REGISTERED) return;
        synchronized (DIG_PUMP_LOCK) {
            if (DIG_PUMP_REGISTERED) return;
            net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
                    .END_CLIENT_TICK.register(mc -> {
                        if (mc.player == null || mc.level == null || mc.gameMode == null) return;
                        // All handle writes happen under the lock so the
                        // WORKER-side reads (polled under the same lock) are
                        // monitor-visible; held only for the active dig's
                        // handful of statements.
                        synchronized (DIG_PUMP_LOCK) {
                            DigPumpHandle h = DIG_PUMP_ACTIVE;
                            if (h == null) return; // no active dig — free
                            // D-006 a″: no gameTime gate. In MC 26.2 END_CLIENT_TICK
                            // already fires once per game tick via the catch-up loop
                            // (min(10, ticksToRun)); the gate was redundant except on
                            // integrated-pause misfires, where it suppressed continues
                            // while the server (dedicated) kept advancing time.
                            mc.gameMode.continueDestroyBlock(h.pos, h.face);
                            mc.player.swing(InteractionHand.MAIN_HAND);
                            h.air = mc.level.getBlockState(h.pos).isAir();
                            h.lastServicedAtMs = System.currentTimeMillis();
                        }
                    });
            DIG_PUMP_REGISTERED = true;
        }
    }

    /**
     * D1-3 (T5.3-LIVE#2): tick-aligned destroy loop shared by dig-block,
     * farm-plot's breakBlockAt and the standing mine leg. Root cause of the
     * multi-tick dig failures: vanilla fires continueDestroyBlock exactly
     * ONCE PER GAME TICK, accumulating destroyProgress per call; HyFuse's
     * old loop fired continues on a wall-clock ~50ms sleep plus two
     * callOnClient round-trips per iteration, i.e. at an unaligned, slower
     * cadence — the FINISH prediction (progress >= 1.0) never fired, so the
     * break never landed server-side even though destroyStage rose (5-9
     * observed live). Additionally the old timeout path sent a blanket
     * stopDestroyBlock() ABORT packet, which discards server-side progress
     * and can leave ghost states; on timeout we now stop sending continues
     * WITHOUT the abort (server progress decays naturally), and we surface
     * the live destroyStage so a retry can resume near where it left off.
     * Every client-state touch stays marshalled (D1-2 discipline).
     */
    static String destroyBlockLoop(Minecraft client, BlockPos pos, Direction face, int timeoutMs) {
        // N11 (T-022, live 3): the D1-3 no-abort-on-timeout policy is
        // superseded BY LIVE EVIDENCE — the dig op held the single rail 103s
        // past its deadline with lastProgressAt frozen (the unbounded
        // callOnClient join wedged the worker between hops; the deadline
        // check only ever ran between hops). Timeout now: ABORT the
        // server-side break (honest state, ghost progress discarded) and
        // release the rail. The D1-4 single-hop cadence is kept.
        final long deadline = System.currentTimeMillis() + timeoutMs;
        // N10: the aim must land on the client thread IN the same hop as the
        // startDestroyBlock so the rotation packets precede the break packet.
        callOnClientBounded(client, () -> {
            aimAtBlockCenter(client.player, pos);
            client.gameMode.startDestroyBlock(pos, face);
            client.player.swing(InteractionHand.MAIN_HAND);
            return null;
        }, CLIENT_HOP_TIMEOUT_MS, null);
        // D1-4 (T5.3-LIVE#3) history: ONE callOnClient hop per continue took
        // the old 3-hops-per-iteration shape down to ~1 frame per continue —
        // which was still FRAME-BOUND. N22 (T-026, live 5) supersedes it:
        // RENDER FRAME — a minimized/unfocused client throttles its render
        // loop, so continues fired ~1-2/s instead of once per game tick and
        // the server's 5-tick no-continue progress reset repeatedly discarded
        // break progress (stone 8005ms background vs 539ms focused, live 5;
        // sessions 3-4 ran minimized, explaining the historic N19 wedged-leg
        // class and the ~N×1s dig durations). The per-tick continue/air work
        // now runs INSIDE a ClientTickEvents.END_CLIENT_TICK pump: game-tick
        // cadence regardless of frame rate. The worker loop below only owns
        // the wall-clock deadline, heartbeats and the stall escape — all
        // client state is touched from the pump ON the client tick thread,
        // which is the correct thread by construction (no marshalling
        // needed). The pump is registered once (first dig) and always-on;
        // with no active dig it exits after a null-check, which is free.
        ensureDigPumpRegistered();
        final DigPumpHandle handle = new DigPumpHandle(pos, face);
        synchronized (DIG_PUMP_LOCK) {
            DIG_PUMP_ACTIVE = handle;
        }
        try {
            while (!handle.air && System.currentTimeMillis() < deadline) {
                // N11: heartbeat every iteration — a long dig no longer freezes
                // lastProgressAt while it actually works.
                QueueTelemetry.heartbeat();
                Thread.sleep(DIG_PUMP_POLL_MS);
                long lastServicedAtMs;
                synchronized (DIG_PUMP_LOCK) {
                    if (handle.air || handle.interrupted) break;
                    lastServicedAtMs = handle.lastServicedAtMs;
                }
                if (handle.air) break;
                // N11 → N22 (T-029, D-006 a″): a client whose tick loop
                // stops servicing the pump entirely (pause-menu stall, hard
                // freeze) must not wedge the rail. Concede on WALL CLOCK —
                // unserviced for DIG_STALL_CONCEDE_MS — NOT on consecutive
                // hop counts: minimized/unfocused frame gaps (500-1000ms in
                // MC 26.2) suppress END_CLIENT_TICK per frame but the tick
                // loop catches up in bursts, and the server's break progress
                // is time-based (no 5-tick no-continue reset — the N11-era
                // premise was wrong). The old 3×100ms hop concession aborted
                // on routine minimized frame gaps and discarded real server
                // progress (self-inflicted N22).
                if (lastServicedAtMs > 0
                        && System.currentTimeMillis() - lastServicedAtMs >= DIG_STALL_CONCEDE_MS) {
                    // N22 residue (T-028, live 6): when the stall coincides
                    // with an UNFOCUSED window, say so: "client thread
                    // stalled" sent operators debugging the wrong subsystem
                    // in sessions 3-6. Plain boolean call — racy but benign
                    // for a diagnostic (MC 26.2: isWindowActive = focused AND
                    // not iconified).
                    boolean windowFocused = client.isWindowActive();
                    return windowFocused
                            ? "timeout@stage-1:client_stalled"
                            : "timeout@stage-1:client_stalled:window_unfocused";
                }
            }
        } catch (InterruptedException ie) {
            synchronized (DIG_PUMP_LOCK) {
                handle.interrupted = true;
            }
            latchInterrupted();
            return "interrupted";
        } finally {
            synchronized (DIG_PUMP_LOCK) {
                DIG_PUMP_ACTIVE = null; // single-rail: this dig owns the slot
            }
        }
        if (handle.interrupted) {
            return "interrupted";
        }
        boolean[] airState = new boolean[] { handle.air || Boolean.TRUE.equals(
                callOnClientBounded(client, () -> Boolean.valueOf(
                        client.level.getBlockState(pos).isAir()),
                        CLIENT_HOP_TIMEOUT_MS, Boolean.TRUE)) };
        if (!airState[0]) {
            // N11: ABORT the break so the server discards the partial
            // progress — no more rail-holding while claiming "stopped".
            callOnClientBounded(client, () -> {
                client.gameMode.stopDestroyBlock();
                return null;
            }, CLIENT_HOP_TIMEOUT_MS, null);
            Integer stage = callOnClientBounded(client,
                    () -> Integer.valueOf(client.gameMode.getDestroyStage()),
                    CLIENT_HOP_TIMEOUT_MS, -1);
            return "timeout@stage" + (stage == null ? -1 : stage.intValue());
        }
        return "broken";
    }

    /** N11: interrupt bookkeeping shared by the bounded destroy loop. */
    static void latchInterrupted() {
        Thread.currentThread().interrupt();
        checkCancelled();
    }
}
