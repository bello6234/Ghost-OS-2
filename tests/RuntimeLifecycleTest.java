package com.ghost.ghostos.runtime;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Phase 1H.3.1 focused test suite for RuntimeController and RuntimeState schema v2.
 * Uses disposable temporary directories only; never touches production rootfs or state.
 */
public class RuntimeLifecycleTest {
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

    public static void main(String[] args) throws Exception {
        File base = new File(args.length > 0 ? args[0] : "/data/local/tmp/ghostos_1h31_test");
        deleteRec(base);
        base.mkdirs();

        // 1. Valid happy-path lifecycle + monotonic generation + recovery_required + preservation
        File d1 = freshEnv(base, "happy");
        RuntimeController c1 = newController(d1);
        assertEq("1_init_state", RuntimeState.State.STOPPED, c1.getState());

        RuntimeController.TransitionResult r = c1.beginStart();
        assertTrue("1_beginStart_ok", r.isSuccess());
        assertEq("1_state_STARTING", RuntimeState.State.STARTING, c1.getState());
        assertEq("1_gen_1", 1L, c1.getGeneration());
        assertTrue("1_rec_req_true_in_STARTING", c1.getPersistedSnapshot().recovery_required);
        assertTrue("1_sentinel_preserved", new File(d1, "rootfs/sentinel.txt").exists());

        r = c1.completeStart();
        assertTrue("1_completeStart_ok", r.isSuccess());
        assertEq("1_state_RUNNING", RuntimeState.State.RUNNING, c1.getState());
        assertTrue("1_rec_req_true_in_RUNNING", c1.getPersistedSnapshot().recovery_required);

        r = c1.beginStop();
        assertTrue("1_beginStop_ok", r.isSuccess());
        assertEq("1_state_STOPPING", RuntimeState.State.STOPPING, c1.getState());

        r = c1.completeStop();
        assertTrue("1_completeStop_ok", r.isSuccess());
        assertEq("1_state_STOPPED", RuntimeState.State.STOPPED, c1.getState());
        assertTrue("1_rec_req_false_after_clean_stop", !c1.getPersistedSnapshot().recovery_required);
        assertTrue("1_last_stopped_set", c1.getPersistedSnapshot().last_stopped_at > 0);

        // Second generation
        assertTrue("1_gen2_start", c1.beginStart().isSuccess());
        assertEq("1_gen_2", 2L, c1.getGeneration());
        assertTrue("1_gen2_run", c1.completeStart().isSuccess());
        assertTrue("1_gen2_stop1", c1.beginStop().isSuccess());
        assertTrue("1_gen2_stop2", c1.completeStop().isSuccess());

        // 2. Invalid transitions rejected
        assertEq("2_reject_completeStart_from_STOPPED",
            RuntimeController.TransitionResult.Outcome.REJECTED, c1.completeStart().outcome);
        assertEq("2_reject_enterRecovering_from_STOPPED",
            RuntimeController.TransitionResult.Outcome.REJECTED, c1.enterRecovering().outcome);
        assertEq("2_reject_completeStop_from_STOPPED",
            RuntimeController.TransitionResult.Outcome.REJECTED, c1.completeStop().outcome);
        assertEq("2_reject_fail_from_STOPPED",
            RuntimeController.TransitionResult.Outcome.REJECTED, c1.fail("x").outcome);
        assertEq("2_reject_reset_from_STOPPED",
            RuntimeController.TransitionResult.Outcome.REJECTED, c1.resetFromFailed().outcome);
        assertEq("2_already_stopped",
            RuntimeController.TransitionResult.Outcome.ALREADY_IN_STATE, c1.beginStop().outcome);

        // 3. Simulated crash while RUNNING -> new controller -> RECOVERING path
        assertTrue("3_start", c1.beginStart().isSuccess());
        assertEq("3_gen_3", 3L, c1.getGeneration());
        assertTrue("3_run", c1.completeStart().isSuccess());
        // Simulate process death by releasing lock via a fresh state handle? On same process, close via state:
        // Re-create controller on a separate dir where state.json was left RUNNING (no lock held)
        File dCrash = freshEnv(base, "crash");
        RuntimeState sCrash = new RuntimeState(dCrash);
        sCrash.initialize("abc");
        RuntimeState.Data crashData = sCrash.read();
        crashData.state = RuntimeState.State.RUNNING.name();
        crashData.generation = 7L;
        crashData.recovery_required = true;
        sCrash.write(crashData);

        RuntimeController cCrash = newController(dCrash);
        assertEq("3_crash_boot_STOPPED", RuntimeState.State.STOPPED, cCrash.getState());
        assertTrue("3_crash_recovery_pending", cCrash.isRecoveryPending());
        assertTrue("3_crash_beginStart", cCrash.beginStart().isSuccess());
        assertEq("3_crash_gen_8", 8L, cCrash.getGeneration());
        assertEq("3_reject_skip_recovering",
            RuntimeController.TransitionResult.Outcome.REJECTED, cCrash.completeStart().outcome);
        assertTrue("3_enter_recovering", cCrash.enterRecovering().isSuccess());
        assertEq("3_state_RECOVERING", RuntimeState.State.RECOVERING, cCrash.getState());
        assertTrue("3_complete_from_recovering", cCrash.completeStart().isSuccess());
        assertEq("3_state_RUNNING_after_rec", RuntimeState.State.RUNNING, cCrash.getState());
        assertTrue("3_stop1", cCrash.beginStop().isSuccess());
        assertTrue("3_stop2", cCrash.completeStop().isSuccess());

        // 4. Failure reason persistence & resetFromFailed
        File dFail = freshEnv(base, "fail");
        RuntimeController cFail = newController(dFail);
        assertTrue("4_start", cFail.beginStart().isSuccess());
        assertTrue("4_fail", cFail.fail("probe timeout 10s").isSuccess());
        assertEq("4_state_FAILED", RuntimeState.State.FAILED, cFail.getState());
        assertEq("4_reason_persisted", "probe timeout 10s", new RuntimeState(dFail).read().failure_reason);
        assertEq("4_reject_start_from_FAILED",
            RuntimeController.TransitionResult.Outcome.REJECTED, cFail.beginStart().outcome);

        // New controller sees FAILED and failure_reason
        RuntimeController cFailReload = newController(dFail);
        assertEq("4_reload_FAILED", RuntimeState.State.FAILED, cFailReload.getState());
        assertEq("4_reload_reason", "probe timeout 10s", cFailReload.getLastError());
        assertTrue("4_reset_ok", cFailReload.resetFromFailed().isSuccess());
        assertEq("4_after_reset_STOPPED", RuntimeState.State.STOPPED, cFailReload.getState());
        assertEq("4_reason_cleared", "", cFailReload.getPersistedSnapshot().failure_reason);

        // 5. Concurrent start/stop serialization
        File dConc = freshEnv(base, "conc");
        RuntimeController cConc = newController(dConc);
        int threads = 8;
        CountDownLatch gate = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger transitionedCount = new AtomicInteger(0);
        AtomicInteger successCount = new AtomicInteger(0);
        for (int i = 0; i < threads; i++) {
            new Thread(() -> {
                try {
                    gate.await();
                    RuntimeController.TransitionResult res = cConc.beginStart();
                    if (res.outcome == RuntimeController.TransitionResult.Outcome.TRANSITIONED) {
                        transitionedCount.incrementAndGet();
                    }
                    if (res.isSuccess()) {
                        successCount.incrementAndGet();
                    }
                } catch (InterruptedException ignored) { }
                finally { done.countDown(); }
            }).start();
        }
        gate.countDown();
        done.await();
        assertEq("5_concurrent_start_single_transition", 1, transitionedCount.get());
        assertEq("5_concurrent_start_all_success_or_coalesced", threads, successCount.get());
        assertEq("5_concurrent_start_gen_1", 1L, cConc.getGeneration());
        assertTrue("5_conc_completeStart", cConc.completeStart().isSuccess());
        assertTrue("5_conc_stop1", cConc.beginStop().isSuccess());
        assertEq("5_conc_reject_start_while_STOPPING",
            RuntimeController.TransitionResult.Outcome.REJECTED, cConc.beginStart().outcome);
        assertTrue("5_conc_stop2", cConc.completeStop().isSuccess());

        // 6. Corrupted, unsupported schema, path mismatch, v1 compatibility, and atomic write failure
        File dCorrupt = freshEnv(base, "corrupt");
        writeRaw(new File(dCorrupt, "runtime/state.json"), "{\"schema\": 2, \"rootfs_path\":");
        RuntimeController cCorrupt = newController(dCorrupt);
        assertEq("6_corrupt_FAILED", RuntimeState.State.FAILED, cCorrupt.getState());
        assertEq("6_corrupt_reset_rejected",
            RuntimeController.TransitionResult.Outcome.REJECTED, cCorrupt.resetFromFailed().outcome);
        assertTrue("6_corrupt_sentinel_preserved", new File(dCorrupt, "rootfs/sentinel.txt").exists());

        // Invalid enum state
        File dBadEnum = freshEnv(base, "badenum");
        writeRaw(new File(dBadEnum, "runtime/state.json"),
            "{\"schema\": 2, \"rootfs_path\": \"" + new File(dBadEnum, "rootfs").getCanonicalPath() + "\", \"state\": \"BOGUS\"}");
        assertEq("6_bad_enum_CORRUPTED", RuntimeState.StateStatus.CORRUPTED, new RuntimeState(dBadEnum).validate().status);

        // Unsupported schema (0 and 99)
        File dSchema = freshEnv(base, "schema99");
        writeRaw(new File(dSchema, "runtime/state.json"),
            "{\"schema\": 99, \"rootfs_path\": \"" + new File(dSchema, "rootfs").getCanonicalPath() + "\", \"state\": \"STOPPED\"}");
        RuntimeController cSchema = newController(dSchema);
        assertEq("6_schema99_FAILED", RuntimeState.State.FAILED, cSchema.getState());
        assertEq("6_schema99_status", RuntimeState.StateStatus.SCHEMA_MISMATCH, new RuntimeState(dSchema).validate().status);
        assertEq("6_schema99_reset_rejected",
            RuntimeController.TransitionResult.Outcome.REJECTED, cSchema.resetFromFailed().outcome);

        // Schema v1 backward compatibility
        File dV1 = freshEnv(base, "v1compat");
        writeRaw(new File(dV1, "runtime/state.json"),
            "{\"schema\": 1, \"rootfs_path\": \"" + new File(dV1, "rootfs").getCanonicalPath() + "\", \"state\": \"STOPPED\"}");
        RuntimeController cV1 = newController(dV1);
        assertEq("6_v1_boot_STOPPED", RuntimeState.State.STOPPED, cV1.getState());
        assertTrue("6_v1_start_upgrades_to_v2", cV1.beginStart().isSuccess());
        assertEq("6_v1_upgraded_schema_2", 2, cV1.getPersistedSnapshot().schema);
        assertTrue("6_v1_run", cV1.completeStart().isSuccess());
        assertTrue("6_v1_stop1", cV1.beginStop().isSuccess());
        assertTrue("6_v1_stop2", cV1.completeStop().isSuccess());

        // Path mismatch
        File dMismatch = freshEnv(base, "mismatch");
        writeRaw(new File(dMismatch, "runtime/state.json"),
            "{\"schema\": 2, \"rootfs_path\": \"/tmp/wrong_rootfs_path\", \"state\": \"STOPPED\"}");
        RuntimeController cMismatch = newController(dMismatch);
        assertEq("6_mismatch_FAILED", RuntimeState.State.FAILED, cMismatch.getState());
        assertEq("6_mismatch_reset_rejected",
            RuntimeController.TransitionResult.Outcome.REJECTED, cMismatch.resetFromFailed().outcome);
        assertTrue("6_mismatch_sentinel_preserved", new File(dMismatch, "rootfs/sentinel.txt").exists());

        // Atomic write failure handling (make state.json a directory so renameTo fails)
        File dWriteFail = freshEnv(base, "writefail");
        RuntimeController cWf = newController(dWriteFail);
        assertTrue("6_wf_start", cWf.beginStart().isSuccess());
        File sf = new File(dWriteFail, "runtime/state.json");
        sf.delete();
        sf.mkdirs(); // now state.json is a directory
        RuntimeController.TransitionResult wfRes = cWf.completeStart();
        assertEq("6_wf_returns_FAILED", RuntimeController.TransitionResult.Outcome.FAILED, wfRes.outcome);
        assertEq("6_wf_io_error", RuntimeState.StateStatus.IO_ERROR, wfRes.validationStatus);
        assertEq("6_wf_state_unchanged_STARTING", RuntimeState.State.STARTING, cWf.getState());
        assertTrue("6_wf_tmp_cleaned", !new File(dWriteFail, "runtime/state.json.tmp").exists());
        sf.delete();

        deleteRec(base);
        System.out.println("SUMMARY: passed=" + passed + " failed=" + failed);
        if (failed > 0) System.exit(1);
    }
}
