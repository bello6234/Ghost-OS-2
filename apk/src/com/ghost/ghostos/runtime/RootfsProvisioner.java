package com.ghost.ghostos.runtime;

import java.io.File;

/**
 * Rootfs validation and provisioning boundary for GhostOS (Phase 1H.3.3).
 *
 * Current status:
 * - Validates an existing Debian 13 ARM64 rootfs at canonical filesDir/rootfs.
 * - Never overwrites or deletes an existing valid installation.
 * - Defines path-traversal and storage-space checks for future archive extraction.
 * - Fresh-install archive bundling/extraction (rootfs-1g.tar.gz, ~82 MB) is NOT yet
 *   bundled inside the APK; clean installs without a provisioned rootfs report
 *   MISSING_ROOTFS clearly instead of pretending a manual copy is automatic.
 */
public final class RootfsProvisioner {

    public static final String EXPECTED_ARCHIVE_NAME = "rootfs-1g.tar.gz";
    public static final String EXPECTED_ARCHIVE_SHA256 =
        "f6dc13dc645dac18dd14775016672836ef203cbbe976db3e18b4f4d2fa186f6b";
    public static final long MIN_REQUIRED_FREE_BYTES = 256L * 1024L * 1024L;

    public enum Status {
        READY,
        MISSING_ROOTFS,
        INCOMPLETE_ROOTFS,
        INSUFFICIENT_STORAGE,
        PATH_ERROR
    }

    public static final class ValidationReport {
        public final Status status;
        public final String canonicalPath;
        public final String message;
        public final String debianVersion;

        public ValidationReport(Status status, String canonicalPath, String message, String debianVersion) {
            this.status = status;
            this.canonicalPath = canonicalPath;
            this.message = message;
            this.debianVersion = debianVersion;
        }

        public boolean isReady() {
            return status == Status.READY;
        }
    }

    private RootfsProvisioner() { }

    /** Validates the canonical rootfs directory without mutating its contents. */
    public static ValidationReport validateExisting(RuntimePaths paths) {
        if (paths == null || paths.rootfs == null) {
            return new ValidationReport(Status.PATH_ERROR, "", "RuntimePaths/rootfs is null", "");
        }
        String canon;
        try {
            canon = paths.rootfs.getCanonicalPath();
        } catch (Exception e) {
            return new ValidationReport(Status.PATH_ERROR, paths.rootfs.getAbsolutePath(),
                "Cannot canonicalize rootfs path: " + e.getMessage(), "");
        }

        File rootfs = new File(canon);
        if (!rootfs.exists() || !rootfs.isDirectory()) {
            return new ValidationReport(Status.MISSING_ROOTFS, canon,
                "Debian rootfs not found at " + canon
                    + ". Fresh-install in-APK archive provisioning (" + EXPECTED_ARCHIVE_NAME
                    + ") is not yet bundled in this build.",
                "");
        }

        // Required Debian directories & executables
        String[] requiredDirs = {"etc", "usr", "var"};
        for (String d : requiredDirs) {
            File f = new File(rootfs, d);
            if (!f.isDirectory()) {
                return new ValidationReport(Status.INCOMPLETE_ROOTFS, canon,
                    "Missing required directory /" + d + " in rootfs", "");
            }
        }

        File bash = new File(rootfs, "bin/bash");
        File usrBash = new File(rootfs, "usr/bin/bash");
        File sh = new File(rootfs, "bin/sh");
        File usrSh = new File(rootfs, "usr/bin/sh");
        if (!bash.exists() && !usrBash.exists() && !sh.exists() && !usrSh.exists()) {
            return new ValidationReport(Status.INCOMPLETE_ROOTFS, canon,
                "Missing shell binary (/bin/bash or /bin/sh) in rootfs", "");
        }

        File dpkg = new File(rootfs, "usr/bin/dpkg");
        if (!dpkg.exists()) {
            return new ValidationReport(Status.INCOMPLETE_ROOTFS, canon,
                "Missing /usr/bin/dpkg in rootfs", "");
        }

        String debVer = readSmallTrimmed(new File(rootfs, "etc/debian_version"));
        return new ValidationReport(Status.READY, canon,
            "Debian rootfs valid" + (debVer.isEmpty() ? "" : " (Debian " + debVer + ")"),
            debVer);
    }

    /** Checks whether app-private storage has enough free space for provisioning/operations. */
    public static boolean hasSufficientStorage(File filesDir, long requiredBytes) {
        if (filesDir == null || !filesDir.exists()) return false;
        return filesDir.getUsableSpace() >= requiredBytes;
    }

    /**
     * Prevents zip/tar path traversal during archive extraction by ensuring every
     * resolved entry path remains strictly inside stagingDir.
     */
    public static File resolveSafeEntryPath(File stagingDir, String entryName) throws java.io.IOException {
        if (stagingDir == null || entryName == null || entryName.isEmpty()) {
            throw new java.io.IOException("Invalid staging dir or entry name");
        }
        String baseCanon = stagingDir.getCanonicalPath();
        File target = new File(stagingDir, entryName);
        String targetCanon = target.getCanonicalPath();
        if (!targetCanon.equals(baseCanon) && !targetCanon.startsWith(baseCanon + File.separator)) {
            throw new java.io.IOException("Blocked path traversal entry: " + entryName);
        }
        return target;
    }

    private static String readSmallTrimmed(File f) {
        if (!f.isFile() || f.length() > 256) return "";
        try {
            byte[] b = java.nio.file.Files.readAllBytes(f.toPath());
            return new String(b, java.nio.charset.StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            return "";
        }
    }
}
