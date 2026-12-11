package com.ghost.ghostos.runtime;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;
import android.widget.Button;
import android.widget.LinearLayout;
import android.view.Gravity;
import android.content.Intent;
import android.util.Log;
import java.io.File;

/** Main launcher activity with visible UI. */
public class MainActivity extends Activity {
    private static final String TAG = "GhostOS-MainActivity";
    private TextView statusView;
    private TextView detailView;
    private Button testButton;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Log.i(TAG, "onCreate");

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setPadding(48, 48, 48, 48);

        TextView title = new TextView(this);
        title.setText("GhostOS Runtime");
        title.setTextSize(28);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, 0, 0, 32);
        root.addView(title);

        statusView = new TextView(this);
        statusView.setText("Initializing…");
        statusView.setTextSize(18);
        statusView.setGravity(Gravity.CENTER);
        statusView.setPadding(0, 0, 0, 16);
        root.addView(statusView);

        detailView = new TextView(this);
        detailView.setText("");
        detailView.setTextSize(14);
        detailView.setGravity(Gravity.CENTER);
        detailView.setLineSpacing(0, 1.3f);
        root.addView(detailView);

        testButton = new Button(this);
        testButton.setText("Run Self-Test");
        testButton.setEnabled(false);
        testButton.setOnClickListener(v -> runSelfTest());
        root.addView(testButton);

        setContentView(root);

        // Kick off initialization check
        new Thread(this::checkRuntime).start();
    }

    private void checkRuntime() {
        try {
            RuntimePaths paths = new RuntimePaths(this);
            RuntimeState state = new RuntimeState(this);

            // Acquire lock before proceeding
            if (!state.tryLock()) {
                runOnUiThread(() -> {
                    statusView.setText("Runtime Locked ✗");
                    detailView.setText("Another instance may be running (runtime.lock held).");
                });
                return;
            }

            // Validate state.json before initializing or starting
            RuntimeState.ValidationResult res = state.validate();
            if (res.status == RuntimeState.StateStatus.MISSING) {
                // First-run initialization only when state.json does not exist
                // Never touches or deletes an existing valid rootfs
                String prootSha256 = computeSha256(paths.proot);
                try {
                    state.initialize(this, prootSha256);
                } catch (Exception e) {
                    Log.e(TAG, "Failed to initialize state.json", e);
                    state.releaseLock();
                    runOnUiThread(() -> {
                        statusView.setText("Runtime Error ✗");
                        detailView.setText("Failed to initialize state: " + e);
                    });
                    return;
                }
                res = state.validate();
            }

            if (!res.isOk()) {
                state.releaseLock();
                final RuntimeState.ValidationResult finalRes = res;
                runOnUiThread(() -> {
                    switch (finalRes.status) {
                        case CORRUPTED:
                            statusView.setText("Runtime State Corrupted ✗");
                            detailView.setText(finalRes.message + "\n\nExisting rootfs was preserved and not modified.");
                            break;
                        case SCHEMA_MISMATCH:
                            statusView.setText("Runtime State Incompatible ✗");
                            detailView.setText(finalRes.message + "\n\nExisting rootfs was preserved.");
                            break;
                        case PATH_MISMATCH:
                            statusView.setText("Rootfs Path Mismatch ✗");
                            detailView.setText(finalRes.message + "\n\nRootfs path must not be relocated after link2symlink files exist.");
                            break;
                        default:
                            statusView.setText("Runtime State Error ✗");
                            detailView.setText(finalRes.message);
                            break;
                    }
                });
                return;
            }

            DebianRuntime rt = new ProotRuntime(paths, new RuntimeLog(paths.logs));
            boolean ready = rt.isReady();
            String desc = rt.describe();

            runOnUiThread(() -> {
                if (ready) {
                    statusView.setText("Runtime Ready ✓");
                    detailView.setText(desc + "\nRootfs: " + paths.rootfs.getAbsolutePath());
                    testButton.setEnabled(true);
                } else {
                    statusView.setText("Runtime Not Ready ✗");
                    detailView.setText(desc + "\nRootfs: " + paths.rootfs.getAbsolutePath() + "\n\nRootfs may need provisioning.");
                }
            });

            state.releaseLock();

            // Debug-only disposable rootfs test hook (requires FLAG_DEBUGGABLE + files/rootfs-test + files/runtime/run_1h2_test)
            boolean isDebuggable = (getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
            File testRootfs = new File(getFilesDir(), "rootfs-test");
            File testTrigger = new File(paths.stateDir, "run_1h2_test");
            if (isDebuggable && testRootfs.isDirectory() && testTrigger.exists()) {
                testTrigger.delete();
                runDisposableApkUidTest(paths, testRootfs);
            }
        } catch (Throwable t) {
            Log.e(TAG, "Runtime check failed", t);
            runOnUiThread(() -> {
                statusView.setText("Runtime Error ✗");
                detailView.setText(t.toString());
            });
        }
    }

    private void runSelfTest() {
        testButton.setEnabled(false);
        statusView.setText("Running Self-Test…");
        detailView.setText("");

        new Thread(() -> {
            RuntimePaths paths = new RuntimePaths(this);
            RuntimeState state = new RuntimeState(this);
            RuntimeLog log = new RuntimeLog(paths.logs);
            StringBuilder sb = new StringBuilder();
            try {
                if (!state.tryLock()) {
                    sb.append("LOCK FAILED: Could not acquire runtime.lock\n");
                } else {
                    String validationError = state.validateRootfsPath(this);
                    if (validationError != null) {
                        sb.append("VALIDATION FAILED: ").append(validationError).append("\n");
                    } else {
                        DebianRuntime rt = new ProotRuntime(paths, log);
                        sb.append(rt.describe()).append("\nready=").append(rt.isReady()).append("\n");
                        DebianRuntime.Result h = rt.execHost("/system/bin/toybox", "echo", "HOST_OK");
                        sb.append("host exit=").append(h.exitCode).append(" out=").append(h.stdout.trim()).append("\n");
                        if (rt.isReady()) {
                            String testCmd = "echo GUEST_OK; cat /etc/debian_version; cd /tmp; echo a>x; ln x y; stat -c '%i %h' x y; rm x y";
                            DebianRuntime.Result g = rt.execGuest("/bin/bash", "-c", testCmd);
                            sb.append("guest exit=").append(g.exitCode).append(" ms=").append(g.millis).append("\n").append(g.stdout).append(g.stderr);
                        }
                    }
                    state.releaseLock();
                }
            } catch (Throwable t) {
                sb.append("EXCEPTION ").append(t).append("\n");
                log.log("selftest exception " + t);
            }
            String result = sb.toString();
            try (java.io.FileWriter w = new java.io.FileWriter(new java.io.File(paths.logs, "selftest.txt"))) {
                w.write(result);
            } catch (Exception ignored) { }
            runOnUiThread(() -> {
                statusView.setText("Self-Test Complete");
                detailView.setText(result.length() > 2000 ? result.substring(0, 2000) + "…\n(full log in files/logs/selftest.txt)" : result);
                testButton.setEnabled(true);
            });
        }, "ghostos-selftest").start();
    }

    private void runDisposableApkUidTest(RuntimePaths paths, File testRootfs) {
        RuntimeLog log = new RuntimeLog(paths.logs);
        ProotLauncher launcher = new ProotLauncher(paths, log, 180_000L);
        StringBuilder sb = new StringBuilder();
        sb.append("=== Phase 1H.2 APK UID Disposable Rootfs Test ===\n");
        sb.append("uid=").append(android.os.Process.myUid()).append(" rootfs=").append(testRootfs.getAbsolutePath()).append("\n");
        String[][] cmds = {
            {"B1_binds", "ls -l /dev/null /dev/urandom /dev/ptmx; echo ok > /dev/null; head -c 8 /dev/urandom | wc -c; ls -ld /proc/self /proc/mounts /sys; head -n 3 /proc/mounts; ls /sys 2>&1 | head -n 3 || true"},
            {"B9_pts", "script -qc tty /dev/null"},
            {"B2_update", "apt-get -o Acquire::https::Verify-Peer=false update"},
            {"B3_install", "apt-get -o Acquire::https::Verify-Peer=false install -y vim-tiny && dpkg -s vim-tiny | grep -E '^(Package|Status|Version):' && vi --version | head -n 2"},
            {"B4_remove", "apt-get remove -y vim-tiny && dpkg -s vim-tiny | grep -E '^(Package|Status):'"},
            {"B5_purge", "apt-get purge -y vim-tiny && dpkg-query -W -f='${Status}\\n' vim-tiny || true"},
            {"B6_ms", "bash /root/ms.sh"},
            {"B7_audit", "dpkg --configure -a && dpkg --audit && grep -i 'posix_openpt\\|Can not write log\\|/dev/pts' /var/log/apt/term.log /var/log/apt/history.log || echo NO_PTS_OR_LOG_ERRORS"}
        };
        for (String[] c : cmds) {
            try {
                DebianRuntime.Result r = launcher.execGuestInRootfs(testRootfs, "/bin/bash", "-c", c[1]);
                sb.append("\n--- ").append(c[0]).append(" exit=").append(r.exitCode).append(" ms=").append(r.millis).append(" ---\n");
                sb.append(r.stdout);
                if (!r.stderr.isEmpty()) sb.append("[STDERR]\n").append(r.stderr);
            } catch (Exception e) {
                sb.append("\n--- ").append(c[0]).append(" EXCEPTION: ").append(e).append(" ---\n");
            }
        }
        try (java.io.FileWriter w = new java.io.FileWriter(new File(paths.logs, "1h2-apk-uid-test.txt"))) {
            w.write(sb.toString());
        } catch (Exception ignored) { }
    }

    private String computeSha256(File f) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] bytes = java.nio.file.Files.readAllBytes(f.toPath());
            md.update(bytes);
            byte[] digest = md.digest();
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "sha256-error";
        }
    }
}