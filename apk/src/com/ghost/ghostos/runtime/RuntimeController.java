package com.ghost.ghostos.runtime;

import android.content.Context;

import java.io.IOException;
import java.time.Instant;

/**
 * Single authority for GhostOS runtime lifecycle transitions (Phase 1H.3.1).
 *
 * Manages the 6-state machine:
 *   STOPPED <-> STARTING -> [RECOVERING ->] RUNNING -> STOPPING -> STOPPED
 *   (and FAILED transitions with explicit reset/retry rules).
 *
 * All transitions are serialized, persisted atomically via RuntimeState (schema v2),
 * and guarded by runtime.lock while active.
 *
 * Phase 1H.3.1 scope only: does NOT spawn processes (ProcessSupervisor is 1H.3.2),
 * does NOT bind Android ForegroundService (RuntimeService is 1H.3.3), and does NOT
 * perform automatic destructive rootfs/dpkg repair (1H.3.5).
 */
public final class RuntimeController {
    private static RuntimeController instance;

    private final RuntimeState runtimeState;
    private final RuntimeLog log;
    private final String prootSha256;
    private final ProcessSupervisor processSupervisor;

    private RuntimeState.State currentState = RuntimeState.State.STOPPED;
    private RuntimeState.Data cachedData = null;
    private boolean recoveryPending = false;
    private boolean lockRetainedInFailure = false;
    private boolean stopPersistenceFailed = false;
    private String lastError = "";

    /**
     * Package-private constructor for unit/audit tests in com.ghost.ghostos.runtime.
     * Production code must use {@link #getInstance(Context, String)}.
     */
    RuntimeController(RuntimeState runtimeState, RuntimeLog log, String prootSha256) {
        this.runtimeState = runtimeState;
        this.log = log;
        this.prootSha256 = prootSha256 != null ? prootSha256 : "";
        this.processSupervisor = new ProcessSupervisor(
            () -> new ProcessSupervisor.LifecycleSnapshot(getState(), getGeneration()),
            this.log
        );
        bootstrapFromDisk();
    }

    public ProcessSupervisor getProcessSupervisor() {
        return processSupervisor;
    }

    public static synchronized RuntimeController getInstance(Context c, String prootSha256) {
        if (instance == null) {
            RuntimePaths paths = new RuntimePaths(c);
            instance = new RuntimeController(
                new RuntimeState(c),
                new RuntimeLog(paths.logs),
                prootSha256
            );
        }
        return instance;
    }

    /** Outcome of a lifecycle transition request. */
    public static final class TransitionResult {
        public enum Outcome {
            TRANSITIONED,
            ALREADY_IN_STATE,
            ALREADY_IN_PROGRESS,
            REJECTED,
            FAILED
        }

        public final Outcome outcome;
        public final RuntimeState.State state;
        public final RuntimeState.StateStatus validationStatus;
        public final String message;
        public final long generation;

        public TransitionResult(
                Outcome outcome,
                RuntimeState.State state,
                RuntimeState.StateStatus validationStatus,
                String message,
                long generation) {
            this.outcome = outcome;
            this.state = state;
            this.validationStatus = validationStatus;
            this.message = message;
            this.generation = generation;
        }

        public boolean isSuccess() {
            return outcome == Outcome.TRANSITIONED
                || outcome == Outcome.ALREADY_IN_STATE
                || outcome == Outcome.ALREADY_IN_PROGRESS;
        }
    }

    /** Reads persisted state at controller creation without mutating existing rootfs or corrupted state. */
    private synchronized void bootstrapFromDisk() {
        RuntimeState.ValidationResult vr = runtimeState.validate();
        if (vr.status == RuntimeState.StateStatus.MISSING) {
            currentState = RuntimeState.State.STOPPED;
            recoveryPending = false;
            lastError = "";
            return;
        }
        if (!vr.isOk()) {
            currentState = RuntimeState.State.FAILED;
            recoveryPending = false;
            lastError = vr.message;
            cachedData = vr.data;
            return;
        }
        cachedData = vr.data;
        RuntimeState.State persisted = RuntimeState.State.valueOf(vr.data.state);
        if (persisted == RuntimeState.State.FAILED) {
            currentState = RuntimeState.State.FAILED;
            lastError = vr.data.failure_reason;
            recoveryPending = vr.data.recovery_required || vr.data.dpkg_in_progress;
        } else if (persisted != RuntimeState.State.STOPPED || vr.data.recovery_required || vr.data.dpkg_in_progress) {
            // After process death / reboot, never trust transient RUNNING/STARTING/STOPPING state or old PIDs.
            // Controller starts in STOPPED and flags recoveryPending for the next start().
            currentState = RuntimeState.State.STOPPED;
            recoveryPending = true;
            lastError = "";
        } else {
            currentState = RuntimeState.State.STOPPED;
            recoveryPending = false;
            lastError = "";
        }
    }

    public synchronized RuntimeState.State getState() {
        return currentState;
    }

    public synchronized long getGeneration() {
        return cachedData != null ? cachedData.generation : 0L;
    }

    public synchronized boolean isRecoveryPending() {
        return recoveryPending;
    }

    public synchronized boolean isLockHeld() {
        return runtimeState.isLocked();
    }

    public synchronized boolean isLockRetainedInFailure() {
        return lockRetainedInFailure;
    }

    public synchronized boolean isStopPersistenceFailed() {
        return stopPersistenceFailed;
    }

    public synchronized String getLastError() {
        return lastError;
    }

    public synchronized RuntimeState.Data getPersistedSnapshot() {
        return cachedData != null ? cachedData.copy() : null;
    }

    /**
     * Validates state.json (initializing on MISSING only) without starting the runtime.
     * Preserves existing rootfs contents in all cases.
     */
    public synchronized RuntimeState.ValidationResult validateOrInitialize() {
        RuntimeState.ValidationResult vr = runtimeState.validate();
        if (vr.status == RuntimeState.StateStatus.MISSING) {
            try {
                runtimeState.initialize(prootSha256);
                vr = runtimeState.validate();
                if (vr.isOk()) {
                    cachedData = vr.data;
                }
            } catch (IOException e) {
                return new RuntimeState.ValidationResult(
                    RuntimeState.StateStatus.IO_ERROR,
                    "Failed to initialize state.json: " + e.getMessage(),
                    null
                );
            }
        } else if (vr.isOk()) {
            cachedData = vr.data;
        }
        return vr;
    }

    /**
     * STOPPED -> STARTING.
     * Acquires runtime.lock, validates/initializes state.json, increments generation,
     * sets recovery_required=true, and detects whether RECOVERING is needed.
     */
    public synchronized TransitionResult beginStart() {
        if (lockRetainedInFailure) {
            return new TransitionResult(
                TransitionResult.Outcome.REJECTED,
                currentState,
                RuntimeState.StateStatus.IO_ERROR,
                "Cannot start while runtime ownership is retained in failure state: " + lastError,
                getGeneration()
            );
        }
        if (currentState == RuntimeState.State.RUNNING) {
            return new TransitionResult(
                TransitionResult.Outcome.ALREADY_IN_STATE,
                currentState,
                RuntimeState.StateStatus.OK,
                "Already RUNNING",
                getGeneration()
            );
        }
        if (currentState == RuntimeState.State.STARTING || currentState == RuntimeState.State.RECOVERING) {
            return new TransitionResult(
                TransitionResult.Outcome.ALREADY_IN_PROGRESS,
                currentState,
                RuntimeState.StateStatus.OK,
                "Start already in progress (" + currentState + ")",
                getGeneration()
            );
        }
        if (currentState == RuntimeState.State.STOPPING) {
            return new TransitionResult(
                TransitionResult.Outcome.REJECTED,
                currentState,
                RuntimeState.StateStatus.OK,
                "Cannot start while STOPPING",
                getGeneration()
            );
        }
        if (currentState == RuntimeState.State.FAILED) {
            return new TransitionResult(
                TransitionResult.Outcome.REJECTED,
                currentState,
                RuntimeState.StateStatus.OK,
                "Cannot start from FAILED without reset(): " + lastError,
                getGeneration()
            );
        }

        if (!runtimeState.tryLock()) {
            return new TransitionResult(
                TransitionResult.Outcome.REJECTED,
                currentState,
                RuntimeState.StateStatus.IO_ERROR,
                "Could not acquire runtime.lock",
                getGeneration()
            );
        }

        RuntimeState.ValidationResult vr = validateOrInitialize();
        if (!vr.isOk()) {
            runtimeState.releaseLock();
            currentState = RuntimeState.State.FAILED;
            lastError = vr.message;
            log.log("controller start refused (" + vr.status + "): " + vr.message);
            return new TransitionResult(
                TransitionResult.Outcome.FAILED,
                currentState,
                vr.status,
                vr.message,
                getGeneration()
            );
        }

        RuntimeState.Data prev = vr.data;
        boolean needsRec = recoveryPending
            || !RuntimeState.State.STOPPED.name().equals(prev.state)
            || prev.recovery_required
            || prev.dpkg_in_progress;

        RuntimeState.Data next = prev.copy();
        next.schema = RuntimeState.SCHEMA_VERSION;
        next.generation = prev.generation + 1L;
        next.state = RuntimeState.State.STARTING.name();
        next.last_started_at = Instant.now().toEpochMilli();
        next.failure_reason = "";
        next.recovery_required = true;
        if (next.proot_sha256 == null || next.proot_sha256.isEmpty()) {
            next.proot_sha256 = prootSha256;
        }

        try {
            runtimeState.write(next, vr.data.generation);
        } catch (IOException e) {
            runtimeState.releaseLock();
            currentState = RuntimeState.State.FAILED;
            lastError = "Failed to persist STARTING state: " + e.getMessage();
            log.log("controller write error in beginStart: " + e.getMessage());
            return new TransitionResult(
                TransitionResult.Outcome.FAILED,
                currentState,
                RuntimeState.StateStatus.IO_ERROR,
                lastError,
                prev.generation
            );
        }

        cachedData = next;
        currentState = RuntimeState.State.STARTING;
        recoveryPending = needsRec;
        lastError = "";
        log.log("lifecycle STOPPED -> STARTING gen=" + next.generation + " recoveryPending=" + recoveryPending);
        return new TransitionResult(
            TransitionResult.Outcome.TRANSITIONED,
            currentState,
            RuntimeState.StateStatus.OK,
            needsRec ? "STARTING (recovery required)" : "STARTING",
            next.generation
        );
    }

    /** STARTING -> RECOVERING. */
    public synchronized TransitionResult enterRecovering() {
        if (currentState != RuntimeState.State.STARTING) {
            return reject("enterRecovering", RuntimeState.State.STARTING);
        }
        return persistTransition(RuntimeState.State.RECOVERING, true, false, "");
    }

    /**
     * STARTING -> RUNNING (when !recoveryPending) or RECOVERING -> RUNNING.
     * Keeps recovery_required=true until clean shutdown.
     */
    public synchronized TransitionResult completeStart() {
        if (currentState == RuntimeState.State.STARTING && recoveryPending) {
            return new TransitionResult(
                TransitionResult.Outcome.REJECTED,
                currentState,
                RuntimeState.StateStatus.OK,
                "Cannot enter RUNNING from STARTING while recoveryPending=true; must transition through RECOVERING",
                getGeneration()
            );
        }
        if (currentState != RuntimeState.State.STARTING && currentState != RuntimeState.State.RECOVERING) {
            return new TransitionResult(
                TransitionResult.Outcome.REJECTED,
                currentState,
                RuntimeState.StateStatus.OK,
                "Invalid transition completeStart() from " + currentState,
                getGeneration()
            );
        }
        recoveryPending = false;
        return persistTransition(RuntimeState.State.RUNNING, true, false, "");
    }

    /** STARTING | RECOVERING | RUNNING | STOPPING -> FAILED. */
    public synchronized TransitionResult fail(String reason) {
        return fail(reason, false);
    }

    /**
     * STARTING | RECOVERING | RUNNING | STOPPING -> FAILED.
     *
     * Lock ownership rules (A-01):
     * - Never releases runtime.lock if persisting FAILED fails (retains explicit locked-failure condition).
     * - Never releases runtime.lock while guestProcessMayBeAlive is true.
     * - Does not report State.FAILED if persistence did not succeed.
     */
    public synchronized TransitionResult fail(String reason, boolean guestProcessMayBeAlive) {
        if (currentState == RuntimeState.State.STOPPED || currentState == RuntimeState.State.FAILED) {
            return new TransitionResult(
                TransitionResult.Outcome.REJECTED,
                currentState,
                RuntimeState.StateStatus.OK,
                "Cannot fail() from " + currentState,
                getGeneration()
            );
        }
        String msg = (reason == null || reason.trim().isEmpty()) ? "Unspecified runtime failure" : reason.trim();
        TransitionResult res = persistTransition(RuntimeState.State.FAILED, true, true, msg);
        if (res.outcome != TransitionResult.Outcome.TRANSITIONED) {
            lockRetainedInFailure = true;
            lastError = "Failed to persist FAILED state (lock retained): " + res.message;
            log.log("controller fail() persistence failed in " + currentState + "; lock retained");
            return new TransitionResult(
                TransitionResult.Outcome.FAILED,
                currentState,
                res.validationStatus,
                lastError,
                getGeneration()
            );
        }
        stopPersistenceFailed = false;
        boolean anyAlive = guestProcessMayBeAlive || processSupervisor.getActiveCount() > 0;
        if (anyAlive) {
            lockRetainedInFailure = true;
            log.log("lifecycle -> FAILED gen=" + res.generation + " (lock retained; guest/managed process may be alive)");
        } else {
            lockRetainedInFailure = false;
            runtimeState.releaseLock();
        }
        return res;
    }

    /**
     * Confirms that a guest process that may have been alive during fail(..., true)
     * has terminated, releasing runtime.lock so resetFromFailed() can proceed.
     */
    public synchronized TransitionResult confirmFailureGuestStopped() {
        if (currentState != RuntimeState.State.FAILED) {
            return reject("confirmFailureGuestStopped", RuntimeState.State.FAILED);
        }
        int active = processSupervisor.getActiveCount();
        if (active > 0) {
            return new TransitionResult(
                TransitionResult.Outcome.REJECTED,
                currentState,
                RuntimeState.StateStatus.IO_ERROR,
                "Cannot release failure lock while " + active + " managed process(es) remain active",
                getGeneration()
            );
        }
        if (!lockRetainedInFailure && !runtimeState.isLocked()) {
            return new TransitionResult(
                TransitionResult.Outcome.ALREADY_IN_STATE,
                currentState,
                RuntimeState.StateStatus.OK,
                "Failure lock already released",
                getGeneration()
            );
        }
        runtimeState.releaseLock();
        lockRetainedInFailure = false;
        log.log("lifecycle FAILED lock released after guest termination confirmation gen=" + getGeneration());
        return new TransitionResult(
            TransitionResult.Outcome.TRANSITIONED,
            currentState,
            RuntimeState.StateStatus.OK,
            "Failure lock released",
            getGeneration()
        );
    }

    /** RUNNING | STARTING -> STOPPING. */
    public synchronized TransitionResult beginStop() {
        if (currentState == RuntimeState.State.STOPPED) {
            return new TransitionResult(
                TransitionResult.Outcome.ALREADY_IN_STATE,
                currentState,
                RuntimeState.StateStatus.OK,
                "Already STOPPED",
                getGeneration()
            );
        }
        if (currentState == RuntimeState.State.STOPPING) {
            return new TransitionResult(
                TransitionResult.Outcome.ALREADY_IN_PROGRESS,
                currentState,
                RuntimeState.StateStatus.OK,
                "Stop already in progress",
                getGeneration()
            );
        }
        if (currentState != RuntimeState.State.RUNNING && currentState != RuntimeState.State.STARTING) {
            return new TransitionResult(
                TransitionResult.Outcome.REJECTED,
                currentState,
                RuntimeState.StateStatus.OK,
                "Cannot stop from " + currentState,
                getGeneration()
            );
        }
        return persistTransition(RuntimeState.State.STOPPING, true, false, "");
    }

    /**
     * Controlled shutdown: transitions to STOPPING (blocking new process registrations),
     * terminates all managed processes with graceful->forced escalation, and completes stop
     * ONLY after all processes are confirmed terminated.
     *
     * Note: terminateAll() runs outside RuntimeController's monitor to avoid lock-ordering
     * deadlocks with reaper threads reading getState()/getGeneration().
     */
    public TransitionResult stopAndDrain(long graceTimeoutMs) {
        TransitionResult stopRes = beginStop();
        if (stopRes.outcome == TransitionResult.Outcome.ALREADY_IN_STATE) {
            return stopRes;
        }
        if (stopRes.outcome != TransitionResult.Outcome.TRANSITIONED
                && stopRes.outcome != TransitionResult.Outcome.ALREADY_IN_PROGRESS) {
            return stopRes;
        }
        ProcessSupervisor.TerminationResult termRes = processSupervisor.terminateAll(graceTimeoutMs);
        if (!termRes.allTerminated) {
            synchronized (this) {
                lastError = termRes.message;
                log.log("controller stopAndDrain incomplete: " + termRes.message);
                return new TransitionResult(
                    TransitionResult.Outcome.FAILED,
                    currentState,
                    RuntimeState.StateStatus.IO_ERROR,
                    termRes.message,
                    getGeneration()
                );
            }
        }
        return completeStop();
    }

    /** STOPPING -> STOPPED. Clears recovery_required & failure_reason, records last_stopped_at, releases lock. */
    public synchronized TransitionResult completeStop() {
        if (currentState != RuntimeState.State.STOPPING) {
            return reject("completeStop", RuntimeState.State.STOPPING);
        }
        int active = processSupervisor.getActiveCount();
        if (active > 0) {
            lastError = "Cannot completeStop while " + active + " managed process(es) are still active";
            log.log("controller completeStop blocked: " + lastError);
            return new TransitionResult(
                TransitionResult.Outcome.FAILED,
                currentState,
                RuntimeState.StateStatus.IO_ERROR,
                lastError,
                getGeneration()
            );
        }
        RuntimeState.Data next = cachedData != null ? cachedData.copy() : new RuntimeState.Data();
        next.schema = RuntimeState.SCHEMA_VERSION;
        next.state = RuntimeState.State.STOPPED.name();
        next.last_stopped_at = Instant.now().toEpochMilli();
        next.recovery_required = false;
        next.failure_reason = "";

        try {
            long expectedGen = cachedData != null ? cachedData.generation : 0L;
            runtimeState.write(next, expectedGen);
        } catch (IOException e) {
            stopPersistenceFailed = true;
            lastError = "Failed to persist STOPPED state (lock retained in STOPPING): " + e.getMessage();
            log.log("controller write error in completeStop (lock retained): " + e.getMessage());
            return new TransitionResult(
                TransitionResult.Outcome.FAILED,
                currentState,
                RuntimeState.StateStatus.IO_ERROR,
                lastError,
                getGeneration()
            );
        }

        cachedData = next;
        currentState = RuntimeState.State.STOPPED;
        recoveryPending = false;
        stopPersistenceFailed = false;
        lastError = "";
        runtimeState.releaseLock();
        log.log("lifecycle STOPPING -> STOPPED gen=" + next.generation);
        return new TransitionResult(
            TransitionResult.Outcome.TRANSITIONED,
            currentState,
            RuntimeState.StateStatus.OK,
            "STOPPED",
            next.generation
        );
    }

    /**
     * FAILED -> STOPPED.
     * Allowed ONLY when state.json and rootfs path validation pass (never bypasses CORRUPTED/PATH_MISMATCH)
     * and runtime.lock is not retained for a potentially live guest process.
     */
    public synchronized TransitionResult resetFromFailed() {
        if (currentState != RuntimeState.State.FAILED) {
            return reject("resetFromFailed", RuntimeState.State.FAILED);
        }
        if (lockRetainedInFailure || runtimeState.isLocked()) {
            return new TransitionResult(
                TransitionResult.Outcome.REJECTED,
                currentState,
                RuntimeState.StateStatus.IO_ERROR,
                "Cannot reset from FAILED while runtime.lock is retained",
                getGeneration()
            );
        }
        RuntimeState.ValidationResult vr = runtimeState.validate();
        if (!vr.isOk()) {
            return new TransitionResult(
                TransitionResult.Outcome.REJECTED,
                currentState,
                vr.status,
                "Cannot reset while state validation fails: " + vr.message,
                getGeneration()
            );
        }
        RuntimeState.Data next = vr.data.copy();
        next.schema = RuntimeState.SCHEMA_VERSION;
        next.state = RuntimeState.State.STOPPED.name();
        next.failure_reason = "";

        try {
            runtimeState.write(next, vr.data.generation);
        } catch (IOException e) {
            return new TransitionResult(
                TransitionResult.Outcome.FAILED,
                currentState,
                RuntimeState.StateStatus.IO_ERROR,
                "Failed to persist reset STOPPED state: " + e.getMessage(),
                getGeneration()
            );
        }

        cachedData = next;
        currentState = RuntimeState.State.STOPPED;
        recoveryPending = next.recovery_required || next.dpkg_in_progress;
        lastError = "";
        log.log("lifecycle FAILED -> STOPPED (reset) gen=" + next.generation);
        return new TransitionResult(
            TransitionResult.Outcome.TRANSITIONED,
            currentState,
            RuntimeState.StateStatus.OK,
            "Reset to STOPPED",
            next.generation
        );
    }

    /**
     * Acquires exclusive managed package-manager ownership for the current generation and
     * persists dpkg_in_progress=true. Prevents simultaneous managed dpkg/apt operations.
     */
    public synchronized TransitionResult beginPackageManagerOperation() {
        if (currentState != RuntimeState.State.RUNNING && currentState != RuntimeState.State.RECOVERING) {
            return new TransitionResult(
                TransitionResult.Outcome.REJECTED,
                currentState,
                RuntimeState.StateStatus.OK,
                "Cannot start package-manager operation from " + currentState,
                getGeneration()
            );
        }
        long gen = getGeneration();
        if (!processSupervisor.tryAcquirePackageManagerSlot(gen)) {
            return new TransitionResult(
                TransitionResult.Outcome.REJECTED,
                currentState,
                RuntimeState.StateStatus.OK,
                "Another package-manager operation is already active",
                gen
            );
        }
        RuntimeState.Data next = cachedData != null ? cachedData.copy() : new RuntimeState.Data();
        next.schema = RuntimeState.SCHEMA_VERSION;
        next.dpkg_in_progress = true;
        try {
            long expectedGen = cachedData != null ? cachedData.generation : 0L;
            runtimeState.write(next, expectedGen);
        } catch (IOException e) {
            processSupervisor.releasePackageManagerSlot(gen);
            lastError = "Failed to persist dpkg_in_progress=true: " + e.getMessage();
            return new TransitionResult(
                TransitionResult.Outcome.FAILED,
                currentState,
                RuntimeState.StateStatus.IO_ERROR,
                lastError,
                gen
            );
        }
        cachedData = next;
        log.log("controller package-manager operation started gen=" + gen);
        return new TransitionResult(
            TransitionResult.Outcome.TRANSITIONED,
            currentState,
            RuntimeState.StateStatus.OK,
            "Package-manager operation active",
            gen
        );
    }

    /**
     * Completes a managed package-manager operation for the specified generation.
     * Rejects stale-generation calls so an old operation cannot clear a newer generation's flag.
     */
    public synchronized TransitionResult completePackageManagerOperation(long generation, boolean clearDpkgFlag) {
        long currentGen = getGeneration();
        if (generation != currentGen) {
            return new TransitionResult(
                TransitionResult.Outcome.REJECTED,
                currentState,
                RuntimeState.StateStatus.OK,
                "Stale-generation package-manager completion rejected (opGen=" + generation + " currentGen=" + currentGen + ")",
                currentGen
            );
        }
        processSupervisor.releasePackageManagerSlot(generation);
        if (clearDpkgFlag && cachedData != null && cachedData.dpkg_in_progress) {
            RuntimeState.Data next = cachedData.copy();
            next.schema = RuntimeState.SCHEMA_VERSION;
            next.dpkg_in_progress = false;
            try {
                runtimeState.write(next, cachedData.generation);
                cachedData = next;
            } catch (IOException e) {
                lastError = "Failed to clear dpkg_in_progress: " + e.getMessage();
                return new TransitionResult(
                    TransitionResult.Outcome.FAILED,
                    currentState,
                    RuntimeState.StateStatus.IO_ERROR,
                    lastError,
                    currentGen
                );
            }
        }
        log.log("controller package-manager operation completed gen=" + generation + " clearFlag=" + clearDpkgFlag);
        return new TransitionResult(
            TransitionResult.Outcome.TRANSITIONED,
            currentState,
            RuntimeState.StateStatus.OK,
            "Package-manager operation completed",
            currentGen
        );
    }

    private TransitionResult persistTransition(
            RuntimeState.State target,
            boolean recoveryRequired,
            boolean keepOldFailureIfEmpty,
            String failureReason) {
        RuntimeState.State prevState = currentState;
        RuntimeState.Data next = cachedData != null ? cachedData.copy() : new RuntimeState.Data();
        next.schema = RuntimeState.SCHEMA_VERSION;
        next.state = target.name();
        next.recovery_required = recoveryRequired;
        if (!keepOldFailureIfEmpty || (failureReason != null && !failureReason.isEmpty())) {
            next.failure_reason = failureReason != null ? failureReason : "";
        }

        try {
            long expectedGen = cachedData != null ? cachedData.generation : 0L;
            runtimeState.write(next, expectedGen);
        } catch (IOException e) {
            String err = "Failed to persist " + target + ": " + e.getMessage();
            log.log("controller write error (" + prevState + " -> " + target + "): " + e.getMessage());
            return new TransitionResult(
                TransitionResult.Outcome.FAILED,
                currentState,
                RuntimeState.StateStatus.IO_ERROR,
                err,
                getGeneration()
            );
        }

        cachedData = next;
        currentState = target;
        lastError = next.failure_reason;
        log.log("lifecycle " + prevState + " -> " + target + " gen=" + next.generation);
        return new TransitionResult(
            TransitionResult.Outcome.TRANSITIONED,
            currentState,
            RuntimeState.StateStatus.OK,
            target.name(),
            next.generation
        );
    }

    private TransitionResult reject(String op, RuntimeState.State expected) {
        return new TransitionResult(
            TransitionResult.Outcome.REJECTED,
            currentState,
            RuntimeState.StateStatus.OK,
            "Invalid " + op + "() from " + currentState + " (expected " + expected + ")",
            getGeneration()
        );
    }
}
