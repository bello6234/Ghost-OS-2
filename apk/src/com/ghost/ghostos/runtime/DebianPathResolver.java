package com.ghost.ghostos.runtime;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * Resolves logical Debian paths strictly within one canonical rootfs.
 *
 * The final component can be resolved with or without following a symlink.
 * Parent directories are always canonicalized, so a dangling final symlink can
 * be operated on as a directory entry without granting access outside rootfs.
 */
public final class DebianPathResolver {
    public enum LinkMode { FOLLOW_FINAL_SYMLINK, NO_FOLLOW_FINAL_SYMLINK }

    public static final class ResolvedPath {
        private final String guestPath;
        private final File file;
        private final boolean exists;
        private final boolean symbolicLink;
        private final boolean root;

        private ResolvedPath(String guestPath, File file, boolean exists, boolean symbolicLink, boolean root) {
            this.guestPath = guestPath;
            this.file = file;
            this.exists = exists;
            this.symbolicLink = symbolicLink;
            this.root = root;
        }

        public String getGuestPath() { return guestPath; }
        public File getFile() { return file; }
        public boolean exists() { return exists; }
        public boolean isSymbolicLink() { return symbolicLink; }
        public boolean isRoot() { return root; }
    }

    private final File rootfs;
    private final Path rootPath;

    public DebianPathResolver(File rootfs) throws IOException {
        if (rootfs == null) throw new IOException("rootfs is null");
        this.rootfs = rootfs.getCanonicalFile();
        if (!this.rootfs.isDirectory()) throw new IOException("rootfs is not a directory");
        this.rootPath = this.rootfs.toPath();
    }

    public File getRootfs() { return rootfs; }

    /** Resolves an existing or non-existing guest path under the rootfs. */
    public ResolvedPath resolve(String guestPath, LinkMode mode, boolean requireExists)
            throws IOException {
        validateGuestPath(guestPath);
        if (mode == null) throw new IOException("link mode is null");

        if ("/".equals(guestPath)) {
            if (requireExists && !Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("rootfs is unavailable");
            }
            return new ResolvedPath("/", rootfs, true, false, true);
        }

        String relative = guestPath.substring(1);
        Path lexical = rootPath.resolve(relative);
        Path parent = lexical.getParent();
        if (parent == null) throw new IOException("path has no parent");
        Path parentReal = parent.toRealPath();
        ensureInside(parentReal);
        Path target = parentReal.resolve(lexical.getFileName().toString());
        boolean link = Files.isSymbolicLink(target);
        boolean exists = Files.exists(target, LinkOption.NOFOLLOW_LINKS);

        if (mode == LinkMode.FOLLOW_FINAL_SYMLINK && exists) {
            Path real = target.toRealPath();
            ensureInside(real);
            target = real;
            link = Files.isSymbolicLink(target);
        }
        if (requireExists && !exists) throw new IOException("path does not exist: " + guestPath);
        return new ResolvedPath(guestPath, target.toFile(), exists, link, false);
    }

    /** Re-resolves a mutation target immediately before the caller changes it. */
    public ResolvedPath validateForMutation(String guestPath, LinkMode mode,
            boolean requireExists) throws IOException {
        ResolvedPath result = resolve(guestPath, mode, requireExists);
        if (result.isRoot()) throw new IOException("rootfs directory cannot be modified");
        return result;
    }

    private void validateGuestPath(String guestPath) throws IOException {
        if (guestPath == null || guestPath.isEmpty()) throw new IOException("empty guest path");
        if (guestPath.indexOf('\0') >= 0) throw new IOException("NUL in guest path");
        if (guestPath.charAt(0) != '/') throw new IOException("guest path must begin with '/'");
        if ("/".equals(guestPath)) return;
        if (guestPath.startsWith("//")) throw new IOException("malformed guest path");
        String canonicalRoot = rootfs.getPath();
        if (guestPath.equals(canonicalRoot) || guestPath.startsWith(canonicalRoot + File.separator)) {
            throw new IOException("host path supplied where guest path was required");
        }
        String[] parts = guestPath.substring(1).split("/", -1);
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                throw new IOException("malformed or traversal guest path");
            }
        }
    }

    private void ensureInside(Path candidate) throws IOException {
        if (!candidate.startsWith(rootPath)) {
            throw new IOException("path escapes Debian rootfs: " + candidate);
        }
    }
}
