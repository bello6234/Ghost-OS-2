package com.ghost.ghostos.runtime;

import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Operation policy and cancellation/progress primitives for Debian file work. */
public final class DebianFileOperations {
    public enum SymlinkPolicy { REJECT, PRESERVE_INTERNAL }

    public interface ProgressListener {
        void onProgress(long completed, long total, String guestPath);
    }

    public static final class OperationContext {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final ProgressListener listener;
        private final long total;
        private long completed;

        public OperationContext() { this(null, 0L); }
        public OperationContext(ProgressListener listener, long total) {
            this.listener = listener;
            this.total = Math.max(0L, total);
        }
        public void cancel() { cancelled.set(true); }
        public boolean isCancelled() { return cancelled.get(); }
        public void checkCancelled() {
            if (isCancelled()) throw new CancellationException("operation cancelled");
        }
        void progressed(String path) {
            completed++;
            if (listener != null) {
                try { listener.onProgress(completed, total, path); }
                catch (RuntimeException ignored) { /* observer failure must not alter filesystem work */ }
            }
        }
    }

    private DebianFileOperations() { }
}
