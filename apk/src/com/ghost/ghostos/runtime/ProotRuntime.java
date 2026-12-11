package com.ghost.ghostos.runtime;

import java.io.File;
import java.util.Map;

/** DebianRuntime backed by PRoot 5.1.107.104 with --link2symlink (-l).
 *  Delegates launch configuration and execution to ProotLauncher. */
public final class ProotRuntime implements DebianRuntime {
    private final RuntimePaths p;
    private final RuntimeLog log;
    private final ProotLauncher launcher;

    public ProotRuntime(RuntimePaths p, RuntimeLog log) {
        this.p = p;
        this.log = log;
        this.launcher = new ProotLauncher(p, log);
    }

    @Override public boolean isReady() {
        return p.proot.canExecute() && p.loader.exists() && new File(p.rootfs, "bin").exists();
    }
    @Override public String describe() {
        return "proot=" + p.proot + " loader=" + p.loader + " rootfs=" + p.rootfs;
    }

    @Override public Result execHost(String... argv) throws Exception {
        return launcher.execHost(argv);
    }

    @Override public Result execGuest(String... argv) throws Exception {
        return launcher.execGuest(argv);
    }

    /** Supervised guest execution registered with ProcessSupervisor under the active generation. */
    public Result execGuestSupervised(
            ProcessSupervisor supervisor,
            long generation,
            ProcessSupervisor.ProcessKind kind,
            String description,
            ProotLauncher.SessionStartListener startListener,
            String... argv) throws Exception {
        return launcher.execGuestSupervised(supervisor, generation, kind, description, startListener, null, argv);
    }

    /** Supervised guest execution with streaming stdout/stderr callbacks. */
    public Result execGuestSupervised(
            ProcessSupervisor supervisor,
            long generation,
            ProcessSupervisor.ProcessKind kind,
            String description,
            ProotLauncher.SessionStartListener startListener,
            ProotLauncher.OutputListener outputListener,
            String... argv) throws Exception {
        return launcher.execGuestSupervised(supervisor, generation, kind, description, startListener, outputListener, argv);
    }

    /** Starts a persistent interactive PTY shell session under ProcessSupervisor. */
    public ProotLauncher.PtySession startInteractiveShell(
            ProcessSupervisor supervisor,
            long generation,
            int rows,
            int cols,
            ProcessSupervisor.CompletionCallback completionCallback) throws Exception {
        return launcher.startInteractiveShell(supervisor, generation, rows, cols, completionCallback);
    }
}
