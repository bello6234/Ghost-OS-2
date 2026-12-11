package com.ghost.ghostos.runtime;

import android.app.Activity;
import android.os.Bundle;

/** No UI. Runs the runtime self-test in a worker thread; results go to filesDir/logs/{runtime.log,selftest.txt}.
 *  Not exported — internal use only. Accepts no external command input. */
public class DiagActivity extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        final RuntimePaths paths = new RuntimePaths(this);
        // Hardcoded self-test command only — no external input accepted
        final String testCmd = "echo GUEST_OK; cat /etc/debian_version; cd /tmp; echo a>x; ln x y; stat -c '%i %h' x y; rm x y";
        new Thread(() -> {
            RuntimeLog log = new RuntimeLog(paths.logs);
            StringBuilder sb = new StringBuilder();
            try {
                DebianRuntime rt = new ProotRuntime(paths, log);
                sb.append(rt.describe()).append("\nready=").append(rt.isReady()).append("\n");
                DebianRuntime.Result h = rt.execHost("/system/bin/toybox", "echo", "HOST_OK");
                sb.append("host exit=").append(h.exitCode).append(" out=").append(h.stdout.trim()).append("\n");
                if (rt.isReady()) {
                    DebianRuntime.Result g = rt.execGuest("/bin/bash", "-c", testCmd);
                    sb.append("guest exit=").append(g.exitCode).append(" ms=").append(g.millis).append("\n").append(g.stdout).append(g.stderr);
                }
            } catch (Throwable t) { sb.append("EXCEPTION ").append(t).append("\n"); log.log("selftest exception " + t); }
            try (java.io.FileWriter w = new java.io.FileWriter(new java.io.File(paths.logs, "selftest.txt"))) { w.write(sb.toString()); } catch (Exception ignored) { }
        }, "ghostos-selftest").start();
        if (!isFinishing()) {
            finish();
        }
    }

    @Override protected void onStart() {
        super.onStart();
        if (!isFinishing()) {
            finish();
        }
    }

    @Override protected void onResume() {
        if (!isFinishing()) {
            finish();
        }
        super.onResume();
    }
}
