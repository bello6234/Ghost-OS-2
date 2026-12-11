package com.ghost.ghostos.runtime;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Centralized PRoot launch configuration and execution.
 * Single source of truth for argv/env, bounded output, timeouts, and process cleanup.
 */
public final class ProotLauncher {
    private static final String TAG = "GhostOS-ProotLauncher";

    // Default execution timeout (ms)
    public static final long DEFAULT_TIMEOUT_MS = 120_000L;
    // Maximum output capture (bytes) — 1 MB
    public static final int MAX_OUTPUT_BYTES = 1_048_576;

    private final RuntimePaths paths;
    private final RuntimeLog log;
    private final long timeoutMs;

    public ProotLauncher(RuntimePaths paths, RuntimeLog log) {
        this(paths, log, DEFAULT_TIMEOUT_MS);
    }

    public ProotLauncher(RuntimePaths paths, RuntimeLog log, long timeoutMs) {
        this.paths = paths;
        this.log = log;
        this.timeoutMs = timeoutMs;
    }

    /**
     * Builds the base PRoot argv for guest execution.
     * Phase 1H.2 flags:
     *   -l        --link2symlink
     *   -0        --no-syscalls (seccomp disabled)
     *   -r <rootfs>
     *   -w /root  --working-directory
     *   --kill-on-exit  (ensures child reaping on PRoot exit)
     *   -b /dev -b /proc -b /sys  (guest filesystem binds)
     */
    public List<String> buildGuestArgv(String... guestArgv) {
        return buildGuestArgvForRootfs(paths.rootfs, guestArgv);
    }

    /**
     * Builds PRoot argv targeting a specific rootfs directory (e.g. disposable test rootfs).
     */
    public List<String> buildGuestArgvForRootfs(File rootfsDir, String... guestArgv) {
        List<String> cmd = new ArrayList<>();
        cmd.add(paths.proot.getPath());
        cmd.add("-l");
        cmd.add("-0");
        cmd.add("-r"); cmd.add(rootfsDir.getPath());
        cmd.add("-w"); cmd.add("/root");
        cmd.add("--kill-on-exit");
        cmd.add("-b"); cmd.add("/dev");
        cmd.add("-b"); cmd.add("/proc");
        cmd.add("-b"); cmd.add("/sys");
        for (String a : guestArgv) cmd.add(a);
        return cmd;
    }

    /**
     * Builds the environment for guest execution.
     * Never inherits host environment.
     */
    public Map<String, String> buildGuestEnv(Map<String, String> env) {
        env.clear();
        env.put("PROOT_LOADER", paths.loader.getPath());
        env.put("PROOT_TMP_DIR", paths.tmp.getPath());
        env.put("PATH", "/usr/sbin:/usr/bin:/sbin:/bin");
        env.put("HOME", "/root");
        env.put("TERM", "xterm");
        env.put("LANG", "C.UTF-8");
        env.put("DEBIAN_FRONTEND", "noninteractive");
        return env;
    }

    /**
     * Executes a guest command with bounded output and timeout.
     * Output is streamed to a temporary file to avoid unbounded memory growth.
     */
    public DebianRuntime.Result execGuest(String... guestArgv) throws Exception {
        return execGuestInRootfs(paths.rootfs, guestArgv);
    }

    /**
     * Executes a guest command against a specified rootfs directory.
     */
    public DebianRuntime.Result execGuestInRootfs(File rootfsDir, String... guestArgv) throws Exception {
        List<String> cmd = buildGuestArgvForRootfs(rootfsDir, guestArgv);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        buildGuestEnv(pb.environment());
        return runWithBounds(pb, "guest");
    }

    /**
     * Executes a host command (no PRoot wrapping).
     */
    public DebianRuntime.Result execHost(String... hostArgv) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(hostArgv);
        // Host commands inherit minimal env — caller can customize if needed
        return runWithBounds(pb, "host");
    }

    /**
     * Runs a ProcessBuilder with:
     * - Bounded output capture (max MAX_OUTPUT_BYTES each for stdout/stderr)
     * - Timeout enforcement
     * - Guaranteed process cleanup on timeout or exception
     */
    private DebianRuntime.Result runWithBounds(ProcessBuilder pb, String kind) throws Exception {
        long t0 = System.nanoTime();
        log.log("exec[" + kind + "] " + pb.command());

        // Use a temp file for bounded stdout capture
        File outFile = File.createTempFile("ghostos-out-", ".tmp", paths.tmp);
        File errFile = File.createTempFile("ghostos-err-", ".tmp", paths.tmp);
        outFile.deleteOnExit();
        errFile.deleteOnExit();

        Process pr = pb.start();
        pr.getOutputStream().close(); // no stdin

        // Stderr pump to temp file (bounded)
        Thread errThread = new Thread(() -> {
            try (InputStream in = pr.getErrorStream(); FileOutputStream out = new FileOutputStream(errFile)) {
                copyBounded(in, out, MAX_OUTPUT_BYTES);
            } catch (Exception ignored) { }
        });
        errThread.start();

        // Stdout pump to temp file (bounded)
        try (InputStream in = pr.getInputStream(); FileOutputStream out = new FileOutputStream(outFile)) {
            copyBounded(in, out, MAX_OUTPUT_BYTES);
        }

        // Wait with timeout
        boolean finished = pr.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        errThread.join(5000); // give err thread a moment

        long ms = (System.nanoTime() - t0) / 1_000_000;

        String stdout, stderr;
        int code;

        if (!finished) {
            // Timeout — destroy forcibly and reap
            log.log("exec[" + kind + "] TIMEOUT after " + ms + "ms — destroying process");
            pr.destroyForcibly();
            try { pr.waitFor(5, TimeUnit.SECONDS); } catch (Exception ignored) { }
            code = -1; // sentinel for timeout
            stdout = readFileBounded(outFile);
            stderr = readFileBounded(errFile) + "\n[TIMEOUT after " + timeoutMs + "ms]";
        } else {
            code = pr.exitValue();
            stdout = readFileBounded(outFile);
            stderr = readFileBounded(errFile);
        }

        log.log("exit[" + kind + "]=" + code + " in " + ms + "ms stderr=" + (stderr.length() > 200 ? stderr.substring(0, 200) + "…" : stderr));

        // Cleanup temp files
        outFile.delete();
        errFile.delete();

        return new DebianRuntime.Result(code, stdout, stderr, ms);
    }

    private void copyBounded(InputStream in, OutputStream out, int maxBytes) throws IOException {
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            if (total + n > maxBytes) {
                out.write(buf, 0, maxBytes - total);
                break;
            }
            out.write(buf, 0, n);
            total += n;
        }
    }

    private String readFileBounded(File f) {
        try {
            byte[] bytes = java.nio.file.Files.readAllBytes(f.toPath());
            if (bytes.length > MAX_OUTPUT_BYTES) {
                // Should not happen due to bounded write, but guard anyway
                byte[] truncated = new byte[MAX_OUTPUT_BYTES];
                System.arraycopy(bytes, 0, truncated, 0, MAX_OUTPUT_BYTES);
                return new String(truncated, "UTF-8") + "\n[TRUNCATED]";
            }
            return new String(bytes, "UTF-8");
        } catch (Exception e) {
            return "[read error: " + e + "]";
        }
    }
}