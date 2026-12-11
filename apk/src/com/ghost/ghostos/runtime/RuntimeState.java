package com.ghost.ghostos.runtime;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.SyncFailedException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

/**
 * Persistent runtime state with file locking, atomic persistence, and rootfs path validation.
 * Schema version 2 (backward-compatible read of schema v1).
 *
 * Never persists or trusts a host PID across Android process restarts.
 */
public final class RuntimeState {
    private static final String TAG = "GhostOS-RuntimeState";
    public static final int SCHEMA_VERSION = 2;
    public static final int MIN_SUPPORTED_SCHEMA = 1;

    public final File filesDir;
    public final File stateDir;
    public final File stateFile;
    public final File lockFile;

    private FileLock lock = null;
    private RandomAccessFile lockRaf = null;

    public RuntimeState(Context c) {
        this(c.getFilesDir());
    }

    public RuntimeState(File filesDir) {
        this.filesDir = filesDir;
        stateDir = new File(filesDir, "runtime");
        stateFile = new File(stateDir, "state.json");
        lockFile = new File(stateDir, "runtime.lock");
        stateDir.mkdirs();
    }

    /** Attempts to acquire exclusive lock. Returns true if acquired. */
    public synchronized boolean tryLock() {
        if (isLocked()) return true;
        try {
            stateDir.mkdirs();
            lockRaf = new RandomAccessFile(lockFile, "rw");
            FileChannel ch = lockRaf.getChannel();
            lock = ch.tryLock();
            if (lock != null && lock.isValid()) {
                return true;
            }
            releaseLock();
            return false;
        } catch (Exception e) {
            Log.e(TAG, "Lock acquisition failed", e);
            releaseLock();
            return false;
        }
    }

    /** Returns true if this RuntimeState currently holds a valid FileLock. */
    public synchronized boolean isLocked() {
        return lock != null && lock.isValid();
    }

    /** Releases the lock if held. Never deletes runtime.lock. */
    public synchronized void releaseLock() {
        try { if (lock != null) lock.release(); } catch (Exception ignored) { }
        try { if (lockRaf != null) lockRaf.close(); } catch (Exception ignored) { }
        lock = null;
        lockRaf = null;
    }

    /** Runtime lifecycle states. */
    public enum State {
        STOPPED,
        STARTING,
        RECOVERING,
        RUNNING,
        STOPPING,
        FAILED
    }

    /** Validation status for state.json. */
    public enum StateStatus {
        OK,
        MISSING,
        CORRUPTED,
        SCHEMA_MISMATCH,
        PATH_MISMATCH,
        IO_ERROR
    }

    /** Detailed result of state validation. */
    public static final class ValidationResult {
        public final StateStatus status;
        public final String message;
        public final Data data;

        public ValidationResult(StateStatus status, String message, Data data) {
            this.status = status;
            this.message = message;
            this.data = data;
        }

        public boolean isOk() { return status == StateStatus.OK; }
    }

    /** Data model for state.json (schema v2). */
    public static class Data {
        public int schema = SCHEMA_VERSION;
        public int rootfs_version = 1;
        public String rootfs_path = "";
        public long created_at = 0L;
        public String proot_sha256 = "";
        public String state = State.STOPPED.name();
        public long generation = 0L;
        public long last_started_at = 0L;
        public long last_stopped_at = 0L;
        public String failure_reason = "";
        public boolean recovery_required = false;
        public boolean dpkg_in_progress = false;

        public Data copy() {
            Data c = new Data();
            c.schema = this.schema;
            c.rootfs_version = this.rootfs_version;
            c.rootfs_path = this.rootfs_path;
            c.created_at = this.created_at;
            c.proot_sha256 = this.proot_sha256;
            c.state = this.state;
            c.generation = this.generation;
            c.last_started_at = this.last_started_at;
            c.last_stopped_at = this.last_stopped_at;
            c.failure_reason = this.failure_reason;
            c.recovery_required = this.recovery_required;
            c.dpkg_in_progress = this.dpkg_in_progress;
            return c;
        }
    }

    /** Reads and parses state.json. Returns null if missing, empty, or corrupted. */
    public Data read() {
        if (!stateFile.exists() || !stateFile.isFile() || stateFile.length() == 0) return null;
        try (FileInputStream fis = new FileInputStream(stateFile)) {
            byte[] bytes = new byte[(int) stateFile.length()];
            int read = fis.read(bytes);
            if (read <= 0) return null;
            String json = new String(bytes, 0, read, StandardCharsets.UTF_8);
            return parseJsonStrict(json);
        } catch (Exception e) {
            Log.e(TAG, "Failed to read state.json", e);
            return null;
        }
    }

    /** Writes state.json atomically via state.json.tmp + sync + rename + dir sync. */
    public synchronized void write(Data d) throws IOException {
        write(d, -1L);
    }

    /**
     * Writes state.json atomically with generation protection:
     * - If expectedOnDiskGeneration >= 0 and state.json exists, rejects if on-disk generation != expectedOnDiskGeneration.
     * - Always rejects if d.generation < on-disk generation (monotonicity guard).
     * - Synchronizes staged temp file (handling SyncFailedException separately without swallowing arbitrary IOException).
     * - Atomically renames state.json.tmp -> state.json, preserving previous state.json on failure.
     * - Synchronizes containing directory on supported Android/Linux filesystems (API 26+).
     */
    public synchronized void write(Data d, long expectedOnDiskGeneration) throws IOException {
        if (d == null) throw new IllegalArgumentException("Data must not be null");
        stateDir.mkdirs();

        if (stateFile.exists() && stateFile.isFile() && stateFile.length() > 0) {
            Data disk = read();
            if (disk != null) {
                if (expectedOnDiskGeneration >= 0 && disk.generation != expectedOnDiskGeneration) {
                    throw new IOException("Stale generation write rejected: expected on-disk generation "
                        + expectedOnDiskGeneration + " but found " + disk.generation);
                }
                if (d.generation < disk.generation) {
                    throw new IOException("Monotonic generation violation: attempted generation "
                        + d.generation + " < on-disk generation " + disk.generation);
                }
            }
        }

        File tmp = new File(stateDir, "state.json.tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(toJson(d).getBytes(StandardCharsets.UTF_8));
            fos.flush();
            try {
                fos.getFD().sync();
            } catch (SyncFailedException sfe) {
                // Limitation: some virtual/FUSE filesystems do not support fsync on regular files.
                Log.w(TAG, "FileDescriptor.sync() unsupported on staged state.json.tmp: " + sfe.getMessage());
            }
        } catch (IOException e) {
            tmp.delete();
            throw e;
        }
        if (stateFile.isDirectory()) {
            tmp.delete();
            throw new IOException("state.json target is a directory");
        }
        if (!tmp.renameTo(stateFile)) {
            tmp.delete();
            throw new IOException("Failed to rename state.json.tmp to state.json");
        }
        syncDirectory(stateDir);
    }

    /**
     * Best-effort directory fsync after atomic rename.
     * Limitation: some filesystems or SELinux/sandbox mounts may reject O_RDONLY directory fsync.
     */
    private void syncDirectory(File dir) {
        try (FileChannel dirChannel = FileChannel.open(dir.toPath(), StandardOpenOption.READ)) {
            dirChannel.force(true);
        } catch (IOException e) {
            Log.w(TAG, "Directory fsync unsupported or failed for " + dir.getAbsolutePath() + ": " + e.getMessage());
        }
    }

    /**
     * Validates state.json and rootfs_path, distinguishing:
     * - MISSING (first run)
     * - CORRUPTED (malformed/truncated JSON, invalid state enum, or missing required fields)
     * - SCHEMA_MISMATCH (unsupported schema version)
     * - PATH_MISMATCH (canonical rootfs_path differs from expected filesDir/rootfs)
     * - IO_ERROR (unreadable file or path canonicalization failure)
     */
    public ValidationResult validate() {
        if (!stateFile.exists()) {
            return new ValidationResult(StateStatus.MISSING, "state.json not found — first run", null);
        }
        if (!stateFile.isFile() || stateFile.length() == 0) {
            return new ValidationResult(StateStatus.CORRUPTED, "state.json is empty or not a regular file", null);
        }
        String json;
        try (FileInputStream fis = new FileInputStream(stateFile)) {
            byte[] bytes = new byte[(int) stateFile.length()];
            int read = fis.read(bytes);
            if (read <= 0) {
                return new ValidationResult(StateStatus.CORRUPTED, "state.json could not be read (0 bytes)", null);
            }
            json = new String(bytes, 0, read, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return new ValidationResult(StateStatus.IO_ERROR, "Failed to read state.json: " + e.getMessage(), null);
        }

        Data d = parseJsonStrict(json);
        if (d == null) {
            return new ValidationResult(StateStatus.CORRUPTED, "state.json is malformed or missing required fields", null);
        }
        if (d.schema < MIN_SUPPORTED_SCHEMA || d.schema > SCHEMA_VERSION) {
            return new ValidationResult(StateStatus.SCHEMA_MISMATCH,
                "Unsupported state schema version: " + d.schema + " (supported: " + MIN_SUPPORTED_SCHEMA + ".." + SCHEMA_VERSION + ")", d);
        }
        File expected = new File(filesDir, "rootfs");
        String expectedCanon;
        try {
            expectedCanon = expected.getCanonicalPath();
        } catch (IOException e) {
            return new ValidationResult(StateStatus.IO_ERROR, "Cannot canonicalize expected rootfs path: " + e.getMessage(), d);
        }
        if (d.rootfs_path == null || d.rootfs_path.isEmpty()) {
            return new ValidationResult(StateStatus.CORRUPTED, "state.json missing rootfs_path", d);
        }
        String recordedCanon;
        try {
            recordedCanon = new File(d.rootfs_path).getCanonicalPath();
        } catch (IOException e) {
            return new ValidationResult(StateStatus.IO_ERROR, "Cannot canonicalize recorded rootfs_path: " + e.getMessage(), d);
        }
        if (!expectedCanon.equals(recordedCanon)) {
            return new ValidationResult(StateStatus.PATH_MISMATCH,
                "Rootfs path mismatch: expected " + expectedCanon + " but state.json has " + recordedCanon, d);
        }
        return new ValidationResult(StateStatus.OK, "OK", d);
    }

    /** Validates that the recorded rootfs_path matches the canonical expected path.
     *  Returns null if valid, or an error message if invalid/mismatched. */
    public String validateRootfsPath(Context c) {
        ValidationResult res = validate();
        return res.isOk() ? null : res.message;
    }

    /** Initializes state.json on first run (or after verified rootfs provisioning). */
    public void initialize(Context c, String prootSha256) throws IOException {
        initialize(prootSha256);
    }

    /** Initializes state.json (schema v2) on first run using filesDir. Never touches existing rootfs. */
    public void initialize(String prootSha256) throws IOException {
        Data d = new Data();
        d.schema = SCHEMA_VERSION;
        d.rootfs_path = new File(filesDir, "rootfs").getCanonicalPath();
        d.created_at = Instant.now().toEpochMilli();
        d.proot_sha256 = prootSha256 != null ? prootSha256 : "";
        d.state = State.STOPPED.name();
        d.generation = 0L;
        d.last_started_at = 0L;
        d.last_stopped_at = 0L;
        d.failure_reason = "";
        d.recovery_required = false;
        d.dpkg_in_progress = false;
        write(d);
    }

    /** Updates the runtime state (legacy helper; RuntimeController owns transitions in 1H.3.1+). */
    public void setState(State s) throws IOException {
        Data d = read();
        if (d == null) throw new IllegalStateException("No state to update");
        d.schema = SCHEMA_VERSION;
        d.state = s.name();
        write(d);
    }

    /** Sets dpkg_in_progress flag. */
    public void setDpkgInProgress(boolean inProgress) throws IOException {
        Data d = read();
        if (d == null) throw new IllegalStateException("No state to update");
        d.schema = SCHEMA_VERSION;
        d.dpkg_in_progress = inProgress;
        write(d);
    }

    // Minimal strict JSON (de)serialization to avoid external deps
    private Data parseJsonStrict(String json) {
        if (json == null) return null;
        String trimmed = json.trim();
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null;

        Integer schema = extractIntOptional(trimmed, "schema");
        String rootfsPath = extractStringOptional(trimmed, "rootfs_path");
        String stateStr = extractStringOptional(trimmed, "state");
        if (schema == null || rootfsPath == null || stateStr == null) {
            return null;
        }
        // Validate state enum value
        try {
            State.valueOf(stateStr);
        } catch (IllegalArgumentException e) {
            return null;
        }

        Data d = new Data();
        d.schema = schema;
        Integer rv = extractIntOptional(trimmed, "rootfs_version");
        d.rootfs_version = rv != null ? rv : 1;
        d.rootfs_path = rootfsPath;
        d.created_at = extractLong(trimmed, "created_at");
        String prootSha = extractStringOptional(trimmed, "proot_sha256");
        d.proot_sha256 = prootSha != null ? prootSha : "";
        d.state = stateStr;
        d.generation = extractLong(trimmed, "generation");
        d.last_started_at = extractLong(trimmed, "last_started_at");
        d.last_stopped_at = extractLong(trimmed, "last_stopped_at");
        String failureReason = extractStringOptional(trimmed, "failure_reason");
        d.failure_reason = failureReason != null ? failureReason : "";
        d.recovery_required = extractBoolean(trimmed, "recovery_required");
        d.dpkg_in_progress = extractBoolean(trimmed, "dpkg_in_progress");
        return d;
    }

    private String toJson(Data d) {
        return "{\n"
            + "  \"schema\": " + d.schema + ",\n"
            + "  \"rootfs_version\": " + d.rootfs_version + ",\n"
            + "  \"rootfs_path\": \"" + escape(d.rootfs_path) + "\",\n"
            + "  \"created_at\": " + d.created_at + ",\n"
            + "  \"proot_sha256\": \"" + escape(d.proot_sha256) + "\",\n"
            + "  \"state\": \"" + escape(d.state) + "\",\n"
            + "  \"generation\": " + d.generation + ",\n"
            + "  \"last_started_at\": " + d.last_started_at + ",\n"
            + "  \"last_stopped_at\": " + d.last_stopped_at + ",\n"
            + "  \"failure_reason\": \"" + escape(d.failure_reason) + "\",\n"
            + "  \"recovery_required\": " + d.recovery_required + ",\n"
            + "  \"dpkg_in_progress\": " + d.dpkg_in_progress + "\n"
            + "}";
    }

    private Integer extractIntOptional(String json, String key) {
        String pat = "\"" + key + "\"\\s*:\\s*(-?\\d+)";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(pat).matcher(json);
        return m.find() ? Integer.valueOf(Integer.parseInt(m.group(1))) : null;
    }

    private long extractLong(String json, String key) {
        String pat = "\"" + key + "\"\\s*:\\s*(-?\\d+)";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(pat).matcher(json);
        return m.find() ? Long.parseLong(m.group(1)) : 0L;
    }

    private String extractStringOptional(String json, String key) {
        String pat = "\"" + key + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(pat).matcher(json);
        return m.find() ? unescape(m.group(1)) : null;
    }

    private boolean extractBoolean(String json, String key) {
        String pat = "\"" + key + "\"\\s*:\\s*(true|false)";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(pat).matcher(json);
        return m.find() && Boolean.parseBoolean(m.group(1));
    }

    private String escape(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t");
    }

    private String unescape(String s) {
        if (s == null) return null;
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                switch (n) {
                    case '\\': sb.append('\\'); break;
                    case '"': sb.append('"'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    default: sb.append(n); break;
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
