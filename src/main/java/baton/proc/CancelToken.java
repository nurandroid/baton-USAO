package baton.proc;

import java.util.concurrent.atomic.AtomicBoolean;

/** Признак отмены внешнего вызова. */
public final class CancelToken {

    private final AtomicBoolean cancelled = new AtomicBoolean();

    public void cancel() {
        cancelled.set(true);
    }

    public boolean isCancelled() {
        return cancelled.get();
    }
}
