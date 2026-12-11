package com.ghost.ghostos.runtime;

import android.net.Uri;

/** Immutable metadata returned by the SAF backend. */
public final class SafFileEntry {
    private final Uri uri;
    private final String documentId;
    private final String name;
    private final String mimeType;
    private final boolean directory;
    private final long size;
    private final long lastModified;
    private final int flags;

    public SafFileEntry(Uri uri, String documentId, String name, String mimeType,
            boolean directory, long size, long lastModified, int flags) {
        this.uri = uri; this.documentId = documentId; this.name = name; this.mimeType = mimeType;
        this.directory = directory; this.size = size; this.lastModified = lastModified; this.flags = flags;
    }
    public Uri getUri() { return uri; }
    public String getDocumentId() { return documentId; }
    public String getName() { return name; }
    public String getMimeType() { return mimeType; }
    public boolean isDirectory() { return directory; }
    public long getSize() { return size; }
    public long getLastModified() { return lastModified; }
    public int getFlags() { return flags; }
    public boolean canWrite() { return (flags & android.provider.DocumentsContract.Document.FLAG_SUPPORTS_WRITE) != 0; }
    public boolean canRename() { return (flags & android.provider.DocumentsContract.Document.FLAG_SUPPORTS_RENAME) != 0; }
    public boolean canDelete() { return (flags & android.provider.DocumentsContract.Document.FLAG_SUPPORTS_DELETE) != 0; }
}
