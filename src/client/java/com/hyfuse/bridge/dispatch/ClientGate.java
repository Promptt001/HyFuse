package com.hyfuse.bridge.dispatch;

import net.minecraft.client.Minecraft;

import java.util.concurrent.CompletableFuture;

/** Client-thread marshalling for tool handlers. Handlers run on worker threads but Minecraft client state is only safe on the client thread, so every client-state hop goes through callOnClient; bounded hops (callOnClientBounded, N11/N19) keep a stalled client thread from wedging the single queue rail. Extracted from ToolDispatcher (maintainability pass) with bodies kept byte-identical. */
final class ClientGate {

    static <T> T callOnClient(Minecraft client, java.util.concurrent.Callable<T> action) {
        if (client.isSameThread()) {
            try {
                return action.call();
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
        CompletableFuture<T> result = new CompletableFuture<>();
        client.execute(() -> {
            try {
                result.complete(action.call());
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        });
        try {
            return result.join();
        } catch (java.util.concurrent.CompletionException wrapped) {
            // Callers look for ToolException codes, so hand on the real cause.
            if (wrapped.getCause() instanceof RuntimeException real) throw real;
            throw wrapped;
        }
    }

    /**
     * N11 (T-022, live 3): bounded callOnClient. The unbounded join let a
     * stalled client thread wedge the queue worker forever — the dig op
     * held the single rail 103s with lastProgressAt frozen while its own
     * wall-clock deadline waited to be checked between hops that never
     * returned. Hops that must never wedge the rail use this bound; a
     * timeout returns the fallback and the caller decides (retry once,
     * then abort).
     */
    static final long CLIENT_HOP_TIMEOUT_MS = 2000L;

    static <T> T callOnClientBounded(Minecraft client, java.util.concurrent.Callable<T> action,
            long timeoutMs, T fallback) {
        if (client.isSameThread()) {
            try {
                return action.call();
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
        CompletableFuture<T> result = new CompletableFuture<>();
        client.execute(() -> {
            try {
                result.complete(action.call());
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        });
        try {
            return result.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException te) {
            return fallback;
        } catch (java.util.concurrent.ExecutionException ee) {
            Throwable c = ee.getCause() == null ? ee: ee.getCause();
            if (c instanceof RuntimeException re) throw re;
            if (c instanceof Error err) throw err;
            throw new RuntimeException(c);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(ie);
        }
    }
}
