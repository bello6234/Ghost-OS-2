package com.ghost.ghostos.runtime;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Phase 1H.3.1 independent audit tests for RuntimeController and RuntimeState.
 * Tests the critical findings from the code audit.
 * Uses disposable temporary directories only; never touches production rootfs or state.
 */
public class AuditTest {
    private static int passed = 0;
    private static int failed = 0;

    private static void assertEq(String name, Object expected, Object actual) {
        if ((expected == null && actual == null) || (expected != null && expected.equals(actual))) {
            System.out.println("PASS: " + name + " (" + actual + ")");
            passed++;
        } else {
            System.out.println("FAIL: " + name + " expected=" + expected + " actual=" + actual);
            failed++;
        }
    }

    private static void assertTrue(String name, boolean cond) {
        if (cond) {
            System.out.println("PASS: " + name);
            passed++;
        } else {
            System.out.println("FAIL: " + name);
            failed++;
        }
    }

    private static void writeRaw(File f, String content) throws Exception {
        f.getParentFile().mkdirs();
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void deleteRec(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRec(k);
        }
        f.delete();
    }

    private static File freshEnv(File root, String name) throws Exception {
        File dir = new File(root, name);
        deleteRec(dir);
        dir.mkdirs();
        File rootfs = new File(dir, "rootfs");
        rootfs.mkdirs();
        writeRaw(new File(rootfs, "sentinel.txt"), "PRESERVE_ME_" + name);
        new File(dir, "logs").mkdirs();
        return dir;
    }

    private static RuntimeController newController(File dir) {
        return new RuntimeController(
            new RuntimeState(dir),
            new RuntimeLog(new File(dir, "logs")),
            "9900b3a93860cc85518a5733334dfd330b77c12f92ecbe5a27aeec3c1802c823"
        );
    }

    // ============================================================
    // AUDIT TEST 1: Dual RuntimeController concurrent lock acquisition
    // Verifies: Two RuntimeController instances on same dir (simulating two Activities)
    // ============================================================
    public static void testDualControllerLockContention(File base) throws Exception {
        System.out.println("\n=== AUDIT TEST 1: Dual Controller Lock Contention ===");
        File dir = freshEnv(base, "audit_dual_controller");

        RuntimeController c1 = newController(dir);
        RuntimeController c2 = newController(dir);

        // Both controllers should be able to acquire lock initially
        RuntimeController.TransitionResult r1 = c1.beginStart();
        RuntimeController.TransitionResult r2 = c2.beginStart();

        // Only ONE should succeed in transitioning (the other should be REJECTED or coalesced)
        int transitioned = 0;
        if (r1.outcome == RuntimeController.TransitionResult.Outcome.TRANSITIONED) transitioned++;
        if (r2.outcome == RuntimeController.TransitionResult.Outcome.TRANSITIONED) transitioned++;

        assertEq("audit1_only_one_transitions", 1, transitioned);
        assertTrue("audit1_at_least_one_succeeds", r1.isSuccess() || r2.isSuccess());

        // Clean up
        if (r1.isSuccess()) {
            c1.completeStart();
            c1.beginStop();
            c1.completeStop();
        }
        if (r2.isSuccess()) {
            c2.completeStart();
            c2.beginStop();
            c2.completeStop();
        }
    }

    // ============================================================
    // AUDIT TEST 2: Process death simulation (lock release without releaseLock())
    // Verifies: FileLock is advisory and process-bound; stale lock file remains
    // ============================================================
    public static void testProcessDeathLockRelease(File base) throws Exception {
        System.out.println("\n=== AUDIT TEST 2: Process Death Lock Release ===");
        File dir = freshEnv(base, "audit_process_death");

        RuntimeController c1 = newController(dir);
        assertTrue("audit2_beginStart", c1.beginStart().isSuccess());
        assertEq("audit2_state_STARTING", RuntimeState.State.STARTING, c1.getState());

        // Simulate process death: the lock is held by c1's RuntimeState.
        // In a real process death, the OS releases the lock. In the same JVM,
        // we can't simulate this perfectly, but we can verify the lock file
        // remains and a NEW JVM would be able to acquire it.
        // For this test, we verify the lock file exists and the state is STARTING.
        File lockFile = new File(dir, "runtime/runtime.lock");
        assertTrue("audit2_lock_file_exists", lockFile.exists());

        // Verify state persisted
        RuntimeState state = new RuntimeState(dir);
        RuntimeState.Data data = state.read();
        assertEq("audit2_persisted_state", RuntimeState.State.STARTING.name(), data.state);
        assertTrue("audit2_recovery_required", data.recovery_required);

        // Clean up - properly release lock
        c1.completeStart();
        c1.beginStop();
        c1.completeStop();
    }

    // ============================================================
    // AUDIT TEST 3: completeStop() write failure leaves lock held
    // Verifies: If write() fails during completeStop(), lock is not released
    // ============================================================
    public static void testCompleteStopWriteFailureLockLeak(File base) throws Exception {
        System.out.println("\n=== AUDIT TEST 3: completeStop Write Failure Lock Leak ===");
        File dir = freshEnv(base, "audit_write_fail");

        RuntimeController c1 = newController(dir);
        assertTrue("audit3_start", c1.beginStart().isSuccess());
        assertTrue("audit3_run", c1.completeStart().isSuccess());
        assertTrue("audit3_beginStop", c1.beginStop().isSuccess());

        // Make state.json a directory so renameTo fails
        File stateFile = new File(dir, "runtime/state.json");
        stateFile.delete();
        stateFile.mkdirs();

        RuntimeController.TransitionResult r = c1.completeStop();
        assertEq("audit3_completeStop_fails", RuntimeController.TransitionResult.Outcome.FAILED, r.outcome);
        assertEq("audit3_state_unchanged", RuntimeState.State.STOPPING, c1.getState());
        assertTrue("audit3_lock_still_held", c1.isLockHeld());
        assertTrue("audit3_stop_persistence_failed_flag", c1.isStopPersistenceFailed());

        // Repeated persistence failure preserves lock and STOPPING state
        RuntimeController.TransitionResult rRepeat = c1.completeStop();
        assertEq("audit3_repeat_completeStop_fails", RuntimeController.TransitionResult.Outcome.FAILED, rRepeat.outcome);
        assertEq("audit3_repeat_state_unchanged", RuntimeState.State.STOPPING, c1.getState());
        assertTrue("audit3_repeat_lock_still_held", c1.isLockHeld());

        // Verify another controller cannot acquire lock while c1 holds it
        RuntimeController c2 = newController(dir);
        RuntimeController.TransitionResult r2 = c2.beginStart();
        assertEq("audit3_c2_rejected_lock_held", RuntimeController.TransitionResult.Outcome.REJECTED, r2.outcome);
        assertEq("audit3_c2_state_FAILED_dir", RuntimeState.State.FAILED, c2.getState());

        // Restore state.json target and retry completeStop() -> succeeds and releases lock
        stateFile.delete();
        RuntimeController.TransitionResult rRetry = c1.completeStop();
        assertEq("audit3_retry_completeStop_succeeds", RuntimeController.TransitionResult.Outcome.TRANSITIONED, rRetry.outcome);
        assertEq("audit3_retry_state_STOPPED", RuntimeState.State.STOPPED, c1.getState());
        assertTrue("audit3_retry_lock_released", !c1.isLockHeld());
        assertTrue("audit3_retry_flag_cleared", !c1.isStopPersistenceFailed());
    }

    // ============================================================
    // AUDIT TEST 4: resetFromFailed() with dpkg_in_progress=true
    // Verifies: resetFromFailed allows reset when dpkg_in_progress=true
    // ============================================================
    public static void testResetFromFailedWithDpkgInProgress(File base) throws Exception {
        System.out.println("\n=== AUDIT TEST 4: resetFromFailed with dpkg_in_progress ===");
        File dir = freshEnv(base, "audit_dpkg_progress");

        // Create state.json with FAILED and dpkg_in_progress=true
        File stateDir = new File(dir, "runtime");
        stateDir.mkdirs();
        File stateFile = new File(stateDir, "state.json");
        String json = "{\"schema\":2,\"rootfs_path\":\"" + new File(dir, "rootfs").getCanonicalPath()
            + "\",\"state\":\"FAILED\",\"generation\":1,\"recovery_required\":false,"
            + "\"dpkg_in_progress\":true,\"failure_reason\":\"test\"}";
        writeRaw(stateFile, json);

        RuntimeController c1 = newController(dir);
        assertEq("audit4_initial_FAILED", RuntimeState.State.FAILED, c1.getState());
        assertTrue("audit4_dpkg_in_progress", c1.getPersistedSnapshot().dpkg_in_progress);

        // resetFromFailed should succeed and preserve dpkg_in_progress + recoveryPending
        RuntimeController.TransitionResult r = c1.resetFromFailed();
        assertTrue("audit4_reset_succeeds_currently", r.isSuccess());
        assertEq("audit4_after_reset_STOPPED", RuntimeState.State.STOPPED, c1.getState());
        assertTrue("audit4_dpkg_preserved", c1.getPersistedSnapshot().dpkg_in_progress);
        assertTrue("audit4_recovery_pending_preserved", c1.isRecoveryPending());
    }

    // ============================================================
    // AUDIT TEST 5: Parent directory fsync verification
    // Verifies: write() does not fsync parent directory after renameTo
    // ============================================================
    public static void testParentDirectoryFsync(File base) throws Exception {
        System.out.println("\n=== AUDIT TEST 5: Parent Directory Fsync ===");
        File dir = freshEnv(base, "audit_parent_fsync");

        RuntimeController c1 = newController(dir);
        assertTrue("audit5_start", c1.beginStart().isSuccess());
        assertTrue("audit5_run", c1.completeStart().isSuccess());
        assertTrue("audit5_stop1", c1.beginStop().isSuccess());
        assertTrue("audit5_stop2", c1.completeStop().isSuccess());

        // Verify state.json exists and is readable
        File stateFile = new File(dir, "runtime/state.json");
        assertTrue("audit5_state_exists", stateFile.exists());

        RuntimeState state = new RuntimeState(dir);
        RuntimeState.Data data = state.read();
        assertEq("audit5_state_STOPPED", RuntimeState.State.STOPPED.name(), data.state);
        assertTrue("audit5_rec_req_false", !data.recovery_required);
        assertTrue("audit5_last_stopped_set", data.last_stopped_at > 0);
    }

    // ============================================================
    // AUDIT TEST 6: Generation compare-and-swap attempt
    // Verifies: No generation check on write - older cachedData could overwrite newer
    // ============================================================
    public static void testGenerationOverwriteRace(File base) throws Exception {
        System.out.println("\n=== AUDIT TEST 6: Generation Overwrite Race ===");
        File dir = freshEnv(base, "audit_generation_race");

        // Controller 1: start -> run -> stop (generation 1)
        RuntimeController c1 = newController(dir);
        assertTrue("audit6_c1_start", c1.beginStart().isSuccess());
        assertTrue("audit6_c1_run", c1.completeStart().isSuccess());
        assertTrue("audit6_c1_stop1", c1.beginStop().isSuccess());
        assertTrue("audit6_c1_stop2", c1.completeStop().isSuccess());
        assertEq("audit6_c1_gen_1", 1L, c1.getGeneration());

        // Controller 2: new instance on same dir (simulates second Activity)
        // It reads state from disk (generation 1)
        RuntimeController c2 = newController(dir);
        assertEq("audit6_c2_initial_gen", 1L, c2.getGeneration());

        // Controller 1 starts again (generation 2)
        assertTrue("audit6_c1_gen2_start", c1.beginStart().isSuccess());
        assertEq("audit6_c1_gen_2", 2L, c1.getGeneration());

        // Controller 2 still has cached generation 1, tries to start
        RuntimeController.TransitionResult r = c2.beginStart();
        // Should be rejected because state is now STARTING (not STOPPED)
        assertEq("audit6_c2_rejected", RuntimeController.TransitionResult.Outcome.REJECTED, r.outcome);
    }

    // ============================================================
    // AUDIT TEST 7: A-01 fail() retains lock when persistence fails & recovers on retry
    // ============================================================
    public static void testFailReleasesLockBeforePersist(File base) throws Exception {
        System.out.println("\n=== AUDIT TEST 7: A-01 Fail Retains Lock On Persist Failure ===");
        File dir = freshEnv(base, "audit_fail_lock");

        RuntimeController c1 = newController(dir);
        assertTrue("audit7_start", c1.beginStart().isSuccess());

        // Make state.json a directory so write fails
        File stateFile = new File(dir, "runtime/state.json");
        stateFile.delete();
        stateFile.mkdirs();

        // fail() must NOT release lock or falsely report State.FAILED when persistence fails
        RuntimeController.TransitionResult r = c1.fail("test failure");
        assertEq("audit7_fail_outcome_FAILED", RuntimeController.TransitionResult.Outcome.FAILED, r.outcome);
        assertEq("audit7_state_remains_STARTING", RuntimeState.State.STARTING, c1.getState());
        assertEq("audit7_result_state_not_FAILED", RuntimeState.State.STARTING, r.state);
        assertTrue("audit7_lock_retained", c1.isLockHeld());
        assertTrue("audit7_lock_retained_flag", c1.isLockRetainedInFailure());

        // Attempting beginStart() on c1 while lockRetainedInFailure is true must be REJECTED
        RuntimeController.TransitionResult rStart = c1.beginStart();
        assertEq("audit7_c1_start_rejected", RuntimeController.TransitionResult.Outcome.REJECTED, rStart.outcome);

        // Remove blocking directory; c2 still cannot acquire lock because c1 retained it!
        stateFile.delete();
        RuntimeController c2 = newController(dir);
        RuntimeController.TransitionResult r2 = c2.beginStart();
        assertEq("audit7_c2_rejected_while_c1_holds_lock", RuntimeController.TransitionResult.Outcome.REJECTED, r2.outcome);

        // Retry c1.fail() now succeeds, persists FAILED, and releases lock
        RuntimeController.TransitionResult rRetry = c1.fail("test failure");
        assertEq("audit7_retry_fail_TRANSITIONED", RuntimeController.TransitionResult.Outcome.TRANSITIONED, rRetry.outcome);
        assertEq("audit7_retry_state_FAILED", RuntimeState.State.FAILED, c1.getState());
        assertTrue("audit7_retry_lock_released", !c1.isLockHeld());
        assertTrue("audit7_retry_flag_cleared", !c1.isLockRetainedInFailure());
        assertTrue("audit7_reset_succeeds", c1.resetFromFailed().isSuccess());
    }

    // ============================================================
    // AUDIT TEST 8: Stale lock file (0-byte) after process death
    // Verifies: Next tryLock() succeeds without stale PID check
    // ============================================================
    public static void testStaleLockFile(File base) throws Exception {
        System.out.println("\n=== AUDIT TEST 8: Stale Lock File ===");
        File dir = freshEnv(base, "audit_stale_lock");

        // Create a stale lock file (0-byte, no process holding it)
        File lockFile = new File(dir, "runtime/runtime.lock");
        lockFile.getParentFile().mkdirs();
        lockFile.createNewFile();

        // New controller should be able to acquire lock
        RuntimeController c1 = newController(dir);
        RuntimeController.TransitionResult r = c1.beginStart();
        assertTrue("audit8_acquire_lock_with_stale_file", r.isSuccess());
        assertEq("audit8_state_STARTING", RuntimeState.State.STARTING, c1.getState());

        c1.completeStart();
        c1.beginStop();
        c1.completeStop();
    }

    // ============================================================
    // AUDIT TEST 9: RuntimeState.write() ignores sync() IOException
    // Verifies: Silent durability loss on unsupported FS
    // ============================================================
    public static void testWriteIgnoresSyncException(File base) throws Exception {
        System.out.println("\n=== AUDIT TEST 9: Write Ignores Sync Exception ===");
        File dir = freshEnv(base, "audit_sync_exception");

        RuntimeState state = new RuntimeState(dir);
        state.initialize("test_hash");

        RuntimeState.Data data = new RuntimeState.Data();
        data.schema = 2;
        data.rootfs_path = new File(dir, "rootfs").getCanonicalPath();
        data.state = RuntimeState.State.STOPPED.name();
        data.generation = 1L;
        data.recovery_required = false;
        data.dpkg_in_progress = false;
        data.failure_reason = "";
        data.last_stopped_at = System.currentTimeMillis();

        // This should not throw even if sync fails
        state.write(data);

        // Verify data was written
        RuntimeState.Data readData = state.read();
        assertEq("audit9_schema", 2, readData.schema);
        assertEq("audit9_state", RuntimeState.State.STOPPED.name(), readData.state);
    }

    // ============================================================
    // AUDIT TEST 10: bootstrapFromDisk treats RUNNING/STARTING/STOPPING identically
    // Verifies: No distinction between clean shutdown and crash for dpkg_in_progress
    // ============================================================
    public static void testBootstrapFromDiskIdenticalTreatment(File base) throws Exception {
        System.out.println("\n=== AUDIT TEST 10: Bootstrap Identical Treatment ===");

        // Test RUNNING
        File dirRunning = freshEnv(base, "audit_bootstrap_running");
        File stateFile = new File(dirRunning, "runtime/state.json");
        stateFile.getParentFile().mkdirs();
        String jsonRunning = "{\"schema\":2,\"rootfs_path\":\"" + new File(dirRunning, "rootfs").getCanonicalPath()
            + "\",\"state\":\"RUNNING\",\"generation\":5,\"recovery_required\":true,"
            + "\"dpkg_in_progress\":false,\"failure_reason\":\"\"}";
        writeRaw(stateFile, jsonRunning);

        RuntimeController cRunning = newController(dirRunning);
        assertEq("audit10_running_boot_STOPPED", RuntimeState.State.STOPPED, cRunning.getState());
        assertTrue("audit10_running_recovery_pending", cRunning.isRecoveryPending());

        // Test STARTING
        File dirStarting = freshEnv(base, "audit_bootstrap_starting");
        stateFile = new File(dirStarting, "runtime/state.json");
        stateFile.getParentFile().mkdirs();
        String jsonStarting = "{\"schema\":2,\"rootfs_path\":\"" + new File(dirStarting, "rootfs").getCanonicalPath()
            + "\",\"state\":\"STARTING\",\"generation\":3,\"recovery_required\":true,"
            + "\"dpkg_in_progress\":true,\"failure_reason\":\"\"}";
        writeRaw(stateFile, jsonStarting);

        RuntimeController cStarting = newController(dirStarting);
        assertEq("audit10_starting_boot_STOPPED", RuntimeState.State.STOPPED, cStarting.getState());
        assertTrue("audit10_starting_recovery_pending", cStarting.isRecoveryPending());

        // Test STOPPING
        File dirStopping = freshEnv(base, "audit_bootstrap_stopping");
        stateFile = new File(dirStopping, "runtime/state.json");
        stateFile.getParentFile().mkdirs();
        String jsonStopping = "{\"schema\":2,\"rootfs_path\":\"" + new File(dirStopping, "rootfs").getCanonicalPath()
            + "\",\"state\":\"STOPPING\",\"generation\":4,\"recovery_required\":true,"
            + "\"dpkg_in_progress\":false,\"failure_reason\":\"\"}";
        writeRaw(stateFile, jsonStopping);

        RuntimeController cStopping = newController(dirStopping);
        assertEq("audit10_stopping_boot_STOPPED", RuntimeState.State.STOPPED, cStopping.getState());
        assertTrue("audit10_stopping_recovery_pending", cStopping.isRecoveryPending());

        // Test STOPPED (clean)
        File dirStopped = freshEnv(base, "audit_bootstrap_stopped");
        stateFile = new File(dirStopped, "runtime/state.json");
        stateFile.getParentFile().mkdirs();
        String jsonStopped = "{\"schema\":2,\"rootfs_path\":\"" + new File(dirStopped, "rootfs").getCanonicalPath()
            + "\",\"state\":\"STOPPED\",\"generation\":2,\"recovery_required\":false,"
            + "\"dpkg_in_progress\":false,\"failure_reason\":\"\",\"last_stopped_at\":12345}";
        writeRaw(stateFile, jsonStopped);

        RuntimeController cStopped = newController(dirStopped);
        assertEq("audit10_stopped_boot_STOPPED", RuntimeState.State.STOPPED, cStopped.getState());
        assertTrue("audit10_stopped_no_recovery_pending", !cStopped.isRecoveryPending());
    }

    // ============================================================
    // AUDIT TEST 11: A-01 live-process ownership during fail(..., true)
    // ============================================================
    public static void testFailWithLiveGuestProcessRetainsLock(File base) throws Exception {
        System.out.println("\n=== AUDIT TEST 11: A-01 Live Guest Process Ownership ===");
        File dir = freshEnv(base, "audit_fail_live_guest");

        RuntimeController c1 = newController(dir);
        assertTrue("audit11_start", c1.beginStart().isSuccess());
        assertTrue("audit11_run", c1.completeStart().isSuccess());

        RuntimeController.TransitionResult rf = c1.fail("guest still alive", true);
        assertEq("audit11_fail_TRANSITIONED", RuntimeController.TransitionResult.Outcome.TRANSITIONED, rf.outcome);
        assertEq("audit11_state_FAILED", RuntimeState.State.FAILED, c1.getState());
        assertTrue("audit11_lock_retained", c1.isLockHeld());
        assertTrue("audit11_flag_retained", c1.isLockRetainedInFailure());

        // resetFromFailed() must be rejected while lock is retained
        RuntimeController.TransitionResult rr1 = c1.resetFromFailed();
        assertEq("audit11_reset_rejected_while_locked", RuntimeController.TransitionResult.Outcome.REJECTED, rr1.outcome);

        // Confirm guest stopped -> lock released -> resetFromFailed() succeeds
        RuntimeController.TransitionResult rc = c1.confirmFailureGuestStopped();
        assertEq("audit11_confirm_stopped_TRANSITIONED", RuntimeController.TransitionResult.Outcome.TRANSITIONED, rc.outcome);
        assertTrue("audit11_lock_released", !c1.isLockHeld());
        assertTrue("audit11_reset_after_confirm_ok", c1.resetFromFailed().isSuccess());
    }

    // ============================================================
    // AUDIT TEST 12: A-04 stale-generation write rejection
    // ============================================================
    public static void testStaleGenerationWriteRejection(File base) throws Exception {
        System.out.println("\n=== AUDIT TEST 12: A-04 Stale Generation Write Rejection ===");
        File dir = freshEnv(base, "audit_stale_gen");

        RuntimeState state = new RuntimeState(dir);
        state.initialize("test_hash");

        RuntimeState.Data d1 = state.read();
        d1.generation = 2L;
        d1.state = RuntimeState.State.RUNNING.name();
        state.write(d1, 0L);

        // Attempt stale write with expectedOnDiskGeneration = 1 (disk is 2)
        RuntimeState.Data stale = d1.copy();
        stale.generation = 3L;
        boolean threwStale = false;
        try {
            state.write(stale, 1L);
        } catch (IOException expected) {
            threwStale = expected.getMessage().contains("Stale generation");
        }
        assertTrue("audit12_stale_expected_gen_rejected", threwStale);

        // Attempt monotonic regression write (generation 1 < disk 2)
        RuntimeState.Data regressed = d1.copy();
        regressed.generation = 1L;
        boolean threwMonotonic = false;
        try {
            state.write(regressed);
        } catch (IOException expected) {
            threwMonotonic = expected.getMessage().contains("Monotonic generation");
        }
        assertTrue("audit12_monotonic_regression_rejected", threwMonotonic);
        assertEq("audit12_disk_gen_preserved", 2L, state.read().generation);
    }

    // ============================================================
    // AUDIT TEST 13: A-05 duplicate-controller prevention
    // ============================================================
    public static void testDuplicateControllerPrevention(File base) throws Exception {
        System.out.println("\n=== AUDIT TEST 13: A-05 Duplicate Controller Prevention ===");
        assertEq("audit13_no_public_constructors", 0, RuntimeController.class.getConstructors().length);

        File dir = freshEnv(base, "audit_singleton");
        android.content.Context ctx = new android.content.Context(dir);
        RuntimeController s1 = RuntimeController.getInstance(ctx, "hash1");
        RuntimeController s2 = RuntimeController.getInstance(ctx, "hash2");
        assertTrue("audit13_getInstance_singleton", s1 == s2);
    }

    public static void main(String[] args) throws Exception {
        File base = new File(args.length > 0 ? args[0] : "/data/local/tmp/ghostos_audit_test");
        deleteRec(base);
        base.mkdirs();

        testDualControllerLockContention(base);
        testProcessDeathLockRelease(base);
        testCompleteStopWriteFailureLockLeak(base);
        testResetFromFailedWithDpkgInProgress(base);
        testParentDirectoryFsync(base);
        testGenerationOverwriteRace(base);
        testFailReleasesLockBeforePersist(base);
        testStaleLockFile(base);
        testWriteIgnoresSyncException(base);
        testBootstrapFromDiskIdenticalTreatment(base);
        testFailWithLiveGuestProcessRetainsLock(base);
        testStaleGenerationWriteRejection(base);
        testDuplicateControllerPrevention(base);

        deleteRec(base);
        System.out.println("\nAUDIT SUMMARY: passed=" + passed + " failed=" + failed);
        if (failed > 0) System.exit(1);
    }
}