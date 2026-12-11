package com.ghost.ghostos.runtime;

import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public final class RuntimeLog {
    private final File file;
    public RuntimeLog(File dir) { file = new File(dir, "runtime.log"); }
    public synchronized void log(String msg) {
        try (FileWriter w = new FileWriter(file, true)) {
            w.write(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date()) + " " + msg + "\n");
        } catch (Exception ignored) { }
    }
}
