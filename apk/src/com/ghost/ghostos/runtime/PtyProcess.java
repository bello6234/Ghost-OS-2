package com.ghost.ghostos.runtime;

import android.os.ParcelFileDescriptor;

import java.io.ByteArrayInputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * java.lang.Process implementation backed by a real Linux PTY (/dev/ptmx) via libghostpty.so.
 * Integrates directly with ProcessSupervisor for lifecycle, reaping, and termination.
 */
public final class PtyProcess extends Process {
    static {
        System.loadLibrary("ghostpty");
    }

    private final int pid;
    private final int masterFd;
    private final ParcelFileDescriptor pfd;
    private final InputStream inputStream;
    private final OutputStream outputStream;
    private final InputStream errorStream = new ByteArrayInputStream(new byte[0]);

    private final Object waitLock = new Object();
    private boolean hasExited = false;
    private int exitCode = -1;
    private boolean closed = false;

    private PtyProcess(int pid, int masterFd) {
        this.pid = pid;
        this.masterFd = masterFd;
        this.pfd = ParcelFileDescriptor.adoptFd(masterFd);
        this.inputStream = new FileInputStream(this.pfd.getFileDescriptor());
        this.outputStream = new FileOutputStream(this.pfd.getFileDescriptor());

        Thread waiter = new Thread(() -> {
            int code = waitForPid(pid);
            synchronized (waitLock) {
                exitCode = code;
                hasExited = true;
                waitLock.notifyAll();
            }
        }, "ghostos-pty-wait-" + pid);
        waiter.setDaemon(true);
        waiter.start();
    }

    public static PtyProcess start(
            List<String> command,
            Map<String, String> envMap,
            String cwd,
            int rows,
            int cols) throws IOException {
        if (command == null || command.isEmpty()) {
            throw new IllegalArgumentException("Command must not be empty");
        }
        String cmd = command.get(0);
        String[] argv = command.toArray(new String[0]);

        List<String> envList = new ArrayList<>();
        if (envMap != null) {
            for (Map.Entry<String, String> e : envMap.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    envList.add(e.getKey() + "=" + e.getValue());
                }
            }
        }
        String[] envp = envList.toArray(new String[0]);
        int[] pidOut = new int[1];

        int fd;
        try {
            fd = createSubprocess(cmd, cwd, argv, envp, pidOut, rows, cols);
        } catch (RuntimeException re) {
            throw new IOException("Failed to start PTY subprocess: " + re.getMessage(), re);
        }
        if (fd < 0 || pidOut[0] <= 0) {
            throw new IOException("Invalid PTY fd/pid returned: fd=" + fd + " pid=" + pidOut[0]);
        }
        return new PtyProcess(pidOut[0], fd);
    }

    public int getPid() {
        return pid;
    }

    public void resize(int rows, int cols) {
        synchronized (waitLock) {
            if (!closed && !hasExited) {
                setPtyWindowSize(masterFd, rows, cols);
            }
        }
    }

    public void closeMaster() {
        synchronized (waitLock) {
            if (!closed) {
                closed = true;
                try {
                    pfd.close();
                } catch (IOException ignored) { }
            }
        }
    }

    @Override
    public OutputStream getOutputStream() {
        return outputStream;
    }

    @Override
    public InputStream getInputStream() {
        return inputStream;
    }

    @Override
    public InputStream getErrorStream() {
        return errorStream;
    }

    @Override
    public int waitFor() throws InterruptedException {
        synchronized (waitLock) {
            while (!hasExited) {
                waitLock.wait();
            }
            return exitCode;
        }
    }

    @Override
    public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
        long timeoutMs = unit.toMillis(timeout);
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
        synchronized (waitLock) {
            while (!hasExited) {
                long rem = deadline - System.currentTimeMillis();
                if (rem <= 0L) {
                    return false;
                }
                waitLock.wait(rem);
            }
            return true;
        }
    }

    @Override
    public int exitValue() {
        synchronized (waitLock) {
            if (!hasExited) {
                throw new IllegalThreadStateException("Process " + pid + " has not exited");
            }
            return exitCode;
        }
    }

    @Override
    public boolean isAlive() {
        synchronized (waitLock) {
            return !hasExited;
        }
    }

    @Override
    public void destroy() {
        synchronized (waitLock) {
            if (!hasExited) {
                killProcess(pid, 15); // SIGTERM
            }
        }
    }

    @Override
    public Process destroyForcibly() {
        synchronized (waitLock) {
            if (!hasExited) {
                killProcess(pid, 9); // SIGKILL
            }
        }
        closeMaster();
        return this;
    }

    private static native int createSubprocess(
            String cmd,
            String cwd,
            String[] args,
            String[] envVars,
            int[] processIdArray,
            int rows,
            int cols);

    private static native void setPtyWindowSize(int fd, int rows, int cols);

    private static native int waitForPid(int pid);

    private static native void killProcess(int pid, int signal);

    private static native void closeFd(int fd);
}
