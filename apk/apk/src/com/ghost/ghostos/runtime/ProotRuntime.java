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
}
