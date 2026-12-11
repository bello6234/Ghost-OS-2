package android.content;

import android.content.pm.ApplicationInfo;
import java.io.File;

public class Context {
    private File filesDir;
    private ApplicationInfo applicationInfo;

    public Context() {
        this.filesDir = new File("/tmp/ghostos_test");
        this.applicationInfo = new ApplicationInfo();
    }

    public Context(File filesDir) {
        this.filesDir = filesDir;
        this.applicationInfo = new ApplicationInfo();
    }

    public File getFilesDir() {
        return filesDir;
    }

    public ApplicationInfo getApplicationInfo() {
        return applicationInfo;
    }
}