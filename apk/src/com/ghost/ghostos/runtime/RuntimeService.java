package com.ghost.ghostos.runtime;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.ByteArrayOutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Foreground service owning the active GhostOS Debian runtime lifecycle (Phase 1H.3.3).
 *
 * - Single lifecycle authority: RuntimeController.
 * - Single process registry: ProcessSupervisor (owned by RuntimeController).
 * - Non-exported; uses START_NOT_STICKY (never silently respawns in background after OS kill).
 * - Foreground type: specialUse (API 34+) with low-importance ongoing notification + Stop action.
 */
public final class RuntimeService extends Service {
    private static final String TAG = "GhostOS-RuntimeService";

    public static final String ACTION_START = "com.ghost.ghostos.runtime.action.START";
    public static final String ACTION_STOP = "com.ghost.ghostos.runtime.action.STOP";

    private static final String CHANNEL_ID = "ghostos_runtime_channel";
    private static final int NOTIFICATION_ID = 1001;

    public interface StateListener {
        void onRuntimeStateChanged(RuntimeState.State state, long generation, int activeProcs, String detail);
    }

    public interface CommandCallback {
        void onStarted(String sessionId);
        void onOutput(String chunk, boolean isStderr);
        void onCompleted(DebianRuntime.Result result, String error);
    }

    public interface ShellListener {
        void onShellStarted(String sessionId);
        void onShellOutput(String chunk);
        void onShellExited(int exitCode, String reason);
    }

    public final class LocalBinder extends Binder {
        public RuntimeService getService() {
            return RuntimeService.this;
        }
    }

    private final IBinder binder = new LocalBinder();
    private final CopyOnWriteArraySet<StateListener> listeners = new CopyOnWriteArraySet<>();
    private final CopyOnWriteArraySet<ShellListener> shellListeners = new CopyOnWriteArraySet<>();
    private final ExecutorService lifecycleExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ghostos-lifecycle");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService commandExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "ghostos-cmd");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService shellWriteExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ghostos-pty-write");
        t.setDaemon(true);
        return t;
    });

    private RuntimePaths paths;
    private RuntimeLog log;
    private RuntimeController controller;
    private ProotRuntime prootRuntime;
    private String lastDetail = "";

    private static final int MAX_SHELL_TRANSCRIPT_CHARS = 262144;
    private final Object shellLock = new Object();
    private final Object shellTranscriptLock = new Object();
    private final StringBuilder shellTranscript = new StringBuilder();
    private boolean shellTranscriptTruncated = false;
    private ProotLauncher.PtySession activeShellSession = null;
    private boolean shellStarting = false;

    @Override
    public void onCreate() {
        super.onCreate();
        paths = new RuntimePaths(this);
        log = new RuntimeLog(paths.logs);
        String prootSha = computeSha256(paths.proot);
        controller = RuntimeController.getInstance(this, prootSha);
        prootRuntime = new ProotRuntime(paths, log);
        createNotificationChannel();
        log.log("RuntimeService onCreate state=" + controller.getState());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        log.log("RuntimeService onStartCommand action=" + action);

        if (ACTION_STOP.equals(action)) {
            stopRuntimeAsync();
            return START_NOT_STICKY;
        }

        // Must enter foreground promptly when started via startForegroundService()
        enterForeground(buildNotification("Starting Debian runtime…"));
        if (ACTION_START.equals(action) || action == null) {
            startRuntimeAsync();
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        log.log("RuntimeService onDestroy state=" + (controller != null ? controller.getState() : "null"));
        if (controller != null) {
            RuntimeState.State st = controller.getState();
            if (st == RuntimeState.State.STARTING
                    || st == RuntimeState.State.RECOVERING
                    || st == RuntimeState.State.RUNNING) {
                controller.stopAndDrain(2000L);
            }
        }
        lifecycleExecutor.shutdownNow();
        commandExecutor.shutdownNow();
        shellWriteExecutor.shutdownNow();
        super.onDestroy();
    }

    public void addStateListener(StateListener listener) {
        if (listener != null) {
            listeners.add(listener);
            notifyListeners(lastDetail);
        }
    }

    public void removeStateListener(StateListener listener) {
        listeners.remove(listener);
    }

    public void addShellListener(ShellListener listener) {
        if (listener == null) return;
        synchronized (shellTranscriptLock) {
            if (!shellListeners.add(listener)) return;
            ProotLauncher.PtySession session;
            synchronized (shellLock) { session = activeShellSession; }
            if (session != null && session.process.isAlive()) {
                try { listener.onShellStarted(session.sessionId); } catch (Exception ignored) { }
            }
            if (shellTranscript.length() > 0) {
                String replay = (shellTranscriptTruncated
                    ? "[... earlier terminal output omitted ...]\n" : "") + shellTranscript;
                try { listener.onShellOutput(replay); } catch (Exception ignored) { }
            }
        }
    }

    public void removeShellListener(ShellListener listener) {
        shellListeners.remove(listener);
    }

    public boolean isShellActive() {
        synchronized (shellLock) {
            return activeShellSession != null && activeShellSession.process.isAlive();
        }
    }

    public void ensureShellSession(int rows, int cols) {
        synchronized (shellLock) {
            if ((activeShellSession != null && activeShellSession.process.isAlive()) || shellStarting) {
                return;
            }
            shellStarting = true;
        }

        commandExecutor.execute(() -> {
            ProotLauncher.PtySession session = null;
            try {
                RuntimeState.State st = controller.getState();
                if (st != RuntimeState.State.RUNNING) {
                    notifyShellExited(-1, "Runtime is " + st + " (must be RUNNING)");
                    return;
                }
                long gen = controller.getGeneration();
                session = prootRuntime.startInteractiveShell(
                    controller.getProcessSupervisor(),
                    gen,
                    rows > 0 ? rows : 28,
                    cols > 0 ? cols : 72,
                    (info, exitCode) -> {
                        synchronized (shellLock) {
                            if (activeShellSession != null && activeShellSession.sessionId.equals(info.sessionId)) {
                                activeShellSession.process.closeMaster();
                                activeShellSession = null;
                            }
                        }
                        updateNotification();
                        notifyListeners("Shell exited (code=" + exitCode + ")");
                        notifyShellExited(exitCode, "Shell exited (code=" + exitCode + ")");
                    }
                );

                synchronized (shellTranscriptLock) {
                    shellTranscript.setLength(0);
                    shellTranscriptTruncated = false;
                }
                synchronized (shellLock) {
                    activeShellSession = session;
                    shellStarting = false;
                }

                updateNotification();
                notifyListeners("Interactive shell active (" + session.sessionId + ")");
                for (ShellListener l : shellListeners) {
                    try { l.onShellStarted(session.sessionId); } catch (Exception ignored) { }
                }

                final ProotLauncher.PtySession readSession = session;
                Thread reader = new Thread(() -> readPtyLoop(readSession), "ghostos-pty-read-" + session.sessionId);
                reader.setDaemon(true);
                reader.start();
            } catch (Throwable t) {
                synchronized (shellLock) {
                    shellStarting = false;
                }
                String msg = t.getMessage() != null ? t.getMessage() : t.toString();
                log.log("ensureShellSession error: " + msg);
                notifyShellExited(-1, msg);
            } finally {
                synchronized (shellLock) {
                    if (session == null) {
                        shellStarting = false;
                    }
                }
            }
        });
    }

    private void readPtyLoop(ProotLauncher.PtySession session) {
        char[] buf = new char[4096];
        try (InputStreamReader reader = new InputStreamReader(session.process.getInputStream(), StandardCharsets.UTF_8)) {
            int n;
            while ((n = reader.read(buf)) > 0) {
                String chunk = new String(buf, 0, n);
                synchronized (shellTranscriptLock) {
                    synchronized (shellLock) {
                        if (activeShellSession != session) {
                            continue;
                        }
                    }
                    shellTranscript.append(chunk);
                    if (shellTranscript.length() > MAX_SHELL_TRANSCRIPT_CHARS) {
                        int excess = shellTranscript.length() - MAX_SHELL_TRANSCRIPT_CHARS;
                        int nextLine = shellTranscript.indexOf("\n", excess);
                        int remove = nextLine >= 0 ? nextLine + 1 : excess;
                        shellTranscript.delete(0, remove);
                        shellTranscriptTruncated = true;
                    }
                    for (ShellListener l : shellListeners) {
                        try { l.onShellOutput(chunk); } catch (Exception ignored) { }
                    }
                }
            }
        } catch (Exception e) {
            log.log("PTY read ended [" + session.sessionId + "]: " + e.getMessage());
        } finally {
            session.process.closeMaster();
        }
    }

    public void sendShellInput(String text) {
        if (text == null || text.isEmpty()) return;
        sendShellBytes(text.getBytes(StandardCharsets.UTF_8));
    }

    public void sendShellBytes(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return;
        final ProotLauncher.PtySession target;
        final byte[] payload = bytes.clone();
        synchronized (shellLock) {
            target = activeShellSession;
        }
        if (target == null) return;
        shellWriteExecutor.execute(() -> {
            synchronized (shellLock) {
                if (activeShellSession != target || !target.process.isAlive()) return;
            }
            try {
                OutputStream os = target.process.getOutputStream();
                os.write(payload);
                os.flush();
            } catch (Exception e) {
                log.log("PTY write error [" + target.sessionId + "]: " + e.getMessage());
            }
        });
    }

    public void resizeShell(int rows, int cols) {
        ProotLauncher.PtySession session;
        synchronized (shellLock) {
            session = activeShellSession;
        }
        if (session != null && session.process.isAlive()) {
            session.process.resize(rows, cols);
        }
    }

    private void notifyShellExited(int exitCode, String reason) {
        for (ShellListener l : shellListeners) {
            try { l.onShellExited(exitCode, reason); } catch (Exception ignored) { }
        }
    }

    public RuntimeController getController() {
        return controller;
    }

    public RuntimePaths getPaths() {
        return paths;
    }

    public RootfsProvisioner.ValidationReport validateRootfs() {
        return RootfsProvisioner.validateExisting(paths);
    }

    public void startRuntimeAsync() {
        lifecycleExecutor.execute(this::doStartRuntime);
    }

    public void stopRuntimeAsync() {
        lifecycleExecutor.execute(this::doStopRuntime);
    }

    public void resetFromFailedAsync() {
        lifecycleExecutor.execute(() -> {
            RuntimeController.TransitionResult res = controller.resetFromFailed();
            lastDetail = res.message;
            notifyListeners(res.message);
        });
    }

    /**
     * Executes a non-interactive guest command inside Debian via ProotRuntime + ProcessSupervisor.
     * Never executes host shell commands or external Intent extras.
     */
    public void executeGuestCommand(String[] argv, String description, CommandCallback callback) {
        if (argv == null || argv.length == 0) {
            if (callback != null) callback.onCompleted(null, "Empty command");
            return;
        }
        commandExecutor.execute(() -> {
            RuntimeState.State st = controller.getState();
            if (st != RuntimeState.State.RUNNING) {
                if (callback != null) {
                    callback.onCompleted(null, "Cannot execute command: runtime is " + st + " (must be RUNNING)");
                }
                return;
            }
            long gen = controller.getGeneration();
            try {
                ProotLauncher.OutputListener outListener = callback == null ? null : new ProotLauncher.OutputListener() {
                    @Override
                    public void onStdout(String chunk) {
                        callback.onOutput(chunk, false);
                    }

                    @Override
                    public void onStderr(String chunk) {
                        callback.onOutput(chunk, true);
                    }
                };
                DebianRuntime.Result res = prootRuntime.execGuestSupervised(
                    controller.getProcessSupervisor(),
                    gen,
                    ProcessSupervisor.ProcessKind.COMMAND,
                    description,
                    sessionId -> {
                        updateNotification();
                        notifyListeners("Running command " + sessionId);
                        if (callback != null) callback.onStarted(sessionId);
                    },
                    outListener,
                    argv
                );
                updateNotification();
                notifyListeners("Command finished (exit=" + res.exitCode + ")");
                if (callback != null) callback.onCompleted(res, null);
            } catch (Throwable t) {
                updateNotification();
                notifyListeners("Command error: " + t.getMessage());
                if (callback != null) callback.onCompleted(null, t.getMessage() != null ? t.getMessage() : t.toString());
            }
        });
    }

    public ProcessSupervisor.TerminationResult cancelCommand(String sessionId) {
        ProcessSupervisor.TerminationResult res = controller.getProcessSupervisor().terminateProcess(sessionId, 1000L);
        updateNotification();
        notifyListeners(res.message);
        return res;
    }

    private void doStartRuntime() {
        RuntimeState.State cur = controller.getState();
        if (cur == RuntimeState.State.RUNNING) {
            try {
                prepareGuestNetwork();
            } catch (IOException e) {
                log.log("Debian network config refresh failed: " + e.getMessage());
                notifyListeners("Debian is running; network config refresh failed: " + e.getMessage());
            }
            updateNotification();
            notifyListeners("Debian runtime already RUNNING");
            return;
        }

        // 1. Validate rootfs before starting
        RootfsProvisioner.ValidationReport vr = RootfsProvisioner.validateExisting(paths);
        if (!vr.isReady()) {
            lastDetail = vr.message;
            notifyListeners(vr.message);
            exitForegroundAndStop();
            return;
        }
        if (!prootRuntime.isReady()) {
            lastDetail = "PRoot native binaries not ready: " + prootRuntime.describe();
            notifyListeners(lastDetail);
            exitForegroundAndStop();
            return;
        }
        try {
            prepareGuestNetwork();
        } catch (IOException e) {
            lastDetail = "Failed to configure Debian IPv4/DNS settings: " + e.getMessage();
            log.log(lastDetail);
            notifyListeners(lastDetail);
            exitForegroundAndStop();
            return;
        }

        // 2. Acquire lock and transition STOPPED -> STARTING
        RuntimeController.TransitionResult startRes = controller.beginStart();
        if (startRes.outcome == RuntimeController.TransitionResult.Outcome.ALREADY_IN_STATE) {
            updateNotification();
            notifyListeners("Already RUNNING");
            return;
        }
        if (startRes.outcome == RuntimeController.TransitionResult.Outcome.ALREADY_IN_PROGRESS) {
            updateNotification();
            notifyListeners("Startup already in progress");
            return;
        }
        if (!startRes.isSuccess()) {
            lastDetail = startRes.message;
            notifyListeners(startRes.message);
            exitForegroundAndStop();
            return;
        }

        long gen = controller.getGeneration();
        updateNotification();
        notifyListeners("Starting Debian (gen=" + gen + ")…");

        // 3. Handle recovery state if previous run did not stop cleanly
        if (controller.isRecoveryPending()) {
            RuntimeController.TransitionResult recRes = controller.enterRecovering();
            if (!recRes.isSuccess()) {
                controller.fail("Failed to enter RECOVERING: " + recRes.message);
                lastDetail = controller.getLastError();
                notifyListeners(lastDetail);
                exitForegroundAndStop();
                return;
            }
            updateNotification();
            notifyListeners("Recovering runtime state (gen=" + gen + ")…");
        }

        // 4. Verify Debian guest execution via supervised readiness probe
        try {
            DebianRuntime.Result probe = prootRuntime.execGuestSupervised(
                controller.getProcessSupervisor(),
                gen,
                ProcessSupervisor.ProcessKind.COMMAND,
                "readiness-probe",
                null,
                "/bin/sh", "-c", "id -u && uname -m"
            );
            if (probe.exitCode != 0) {
                String err = "Guest readiness probe failed (exit=" + probe.exitCode + "): " + probe.stderr.trim();
                controller.fail(err);
                lastDetail = err;
                notifyListeners(err);
                exitForegroundAndStop();
                return;
            }
        } catch (Throwable t) {
            String err = "Guest readiness probe exception: " + t.getMessage();
            controller.fail(err);
            lastDetail = err;
            notifyListeners(err);
            exitForegroundAndStop();
            return;
        }

        // 5. Only now transition to RUNNING
        RuntimeController.TransitionResult runRes = controller.completeStart();
        if (!runRes.isSuccess()) {
            controller.fail("completeStart failed: " + runRes.message);
            lastDetail = runRes.message;
            notifyListeners(lastDetail);
            exitForegroundAndStop();
            return;
        }

        lastDetail = vr.message + " (gen=" + gen + ")";
        updateNotification();
        notifyListeners(lastDetail);
    }

    /**
     * Makes apt prefer IPv4 and points the guest resolver at the active Android
     * network's IPv4 DNS servers. If Android supplies none, retain a usable guest
     * resolver or seed the same public IPv4 resolvers used by the provisioned rootfs.
     */
    private void prepareGuestNetwork() throws IOException {
        File aptConfigDir = new File(paths.rootfs, "etc/apt/apt.conf.d");
        if (!aptConfigDir.isDirectory() && !aptConfigDir.mkdirs()) {
            throw new IOException("cannot create " + aptConfigDir.getAbsolutePath());
        }
        writeIfChanged(new File(aptConfigDir, "99force-ipv4"), "Acquire::ForceIPv4 \"true\";\n");
        writeIfChanged(new File(aptConfigDir, "99ghostos-https-ca"),
            "Acquire::https::CAInfo \"/etc/ssl/certs/ca-certificates.crt\";\n");
        preferHttpsForDebianMirrors();
        ensureGuestCaBundle();

        String dnsConfig = activeIpv4DnsConfig();
        if (dnsConfig == null) {
            File resolver = new File(paths.rootfs, "etc/resolv.conf");
            String current = resolver.isFile()
                ? new String(Files.readAllBytes(resolver.toPath()), StandardCharsets.UTF_8) : "";
            if (hasIpv4Nameserver(current)) return;
            dnsConfig = "nameserver 1.1.1.1\nnameserver 1.0.0.1\n";
        }
        writeIfChanged(new File(paths.rootfs, "etc/resolv.conf"), dnsConfig);
    }

    /**
     * Some Android networks block clear-text HTTP while allowing HTTPS. Keep the
     * configured Debian mirror and suites, but use its HTTPS endpoint so apt can
     * fetch package indexes on those networks.
     */
    private void preferHttpsForDebianMirrors() throws IOException {
        File aptDir = new File(paths.rootfs, "etc/apt");
        File sourcesList = new File(aptDir, "sources.list");
        upgradeDebianMirrorUris(sourcesList);
        File sourcesDir = new File(aptDir, "sources.list.d");
        File[] sourceFiles = sourcesDir.listFiles();
        if (sourceFiles == null) return;
        for (File sourceFile : sourceFiles) {
            if (sourceFile.isFile() && (sourceFile.getName().endsWith(".list")
                    || sourceFile.getName().endsWith(".sources"))) {
                upgradeDebianMirrorUris(sourceFile);
            }
        }
    }

    private static void upgradeDebianMirrorUris(File sourceFile) throws IOException {
        if (!sourceFile.isFile()) return;
        String content = new String(Files.readAllBytes(sourceFile.toPath()), StandardCharsets.UTF_8);
        String updated = content
            .replace("http://deb.debian.org/", "https://deb.debian.org/")
            .replace("http://security.debian.org/", "https://security.debian.org/");
        if (!updated.equals(content)) writeIfChanged(sourceFile, updated);
    }

    /** Seed apt's CA bundle from Android's trusted system roots for minimal rootfs builds. */
    private void ensureGuestCaBundle() throws IOException {
        File caBundle = new File(paths.rootfs, "etc/ssl/certs/ca-certificates.crt");
        boolean needBundle = !caBundle.isFile() || caBundle.length() == 0;

        File androidRoots = new File("/system/etc/security/cacerts");
        File[] certificates = androidRoots.listFiles((dir, name) -> name.endsWith(".0"));
        if (certificates == null || certificates.length == 0) {
            log.log("Android system CA roots unavailable; apt HTTPS may fail in this rootfs");
            return;
        }
        ByteArrayOutputStream bundle = new ByteArrayOutputStream();
        for (File certificate : certificates) {
            byte[] pem = Files.readAllBytes(certificate.toPath());
            bundle.write(pem);
            if (pem.length == 0 || pem[pem.length - 1] != '\n') bundle.write('\n');

            // Some TLS clients load hashed CApath entries instead of the bundle.
            File guestCert = new File(caBundle.getParentFile(), certificate.getName());
            if (!guestCert.isFile() || guestCert.length() == 0) {
                writeIfChanged(guestCert, new String(pem, StandardCharsets.US_ASCII));
            }
        }
        if (!needBundle) return;

        File parent = caBundle.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("cannot create " + parent.getAbsolutePath());
        }
        File temp = new File(parent, caBundle.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temp)) {
            bundle.writeTo(out);
            out.getFD().sync();
        }
        try {
            Files.move(temp.toPath(), caBundle.toPath(), StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp.toPath(), caBundle.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } finally {
            if (temp.exists()) temp.delete();
        }
        log.log("Seeded Debian CA bundle from Android system trust roots (" + certificates.length + " certs)");
    }

    private String activeIpv4DnsConfig() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (cm == null) return null;
        Network active = cm.getActiveNetwork();
        LinkProperties props = active != null ? cm.getLinkProperties(active) : null;
        if (props == null) return null;

        StringBuilder config = new StringBuilder();
        for (InetAddress address : props.getDnsServers()) {
            if (address instanceof Inet4Address) {
                config.append("nameserver ").append(address.getHostAddress()).append('\n');
            }
        }
        return config.length() > 0 ? config.toString() : null;
    }

    private static boolean hasIpv4Nameserver(String resolver) {
        if (resolver == null) return false;
        for (String line : resolver.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("nameserver ")) continue;
            String address = trimmed.substring("nameserver ".length()).trim();
            if (!address.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")) continue;
            String[] octets = address.split("\\.");
            boolean valid = true;
            for (String octet : octets) {
                int value;
                try {
                    value = Integer.parseInt(octet);
                } catch (NumberFormatException e) {
                    valid = false;
                    break;
                }
                if (value > 255) {
                    valid = false;
                    break;
                }
            }
            if (valid) return true;
        }
        return false;
    }

    private static void writeIfChanged(File target, String content) throws IOException {
        if (target.isFile()) {
            String existing = new String(Files.readAllBytes(target.toPath()), StandardCharsets.UTF_8);
            if (content.equals(existing)) return;
        }
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("cannot create " + parent.getAbsolutePath());
        }
        File temp = new File(parent, target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temp)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } finally {
            if (temp.exists()) temp.delete();
        }
    }

    private void doStopRuntime() {
        RuntimeState.State cur = controller.getState();
        if (cur == RuntimeState.State.STOPPED || cur == RuntimeState.State.FAILED) {
            lastDetail = "Runtime is " + cur;
            notifyListeners(lastDetail);
            exitForegroundAndStop();
            return;
        }

        updateNotification();
        notifyListeners("Stopping Debian runtime…");

        RuntimeController.TransitionResult stopRes = controller.stopAndDrain(5000L);
        lastDetail = stopRes.message;
        notifyListeners(stopRes.message);

        if (controller.getState() == RuntimeState.State.STOPPED
                || (controller.getState() == RuntimeState.State.FAILED && !controller.isLockHeld())) {
            exitForegroundAndStop();
        } else {
            // Keep foreground/notification alive if lock is still retained due to unstopped process
            updateNotification();
        }
    }

    private void enterForeground(Notification notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void exitForegroundAndStop() {
        if (Build.VERSION.SDK_INT >= 24) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
        stopSelf();
    }

    private void updateNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        RuntimeState.State st = controller.getState();
        int active = controller.getProcessSupervisor().getActiveCount();
        String text = "State: " + st + " | gen=" + controller.getGeneration() + " | active=" + active;
        nm.notify(NOTIFICATION_ID, buildNotification(text));
    }

    private Notification buildNotification(String text) {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent stopIntent = new Intent(this, RuntimeService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(
            this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("GhostOS Debian Runtime")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(new Notification.Action.Builder(null, "Stop", stopPi).build());
        return b.build();
    }

    private void createNotificationChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
            CHANNEL_ID, "GhostOS Runtime", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Status of the local Debian userspace runtime");
        nm.createNotificationChannel(ch);
    }

    private void notifyListeners(String detail) {
        if (controller == null) return;
        RuntimeState.State st = controller.getState();
        long gen = controller.getGeneration();
        int active = controller.getProcessSupervisor().getActiveCount();
        for (StateListener l : listeners) {
            try {
                l.onRuntimeStateChanged(st, gen, active, detail);
            } catch (Exception e) {
                Log.w(TAG, "Listener error: " + e.getMessage());
            }
        }
    }

    private String computeSha256(File f) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(Files.readAllBytes(f.toPath()));
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
