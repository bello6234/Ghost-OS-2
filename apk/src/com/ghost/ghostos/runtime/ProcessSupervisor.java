package com.ghost.ghostos.runtime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Centralized process ownership and supervision for GhostOS (Phase 1H.3.2).
 *
 * Responsibilities:
 * - Assigns unique, monotonically increasing session IDs to registered processes.
 * - Associates every managed process with a specific runtime generation.
 * - Rejects registration when runtime state is ineligible (e.g. STOPPED, STOPPING, FAILED)
 *   or when generation is stale.
 * - Prevents duplicate registration of the same Process instance.
 * - Tracks process completion via generation-aware waiter threads and removes entries
 *   from the active registry ONLY after confirmed termination (waitFor()).
 * - Enforces controlled termination: graceful destroy() -> configurable timeout ->
 *   destroyForcibly() -> waitFor() confirmation.
 * - Serializes managed package-manager operations (dpkg/apt).
 *
 * Ownership boundaries:
 * - ProcessSupervisor NEVER changes RuntimeController lifecycle states directly.
 * - ProcessSupervisor NEVER adopts unknown/external processes or persists host PIDs.
 * - ProcessSupervisor NEVER uses broad process-name matching (e.g. killall).
 */
public final class ProcessSupervisor {

    /** Process category for observability and policy enforcement. */
    public enum ProcessKind {
        COMMAND,
        RECOVERY,
        PACKAGE_MANAGER,
        SESSION
    }

    /** Snapshot of authoritative runtime lifecycle state read from RuntimeController. */
    public static final class LifecycleSnapshot {
        public final RuntimeState.State state;
        public final long generation;

        public LifecycleSnapshot(RuntimeState.State state, long generation) {
            this.state = state;
            this.generation = generation;
        }
    }

    /** Read-only lifecycle provider interface (avoids circular dependency with RuntimeController). */
    public interface LifecycleAuthority {
        LifecycleSnapshot getLifecycleSnapshot();
    }

    /** Generation-aware completion callback. */
    public interface CompletionCallback {
        void onProcessExited(ManagedProcessInfo info, int exitCode);
    }

    /** Immutable metadata snapshot for a managed process. */
    public static final class ManagedProcessInfo {
        public final String sessionId;
        public final long generation;
        public final ProcessKind kind;
        public final String description;
        public final long startedAtMs;
        public final boolean packageManagerOp;

        public ManagedProcessInfo(
                String sessionId,
                long generation,
                ProcessKind kind,
                String description,
                long startedAtMs,
                boolean packageManagerOp) {
            this.sessionId = sessionId;
            this.generation = generation;
            this.kind = kind;
            this.description = description;
            this.startedAtMs = startedAtMs;
            this.packageManagerOp = packageManagerOp;
        }
    }

    /** Result of a process registration attempt. */
    public static final class RegistrationResult {
        public final boolean accepted;
        public final String sessionId;
        public final String reason;
        public final ManagedProcessInfo info;

        private RegistrationResult(boolean accepted, String sessionId, String reason, ManagedProcessInfo info) {
            this.accepted = accepted;
            this.sessionId = sessionId;
            this.reason = reason;
            this.info = info;
        }

        public static RegistrationResult accepted(ManagedProcessInfo info) {
            return new RegistrationResult(true, info.sessionId, "REGISTERED", info);
        }

        public static RegistrationResult rejected(String reason) {
            return new RegistrationResult(false, null, reason, null);
        }
    }

    /** Result of terminating one or all managed processes. */
    public static final class TerminationResult {
        public final boolean allTerminated;
        public final int terminatedCount;
        public final int remainingCount;
        public final String message;

        public TerminationResult(boolean allTerminated, int terminatedCount, int remainingCount, String message) {
            this.allTerminated = allTerminated;
            this.terminatedCount = terminatedCount;
            this.remainingCount = remainingCount;
            this.message = message;
        }
    }

    private static final class ManagedEntry {
        final ManagedProcessInfo info;
        final Process process;
        final CompletionCallback callback;
        volatile boolean terminated = false;
        volatile int exitCode = -1;

        ManagedEntry(ManagedProcessInfo info, Process process, CompletionCallback callback) {
            this.info = info;
            this.process = process;
            this.callback = callback;
        }
    }

    private static final Set<RuntimeState.State> ELIGIBLE_STATES = EnumSet.of(
        RuntimeState.State.STARTING,
        RuntimeState.State.RECOVERING,
        RuntimeState.State.RUNNING
    );

    public static final long DEFAULT_FORCE_WAIT_MS = 3_000L;

    private final LifecycleAuthority authority;
    private final RuntimeLog log;
    private final AtomicLong nextSessionSeq = new AtomicLong(1L);

    private final Object registryLock = new Object();
    private final ConcurrentHashMap<String, ManagedEntry> activeBySession = new ConcurrentHashMap<>();
    private final Map<Process, String> activeByProcess = new IdentityHashMap<>();

    private boolean packageManagerActive = false;
    private long packageManagerGeneration = 0L;
    private String packageManagerSessionId = null;

    public ProcessSupervisor(LifecycleAuthority authority, RuntimeLog log) {
        if (authority == null) throw new IllegalArgumentException("authority must not be null");
        if (log == null) throw new IllegalArgumentException("log must not be null");
        this.authority = authority;
        this.log = log;
    }

    /**
     * Registers an already-started Process handle under the given expected generation.
     * Rejects if:
     * - process is null
     * - expectedGeneration <= 0 or != current lifecycle generation
     * - current lifecycle state is not eligible (e.g. STOPPED, STOPPING, FAILED)
     * - exact Process instance is already registered
     * - kind == PACKAGE_MANAGER (or packageManagerOp == true) while another package-manager op is active
     */
    public RegistrationResult registerProcess(
            Process process,
            long expectedGeneration,
            ProcessKind kind,
            String description,
            CompletionCallback callback) {
        if (process == null) {
            return RegistrationResult.rejected("Process must not be null");
        }
        ProcessKind resolvedKind = kind != null ? kind : ProcessKind.COMMAND;
        boolean isPkgOp = (resolvedKind == ProcessKind.PACKAGE_MANAGER);
        String desc = description != null ? description : "";

        ManagedEntry entry;
        synchronized (registryLock) {
            LifecycleSnapshot snap = authority.getLifecycleSnapshot();
            if (snap == null || snap.state == null) {
                return RegistrationResult.rejected("Lifecycle snapshot unavailable");
            }
            if (!ELIGIBLE_STATES.contains(snap.state)) {
                return RegistrationResult.rejected("Lifecycle state " + snap.state + " is not eligible for process registration");
            }
            if (expectedGeneration <= 0 || expectedGeneration != snap.generation) {
                return RegistrationResult.rejected(
                    "Stale or invalid generation: requested=" + expectedGeneration + " current=" + snap.generation);
            }
            if (activeByProcess.containsKey(process)) {
                return RegistrationResult.rejected("Duplicate process registration rejected");
            }
            if (isPkgOp && packageManagerActive) {
                return RegistrationResult.rejected(
                    "Package-manager operation already active (gen=" + packageManagerGeneration + ", session=" + packageManagerSessionId + ")");
            }

            long seq = nextSessionSeq.getAndIncrement();
            String sessionId = "sess-" + seq;
            ManagedProcessInfo info = new ManagedProcessInfo(
                sessionId,
                expectedGeneration,
                resolvedKind,
                desc,
                System.currentTimeMillis(),
                isPkgOp
            );
            entry = new ManagedEntry(info, process, callback);
            activeBySession.put(sessionId, entry);
            activeByProcess.put(process, sessionId);

            if (isPkgOp) {
                packageManagerActive = true;
                packageManagerGeneration = expectedGeneration;
                packageManagerSessionId = sessionId;
            }
        }

        log.log("supervisor registered " + entry.info.sessionId
            + " gen=" + entry.info.generation
            + " kind=" + entry.info.kind
            + " desc=" + entry.info.description);

        startReaperThread(entry);
        return RegistrationResult.accepted(entry.info);
    }

    /**
     * Acquires the exclusive package-manager slot for the current generation without spawning
     * a Process directly (used by RuntimeController.beginPackageManagerOperation()).
     */
    public boolean tryAcquirePackageManagerSlot(long expectedGeneration) {
        synchronized (registryLock) {
            LifecycleSnapshot snap = authority.getLifecycleSnapshot();
            if (snap == null || !ELIGIBLE_STATES.contains(snap.state)) {
                return false;
            }
            if (expectedGeneration <= 0 || expectedGeneration != snap.generation) {
                return false;
            }
            if (packageManagerActive) {
                return false;
            }
            packageManagerActive = true;
            packageManagerGeneration = expectedGeneration;
            packageManagerSessionId = "pkg-gen-" + expectedGeneration;
            return true;
        }
    }

    /**
     * Releases the exclusive package-manager slot ONLY if owned by the specified generation.
     */
    public boolean releasePackageManagerSlot(long generation) {
        synchronized (registryLock) {
            if (!packageManagerActive) {
                return false;
            }
            if (packageManagerGeneration != generation) {
                log.log("supervisor ignored stale package-manager release gen=" + generation
                    + " activeGen=" + packageManagerGeneration);
                return false;
            }
            packageManagerActive = false;
            packageManagerGeneration = 0L;
            packageManagerSessionId = null;
            return true;
        }
    }

    public boolean isPackageManagerActive() {
        synchronized (registryLock) {
            return packageManagerActive;
        }
    }

    private void startReaperThread(final ManagedEntry entry) {
        Thread t = new Thread(() -> {
            int code = -1;
            while (true) {
                try {
                    code = entry.process.waitFor();
                    break;
                } catch (InterruptedException ie) {
                    // Continue waiting until the process genuinely exits
                    if (!entry.process.isAlive()) {
                        try {
                            code = entry.process.exitValue();
                        } catch (IllegalThreadStateException ignored) {
                            code = -1;
                        }
                        break;
                    }
                }
            }

            boolean shouldNotify = false;
            synchronized (registryLock) {
                // Only clean up after waitFor() confirms exit
                if (!entry.terminated) {
                    entry.terminated = true;
                    entry.exitCode = code;
                    activeBySession.remove(entry.info.sessionId);
                    activeByProcess.remove(entry.process);
                    if (entry.info.packageManagerOp
                            && packageManagerActive
                            && entry.info.sessionId.equals(packageManagerSessionId)) {
                        packageManagerActive = false;
                        packageManagerGeneration = 0L;
                        packageManagerSessionId = null;
                    }
                    shouldNotify = true;
                }
            }

            if (shouldNotify) {
                log.log("supervisor reaped " + entry.info.sessionId
                    + " gen=" + entry.info.generation + " exit=" + code);
                if (entry.callback != null) {
                    LifecycleSnapshot snap = authority.getLifecycleSnapshot();
                    if (snap != null && snap.generation == entry.info.generation) {
                        try {
                            entry.callback.onProcessExited(entry.info, code);
                        } catch (Exception e) {
                            log.log("supervisor callback error for " + entry.info.sessionId + ": " + e.getMessage());
                        }
                    } else {
                        log.log("supervisor suppressed stale-gen callback for " + entry.info.sessionId
                            + " procGen=" + entry.info.generation
                            + " currentGen=" + (snap != null ? snap.generation : -1L));
                    }
                }
            }
        }, "ghostos-reaper-" + entry.info.sessionId);
        t.setDaemon(true);
        t.start();
    }

    /**
     * Terminates a single managed process by sessionId:
     * 1. Graceful destroy() (SIGTERM)
     * 2. Wait up to graceTimeoutMs
     * 3. Forced destroyForcibly() (SIGKILL) if still alive
     * 4. Wait up to DEFAULT_FORCE_WAIT_MS for waitFor() confirmation
     * 5. Remove from registry ONLY if confirmed terminated (!isAlive()).
     */
    public TerminationResult terminateProcess(String sessionId, long graceTimeoutMs) {
        ManagedEntry entry = activeBySession.get(sessionId);
        if (entry == null) {
            return new TerminationResult(true, 0, getActiveCount(), "Session not active: " + sessionId);
        }
        boolean dead = terminateEntry(entry, Math.max(0L, graceTimeoutMs), DEFAULT_FORCE_WAIT_MS);
        int remaining = getActiveCount();
        if (dead) {
            return new TerminationResult(true, 1, remaining, "Terminated " + sessionId);
        }
        return new TerminationResult(false, 0, remaining, "Failed to confirm termination of " + sessionId);
    }

    /**
     * Terminates all currently active managed processes with graceful -> forced escalation.
     * Returns allTerminated=true ONLY if every process is confirmed dead via waitFor().
     */
    public TerminationResult terminateAll(long graceTimeoutMs) {
        List<ManagedEntry> snapshot;
        synchronized (registryLock) {
            snapshot = new ArrayList<>(activeBySession.values());
        }
        if (snapshot.isEmpty()) {
            return new TerminationResult(true, 0, 0, "No active managed processes");
        }

        long grace = Math.max(0L, graceTimeoutMs);
        // Step 1: Send graceful termination to all active processes
        for (ManagedEntry entry : snapshot) {
            if (!entry.terminated && entry.process.isAlive()) {
                log.log("supervisor graceful destroy " + entry.info.sessionId + " gen=" + entry.info.generation);
                entry.process.destroy();
            }
        }

        // Step 2: Wait up to graceTimeoutMs total across processes, then escalate per survivor
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(grace);
        int terminatedCount = 0;
        List<String> failedSessions = new ArrayList<>();

        for (ManagedEntry entry : snapshot) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, deadlineNs - System.nanoTime()));
            boolean dead = waitForOrForceKill(entry, remainingMs, DEFAULT_FORCE_WAIT_MS);
            if (dead) {
                terminatedCount++;
            } else {
                failedSessions.add(entry.info.sessionId);
            }
        }

        int remaining = getActiveCount();
        boolean allDone = failedSessions.isEmpty() && remaining == 0;
        String msg = allDone
            ? "Terminated all " + terminatedCount + " managed process(es)"
            : "Termination incomplete; still alive: " + failedSessions + " (active=" + remaining + ")";
        log.log("supervisor terminateAll: " + msg);
        return new TerminationResult(allDone, terminatedCount, remaining, msg);
    }

    private boolean terminateEntry(ManagedEntry entry, long graceTimeoutMs, long forceWaitMs) {
        if (!entry.terminated && entry.process.isAlive()) {
            log.log("supervisor graceful destroy " + entry.info.sessionId + " gen=" + entry.info.generation);
            entry.process.destroy();
        }
        return waitForOrForceKill(entry, graceTimeoutMs, forceWaitMs);
    }

    private boolean waitForOrForceKill(ManagedEntry entry, long graceTimeoutMs, long forceWaitMs) {
        boolean exited = false;
        try {
            if (graceTimeoutMs > 0) {
                exited = entry.process.waitFor(graceTimeoutMs, TimeUnit.MILLISECONDS);
            } else {
                exited = !entry.process.isAlive();
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            exited = !entry.process.isAlive();
        }

        if (!exited && entry.process.isAlive()) {
            log.log("supervisor force destroyForcibly " + entry.info.sessionId + " gen=" + entry.info.generation);
            entry.process.destroyForcibly();
            try {
                exited = entry.process.waitFor(forceWaitMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                exited = !entry.process.isAlive();
            }
        }

        if (!exited || entry.process.isAlive()) {
            // Do NOT remove from active registry when process is still alive
            return false;
        }

        int code = -1;
        try {
            code = entry.process.exitValue();
        } catch (IllegalThreadStateException ignored) { }

        synchronized (registryLock) {
            if (!entry.terminated) {
                entry.terminated = true;
                entry.exitCode = code;
                activeBySession.remove(entry.info.sessionId);
                activeByProcess.remove(entry.process);
                if (entry.info.packageManagerOp
                        && packageManagerActive
                        && entry.info.sessionId.equals(packageManagerSessionId)) {
                    packageManagerActive = false;
                    packageManagerGeneration = 0L;
                    packageManagerSessionId = null;
                }
            }
        }
        return true;
    }

    /** Returns total active managed processes in the current JVM. */
    public int getActiveCount() {
        synchronized (registryLock) {
            return activeBySession.size();
        }
    }

    /** Returns active managed processes belonging to the specified generation. */
    public int getActiveCountForGeneration(long generation) {
        synchronized (registryLock) {
            int count = 0;
            for (ManagedEntry entry : activeBySession.values()) {
                if (entry.info.generation == generation) {
                    count++;
                }
            }
            return count;
        }
    }

    /** Returns an immutable snapshot of active managed process metadata. */
    public List<ManagedProcessInfo> getActiveProcesses() {
        synchronized (registryLock) {
            List<ManagedProcessInfo> list = new ArrayList<>(activeBySession.size());
            for (ManagedEntry entry : activeBySession.values()) {
                list.add(entry.info);
            }
            return Collections.unmodifiableList(list);
        }
    }

    /** Returns true if the given sessionId is currently active. */
    public boolean isSessionActive(String sessionId) {
        return sessionId != null && activeBySession.containsKey(sessionId);
    }
}
