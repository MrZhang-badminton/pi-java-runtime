package com.pi.runtime.model;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Thread-safe cancellation token mirroring JS AbortController/AbortSignal.
 * Supports registering abort listeners (e.g. to kill in-flight HTTP streams or subprocesses).
 */
public class CancelToken {
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    public boolean isCancelled() {
        return cancelled.get();
    }

    public void cancel() {
        if (cancelled.compareAndSet(false, true)) {
            for (Runnable listener : listeners) {
                try {
                    listener.run();
                } catch (Exception ignored) {
                }
            }
        }
    }

    public void onCancel(Runnable listener) {
        if (cancelled.get()) {
            try {
                listener.run();
            } catch (Exception ignored) {
            }
        } else {
            listeners.add(listener);
        }
    }
}
