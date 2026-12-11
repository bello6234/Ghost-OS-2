package com.ghost.ghostos.runtime;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

/**
 * Persistent runtime state with file locking and rootfs path validation.
 * Schema version 1.
 */
public final class RuntimeState {
    private static final String TAG = "GhostOS-RuntimeState";
    public static final int SCHEMA_VERSION = 1;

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
    public boolean tryLock() {
        try {
            lockRaf = new RandomAccessFile(lockFile, "rw");
            FileChannel ch = lockRaf.getChannel();
            lock = ch.tryLock();
            return lock != null && lock.isValid();
        } catch (Exception e) {
            Log.e(TAG, "Lock acquisition failed", e);
            releaseLock();
            return false;
        }
    }

    /** Releases the lock if held. */
    public void releaseLock() {
        try { if (lock != null) lock.release(); } catch (Exception ignored) { }
        try { if (lockRaf != null) lockRaf.close(); } catch (Exception ignored) { }
        lock = null;
        lockRaf = null;
    }

    /** Current runtime state enum. */
    public enum State { STOPPED, STARTING, RUNNING, STOPPING, FAILED }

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

    /** Data model for state.json. */
    public static class Data {
        public int schema = SCHEMA_VERSION;
        public int rootfs_version = 1;
        public String rootfs_path;
        public long created_at;
        public String proot_sha256;
        public String state = "STOPPED";
        public boolean dpkg_in_progress = false;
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

    /** Writes state.json atomically. */
    public void write(Data d) throws IOException {
        File tmp = new File(stateDir, "state.json.tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(toJson(d).getBytes(StandardCharsets.UTF_8));
        }
        if (!tmp.renameTo(stateFile)) {
            throw new IOException("Failed to rename state.json.tmp to state.json");
        }
    }

    /**
     * Validates state.json and rootfs_path, distinguishing:
     * - MISSING (first run)
     * - CORRUPTED (malformed/truncated JSON or missing required fields)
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
        if (d.schema != SCHEMA_VERSION) {
            return new ValidationResult(StateStatus.SCHEMA_MISMATCH, "State schema version mismatch: " + d.schema + " != " + SCHEMA_VERSION, d);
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

    /** Initializes state.json on first run using filesDir. */
    public void initialize(String prootSha256) throws IOException {
        Data d = new Data();
        d.rootfs_path = new File(filesDir, "rootfs").getCanonicalPath();
        d.created_at = Instant.now().toEpochMilli();
        d.proot_sha256 = prootSha256;
        d.state = "STOPPED";
        write(d);
    }

    /** Updates the runtime state (STARTING, RUNNING, STOPPING, FAILED). */
    public void setState(State s) throws IOException {
        Data d = read();
        if (d == null) throw new IllegalStateException("No state to update");
        d.state = s.name();
        write(d);
    }

    /** Sets dpkg_in_progress flag. */
    public void setDpkgInProgress(boolean inProgress) throws IOException {
        Data d = read();
        if (d == null) throw new IllegalStateException("No state to update");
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

        Data d = new Data();
        d.schema = schema;
        Integer rv = extractIntOptional(trimmed, "rootfs_version");
        d.rootfs_version = rv != null ? rv : 1;
        d.rootfs_path = rootfsPath;
        d.created_at = extractLong(trimmed, "created_at");
        String prootSha = extractStringOptional(trimmed, "proot_sha256");
        d.proot_sha256 = prootSha != null ? prootSha : "";
        d.state = stateStr;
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
        String pat = "\"" + key + "\"\\s*:\\s*\"([^\"]*)\"";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(pat).matcher(json);
        return m.find() ? m.group(1) : null;
    }
    private boolean extractBoolean(String json, String key) {
        String pat = "\"" + key + "\"\\s*:\\s*(true|false)";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(pat).matcher(json);
        return m.find() && Boolean.parseBoolean(m.group(1));
    }
    private String escape(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }
}