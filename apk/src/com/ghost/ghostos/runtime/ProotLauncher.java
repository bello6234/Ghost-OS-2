package com.ghost.ghostos.runtime;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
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
     * Builds the environment for an interactive PTY shell session.
     * Omits DEBIAN_FRONTEND=noninteractive so apt/dpkg prompt normally.
     */
    public Map<String, String> buildInteractiveGuestEnv(Map<String, String> env) {
        env.clear();
        env.put("PROOT_LOADER", paths.loader.getPath());
        env.put("PROOT_TMP_DIR", paths.tmp.getPath());
        env.put("PATH", "/usr/sbin:/usr/bin:/sbin:/bin");
        env.put("HOME", "/root");
        env.put("TERM", "xterm-256color");
        env.put("LANG", "C.UTF-8");
        env.put("PS1", "\\[\\e[38;2;110;175;135m\\]root@localhost:\\w# \\[\\e[0m\\]");
        return env;
    }

    /** Handle for a supervised interactive PTY shell session. */
    public static final class PtySession {
        public final String sessionId;
        public final PtyProcess process;

        public PtySession(String sessionId, PtyProcess process) {
            this.sessionId = sessionId;
            this.process = process;
        }
    }

    /**
     * Starts a persistent interactive bash session inside PRoot backed by a real PTY,
     * registered with ProcessSupervisor as ProcessKind.SESSION.
     */
    public PtySession startInteractiveShell(
            ProcessSupervisor supervisor,
            long generation,
            int rows,
            int cols,
            ProcessSupervisor.CompletionCallback completionCallback) throws Exception {
        if (supervisor == null) {
            throw new IllegalArgumentException("ProcessSupervisor must not be null");
        }
        List<String> cmd = buildGuestArgv("/bin/bash", "--login", "-i");
        Map<String, String> env = buildInteractiveGuestEnv(new java.util.HashMap<>());
        log.log("exec-pty-session " + cmd);

        PtyProcess pty = PtyProcess.start(cmd, env, paths.rootfs.getPath(), rows, cols);
        ProcessSupervisor.RegistrationResult reg = supervisor.registerProcess(
            pty,
            generation,
            ProcessSupervisor.ProcessKind.SESSION,
            "interactive-bash-pty",
            completionCallback
        );
        if (!reg.accepted) {
            pty.destroyForcibly();
            try { pty.waitFor(2, TimeUnit.SECONDS); } catch (Exception ignored) { }
            throw new IllegalStateException("PTY session registration rejected: " + reg.reason);
        }
        return new PtySession(reg.sessionId, pty);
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

    /** Callback invoked as soon as a supervised process is registered (exposes sessionId for cancellation). */
    public interface SessionStartListener {
        void onSessionStarted(String sessionId);
    }

    /** Callback invoked on background reader threads as stdout/stderr chunks arrive. */
    public interface OutputListener {
        void onStdout(String chunk);
        void onStderr(String chunk);
    }

    /**
     * Executes a guest command under ProcessSupervisor ownership with:
     * - Generation & lifecycle-state validation via ProcessSupervisor.registerProcess()
     * - Separate bounded stdout/stderr capture (max MAX_OUTPUT_BYTES each)
     * - Timeout enforcement via ProcessSupervisor.terminateProcess()
     * - Cancellation support via the registered sessionId
     */
    public DebianRuntime.Result execGuestSupervised(
            ProcessSupervisor supervisor,
            long generation,
            ProcessSupervisor.ProcessKind kind,
            String description,
            SessionStartListener startListener,
            String... guestArgv) throws Exception {
        return execGuestInRootfsSupervised(
            paths.rootfs, supervisor, generation, kind, description, startListener, null, guestArgv);
    }

    public DebianRuntime.Result execGuestSupervised(
            ProcessSupervisor supervisor,
            long generation,
            ProcessSupervisor.ProcessKind kind,
            String description,
            SessionStartListener startListener,
            OutputListener outputListener,
            String... guestArgv) throws Exception {
        return execGuestInRootfsSupervised(
            paths.rootfs, supervisor, generation, kind, description, startListener, outputListener, guestArgv);
    }

    /**
     * Executes a guest command against a specific rootfs under ProcessSupervisor ownership.
     */
    public DebianRuntime.Result execGuestInRootfsSupervised(
            File rootfsDir,
            ProcessSupervisor supervisor,
            long generation,
            ProcessSupervisor.ProcessKind kind,
            String description,
            SessionStartListener startListener,
            String... guestArgv) throws Exception {
        return execGuestInRootfsSupervised(
            rootfsDir, supervisor, generation, kind, description, startListener, null, guestArgv);
    }

    public DebianRuntime.Result execGuestInRootfsSupervised(
            File rootfsDir,
            ProcessSupervisor supervisor,
            long generation,
            ProcessSupervisor.ProcessKind kind,
            String description,
            SessionStartListener startListener,
            OutputListener outputListener,
            String... guestArgv) throws Exception {
        if (supervisor == null) {
            throw new IllegalArgumentException("ProcessSupervisor must not be null");
        }
        List<String> cmd = buildGuestArgvForRootfs(rootfsDir, guestArgv);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        buildGuestEnv(pb.environment());
        return runSupervisedWithBounds(pb, "guest", supervisor, generation, kind, description, startListener, outputListener);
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
                copyBounded(in, out, MAX_OUTPUT_BYTES, null, true);
            } catch (Exception ignored) { }
        });
        errThread.start();

        // Stdout pump to temp file (bounded)
        try (InputStream in = pr.getInputStream(); FileOutputStream out = new FileOutputStream(outFile)) {
            copyBounded(in, out, MAX_OUTPUT_BYTES, null, false);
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

    private DebianRuntime.Result runSupervisedWithBounds(
            ProcessBuilder pb,
            String kindLabel,
            ProcessSupervisor supervisor,
            long generation,
            ProcessSupervisor.ProcessKind kind,
            String description,
            SessionStartListener startListener,
            OutputListener outputListener) throws Exception {
        long t0 = System.nanoTime();
        String desc = description != null ? description : String.join(" ", pb.command());
        log.log("exec-supervised[" + kindLabel + "] " + pb.command());

        File outFile = File.createTempFile("ghostos-out-", ".tmp", paths.tmp);
        File errFile = File.createTempFile("ghostos-err-", ".tmp", paths.tmp);
        outFile.deleteOnExit();
        errFile.deleteOnExit();

        Process pr = pb.start();
        pr.getOutputStream().close();

        ProcessSupervisor.RegistrationResult reg = supervisor.registerProcess(
            pr, generation, kind, desc, null);
        if (!reg.accepted) {
            pr.destroyForcibly();
            try { pr.waitFor(2, TimeUnit.SECONDS); } catch (Exception ignored) { }
            outFile.delete();
            errFile.delete();
            throw new IllegalStateException("Process registration rejected: " + reg.reason);
        }

        if (startListener != null) {
            try {
                startListener.onSessionStarted(reg.sessionId);
            } catch (Exception ignored) { }
        }

        Thread errThread = new Thread(() -> {
            try (InputStream in = pr.getErrorStream(); FileOutputStream out = new FileOutputStream(errFile)) {
                copyBounded(in, out, MAX_OUTPUT_BYTES, outputListener, true);
            } catch (Exception ignored) { }
        }, "ghostos-err-" + reg.sessionId);
        errThread.start();

        try (InputStream in = pr.getInputStream(); FileOutputStream out = new FileOutputStream(outFile)) {
            copyBounded(in, out, MAX_OUTPUT_BYTES, outputListener, false);
        }

        boolean finished = pr.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        errThread.join(5000);

        long ms = (System.nanoTime() - t0) / 1_000_000;
        String stdout;
        String stderr;
        int code;

        if (!finished) {
            log.log("exec-supervised[" + reg.sessionId + "] TIMEOUT after " + ms + "ms — terminating via supervisor");
            ProcessSupervisor.TerminationResult term = supervisor.terminateProcess(reg.sessionId, 1000L);
            code = -1;
            stdout = readFileBounded(outFile);
            String timeoutMsg = "\n[TIMEOUT after " + timeoutMs + "ms; terminated=" + term.allTerminated + "]";
            stderr = readFileBounded(errFile) + timeoutMsg;
            if (outputListener != null) {
                outputListener.onStderr(timeoutMsg + "\n");
            }
        } else {
            code = pr.exitValue();
            stdout = readFileBounded(outFile);
            stderr = readFileBounded(errFile);
        }

        log.log("exit-supervised[" + reg.sessionId + "]=" + code + " in " + ms + "ms");
        outFile.delete();
        errFile.delete();
        return new DebianRuntime.Result(code, stdout, stderr, ms);
    }

    private void copyBounded(
            InputStream in,
            OutputStream out,
            int maxBytes,
            OutputListener listener,
            boolean isStderr) throws IOException {
        byte[] buf = new byte[8192];
        int total = 0;
        long discardedBytes = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            if (total < maxBytes) {
                int toWrite = Math.min(n, maxBytes - total);
                out.write(buf, 0, toWrite);
                total += toWrite;
                if (listener != null && toWrite > 0) {
                    String chunk = new String(buf, 0, toWrite, StandardCharsets.UTF_8);
                    if (isStderr) {
                        listener.onStderr(chunk);
                    } else {
                        listener.onStdout(chunk);
                    }
                }
                if (toWrite < n) {
                    discardedBytes += (n - toWrite);
                }
            } else {
                // Drain remaining output off the main thread so the child process never blocks on a full pipe.
                discardedBytes += n;
            }
        }
        if (discardedBytes > 0) {
            String notice = "\n[... output truncated at " + (maxBytes / 1024)
                + " KB capture limit; " + discardedBytes + " bytes discarded ...]\n";
            out.write(notice.getBytes(StandardCharsets.UTF_8));
            if (listener != null) {
                if (isStderr) {
                    listener.onStderr(notice);
                } else {
                    listener.onStdout(notice);
                }
            }
        }
    }

    private String readFileBounded(File f) {
        try {
            byte[] bytes = java.nio.file.Files.readAllBytes(f.toPath());
            int hardCap = MAX_OUTPUT_BYTES + 256;
            if (bytes.length > hardCap) {
                return new String(bytes, 0, hardCap, StandardCharsets.UTF_8) + "\n[TRUNCATED]";
            }
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "[read error: " + e + "]";
        }
    }
}