package com.ghost.ghostos.runtime;

import java.util.Objects;

/** Immutable metadata for one Debian-rootfs entry. */
public final class DebianFileEntry {
    private final String guestPath;
    private final String name;
    private final boolean directory;
    private final boolean regularFile;
    private final boolean symbolicLink;
    private final boolean hidden;
    private final long size;
    private final long lastModifiedMillis;
    private final boolean readable;
    private final boolean writable;

    public DebianFileEntry(String guestPath, String name, boolean directory,
            boolean regularFile, boolean symbolicLink, boolean hidden, long size,
            long lastModifiedMillis, boolean readable, boolean writable) {
        this.guestPath = requireText(guestPath, "guestPath");
        this.name = requireText(name, "name");
        this.directory = directory;
        this.regularFile = regularFile;
        this.symbolicLink = symbolicLink;
        this.hidden = hidden;
        this.size = Math.max(0L, size);
        this.lastModifiedMillis = Math.max(0L, lastModifiedMillis);
        this.readable = readable;
        this.writable = writable;
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isEmpty()) throw new IllegalArgumentException(field + " is empty");
        return value;
    }

    public String getGuestPath() { return guestPath; }
    public String getName() { return name; }
    public boolean isDirectory() { return directory; }
    public boolean isRegularFile() { return regularFile; }
    public boolean isSymbolicLink() { return symbolicLink; }
    public boolean isHidden() { return hidden; }
    public long getSize() { return size; }
    public long getLastModifiedMillis() { return lastModifiedMillis; }
    public boolean isReadable() { return readable; }
    public boolean isWritable() { return writable; }

    @Override public boolean equals(Object other) {
        if (!(other instanceof DebianFileEntry)) return false;
        DebianFileEntry that = (DebianFileEntry) other;
        return directory == that.directory && regularFile == that.regularFile
            && symbolicLink == that.symbolicLink && hidden == that.hidden
            && size == that.size && lastModifiedMillis == that.lastModifiedMillis
            && readable == that.readable && writable == that.writable
            && guestPath.equals(that.guestPath) && name.equals(that.name);
    }

    @Override public int hashCode() {
        return Objects.hash(guestPath, name, directory, regularFile, symbolicLink,
            hidden, size, lastModifiedMillis, readable, writable);
    }
}
