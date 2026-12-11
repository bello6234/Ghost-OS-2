package com.ghost.ghostos.runtime;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;

/** Persists the user-authorized SAF tree without converting it to a raw path. */
public final class SafTreeStore {
    private static final String PREFS = "ghostos_file_manager";
    private static final String TREE_URI = "shared_tree_uri";
    private final Context context;

    public SafTreeStore(Context context) {
        if (context == null) throw new IllegalArgumentException("context is null");
        this.context = context.getApplicationContext();
    }

    public Uri getTreeUri() {
        String value = prefs().getString(TREE_URI, null);
        return value == null ? null : Uri.parse(value);
    }

    public boolean hasTree() { return getTreeUri() != null; }

    public void persistFromPicker(Intent result) throws SecurityException {
        if (result == null || result.getData() == null) throw new IllegalArgumentException("picker result has no tree");
        int flags = result.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        if ((flags & Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0) throw new SecurityException("shared-storage read permission was not granted");
        if ((result.getFlags() & Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) == 0) {
            throw new SecurityException("provider did not grant persistable tree permission");
        }
        context.getContentResolver().takePersistableUriPermission(result.getData(), flags);
        prefs().edit().putString(TREE_URI, result.getData().toString()).apply();
    }

    public void clear() {
        Uri old = getTreeUri();
        if (old != null) {
            try {
                for (android.content.UriPermission permission : context.getContentResolver().getPersistedUriPermissions()) {
                    if (old.equals(permission.getUri())) {
                        int mode = 0;
                        if (permission.isReadPermission()) mode |= Intent.FLAG_GRANT_READ_URI_PERMISSION;
                        if (permission.isWritePermission()) mode |= Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
                        if (mode != 0) context.getContentResolver().releasePersistableUriPermission(old, mode);
                    }
                }
            } catch (SecurityException ignored) { }
        }
        prefs().edit().remove(TREE_URI).apply();
    }

    private SharedPreferences prefs() { return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }
}
