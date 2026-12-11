# GhostOS File Manager — Phase 1H.5 Architecture Inspection

## Scope

Read-only inspection and architecture proposal for a native File Manager with two separate storage sections:

- Debian 13 Trixie ARM64 rootfs.
- Android shared storage through Storage Access Framework (SAF).

No source files were edited, no APK was built or installed, and the Debian rootfs was not modified.

## Current architecture

The app uses one exported launcher activity, `MainActivity`, with programmatic UI construction. It currently has three destinations:

```text
DEST_HOME
DEST_TERMINAL
DEST_SETTINGS
```

`navigateTo(int dest)` switches full-screen view visibility. `MainActivity` binds to the non-exported `RuntimeService` in `onStart()` and removes state and shell listeners in `onStop()`.

The runtime authority consists of:

- `RuntimeController`
- `ProcessSupervisor`
- `RuntimeService`
- `RuntimeState`
- `ProotRuntime`
- `ProotLauncher`
- `RootfsProvisioner`
- `RuntimePaths`

The build targets Android SDK 34, with minimum SDK 29 and target SDK 34. The project is a lightweight Java build using `android-34/android.jar`, `javac`, `d8`, `aapt2`, `zipalign`, and `apksigner`; it has no Gradle dependency graph.

## Home launcher and navigation

The Home screen is created by `buildWallpaperHomeView()`. Its dock currently contains Terminal and Settings icons, created through `buildDockIcon()` and themed by `GhostTheme`.

Add:

```text
DEST_FILES
```

and add a File Manager dock icon through the same `buildDockIcon()` mechanism. Add its drawable beside `terminalIconDrawable()` and `settingsIconDrawable()` in `GhostTheme`.

The first implementation should remain inside `MainActivity`; a separate activity is unnecessary until the screen becomes independently complex.

Proposed navigation:

```text
Home
 ├── Terminal
 ├── Settings
 └── File Manager
      ├── Debian Filesystem
      └── Android Storage
```

## RuntimeService inspection

Relevant public APIs are:

```java
getController()
getPaths()
validateRootfs()
executeGuestCommand(...)
cancelCommand(...)
isShellActive()
sendShellInput(...)
sendShellBytes(...)
resizeShell(...)
ensureShellSession(...)
```

`executeGuestCommand()` uses an argument array and supervised PRoot execution. It is safer than shell-string concatenation, but it is not a suitable primary File Manager backend because it requires the runtime to be `RUNNING`, creates process overhead for each operation, and is inefficient for listings and metadata.

There is currently no dedicated safe Debian filesystem API. File Manager should add repositories rather than a second runtime controller:

```text
FileManagerRepository
 ├── DebianFileRepository
 └── SafFileRepository
```

`RuntimeService` remains responsible for lifecycle and process supervision.

## Rootfs paths and validation

`RuntimePaths` defines the Debian rootfs as:

```text
Context.getFilesDir()/rootfs
```

It also defines app-private temporary, log, runtime-state, and lock paths.

`RootfsProvisioner.validateExisting()` canonicalizes the rootfs, checks that it is a directory, requires `/etc`, `/usr`, `/var`, a shell, and `/usr/bin/dpkg`, and reads `/etc/debian_version`.

`RootfsProvisioner.resolveSafeEntryPath()` already protects archive extraction by canonicalizing base and target paths and rejecting traversal outside the staging directory.

### Required DebianPathResolver

File Manager needs a resolver for ordinary filesystem operations. It must:

- Map `/` to the canonical rootfs directory.
- Normalize `.` and `..` safely.
- Reject malformed paths and host absolute paths.
- Canonicalize every resolved path.
- Reject paths outside the rootfs.
- Reject symlinks that resolve outside the rootfs.
- Recheck the boundary before every mutation.
- Protect listing, reading, creating, renaming, copying, moving, deleting, and searching.

A string-prefix check is insufficient because symlinks can escape the rootfs.

## Runtime stopped behavior

`executeGuestCommand()` rejects commands unless the controller is `RUNNING`; interactive shell startup has the same requirement.

Browsing and ordinary file operations should remain available while the runtime is stopped because the rootfs is app-private storage. Guest-only operations, such as executing scripts or relying on Linux process semantics, should be disabled until the runtime is running.

The UI should display both facts independently:

```text
Debian rootfs available
Runtime stopped
```

## Android SAF strategy

The manifest currently declares no broad shared-storage permission. Keep it that way.

Use `ACTION_OPEN_DOCUMENT_TREE` with read, write, and persistable URI flags. After the user chooses a folder:

1. Take persistable URI permission.
2. Store the tree URI in app-private settings.
3. Reopen it with `DocumentFile` and `ContentResolver`.

Use `DocumentFile` for listing, metadata, creation, rename, and deletion. Use `ContentResolver` streams for reads and writes. Use provider move support where available; otherwise implement copy-then-delete with explicit failure handling.

Downloads, Documents, Pictures, Movies, Music, and other folders must be user-authorized trees. Do not assume direct access to `/storage/emulated/0`, and do not add `MANAGE_EXTERNAL_STORAGE`.

## Suggested Java classes

### UI

```text
MainActivity
FileManagerView
FileManagerAdapter
FileManagerState
```

`MainActivity` adds the destination and handles SAF activity results. `FileManagerView` renders storage selection, breadcrumbs, entries, sorting, hidden-file controls, and menus. `FileManagerAdapter` renders immutable rows. `FileManagerState` tracks the current section, Debian path or SAF URI, sorting, hidden-file preference, loading, and errors.

### Debian

```text
DebianFileRepository
DebianPathResolver
DebianFileEntry
DebianFileOperations
```

These provide safe listing, metadata, text reading, create, rename, copy, move, delete, bounded search, cancellation, and progress.

### Android

```text
SafFileRepository
SafTreeStore
SafFileEntry
```

These provide URI-tree operations, persisted permissions, provider capability detection, and recovery from revoked permissions.

Shared UI models may use `FileEntry` and `FileStorageSection`, but Debian paths and Android URI trees must remain separate internally.

## File operation design

### Listing and search

- Run all I/O off the main thread.
- Return immutable entries.
- Sort and filter hidden files before rendering.
- Bound or incrementally load very large directories.
- Support cancellation for recursive search.

### Properties

Display name, path or provider label, type, size, modification time, hidden state, readable/writable state, and Debian symlink status.

### Create and rename

Validate Debian parent and child names, reject separators and null bytes, then use Java filesystem APIs. SAF uses `DocumentFile.createFile()`, `createDirectory()`, and `renameTo()`.

### Copy and move

Use streaming copies and recursive directory handling. Reject copying a directory into itself. Validate the destination independently. Use temporary targets and atomic rename where appropriate. SAF must account for provider limitations.

### Delete

Protect Debian `/`. Confirm non-empty directory deletion. Report partial recursive failures. Never delete the rootfs itself.

### Text viewing

Use a bounded size, detect likely binary files, prefer UTF-8, stream or limit large reads, and show content read-only. Never execute viewed content.

## Security boundaries

### Debian

The canonical rootfs directory is the only permitted Debian storage root. Reject traversal, escaping symlinks, host paths, rootfs-parent operations, and unrelated app-private directories. Resolve and validate every operation independently.

### Android

SAF tree URIs are the only Android storage authority. Never convert them into guessed raw paths or pass them into Debian path resolution.

### Commands

Do not implement file operations through strings such as:

```text
sh -c "cp " + filename
```

Ordinary operations should use Java or SAF APIs. If a guest command becomes necessary for a specific Linux semantic, use a fixed executable and separate validated argument-array elements.

## Error handling

Use concise storage-specific UI messages and retain technical details in `RuntimeLog`.

Examples:

```text
Debian rootfs unavailable
The runtime rootfs has not been provisioned.
```

```text
Access denied
Android has revoked access to this folder. Select it again.
```

```text
Unsafe path rejected
The requested path escapes the Debian rootfs boundary.
```

Do not expose shell commands or quoting details in normal UI errors.

## Performance risks

Risks include large directory scans, recursive searches, deep symlink trees, large text files, slow document providers, and unbounded recursive copy/delete operations.

Mitigations:

- Background executors for all I/O.
- Bounded results.
- Search cancellation.
- Streaming reads and copies.
- Progress reporting.
- Recursion and cycle protection.
- Short-lived metadata caching.
- Provider capability detection.
- No main-thread `DocumentFile` calls.

## Test infrastructure and plan

Current host-side tests are under:

```text
/data/data/com.termux/files/home/GhostOS/phase1h3/tests/
```

Existing suites:

- `RuntimeLifecycleTest`
- `ProcessSupervisorTest`
- `AuditTest`
- `TerminalBufferTest`

There is no current Gradle test project or Android instrumentation harness.

Suggested host-side tests:

```text
tests/DebianPathResolverTest.java
tests/DebianFileRepositoryTest.java
tests/FileOperationTest.java
tests/FileSearchTest.java
tests/FileManagerStateTest.java
```

Use disposable temporary roots and never the installed Debian rootfs. Test traversal, symlink escape, root protection, recursive operation safety, large directories, bounded text viewing, and binary-file handling.

SAF tests require Android context and a document provider. Add them later as emulator or provider integration tests covering persisted permissions, revoked permissions, read-only trees, provider failures, and copy/move fallbacks.

All existing lifecycle, supervisor, audit, and terminal suites must continue to pass.

## Suggested milestones

### 1. Storage models and path safety

Add storage-section models, `DebianPathResolver`, immutable Debian metadata, and boundary tests.

### 2. Debian repository

Implement background listing, properties, text reading, create, rename, copy, move, delete, sorting, hidden-file filtering, bounded search, cancellation, and progress.

### 3. File Manager screen

Add `DEST_FILES`, the Home dock icon, storage selection, breadcrumbs, directory rows, and reuse of `GhostTheme`.

### 4. Debian operations UI

Add context menus, confirmations, progress, cancellation, hidden-file toggle, and text viewer.

### 5. SAF integration

Add folder selection, persisted URI permissions, Android listing and properties, provider errors, and unsupported-operation handling.

### 6. Integration review

Verify stopped and running runtime states, Activity recreation, listener cleanup, single-controller ownership, all existing regression suites, and emulator SAF behavior when available.

## Recommended architecture

```text
MainActivity
 └── FileManagerView
      ├── DebianFileRepository
      │    └── DebianPathResolver
      └── SafFileRepository
           └── SafTreeStore
```

Keep `RuntimeController`, `ProcessSupervisor`, `RuntimeService`, `RuntimeState`, and `ProotLauncher` as the single runtime authority. Use safe Java filesystem APIs for the Debian rootfs and Android SAF APIs for shared storage. Do not use arbitrary shell commands as the File Manager backend.

Implementation should begin only after architecture review and approval.
