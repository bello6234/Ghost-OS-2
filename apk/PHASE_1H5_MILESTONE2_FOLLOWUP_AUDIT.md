# GhostOS Phase 1H.5 — Milestone 2 Follow-up Audit

## Scope

Read-only inspection of:

- `DebianFileOperations.java`
- `DebianFileRepository.java`
- `DebianFileRepositoryTest.java`
- `DebianPathResolver.java`
- `DebianPathResolverTest.java`

No source, APK, installed application, or real Debian rootfs was modified.

## 1. Methods inspected

### `DebianFileOperations`

- `OperationContext.cancel`
- `OperationContext.isCancelled`
- `OperationContext.checkCancelled`
- `OperationContext.progressed`

### `DebianFileRepository`

- Constructor and executor creation
- `list`
- `metadata`
- `createFile`
- `createDirectory`
- `readText`
- `rename`
- `copy`
- `move`
- `delete`
- `listAsync`
- `copyEntry`
- `deleteEntry`
- `isInsideExistingOrLexical`
- `rejectDirectoryDescendant`
- `cleanupCreated`
- `metadataForHostEntry`

### `DebianPathResolver`

- Constructor
- `resolve`
- `validateForMutation`
- `validateGuestPath`
- `ensureInside`

### Tests inspected

All test methods in `DebianFileRepositoryTest` and `DebianPathResolverTest` were mapped to the behaviors listed below.

## 2. Executor and concurrency findings

### Findings

| Check | Result | Evidence |
|---|---|---|
| Worker count bounded | PASS | `Executors.newFixedThreadPool(2, ...)` creates two workers. |
| Pending queue bounded | **CONCERN** | `newFixedThreadPool` uses an unbounded `LinkedBlockingQueue`. |
| Queue-full behavior | Not applicable | The queue does not reject because it is unbounded. |
| Unlimited submissions | **CONCERN** | `listAsync` exposes `submit` without a repository-level admission limit. |
| Same-path conflict serialization | **CONCERN** | No per-path or per-parent locks are present. |
| Independent concurrency | PASS, limited | Two independent tasks can run concurrently. |
| Cancellation isolation | PASS | Cancellation is held in each `OperationContext`; there is no shared cancellation flag. |
| Progress callback failure | **CONCERN** | Callback exceptions propagate through the operation and can trigger cleanup; callbacks are not isolated or guarded. |
| Worker termination | PASS with limitation | An exception completes the task exceptionally; it does not normally kill the executor worker, but a blocking callback can occupy a worker indefinitely. |

### Smallest safe correction

Replace the default unbounded executor queue with a bounded `ThreadPoolExecutor`, for example two workers with a small bounded queue and an explicit rejection policy. The repository should expose a controlled rejection result or `RejectedExecutionException` rather than allowing unbounded memory growth. This should be combined with callback isolation and documented per-operation admission behavior.

No global runtime lifecycle lock should be added. A repository-local bounded executor plus narrow per-path or per-parent coordination is sufficient for File Manager operations.

## 3. Path and symlink safety

### Public operation trace

- `list` resolves the directory with `FOLLOW_FINAL_SYMLINK`.
- `metadata` resolves with `NO_FOLLOW_FINAL_SYMLINK`.
- `createFile` and `createDirectory` call `validateForMutation` for the destination, then revalidate before mutation.
- `readText` resolves with `FOLLOW_FINAL_SYMLINK`.
- `rename` independently validates source and destination with `NO_FOLLOW_FINAL_SYMLINK`, then revalidates both.
- `copy` independently resolves the source and validates the destination; recursive children are resolved or validated in `copyEntry`.
- `delete` validates with `NO_FOLLOW_FINAL_SYMLINK`; recursive children are validated before deletion.
- `move` delegates to `rename` and therefore currently implements same-filesystem rename semantics only.

### Findings

| Requirement | Result | Finding |
|---|---|---|
| No unchecked host paths from public callers | PASS | Public methods accept guest strings and route through the resolver. |
| Independent source/destination validation | PASS | `rename` and `copy` resolve each independently. |
| Final symlink deletion/rename | PASS | `NO_FOLLOW_FINAL_SYMLINK` and `Files.delete`/`Files.move` act on the link entry. |
| No recursive symlink-directory following | PASS | Directory checks use `NOFOLLOW_LINKS`; symlink entries are handled separately. |
| Preserved links cannot escape | PASS with TOCTOU limitation | Relative link targets are checked against the rootfs before preservation. |
| Dangling links and loops | PASS for tested paths | Follow mode rejects them; no-follow mode permits entry operations. |
| Child revalidation | PASS in recursive copy/delete | Child guest paths are rebuilt and validated before use. |
| Directory entry replacement during traversal | **CONCERN** | A child is enumerated as a host `Path`, then later used after validation. An attacker can replace it between checks and filesystem operation. |
| Listing boundary enforcement | **CONCERN** | `list` validates the parent but calls `metadataForHostEntry` directly on each enumerated child rather than resolving each child through `DebianPathResolver`. |

### Remaining TOCTOU exposure

Validation and filesystem use are separate operations. A directory, file, or symlink can be replaced after `resolve` or `validateForMutation` and before `Files.copy`, `Files.move`, `Files.delete`, `Files.readAttributes`, or stream traversal. Java NIO operations used here do not provide a portable openat-style directory-handle capability that would make these checks race-free. The implementation must therefore document residual TOCTOU exposure and avoid claiming race-free boundary enforcement.

## 4. Copy and replacement semantics

- Existing destinations are rejected by `copy`; there is no explicit replacement parameter for copy.
- `createFile(..., true)` explicitly deletes the existing entry before creating the replacement.
- Replacement is therefore non-atomic and can lose the old entry if creation fails.
- No temporary file, staging directory, or atomic swap is used.
- Regular file copying uses `Files.copy(..., COPY_ATTRIBUTES)`.
- Symlink copying is explicit and preserves the link text only after an inside-root check.
- Directory copying creates the destination and recursively copies children.
- Directory-to-itself and descendant destinations are rejected by `rejectDirectoryDescendant`, subject to the same concurrent replacement race described above.
- Partial copy cleanup calls `cleanupCreated`, which recursively deletes the destination path. Because ownership is not recorded, a concurrent operation could theoretically replace or add entries below that path before cleanup and have them removed.

No atomic replacement claim is justified.

## 5. Move semantics

`move` is an alias for `rename`, which calls `Files.move` without a replacement option.

- Same-filesystem moves use the filesystem move operation.
- Cross-filesystem fallback copy-then-delete is not implemented.
- A failed `Files.move` leaves the source intact in the normal failure case.
- Symlink entries are moved without following their targets.
- Directory moves into descendants are rejected before the move.
- There is no cross-filesystem move implementation to test or report as safe.

The principal failure window for implemented moves is the normal filesystem rename race: another process can alter source or destination after validation. For a future cross-filesystem move, copy and source deletion must remain separate, and source deletion must occur only after a complete successful copy and explicit verification.

## 6. Delete semantics

- Deleting `/` is rejected by `validateForMutation`.
- The resolver rejects the rootfs parent and unrelated host paths through guest-path validation and canonical parent containment.
- Final symlinks are deleted as entries; recursive deletion does not follow symlink directories.
- Non-empty directories are recursively deleted; there is no separate non-recursive delete option.
- Cancellation is checked before each entry and before recursive descent. Cancellation can leave a partially deleted directory and reports an exception rather than success.
- Partial deletion is therefore observable as a failure, but there is no structured result identifying which entries were already deleted.

Residual TOCTOU exposure remains between child validation, enumeration, and deletion.

## 7. Cancellation and progress

### Passes

- Cancellation is checked during recursive copy and recursive delete.
- Copy cancellation is checked before each entry, and cleanup is attempted after failure.
- Progress is incremented after each copied or deleted entry.
- A `CancellationException` propagates, so a cancelled synchronous operation does not later return success.

### Concerns

- A large individual regular file is copied with one `Files.copy` call. Cancellation is not checked during that byte transfer.
- Progress totals are caller-supplied and may be zero or inaccurate; progress is entry-based rather than byte-based.
- Progress is not explicitly monotonic if callbacks observe exceptions or concurrent callers use separate contexts.
- Callback exceptions propagate into the operation. They can cause cleanup, but callback behavior is not isolated from repository state.
- Cleanup after cancellation is best effort and can itself encounter races or failures.

## 8. Text reading and metadata

- `readText` checks `Files.size` before `Files.readAllBytes`, which prevents loading an already oversized file.
- **Concern:** a file can grow after the size check and before `readAllBytes`, allowing an unexpectedly large allocation. A bounded input stream or size-limited read is required for strict enforcement.
- Binary detection is bounded by the bytes read, but it only detects NUL bytes and is a heuristic.
- UTF-8 decoding uses a strict decoder and rejects malformed or unmappable input.
- `metadata` uses `NO_FOLLOW_LINKS`, so final symlink metadata describes the link entry.
- `COPY_ATTRIBUTES` is requested for regular files, but the implementation does not claim complete Unix metadata preservation and does not explicitly report which metadata could not be preserved.

## 9. Requirement-to-test mapping

### Repository tests

`DebianFileRepositoryTest` currently covers:

- Directory listing: `list_directory`
- File metadata: `metadata_file`
- File creation: `create_file`
- Directory creation: `create_directory`
- Existing destination rejection: `create_existing_rejected`
- Explicit file replacement: `explicit_replace`
- Missing parent rejection: `create_missing_parent_rejected`
- Host-path rejection: `cross_boundary_source_rejected`
- Root deletion protection: `root_delete_rejected`
- Invalid filename: `invalid_filename_rejected`
- Text reading: `read_text`
- Text size limit: `text_limit`
- NUL-based binary detection: `binary_rejected`
- Invalid UTF-8: `invalid_utf8_rejected`
- File rename: `rename_file`
- Existing rename destination: `rename_existing_destination_rejected`
- File copy: `copy_file`
- Recursive copy: `recursive_copy`
- Copy into itself: `copy_directory_into_itself`
- Move into descendant: `move_directory_into_descendant`
- Symlink rename: `rename_symlink_entry`
- Symlink target preservation after delete: `delete_symlink_preserves_target`
- External symlink rejection: `copy_external_symlink_rejected`
- Partial copy cleanup: `partial_copy_cleanup`
- Recursive delete symlink protection: `recursive_delete_does_not_follow_symlink`
- Recursive copy cancellation: `recursive_copy_cancellation`
- Cleanup after cancellation: `cancelled_copy_cleanup`
- Failure reporting: `recursive_delete_failure_reported`

`DebianPathResolverTest` covers:

- Root mapping: `root_maps_to_canonical_rootfs`
- Nested paths: `nested_path`
- Missing and existing destinations: `nonexistent_destination_allowed`, `existing_destination_detected`
- Relative and traversal rejection: `relative_path`, `relative_traversal`, `dot_component`, `dot_dot_component`, `empty_component`
- Host absolute path rejection: `absolute_host_path`, `rootfs_parent`
- NUL rejection: `nul_filename`
- Required existence: `nonexistent_required`
- Internal and external symlink modes: `inside_symlink_no_follow_preserves_link`, `inside_symlink_follow_stays_inside`, `outside_symlink_follow_rejected`, `outside_symlink_no_follow_targets_link`
- Dangling link and loop handling: `dangling_symlink_explicit_no_follow`, `dangling_symlink_follow_rejected`, `symlink_loop_follow_rejected`
- Root mutation protection: `root_mutation_rejected`
- No-follow symlink mutation: `symlink_delete_validation_does_not_follow`
- Independent destination validation: `new_rename_destination_validated_independently`
- Root parent protection: `root_parent_mutation_rejected`

## 10. Missing test coverage

The following requested areas are not covered by the current tests:

- Executor queue saturation and submission rejection.
- Conflicting concurrent operations on the same source, destination, or parent.
- Preservation of an old destination when replacement fails.
- Cleanup ownership when another operation changes the destination concurrently.
- Cancellation during a large individual file copy.
- Cancellation during recursive delete.
- Recursive copy preserving an internal symlink while preserving its target boundary.
- Cross-filesystem move failure and source preservation. The implementation has no cross-filesystem fallback path.
- Directory-entry replacement during traversal.
- Progress callback exceptions.
- Oversized text input that grows after the initial `Files.size` check.
- More robust binary content detection beyond NUL bytes.
- Structured partial-operation reporting.
- Explicit metadata preservation and unsupported metadata behavior.

## 11. Exact test results

The two Milestone 2 host suites were recompiled from the relevant Java sources into a disposable audit class directory and executed:

| Suite | Passed | Failed | Result |
|---|---:|---:|---|
| DebianFileRepositoryTest | 28 | 0 | PASS |
| DebianPathResolverTest | 25 | 0 | PASS |
| RuntimeLifecycleTest | unavailable | unavailable | Environment blocked |
| ProcessSupervisorTest | unavailable | unavailable | Environment blocked |
| AuditTest | unavailable | unavailable | Environment blocked |
| TerminalBufferTest | unavailable | unavailable | Environment blocked |

The existing compiled output did not contain the three newer test classes. The lifecycle, process, and audit harnesses also attempted to use `/data/local/tmp/...`, which is unavailable in this host environment. The first attempt therefore failed before meaningful suite execution with `FileNotFoundException`; the stale compiled output also lacked `DebianFileRepositoryTest`, `DebianPathResolverTest`, and `TerminalBufferTest`. These suites are reported as unavailable rather than counted as passes.

The focused source compilation completed successfully with three Java 8 source/target deprecation warnings.

The six-suite total is therefore **53 passed, 0 failed, and 4 unavailable**. This is not equivalent to the previous 327-test verification because four regression suites could not be executed in this environment.

## 12. Minimal required corrections before Milestone 3

1. Replace the unbounded executor queue with a bounded executor and explicit submission rejection behavior.
2. Route each listed child through the resolver or an equivalent resolver-backed metadata operation.
3. Replace `Files.readAllBytes` with a strictly bounded read that cannot exceed the configured byte limit after a concurrent file growth.
4. Define and test operation coordination for conflicting paths and parents.
5. Make cleanup ownership explicit so failed cleanup cannot remove entries created by another operation.
6. Isolate progress callback failures from repository mutation state, or document them as operation failures with deterministic cleanup.
7. Add the missing concurrency, cancellation, replacement, traversal-race, symlink-copy, and move tests before relying on the repository for UI operations.

No Milestone 3 work was started.
