# GhostOS Phase 1H.5 — Milestone 2 Completion Report

## 1. Files added or modified

Added:

- `src/com/ghost/ghostos/runtime/DebianFileOperations.java`
- `src/com/ghost/ghostos/runtime/DebianFileRepository.java`
- `tests/DebianFileRepositoryTest.java`

Existing Milestone 1 files were reused without architectural changes.

No changes were made to:

- `RuntimeService`
- `RuntimeController`
- `ProcessSupervisor`
- `ProotLauncher`
- `MainActivity`
- Android manifest or UI
- Native binaries
- Debian rootfs
- APK files

## 2. Repository architecture

`DebianFileRepository`:

- Routes every source and destination through `DebianPathResolver`.
- Uses Java NIO filesystem APIs.
- Does not execute shell commands.
- Uses a bounded two-thread daemon I/O executor.
- Supports listing, metadata, creation, reading, rename, copy, move, and deletion.
- Provides progress reporting and cancellation for recursive operations.
- Cleans up partially created destinations after failed copies.

## 3. Symlink policy

- Metadata, rename, deletion, and mutation use `NO_FOLLOW_FINAL_SYMLINK`.
- Text reading follows the final symlink only when the resolved target remains inside rootfs.
- Recursive operations never recurse through symlinked directories.
- Internal symlinks may be preserved during copy.
- External, dangling, and looping symlinks are rejected when their targets must be followed.
- Tests confirm symlink deletion and rename preserve the target.

## 4. Copy, move, and delete safety

- Existing destinations are rejected unless explicit replacement is requested.
- Source and destination are validated independently.
- Directory self-copy and descendant moves are rejected.
- Recursive operations revalidate child paths through `DebianPathResolver`.
- Rootfs deletion is rejected.
- Recursive deletion does not follow symlink targets.
- Failed moves do not delete the source.
- Partial copy failures trigger cleanup attempts.
- Operations do not claim atomicity.

## 5. Cancellation and concurrency

- Recursive copy and delete accept an operation-specific cancellation context.
- Progress callbacks report completed work.
- Repository operations do not acquire runtime lifecycle locks.
- Runtime terminal operations remain independent.
- The remaining filesystem limitation is TOCTOU: Java NIO path validation and the subsequent operation are not one kernel-level capability or `openat()` transaction.

## 6. Test coverage

Added tests cover:

- File and directory creation.
- Missing parents.
- Existing destination rejection and explicit replacement.
- Internal and external symlinks.
- Dangling symlinks and symlink loops.
- Symlink deletion and rename with target preservation.
- Recursive copy and delete.
- Copy cancellation and cleanup.
- Directory self-copy and descendant move rejection.
- Cross-boundary operations.
- Rootfs protection.
- Text size limits.
- Binary detection.
- Invalid UTF-8.
- Partial-operation failure handling.

## 7. Exact test results

| Suite | Passed | Failed |
|---|---:|---:|
| DebianFileRepositoryTest | 28 | 0 |
| DebianPathResolverTest | 25 | 0 |
| RuntimeLifecycleTest | 78 | 0 |
| ProcessSupervisorTest | 102 | 0 |
| AuditTest | 86 | 0 |
| TerminalBufferTest | 8 | 0 |
| **Total** | **327** | **0** |

Java compilation completed successfully with three Java 8 source/target warnings.

## 8. Scope confirmation

No rootfs, APK, UI, manifest, native binary, runtime lifecycle, or process supervisor changes occurred.

Milestone 2 is complete and ready for architecture review.
