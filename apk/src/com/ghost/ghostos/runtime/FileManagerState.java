package com.ghost.ghostos.runtime;

/** Immutable UI state model for the future File Manager screen. */
public final class FileManagerState {
    public enum SortMode { NAME, SIZE, MODIFIED }

    private final FileStorageSection section;
    private final String debianPath;
    private final boolean showHidden;
    private final SortMode sortMode;
    private final boolean loading;
    private final String error;

    public FileManagerState(FileStorageSection section, String debianPath,
            boolean showHidden, SortMode sortMode, boolean loading, String error) {
        if (section == null) throw new IllegalArgumentException("section is null");
        if (debianPath == null || debianPath.isEmpty() || debianPath.charAt(0) != '/') {
            throw new IllegalArgumentException("debianPath must be an absolute guest path");
        }
        this.section = section;
        this.debianPath = debianPath;
        this.showHidden = showHidden;
        this.sortMode = sortMode == null ? SortMode.NAME : sortMode;
        this.loading = loading;
        this.error = error == null ? "" : error;
    }

    public static FileManagerState initial() {
        return new FileManagerState(FileStorageSection.DEBIAN, "/", false,
            SortMode.NAME, false, "");
    }

    public FileStorageSection getSection() { return section; }
    public String getDebianPath() { return debianPath; }
    public boolean isShowHidden() { return showHidden; }
    public SortMode getSortMode() { return sortMode; }
    public boolean isLoading() { return loading; }
    public String getError() { return error; }
}
