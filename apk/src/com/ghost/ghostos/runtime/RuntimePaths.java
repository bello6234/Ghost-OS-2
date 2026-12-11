package com.ghost.ghostos.runtime;

import android.content.Context;
import java.io.File;

/** All state lives in the app's private storage: no Termux paths. */
public final class RuntimePaths {
    public final File proot;      // libproot.so in nativeLibraryDir (only place an app may exec from on API 29+)
    public final File loader;     // libproot-loader.so
    public final File rootfs;     // filesDir/rootfs
    public final File tmp;        // filesDir/tmp
    public final File logs;       // filesDir/logs
    // RuntimeState paths
    public final File stateDir;   // filesDir/runtime
    public final File stateFile;  // filesDir/runtime/state.json
    public final File lockFile;   // filesDir/runtime/runtime.lock

    public RuntimePaths(Context c) {
        File lib = new File(c.getApplicationInfo().nativeLibraryDir);
        proot = new File(lib, "libproot.so");
        loader = new File(lib, "libproot-loader.so");
        File filesDir = c.getFilesDir();
        rootfs = new File(filesDir, "rootfs");
        tmp = new File(filesDir, "tmp");
        logs = new File(filesDir, "logs");
        stateDir = new File(filesDir, "runtime");
        stateFile = new File(stateDir, "state.json");
        lockFile = new File(stateDir, "runtime.lock");
        tmp.mkdirs(); logs.mkdirs(); stateDir.mkdirs();
    }
}
