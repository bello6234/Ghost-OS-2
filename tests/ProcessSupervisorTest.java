package com.ghost.ghostos.runtime;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Phase 1H.3.2 Concurrency and Failure Tests for ProcessSupervisor + RuntimeController.
 * Uses controlled host/mock test processes and disposable directories only.
 * Never touches production rootfs or production runtime state.
 */
public class ProcessSupervisorTest {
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

    private static Process spawnSleep(int seconds) throws Exception {
        return new ProcessBuilder("/system/bin/sh", "-c", "sleep " + seconds).start();
    }

    private static Process spawnTrapTermSleep(int seconds) throws Exception {
        return new ProcessBuilder("/system/bin/sh", "-c", "trap '' TERM; sleep " + seconds).start();
    }

    private static Process spawnQuickExit(int code) throws Exception {
        return new ProcessBuilder("/system/bin/sh", "-c", "exit " + code).start();
    }

    /** Controlled mock Process that refuses to die even after destroyForcibly(). */
    private static final class UnkillableMockProcess extends Process {
        private final CountDownLatch releaseLatch = new CountDownLatch(1);
        private volatile boolean alive = true;

        void allowExit() {
            alive = false;
            releaseLatch.countDown();
        }

        @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(new byte[0]); }
        @Override public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }

        @Override
        public int waitFor() throws InterruptedException {
            releaseLatch.await();
            return 0;
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            return releaseLatch.await(timeout, unit);
        }

        @Override public int exitValue() {
            if (alive) throw new IllegalThreadStateException("still alive");
            return 0;
        }

        @Override public void destroy() { /* intentionally ignore SIGTERM */ }
        @Override public Process destroyForcibly() { return this; /* intentionally ignore SIGKILL */ }
        @Override public boolean isAlive() { return alive; }
    }

    // 1. Unique session ID allocation & 2. Concurrent process registration
    public static void testUniqueSessionIdsAndConcurrency(File base) throws Exception {
        System.out.println("\n=== TEST 1: Unique Session IDs & Concurrent Registration ===");
        File dir = freshEnv(base, "ps_concurrent");
        RuntimeController ctrl = newController(dir);
        assertTrue("1_start", ctrl.beginStart().isSuccess());
        assertTrue("1_run", ctrl.completeStart().isSuccess());

        ProcessSupervisor sup = ctrl.getProcessSupervisor();
        long gen = ctrl.getGeneration();

        int N = 8;
        CountDownLatch gate = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(N);
        Set<String> sessionIds = java.util.Collections.synchronizedSet(new HashSet<>());
        AtomicInteger accepted = new AtomicInteger(0);

        for (int i = 0; i < N; i++) {
            new Thread(() -> {
                try {
                    gate.await();
                    Process p = spawnSleep(5);
                    ProcessSupervisor.RegistrationResult res = sup.registerProcess(
                        p, gen, ProcessSupervisor.ProcessKind.COMMAND, "conc-sleep", null);
                    if (res.accepted) {
                        accepted.incrementAndGet();
                        sessionIds.add(res.sessionId);
                    } else {
                        p.destroyForcibly();
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                } finally {
                    done.countDown();
                }
            }).start();
        }
        gate.countDown();
        assertTrue("1_threads_done", done.await(10, TimeUnit.SECONDS));
        assertEq("1_all_accepted", N, accepted.get());
        assertEq("1_unique_session_ids", N, sessionIds.size());
        assertEq("1_active_count", N, sup.getActiveCount());

        RuntimeController.TransitionResult stop = ctrl.stopAndDrain(1000);
        assertEq("1_stopAndDrain_TRANSITIONED", RuntimeController.TransitionResult.Outcome.TRANSITIONED, stop.outcome);
        assertEq("1_active_after_stop", 0, sup.getActiveCount());
    }

    // 3. Duplicate registration rejection & 4. Stale-generation registration rejection
    public static void testDuplicateAndStaleGenRejection(File base) throws Exception {
        System.out.println("\n=== TEST 2: Duplicate & Stale-Generation Registration Rejection ===");
        File dir = freshEnv(base, "ps_dup_stale");
        RuntimeController ctrl = newController(dir);
        assertTrue("2_start", ctrl.beginStart().isSuccess());
        assertTrue("2_run", ctrl.completeStart().isSuccess());

        ProcessSupervisor sup = ctrl.getProcessSupervisor();
        long gen1 = ctrl.getGeneration();

        Process p = spawnSleep(5);
        ProcessSupervisor.RegistrationResult r1 = sup.registerProcess(
            p, gen1, ProcessSupervisor.ProcessKind.COMMAND, "dup-target", null);
        assertTrue("2_first_reg_ok", r1.accepted);

        ProcessSupervisor.RegistrationResult rDup = sup.registerProcess(
            p, gen1, ProcessSupervisor.ProcessKind.COMMAND, "dup-target", null);
        assertTrue("2_dup_rejected", !rDup.accepted);

        assertTrue("2_stop", ctrl.stopAndDrain(1000).isSuccess());

        // Start generation 2
        assertTrue("2_start_gen2", ctrl.beginStart().isSuccess());
        assertTrue("2_run_gen2", ctrl.completeStart().isSuccess());
        long gen2 = ctrl.getGeneration();
        assertTrue("2_gen2_gt_gen1", gen2 > gen1);

        Process p2 = spawnSleep(5);
        ProcessSupervisor.RegistrationResult rStale = sup.registerProcess(
            p2, gen1, ProcessSupervisor.ProcessKind.COMMAND, "stale-gen", null);
        assertTrue("2_stale_gen_rejected", !rStale.accepted);
        p2.destroyForcibly();
        p2.waitFor(2, TimeUnit.SECONDS);

        assertTrue("2_stop_gen2", ctrl.stopAndDrain(1000).isSuccess());
    }

    // 5. Process completion tracking & 6. Registry cleanup
    public static void testCompletionTrackingAndCleanup(File base) throws Exception {
        System.out.println("\n=== TEST 3: Completion Tracking & Registry Cleanup ===");
        File dir = freshEnv(base, "ps_completion");
        RuntimeController ctrl = newController(dir);
        assertTrue("3_start", ctrl.beginStart().isSuccess());
        assertTrue("3_run", ctrl.completeStart().isSuccess());

        ProcessSupervisor sup = ctrl.getProcessSupervisor();
        CountDownLatch cbLatch = new CountDownLatch(1);
        AtomicInteger cbExit = new AtomicInteger(-99);

        Process p = spawnQuickExit(7);
        ProcessSupervisor.RegistrationResult r = sup.registerProcess(
            p, ctrl.getGeneration(), ProcessSupervisor.ProcessKind.COMMAND, "quick-exit-7",
            (info, code) -> {
                cbExit.set(code);
                cbLatch.countDown();
            });
        assertTrue("3_reg_ok", r.accepted);
        assertTrue("3_callback_fired", cbLatch.await(5, TimeUnit.SECONDS));
        assertEq("3_exit_code", 7, cbExit.get());
        assertEq("3_active_cleaned_up", 0, sup.getActiveCount());
        assertTrue("3_session_not_active", !sup.isSessionActive(r.sessionId));

        assertTrue("3_stop", ctrl.stopAndDrain(1000).isSuccess());
    }

    // 7. Graceful termination & 8. Forced termination after timeout
    public static void testGracefulAndForcedTermination(File base) throws Exception {
        System.out.println("\n=== TEST 4: Graceful & Forced Termination ===");
        File dir = freshEnv(base, "ps_termination");
        RuntimeController ctrl = newController(dir);
        assertTrue("4_start", ctrl.beginStart().isSuccess());
        assertTrue("4_run", ctrl.completeStart().isSuccess());

        ProcessSupervisor sup = ctrl.getProcessSupervisor();
        long gen = ctrl.getGeneration();

        // Graceful termination
        Process pGrace = spawnSleep(30);
        ProcessSupervisor.RegistrationResult rg = sup.registerProcess(
            pGrace, gen, ProcessSupervisor.ProcessKind.COMMAND, "grace-sleep", null);
        assertTrue("4_grace_reg_ok", rg.accepted);
        ProcessSupervisor.TerminationResult tg = sup.terminateProcess(rg.sessionId, 2000);
        assertTrue("4_grace_terminated", tg.allTerminated);
        assertTrue("4_grace_process_dead", !pGrace.isAlive());
        assertEq("4_active_0_after_grace", 0, sup.getActiveCount());

        // Forced termination after timeout (trap TERM)
        Process pTrap = spawnTrapTermSleep(30);
        // Brief pause so sh sets trap '' TERM before SIGTERM arrives
        Thread.sleep(150);
        ProcessSupervisor.RegistrationResult rt = sup.registerProcess(
            pTrap, gen, ProcessSupervisor.ProcessKind.COMMAND, "trap-term-sleep", null);
        assertTrue("4_trap_reg_ok", rt.accepted);
        ProcessSupervisor.TerminationResult tt = sup.terminateProcess(rt.sessionId, 250);
        assertTrue("4_forced_terminated", tt.allTerminated);
        assertTrue("4_trap_process_dead", !pTrap.isAlive());
        assertEq("4_active_0_after_force", 0, sup.getActiveCount());

        assertTrue("4_stop", ctrl.stopAndDrain(1000).isSuccess());
    }

    // 9. Failed termination handling (process refuses to die -> stays in registry, lock retained)
    public static void testFailedTerminationHandling(File base) throws Exception {
        System.out.println("\n=== TEST 5: Failed Termination Handling ===");
        File dir = freshEnv(base, "ps_fail_term");
        RuntimeController ctrl = newController(dir);
        assertTrue("5_start", ctrl.beginStart().isSuccess());
        assertTrue("5_run", ctrl.completeStart().isSuccess());

        ProcessSupervisor sup = ctrl.getProcessSupervisor();
        UnkillableMockProcess unkillable = new UnkillableMockProcess();
        ProcessSupervisor.RegistrationResult r = sup.registerProcess(
            unkillable, ctrl.getGeneration(), ProcessSupervisor.ProcessKind.COMMAND, "unkillable", null);
        assertTrue("5_reg_ok", r.accepted);

        // Terminate with short grace; mock refuses to die -> must NOT remove from registry
        ProcessSupervisor.TerminationResult term = sup.terminateProcess(r.sessionId, 100);
        assertTrue("5_term_failed", !term.allTerminated);
        assertEq("5_still_in_registry", 1, sup.getActiveCount());
        assertTrue("5_session_still_active", sup.isSessionActive(r.sessionId));

        // stopAndDrain must also fail and keep runtime.lock held in STOPPING
        RuntimeController.TransitionResult stopFail = ctrl.stopAndDrain(100);
        assertEq("5_stopAndDrain_FAILED", RuntimeController.TransitionResult.Outcome.FAILED, stopFail.outcome);
        assertEq("5_state_STOPPING", RuntimeState.State.STOPPING, ctrl.getState());
        assertTrue("5_lock_still_held", ctrl.isLockHeld());

        // Now allow mock to exit and retry completeStop()
        unkillable.allowExit();
        Thread.sleep(150);
        assertEq("5_active_0_after_exit", 0, sup.getActiveCount());
        RuntimeController.TransitionResult stopOk = ctrl.completeStop();
        assertEq("5_completeStop_ok", RuntimeController.TransitionResult.Outcome.TRANSITIONED, stopOk.outcome);
        assertTrue("5_lock_released", !ctrl.isLockHeld());
    }

    // 10. STOPPING blocks new registration & 11. Shutdown waits for all managed processes
    public static void testStoppingBlocksRegistrationAndShutdownWaits(File base) throws Exception {
        System.out.println("\n=== TEST 6: STOPPING Blocks Registration & Shutdown Waits ===");
        File dir = freshEnv(base, "ps_stopping_blocks");
        RuntimeController ctrl = newController(dir);
        assertTrue("6_start", ctrl.beginStart().isSuccess());
        assertTrue("6_run", ctrl.completeStart().isSuccess());

        ProcessSupervisor sup = ctrl.getProcessSupervisor();
        long gen = ctrl.getGeneration();

        Process p1 = spawnSleep(10);
        assertTrue("6_p1_reg_ok", sup.registerProcess(p1, gen, ProcessSupervisor.ProcessKind.COMMAND, "p1", null).accepted);

        assertTrue("6_beginStop_ok", ctrl.beginStop().isSuccess());
        assertEq("6_state_STOPPING", RuntimeState.State.STOPPING, ctrl.getState());

        // Registration must be rejected in STOPPING
        Process p2 = spawnSleep(5);
        ProcessSupervisor.RegistrationResult r2 = sup.registerProcess(
            p2, gen, ProcessSupervisor.ProcessKind.COMMAND, "p2-in-stopping", null);
        assertTrue("6_stopping_blocks_reg", !r2.accepted);
        p2.destroyForcibly();
        p2.waitFor(2, TimeUnit.SECONDS);

        // completeStop() directly while p1 is still alive must FAIL and retain lock
        RuntimeController.TransitionResult csBlocked = ctrl.completeStop();
        assertEq("6_completeStop_blocked_with_active", RuntimeController.TransitionResult.Outcome.FAILED, csBlocked.outcome);
        assertTrue("6_lock_still_held", ctrl.isLockHeld());

        // stopAndDrain terminates p1 and completes stop
        RuntimeController.TransitionResult drained = ctrl.stopAndDrain(1000);
        assertEq("6_stopAndDrain_ok", RuntimeController.TransitionResult.Outcome.TRANSITIONED, drained.outcome);
        assertTrue("6_p1_dead", !p1.isAlive());
        assertEq("6_active_0", 0, sup.getActiveCount());
        assertTrue("6_lock_released", !ctrl.isLockHeld());
    }

    // 12. FAILED does not release runtime.lock while a managed process remains alive
    public static void testFailedRetainsLockWhileManagedProcessAlive(File base) throws Exception {
        System.out.println("\n=== TEST 7: FAILED Retains Lock While Managed Process Alive ===");
        File dir = freshEnv(base, "ps_failed_alive");
        RuntimeController ctrl = newController(dir);
        assertTrue("7_start", ctrl.beginStart().isSuccess());
        assertTrue("7_run", ctrl.completeStart().isSuccess());

        ProcessSupervisor sup = ctrl.getProcessSupervisor();
        Process p = spawnSleep(10);
        assertTrue("7_reg_ok", sup.registerProcess(p, ctrl.getGeneration(), ProcessSupervisor.ProcessKind.COMMAND, "alive", null).accepted);

        RuntimeController.TransitionResult rf = ctrl.fail("boom");
        assertEq("7_fail_TRANSITIONED", RuntimeController.TransitionResult.Outcome.TRANSITIONED, rf.outcome);
        assertEq("7_state_FAILED", RuntimeState.State.FAILED, ctrl.getState());
        assertTrue("7_lock_retained_in_FAILED", ctrl.isLockHeld());
        assertTrue("7_lock_retained_flag", ctrl.isLockRetainedInFailure());

        // confirmFailureGuestStopped must reject while p is still alive
        assertEq("7_confirm_rejected_while_alive", RuntimeController.TransitionResult.Outcome.REJECTED,
            ctrl.confirmFailureGuestStopped().outcome);

        // Terminate p via supervisor, then confirm -> lock released -> reset ok
        assertTrue("7_terminate_p", sup.terminateAll(1000).allTerminated);
        assertEq("7_confirm_ok", RuntimeController.TransitionResult.Outcome.TRANSITIONED,
            ctrl.confirmFailureGuestStopped().outcome);
        assertTrue("7_lock_released", !ctrl.isLockHeld());
        assertTrue("7_reset_ok", ctrl.resetFromFailed().isSuccess());
    }

    // 13. Old-generation callbacks cannot modify new-generation state
    public static void testOldGenCallbackCannotModifyNewGen(File base) throws Exception {
        System.out.println("\n=== TEST 8: Old-Gen Callback Suppressed & Cannot Mutate New Gen ===");
        File dir = freshEnv(base, "ps_old_gen_cb");
        RuntimeController ctrl = newController(dir);
        assertTrue("8_start1", ctrl.beginStart().isSuccess());
        assertTrue("8_run1", ctrl.completeStart().isSuccess());

        ProcessSupervisor sup = ctrl.getProcessSupervisor();
        long gen1 = ctrl.getGeneration();

        // Use UnkillableMockProcess so it stays alive until gen2 starts
        UnkillableMockProcess mockOld = new UnkillableMockProcess();
        AtomicBoolean oldCallbackRan = new AtomicBoolean(false);
        ProcessSupervisor.RegistrationResult r = sup.registerProcess(
            mockOld, gen1, ProcessSupervisor.ProcessKind.COMMAND, "old-gen-proc",
            (info, code) -> {
                oldCallbackRan.set(true);
                ctrl.completePackageManagerOperation(info.generation, true);
            });
        assertTrue("8_reg_ok", r.accepted);

        // Force stop gen1 with mock still alive? No, simulate generation bump via fresh controller on same dir
        // Wait: to test ProcessSupervisor's generation suppression on the SAME ProcessSupervisor,
        // we can use a custom LifecycleAuthority whose generation advances from 1 -> 2 before mockOld exits!
        mockOld.allowExit();
        Thread.sleep(100);
        assertTrue("8_stop1", ctrl.stopAndDrain(500).isSuccess());

        // Direct ProcessSupervisor test with advancing generation authority
        AtomicInteger authGen = new AtomicInteger(1);
        ProcessSupervisor standaloneSup = new ProcessSupervisor(
            () -> new ProcessSupervisor.LifecycleSnapshot(RuntimeState.State.RUNNING, authGen.get()),
            new RuntimeLog(new File(dir, "logs"))
        );
        UnkillableMockProcess pGen1 = new UnkillableMockProcess();
        AtomicBoolean gen1CbFired = new AtomicBoolean(false);
        assertTrue("8_standalone_reg_ok", standaloneSup.registerProcess(
            pGen1, 1L, ProcessSupervisor.ProcessKind.COMMAND, "gen1",
            (info, code) -> gen1CbFired.set(true)).accepted);

        // Advance generation to 2 before pGen1 exits
        authGen.set(2);
        pGen1.allowExit();
        Thread.sleep(150);
        assertTrue("8_stale_gen_callback_suppressed", !gen1CbFired.get());
        assertEq("8_standalone_active_0", 0, standaloneSup.getActiveCount());

        // Also verify RuntimeController.completePackageManagerOperation rejects stale generation
        assertTrue("8_start2", ctrl.beginStart().isSuccess());
        assertTrue("8_run2", ctrl.completeStart().isSuccess());
        assertTrue("8_begin_pkg_gen2", ctrl.beginPackageManagerOperation().isSuccess());
        RuntimeController.TransitionResult stalePkg = ctrl.completePackageManagerOperation(gen1, true);
        assertEq("8_stale_pkg_complete_rejected", RuntimeController.TransitionResult.Outcome.REJECTED, stalePkg.outcome);
        assertTrue("8_dpkg_still_in_progress", ctrl.getPersistedSnapshot().dpkg_in_progress);
        assertTrue("8_complete_pkg_gen2", ctrl.completePackageManagerOperation(ctrl.getGeneration(), true).isSuccess());
        assertTrue("8_dpkg_cleared_gen2", !ctrl.getPersistedSnapshot().dpkg_in_progress);
        assertTrue("8_stop2", ctrl.stopAndDrain(500).isSuccess());
    }

    // 14. Multiple package-manager operations cannot run simultaneously
    public static void testPackageManagerSerialization(File base) throws Exception {
        System.out.println("\n=== TEST 9: Package-Manager Operation Serialization ===");
        File dir = freshEnv(base, "ps_pkg_serial");
        RuntimeController ctrl = newController(dir);
        assertTrue("9_start", ctrl.beginStart().isSuccess());
        assertTrue("9_run", ctrl.completeStart().isSuccess());

        RuntimeController.TransitionResult pkg1 = ctrl.beginPackageManagerOperation();
        assertEq("9_first_pkg_ok", RuntimeController.TransitionResult.Outcome.TRANSITIONED, pkg1.outcome);
        assertTrue("9_dpkg_flag_true", ctrl.getPersistedSnapshot().dpkg_in_progress);

        // Second simultaneous package-manager op must be rejected
        RuntimeController.TransitionResult pkg2 = ctrl.beginPackageManagerOperation();
        assertEq("9_second_pkg_rejected", RuntimeController.TransitionResult.Outcome.REJECTED, pkg2.outcome);

        // Also ProcessSupervisor.registerProcess(..., PACKAGE_MANAGER) must reject while slot held
        Process p = spawnSleep(5);
        ProcessSupervisor.RegistrationResult rPkgProc = ctrl.getProcessSupervisor().registerProcess(
            p, ctrl.getGeneration(), ProcessSupervisor.ProcessKind.PACKAGE_MANAGER, "dpkg-2", null);
        assertTrue("9_pkg_proc_rejected_while_slot_held", !rPkgProc.accepted);
        p.destroyForcibly();
        p.waitFor(2, TimeUnit.SECONDS);

        assertTrue("9_complete_pkg1", ctrl.completePackageManagerOperation(ctrl.getGeneration(), true).isSuccess());
        assertTrue("9_dpkg_flag_false", !ctrl.getPersistedSnapshot().dpkg_in_progress);
        assertTrue("9_stop", ctrl.stopAndDrain(500).isSuccess());
    }

    // 15. Application/controller restart does not trust persisted PIDs
    public static void testRestartDoesNotTrustPersistedPids(File base) throws Exception {
        System.out.println("\n=== TEST 10: Controller Restart Does Not Trust Persisted PIDs ===");
        File dir = freshEnv(base, "ps_restart_pid");

        // Write a state.json from a crashed session with an arbitrary stale pid field
        File stateFile = new File(dir, "runtime/state.json");
        stateFile.getParentFile().mkdirs();
        String json = "{\n"
            + "  \"schema\": 2,\n"
            + "  \"rootfs_path\": \"" + new File(dir, "rootfs").getCanonicalPath() + "\",\n"
            + "  \"state\": \"RUNNING\",\n"
            + "  \"generation\": 4,\n"
            + "  \"pid\": 99999,\n"
            + "  \"recovery_required\": true,\n"
            + "  \"dpkg_in_progress\": true\n"
            + "}";
        writeRaw(stateFile, json);

        RuntimeController restarted = newController(dir);
        assertEq("10_boot_STOPPED", RuntimeState.State.STOPPED, restarted.getState());
        assertTrue("10_recovery_pending", restarted.isRecoveryPending());
        assertEq("10_supervisor_active_0", 0, restarted.getProcessSupervisor().getActiveCount());
        assertTrue("10_supervisor_pkg_not_active", !restarted.getProcessSupervisor().isPackageManagerActive());
        assertTrue("10_sentinel_preserved", new File(dir, "rootfs/sentinel.txt").exists());
    }

    public static void main(String[] args) throws Exception {
        File base = new File(args.length > 0 ? args[0] : "/data/local/tmp/ghostos_ps_test");
        deleteRec(base);
        base.mkdirs();

        testUniqueSessionIdsAndConcurrency(base);
        testDuplicateAndStaleGenRejection(base);
        testCompletionTrackingAndCleanup(base);
        testGracefulAndForcedTermination(base);
        testFailedTerminationHandling(base);
        testStoppingBlocksRegistrationAndShutdownWaits(base);
        testFailedRetainsLockWhileManagedProcessAlive(base);
        testOldGenCallbackCannotModifyNewGen(base);
        testPackageManagerSerialization(base);
        testRestartDoesNotTrustPersistedPids(base);

        deleteRec(base);
        System.out.println("\nPROCESS SUPERVISOR SUMMARY: passed=" + passed + " failed=" + failed);
        if (failed > 0) System.exit(1);
    }
}
