# GhostOS Phase 1H.5 — Milestone 1 Report

## Implemented scope

- `FileStorageSection`
- Immutable `DebianFileEntry`
- Immutable `FileManagerState`
- `DebianPathResolver`
- Disposable-root host-side security tests in `tests/DebianPathResolverTest.java`

No changes were made to `MainActivity`, `RuntimeService`, `RuntimeController`, `ProcessSupervisor`, `ProotLauncher`, the manifest, the Debian rootfs, or native binaries. No APK was built or installed.

## Resolver design

`DebianPathResolver` stores the canonical rootfs directory and accepts only logical guest paths beginning with `/`. It rejects relative paths, empty components, `.` and `..` components, NUL characters, malformed double-root paths, and the canonical host rootfs path when it is supplied as a guest path.

Resolution has two explicit modes:

- `FOLLOW_FINAL_SYMLINK`: resolves the final target with `toRealPath()` and rejects targets outside the rootfs. Dangling links and loops fail explicitly.
- `NO_FOLLOW_FINAL_SYMLINK`: canonicalizes the parent, preserves the final directory entry, and permits safe operations such as deleting or renaming a symlink without following its target. Dangling final symlinks remain addressable as entries.

Parent canonicalization prevents a parent symlink from escaping the rootfs. `Path.startsWith()` is used on canonical path components rather than string-prefix comparison.

`validateForMutation()` re-resolves the target immediately before a caller mutates it and rejects the rootfs directory itself. Source and destination are intended to be resolved independently.

## Security limitations

Java filesystem validation and mutation are not one atomic operation. A hostile concurrent process could replace a path component between validation and the actual filesystem call. The resolver narrows this TOCTOU window by canonicalizing parents and requiring callers to revalidate immediately before mutation, but complete race-free protection would require filesystem operations with stronger directory-handle or OS-level guarantees that are not exposed by the current Java/Android API surface.

Callers must also avoid converting a validated `File` back through an unvalidated string path. The resolver result should be passed directly to the operation, and mutation failures must be treated as normal errors.

The resolver does not follow final symlinks in `NO_FOLLOW_FINAL_SYMLINK` mode. Callers must choose the mode according to the operation: content access generally follows; unlink, rename, and link-entry metadata operations do not.

## Concurrency policy

File Manager operations should use a dedicated bounded I/O executor and per-operation cancellation. They should not acquire the runtime lifecycle lock and should not introduce a process-wide global lock.

Policy:

1. Independent read operations may run concurrently.
2. Mutations in the same File Manager storage section should be serialized per logical parent directory, or coordinated by a narrow repository-level operation queue.
3. Different directories may continue independently where the operation does not share a source or destination.
4. APT and other package-manager operations remain governed by the existing `RuntimeController` and `ProcessSupervisor` package-operation serialization. File Manager Java I/O must not modify the package-manager state or acquire its slot.
5. Rootfs provisioning, if introduced later, must use its own provisioning state and must reject or defer File Manager mutations while replacing or extracting a rootfs. File Manager must never provision or replace the rootfs in this milestone.
6. Terminal operations continue through the existing runtime and PTY executors. File Manager reads and metadata operations must not block unrelated terminal input or output.

This policy avoids a global lock that would stall terminal use, APT, or unrelated file browsing.

## Tests

`DebianPathResolverTest` uses a disposable temporary root containing normal files, nested paths, inside and outside symlinks, a dangling symlink, and a symlink loop. It covers:

- Root and nested paths.
- Relative traversal.
- Host absolute paths.
- Invalid components and filenames.
- Existing and nonexistent destinations.
- Inside symlinks.
- Outside symlinks.
- Dangling symlinks.
- Symlink loops.
- Root deletion protection.
- Rootfs parent protection.
- No-follow symlink deletion validation.
- Independent destination validation.

Results:

- `DebianPathResolverTest`: **25 passed, 0 failed**
- `RuntimeLifecycleTest`: **78 passed, 0 failed**
- `ProcessSupervisorTest`: **102 passed, 0 failed**
- `AuditTest`: **86 passed, 0 failed**
- Total: **291 passed, 0 failed**

Full Android Java source compilation completed successfully with only the existing Java 8 compatibility/deprecation warnings.

## Dependencies

The new Milestone 1 classes use only Java SE file and path APIs. No AndroidX `DocumentFile`, SAF implementation, external library, or new dependency was added.

## Milestone status

Milestone 1 implementation and host-side verification are complete. Milestone 2, UI work, SAF work, APK building, installation, and rootfs operations remain pending architecture review and approval.
