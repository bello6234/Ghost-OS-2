package com.ghost.ghostos.runtime;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** SAF-only repository. URIs never enter DebianPathResolver. */
public final class SafFileRepository {
    private static final String[] PROJECTION = {
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        DocumentsContract.Document.COLUMN_FLAGS
    };
    private final ContentResolver resolver;
    private final SafTreeStore treeStore;

    public SafFileRepository(Context context, SafTreeStore treeStore) {
        if (context == null || treeStore == null) throw new IllegalArgumentException("null SAF dependency");
        this.resolver = context.getContentResolver(); this.treeStore = treeStore;
    }

    public Uri getAuthorizedTree() { return treeStore.getTreeUri(); }

    public List<SafFileEntry> list(Uri directory) throws IOException {
        requireUri(directory);
        String id = documentId(directory);
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(directory, id);
        List<SafFileEntry> result = new ArrayList<>();
        try (Cursor c = resolver.query(children, PROJECTION, null, null, DocumentsContract.Document.COLUMN_DISPLAY_NAME + " COLLATE NOCASE")) {
            if (c == null) throw new IOException("provider returned no directory listing");
            int idCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID);
            int nameCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
            int mimeCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE);
            int sizeCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE);
            int modifiedCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_LAST_MODIFIED);
            int flagsCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_FLAGS);
            while (c.moveToNext()) {
                String childId = c.getString(idCol);
                String mime = c.getString(mimeCol);
                result.add(new SafFileEntry(DocumentsContract.buildDocumentUriUsingTree(directory, childId), childId,
                    c.getString(nameCol), mime, DocumentsContract.Document.MIME_TYPE_DIR.equals(mime),
                    c.isNull(sizeCol) ? -1L : c.getLong(sizeCol), c.isNull(modifiedCol) ? 0L : c.getLong(modifiedCol), c.getInt(flagsCol)));
            }
        } catch (SecurityException e) { throw new IOException("shared-storage permission revoked", e); }
        return result;
    }

    public Uri createDirectory(Uri parent, String name) throws IOException { return create(parent, DocumentsContract.Document.MIME_TYPE_DIR, name); }
    public Uri createFile(Uri parent, String mimeType, String name) throws IOException { return create(parent, mimeType, name); }

    private Uri create(Uri parent, String mime, String name) throws IOException {
        requireUri(parent); if (name == null || name.length() == 0) throw new IOException("empty document name");
        Uri result = DocumentsContract.createDocument(resolver, parent, mime, name);
        if (result == null) throw new IOException("provider could not create document");
        return result;
    }

    public boolean rename(Uri document, String name) throws IOException {
        requireUri(document); Uri result = DocumentsContract.renameDocument(resolver, document, name);
        if (result == null) throw new IOException("provider does not support rename");
        return true;
    }

    public void delete(Uri document) throws IOException {
        requireUri(document); if (!DocumentsContract.deleteDocument(resolver, document)) throw new IOException("provider could not delete document");
    }

    public String readText(Uri document, long maxBytes) throws IOException {
        if (maxBytes <= 0) throw new IOException("text size limit must be positive");
        ByteArrayOutputStream out = new ByteArrayOutputStream((int)Math.min(maxBytes, 8192L));
        byte[] buffer = new byte[8192]; long total = 0;
        try (InputStream in = resolver.openInputStream(document)) {
            if (in == null) throw new IOException("provider returned no input stream");
            int suspicious = 0;
            int n; while ((n = in.read(buffer)) != -1) {
                total += n; if (total > maxBytes) throw new IOException("text file exceeds limit: " + maxBytes);
                for (int i = 0; i < n; i++) { int value = buffer[i] & 0xff; if (value == 0) throw new IOException("binary file detected"); if (value < 0x09 || (value > 0x0d && value < 0x20)) suspicious++; }
                out.write(buffer, 0, n);
            }
            if (suspicious * 100L > total * 2L) throw new IOException("binary file detected");
        } catch (SecurityException e) { throw new IOException("shared-storage permission revoked", e); }
        try { return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(out.toByteArray())).toString(); }
        catch (CharacterCodingException e) { throw new IOException("invalid UTF-8 text", e); }
    }

    public void copy(Uri source, Uri destination) throws IOException {
        try (InputStream in = resolver.openInputStream(source); OutputStream out = resolver.openOutputStream(destination, "w")) {
            if (in == null || out == null) throw new IOException("provider could not open copy streams");
            byte[] buffer = new byte[8192]; int n; while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
        }
    }

    public void move(Uri source, Uri sourceParent, Uri destinationParent) throws IOException {
        try { Uri moved = DocumentsContract.moveDocument(resolver, source, sourceParent, destinationParent); if (moved != null) return; }
        catch (UnsupportedOperationException ignored) { }
        throw new IOException("provider does not support atomic move; copy-then-delete requires an explicit destination document");
    }

    private void requireUri(Uri uri) throws IOException {
        Uri tree = treeStore.getTreeUri();
        if (uri == null || !"content".equals(uri.getScheme())) throw new IOException("invalid SAF document URI");
        if (tree == null || !"content".equals(tree.getScheme()) || !tree.getAuthority().equals(uri.getAuthority())) {
            throw new IOException("document is outside the authorized shared-storage tree");
        }
        try {
            if (!DocumentsContract.getTreeDocumentId(tree).equals(DocumentsContract.getTreeDocumentId(uri)))
                throw new IOException("document is outside the authorized shared-storage tree");
            documentId(uri);
        } catch (IllegalArgumentException e) { throw new IOException("malformed SAF document URI", e); }
    }

    private String documentId(Uri uri) throws IOException {
        try {
            if (DocumentsContract.isTreeUri(uri)) return DocumentsContract.getTreeDocumentId(uri);
            return DocumentsContract.getDocumentId(uri);
        } catch (IllegalArgumentException e) { throw new IOException("malformed SAF document URI", e); }
    }
}
