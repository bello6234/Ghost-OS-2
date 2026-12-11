# GhostOS Phase 1H.5 — Milestone 1 Follow-up Audit

## Scope inspected

Inspected without modifying files:

- `apk/src/com/ghost/ghostos/runtime/FileStorageSection.java`
- `apk/src/com/ghost/ghostos/runtime/DebianFileEntry.java`
- `apk/src/com/ghost/ghostos/runtime/FileManagerState.java`
- `apk/src/com/ghost/ghostos/runtime/DebianPathResolver.java`
- `tests/DebianPathResolverTest.java`

No source files were edited, no APK was built or installed, and the Debian rootfs was not modified.

## 1. Path-resolution trace

### Root `/`

`resolve("/", mode, requireExists)` validates the special root path, checks that the resolver’s canonical rootfs is still a directory when existence is required, and returns the canonical rootfs with `isRoot() == true`.

`validateForMutation()` rejects this result unconditionally, preventing mutation of the rootfs directory itself.

### Ordinary and nested paths

For a path such as `/etc/hosts`:

1. The path is checked as a logical guest path.
2. The root-relative portion is resolved below the canonical rootfs.
3. The parent is canonicalized with `toRealPath()`.
4. The canonical parent is checked with `Path.startsWith(rootPath)`.
5. The final entry is resolved beneath that verified parent.

### Relative, malformed, and traversal paths

Rejected by `validateGuestPath()`:

- Null and empty paths.
- Paths not beginning with `/`.
- NUL characters.
- Repeated leading separators such as `//etc`.
- Empty path components such as `/etc//hosts`.
- `.` components.
- `..` components.

Rejecting every `..` component is stricter than merely normalizing traversal and prevents paths such as `/etc/../root` from being accepted.

### Host absolute paths

The canonical rootfs path and paths below it are rejected when supplied as guest strings. This prevents callers from passing the app-private host rootfs path directly.

The API necessarily accepts Debian absolute paths beginning with `/`; therefore an arbitrary host path that happens to also be a valid Debian logical path cannot be distinguished from a guest path by syntax alone. The resolver relies on its guest-path contract and canonical rootfs containment.

### Intermediate symlinks

Intermediate components are handled by canonicalizing the parent with `parent.toRealPath()`:

- An intermediate symlink staying inside the rootfs resolves successfully.
- An intermediate symlink escaping the rootfs is rejected by `ensureInside()`.
- A dangling or looping intermediate symlink causes `toRealPath()` to fail.

### Final symlinks

#### `FOLLOW_FINAL_SYMLINK`

When the final entry exists, `target.toRealPath()` follows it and `ensureInside()` checks the final canonical target.

- Ordinary file: follows successfully.
- Internal symlink: follows successfully if the target remains inside rootfs.
- External symlink: rejected.
- Dangling symlink: rejected because `toRealPath()` fails.
- Symlink loop: rejected because `toRealPath()` fails.

#### `NO_FOLLOW_FINAL_SYMLINK`

The final entry is preserved beneath the already-canonical parent. `Files.exists(..., NOFOLLOW_LINKS)` detects the directory entry without following its target.

- Ordinary file: returned directly.
- Internal symlink: returned as the link entry.
- External symlink: returned as the link entry.
- Dangling symlink: returned as the link entry when existence is required.
- Symlink loop: returned as the link entry.

This is the correct mode for unlinking or renaming a symlink itself.

### Nonexistent destinations

A nonexistent final destination can be resolved with `requireExists == false`.

The parent must already exist because `parent.toRealPath()` is required. The parent must also remain inside the canonical rootfs. This supports safe preparation for file and directory creation, subject to a second validation immediately before mutation.

## 2. Security findings

| Requirement | Result | Finding |
|---|---|---|
| Map `/` to canonical rootfs | PASS | Special root branch returns canonical rootfs. |
| Protect rootfs from mutation | PASS | `validateForMutation()` rejects `isRoot()`. |
| Reject relative paths | PASS | First-character validation. |
| Reject `..` traversal | PASS | All `..` components rejected. |
| Reject malformed paths | PASS | Empty components, `.` and repeated leading separators rejected. |
| Reject NUL characters | PASS | Explicit NUL check. |
| Reject canonical host rootfs path | PASS | Canonical rootfs prefix check. |
| Protect intermediate symlinks | PASS | Parent `toRealPath()` plus canonical containment. |
| Protect external final symlinks | PASS | Follow mode canonicalizes final target and checks containment. |
| Handle dangling final symlinks | PASS | Follow mode fails; no-follow mode preserves the entry. |
| Handle symlink loops | PASS | Follow mode fails through `toRealPath()`. |
| No-follow link deletion/rename | PASS with caller obligation | No-follow returns the link entry, but callers must use the correct mode. |
| Resolve nonexistent destination | PASS | Existing canonical parent is required. |
| Protect rootfs parent | PASS in tested scenario | Host rootfs parent is not accepted as a guest path and cannot resolve through the rootfs. |
| Protect unrelated app-private paths | CONCERN | No explicit test proves this. Rejection currently occurs because such paths normally do not have a valid parent beneath the rootfs. |
| Canonical component containment | PASS | Uses `Path.startsWith()` on canonical `Path` objects, not string prefixes. |
| Race-free mutation | CONCERN | Validation and mutation are separate filesystem operations. TOCTOU races remain. |
| Mutation intent enforcement | CONCERN | `validateForMutation()` does not distinguish create, overwrite, rename, delete, or source/destination pairs. |
| Immutable metadata models | PASS | Models use final fields, primitives, enums, and immutable strings; no mutable collections are exposed. |

## 3. Mutation semantics

`validateForMutation()` performs three checks:

1. Resolves the path using the requested link mode.
2. Applies existence requirements.
3. Rejects the rootfs itself.

This is sufficient as a low-level path-boundary check, but it is not a complete operation policy.

### Create

Works for a nonexistent final destination when the parent exists and remains inside rootfs. The eventual creator must still revalidate immediately before creation.

### Overwrite

The resolver can return an existing target, but it does not decide whether overwriting is permitted. A repository must explicitly reject or confirm replacement and must validate the target type.

### Rename

The source and destination must be resolved independently. The current resolver has no pair-level method to prevent moving a directory into itself or to enforce destination replacement policy.

### Delete

Deletion or renaming of a final symlink must use `NO_FOLLOW_FINAL_SYMLINK`. If a caller mistakenly uses `FOLLOW_FINAL_SYMLINK`, the returned `File` refers to the target and the operation can act on the target rather than the link entry.

### Required pre-Milestone-2 improvement

Add operation-specific repository methods or a mutation-operation abstraction that makes link semantics explicit, for example:

- `deleteEntry()` and `renameEntry()` always use no-follow final resolution.
- `readTarget()` and metadata-follow operations use follow resolution.
- Copy/move validates source and destination independently and rejects destination-inside-source cases.
- Create and overwrite have explicit existence policies.

## 4. Path normalization and containment

The resolver does not normalize arbitrary traversal into a different valid path. It rejects `.` and `..` components before resolution.

Containment is checked with:

```java
candidate.startsWith(rootPath)
```

Both values are canonical `Path` objects, so this is component-aware containment rather than a raw string prefix comparison. Intermediate parents and followed final symlink targets are checked.

## 5. Race-condition limitations

The implementation does not provide atomic validation-and-mutation. A concurrent process could replace a path component after validation and before the caller performs a filesystem operation.

The current mitigation is:

- Canonicalize parents.
- Resolve immediately before mutation.
- Validate source and destination separately.
- Pass the resolved object directly to the operation.

This narrows the window but does not make operations race-free. Java and Android filesystem APIs available here do not provide the required directory-handle or openat-style guarantees through this abstraction.

## 6. Model immutability

`FileStorageSection` is an enum.

`DebianFileEntry` is final and stores only final primitive, enum-equivalent, and `String` fields. It exposes no mutable collections.

`FileManagerState` is final and stores final fields. Its error and path values are strings, and it exposes no mutable collections.

`ResolvedPath` is also final in practice through private final fields. `java.io.File` is a mutable-looking path value but does not mutate filesystem state itself; callers remain responsible for using it only after validation.

## 7. Requirement-to-test mapping

| Requirement | Test method or assertion | Coverage |
|---|---|---|
| Root mapping | `root_maps_to_canonical_rootfs` | Covered |
| Nested path | `nested_path` | Covered |
| Relative path rejection | `relative_path` | Covered |
| Relative traversal | `relative_traversal` | Covered |
| Host rootfs path | `absolute_host_path` | Covered for canonical rootfs path |
| Rootfs parent | `rootfs_parent`, `root_parent_mutation_rejected` | Covered indirectly |
| `.` component | `dot_component` | Covered |
| `..` component | `dot_dot_component` | Covered |
| Repeated separator | `empty_component` | Covered |
| NUL | `nul_filename` | Covered |
| Missing required path | `nonexistent_required` | Covered |
| Existing destination | `existing_destination_detected` | Covered |
| Missing destination | `nonexistent_destination_allowed` | Covered |
| Internal final symlink, no-follow | `inside_symlink_no_follow_preserves_link` | Covered |
| Internal final symlink, follow | `inside_symlink_follow_stays_inside` | Covered |
| External final symlink, follow | `outside_symlink_follow_rejected` | Covered |
| External final symlink, no-follow | `outside_symlink_no_follow_targets_link` | Covered |
| Dangling final symlink, no-follow | `dangling_symlink_explicit_no_follow` | Covered |
| Dangling final symlink, follow | `dangling_symlink_follow_rejected` | Covered |
| Symlink loop, follow | `symlink_loop_follow_rejected` | Covered |
| Root mutation | `root_mutation_rejected` | Covered |
| Symlink entry mutation | `symlink_delete_validation_does_not_follow` | Covered for validation |
| Independent destination validation | `new_rename_destination_validated_independently` | Covered minimally |
| Initial state model | `initial_file_manager_state` | Covered |

## 8. Missing test coverage

The following tests should be added before or during the next filesystem-operation milestone:

1. **Intermediate internal symlink** — proves a parent symlink inside rootfs is followed safely.
2. **Intermediate external symlink** — proves a parent symlink escaping rootfs is rejected.
3. **Intermediate dangling symlink** — makes the failure behavior explicit.
4. **Intermediate symlink loop** — makes loop rejection explicit.
5. **Ordinary file in `NO_FOLLOW_FINAL_SYMLINK` mode** — currently inferred but not directly asserted.
6. **Symlink loop in no-follow mode** — proves the loop is treated as a link entry without following it.
7. **Missing parent directory** — confirms nonexistent final destinations are rejected when their parent does not exist.
8. **Unrelated app-private directory** — explicitly verifies a path outside rootfs cannot be targeted.
9. **Directory creation and file creation** — exercises validated nonexistent destinations.
10. **Overwrite policy** — confirms existing targets are rejected or handled only through an explicit policy.
11. **Source/destination pair validation** — rejects directory moves into descendants and cross-boundary destinations.
12. **Actual no-follow delete and rename** — verifies the link remains removed or renamed while its target remains intact.
13. **TOCTOU behavior** — documents expected failure when a path changes after validation; this cannot prove race freedom.
14. **Model immutability** — constructor validation and equality/hash behavior for metadata models.

The current suite validates resolver results but does not perform actual delete or rename operations, so it does not yet prove mutation behavior end to end.

## 9. Test results

All available suites were run read-only.

- `DebianPathResolverTest`: **25 passed, 0 failed**
- `RuntimeLifecycleTest`: **78 passed, 0 failed**
- `ProcessSupervisorTest`: **102 passed, 0 failed**
- `AuditTest`: **86 passed, 0 failed**
- `TerminalBufferTest`: **8 passed, 0 failed**

Total: **299 passed, 0 failed**

The first AuditTest invocation used the wrong working directory and produced a class-not-found error; it was rerun correctly and completed with 86/86 passing. That invocation error is not counted as a test failure.

## 10. Minimal corrections before Milestone 2

Before implementing file operations, add an operation-aware repository layer that:

- Forces no-follow semantics for symlink deletion and rename.
- Defines explicit create, overwrite, rename, copy, move, and delete policies.
- Validates source and destination as a pair where required.
- Protects against directory moves into descendants.
- Adds explicit intermediate-symlink and actual-mutation tests.
- Documents the remaining TOCTOU limitation.

The current Milestone 1 resolver is suitable as a boundary primitive, but `validateForMutation()` alone should not be treated as a complete safe file-operation API.

Milestone 2 has not started.
