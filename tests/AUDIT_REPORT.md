# Phase 1H.3.1 Independent Code Audit Report

**Date:** 2026-12-10
**Scope:**
- [RuntimeController.java](file:///data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/RuntimeController.java) (509 lines)
- [RuntimeState.java](file:///data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/RuntimeState.java) (404 lines)
- [RuntimeLifecycleTest.java](file:///data/data/com.termux/files/home/GhostOS/phase1h3/tests/RuntimeLifecycleTest.java) (272 lines)
- [AuditTest.java](file:///data/data/com.termux/files/home/GhostOS/phase1h3/tests/AuditTest.java) (425 lines)
- [progress.md](file:///data/data/com.termux/files/home/GhostOS/progress.md)
- [PHASE_1H3_RUNTIME_LIFECYCLE_DESIGN.md](file:///data/data/com.termux/files/home/GhostOS/PHASE_1H3_RUNTIME_LIFECYCLE_DESIGN.md)

**Production Preservation:** No production files, APKs, native binaries, or production rootfs/state were modified. All audit tests ran against disposable directories under `phase1h3/scratch/`.

---

## Executive Summary & Recommendation

- **Phase 1H.3.1 Approval:** **APPROVED** (Remediation complete for A-01 through A-05; verified 2026-12-10)
- **Can Phase 1H.3.2 Begin?** **YES — cleared to begin Phase 1H.3.2 (`ProcessSupervisor`) upon user approval.**

All `HIGH` and `MEDIUM` audit findings (A-01 through A-05) have been resolved and verified with regression tests. Remaining `LOW` findings (A-06, A-07) are intentionally deferred to Phase 1H.3.5 (`dpkg_in_progress` recovery branching) and Phase 1H.3.2+ (`RuntimeController` `dpkg_in_progress` routing).

---

## Severity Matrix & Audit Findings

| ID | Severity | Area | File & Method | Summary |
|---|---|---|---|---|
| **A-01** | **HIGH** | Lock Ownership | `RuntimeController.fail()` (`L321-335`) | Releases `runtime.lock` unconditionally even when `persistTransition(FAILED)` fails, and releases lock before `ProcessSupervisor` (1H.3.2) can confirm guest termination. |
| **A-02** | **HIGH** | Lock Ownership | `RuntimeController.completeStop()` (`L370-408`) | Write failure in `completeStop()` leaves controller in `STOPPING` with `runtime.lock` permanently held (leaked) until process death or `fail()`. |
| **A-03** | **MEDIUM** | State Persistence | `RuntimeState.write()` (`L164-188`) | Missing parent-directory `fsync` after `tmp.renameTo(stateFile)`, and `fos.getFD().sync()` silently ignores all `IOException`s. |
| **A-04** | **MEDIUM** | Generation Safety | `RuntimeState.write()` (`L164-188`), `RuntimeController` | No generation compare-and-swap (CAS) on disk write; if two `RuntimeController` instances are constructed directly (bypassing `getInstance()`), stale `cachedData` is only blocked by `FileLock` (`OverlappingFileLockException` in same JVM). |
| **A-05** | **MEDIUM** | Concurrency / Lock | `RuntimeController` (`L34, L41-51`) | Public constructor allows bypassing `getInstance()`, enabling multiple `RuntimeController` instances in one JVM to hit `OverlappingFileLockException` on `runtime.lock`. |
| **A-06** | **LOW** | Recovery / State | `RuntimeController.bootstrapFromDisk()` (`L111-116`) | Treats crash from `RUNNING`, `STARTING`, and `STOPPING` identically (`STOPPED` + `recoveryPending=true`). Acceptable for 1H.3.1, but 1H.3.5 must branch on `dpkg_in_progress` and interrupted `STOPPING`. |
| **A-07** | **LOW** | State Persistence | `RuntimeState.java` (`L278-293`) | Legacy `setState()` and `setDpkgInProgress()` methods remain public on `RuntimeState` and bypass `RuntimeController` locking/serialization. |
| **A-08** | **LOW** | Test Quality | `RuntimeLifecycleTest.java` | Lacks tests for `fail()` write-failure lock release, `completeStop()` write-failure lock leak, dual-controller contention, `RECOVERING -> FAILED`, and `resetFromFailed()` when `dpkg_in_progress=true`. |

---

## Detailed Findings & Evidence

### A-01 [HIGH] — `RuntimeController.fail()` releases `runtime.lock` even if persistence fails (and before process termination in 1H.3.2)
- **Location:** [RuntimeController.java#L321-L335](file:///data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/RuntimeController.java#L321-L335)
- **Implementation:**
  ```java
  TransitionResult res = persistTransition(RuntimeState.State.FAILED, true, true, msg);
  runtimeState.releaseLock();
  return res;
  ```
- **Evidence (`AuditTest` Test 7):** When `state.json` write fails during `fail()`, `persistTransition` returns `Outcome.FAILED` and leaves `currentState` in `STARTING`, yet `runtimeState.releaseLock()` still executes on line 333. `AuditTest` verified that a second controller `c2` immediately acquired `runtime.lock` and transitioned to `STARTING` (`audit7_fail_outcome_FAILED`, `audit7_state_remains_STARTING`, `audit7_c2_acquires_released_lock`).
- **1H.3.2 Implication:** Once `ProcessSupervisor` exists, releasing `runtime.lock` in `fail()` while a PRoot/guest process is still alive would allow a new startup to run concurrently against the same rootfs.
- **Required Correction:**
  1. Only release `runtime.lock` in `fail()` after confirming no active guest process remains (in 1H.3.2).
  2. If `persistTransition(FAILED)` fails due to `IO_ERROR`, do not silently drop into an unlocked `STARTING` state; either keep the lock or explicitly mark the controller locked-failed until resolved.

### A-02 [HIGH] — `RuntimeController.completeStop()` leaks `runtime.lock` on write failure
- **Location:** [RuntimeController.java#L381-L400](file:///data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/RuntimeController.java#L381-L400)
- **Implementation:** `runtimeState.releaseLock()` is at line 399, after the `try { runtimeState.write(next); } catch (IOException e) { return ... FAILED; }` block.
- **Evidence (`AuditTest` Test 3):** Replacing `state.json` with a directory causes `completeStop()` to return `Outcome.FAILED` (`IO_ERROR`) with `currentState == STOPPING`, while `runtime.lock` remains held (`audit3_completeStop_fails`, `audit3_state_unchanged`, `audit3_c2_rejected_lock_held`).
- **Required Correction:** Document/enforce the recovery path from `STOPPING` write failure (`fail(...)` must be callable from `STOPPING` — which it currently is — and callers must invoke `fail()` or retry `completeStop()` so the lock is not stranded).

### A-03 [MEDIUM] — `RuntimeState.write()` omits parent-directory `fsync` and swallows `fos.getFD().sync()` `IOException`
- **Location:** [RuntimeState.java#L164-L188](file:///data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/RuntimeState.java#L164-L188)
- **Implementation:** `fos.getFD().sync()` catches `IOException ignored` (`L171-175`), and after `tmp.renameTo(stateFile)` (`L184`), `stateDir` is never `fsync`'d.
- **Impact:** On sudden power loss or kernel panic immediately after `renameTo`, the directory entry update is not guaranteed durable on ext4/f2fs. Swallowing `IOException` on `sync()` also masks real storage I/O errors during `write()`.
- **Evidence:** Inspected `RuntimeState.java#L164-L188`; verified `AuditTest` Test 5 & Test 9 pass on normal FS, confirming the code path.
- **Required Correction:** On Android/Linux, `fsync` the parent directory (`FileChannel.open(stateDir.toPath(), StandardOpenOption.READ).force(true)` on API 26+, `minSdk=29`), and only ignore `SyncFailedException` / `EINVAL` on virtual filesystems rather than all `IOException`s.

### A-04 [MEDIUM] — No generation compare-and-swap (CAS) in `RuntimeState.write()`
- **Location:** [RuntimeState.java#L164-L188](file:///data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/RuntimeState.java#L164-L188)
- **Implementation:** `write(Data d)` unconditionally overwrites `state.json` without checking that on-disk `generation <= d.generation`.
- **Evidence (`AuditTest` Test 6):** Protected in practice by `FileLock` (`c2.beginStart()` was `REJECTED` with `OverlappingFileLockException`), so `c2` could not overwrite `c1`'s generation 2. However, if a caller ever invokes `RuntimeState.write()` directly without holding `runtime.lock`, an older generation could overwrite a newer one.
- **Required Correction:** Add a monotonic generation guard or restrict `write()` visibility once legacy helpers are removed.

### A-05 [MEDIUM] — Public `RuntimeController` constructor bypasses `getInstance()` singleton
- **Location:** [RuntimeController.java#L34-L51](file:///data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/RuntimeController.java#L34-L51)
- **Evidence (`AuditTest` Test 1 & Test 6):** Two `RuntimeController` instances created via `new RuntimeController(...)` in the same JVM both pass `synchronized` on their own monitors and collide in `FileChannel.tryLock()`, throwing `OverlappingFileLockException` (caught and turned into `REJECTED` by `RuntimeState.tryLock()`).
- **Required Correction:** Keep the constructor package-private for unit tests, and ensure all production Android code uses `RuntimeController.getInstance(context, prootSha256)`.

### A-06 [LOW] — `bootstrapFromDisk()` treats crashed `STARTING`, `RECOVERING`, `RUNNING`, and `STOPPING` identically
- **Location:** [RuntimeController.java#L106-L121](file:///data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/RuntimeController.java#L106-L121)
- **Evidence (`AuditTest` Test 10):** Confirmed all transient states boot into `STOPPED` with `recoveryPending=true`.
- **Assessment:** Safe for Phase 1H.3.1 (never trusts stale PIDs, never auto-deletes rootfs). Phase 1H.3.5 will need to inspect `dpkg_in_progress` and interrupted `STOPPING` during `RECOVERING`.

### A-07 [LOW] — Legacy `setState()` / `setDpkgInProgress()` on `RuntimeState` bypass `RuntimeController`
- **Location:** [RuntimeState.java#L278-L293](file:///data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/RuntimeState.java#L278-L293)
- **Assessment:** `setState()` and `setDpkgInProgress()` perform unsynchronized read-modify-write outside `RuntimeController`. Ensure `dpkg_in_progress` updates in 1H.3.2+ go through `RuntimeController`.

### A-08 [LOW] — Test quality gaps in `RuntimeLifecycleTest.java`
- `RuntimeLifecycleTest.java` (`78/78` passing) uses real `RuntimeController`/`RuntimeState` on disposable directories (no mocks, no production mutation).
- Gaps identified and now covered by `AuditTest.java` (`53/53` passing):
  1. Dual-controller lock contention (`OverlappingFileLockException` handling).
  2. `completeStop()` write-failure lock retention.
  3. `fail()` write-failure lock release behavior.
  4. `resetFromFailed()` preservation of `dpkg_in_progress=true` and `recoveryPending=true`.
  5. Stale 0-byte `runtime.lock` acquisition after crash.
  6. Bootstrap behavior across `RUNNING`, `STARTING`, `STOPPING`, and `STOPPED`.

---

## Audit Area Verification Summary

1. **Lock Ownership:** `tryLock()` uses `FileChannel.tryLock()` on `runtime/runtime.lock`, which is OS-enforced across process death. Single-controller concurrency is serialized via `synchronized`. Gaps A-01 and A-02 identified on `fail()` and `completeStop()` error paths.
2. **State Persistence:** Atomic `state.json.tmp` -> `flush()` -> `sync()` -> `renameTo(state.json)` preserves previous valid `state.json` on write/rename failure and cleans up `state.json.tmp`. Gap A-03 identified for parent-dir `fsync`.
3. **Generation Safety:** Generation increments by `+1` exclusively inside `beginStart()` after lock acquisition and validation (`L246`). Survives restarts. Concurrent `beginStart()` calls coalesce (`ALREADY_IN_PROGRESS`).
4. **Recovery Correctness:** No host PID is persisted or trusted. Crashed transient states boot to `STOPPED` with `recoveryPending=true`, forcing `STARTING -> RECOVERING -> RUNNING` (skipping `RECOVERING` is `REJECTED`). No destructive rootfs actions occur.
5. **State-Machine Correctness:** All invalid transitions are rejected; `CORRUPTED`, `SCHEMA_MISMATCH`, and `PATH_MISMATCH` boot to `FAILED` and cannot be bypassed via `resetFromFailed()`. `resetFromFailed()` preserves `dpkg_in_progress` and `recoveryPending`.

---

## Test Execution Results (Post-Remediation)

- **Audit Suite (`AuditTest.java`):** `86/86 PASSED` (`0 FAILED`)
  - Command: `java -cp out/audit-tests com.ghost.ghostos.runtime.AuditTest /data/data/com.termux/files/home/GhostOS/phase1h3/scratch/audit_test`
- **Lifecycle Suite (`RuntimeLifecycleTest.java`):** `78/78 PASSED` (`0 FAILED`)
  - Command: `java -cp out/audit-tests com.ghost.ghostos.runtime.RuntimeLifecycleTest /data/data/com.termux/files/home/GhostOS/phase1h3/scratch/lifecycle_test`
- **State Validation Suite (`RuntimeStateTest.java`):** `12/12 PASSED` (`0 FAILED`)
  - Command: `java -cp out/audit-tests com.ghost.ghostos.runtime.RuntimeStateTest /data/data/com.termux/files/home/GhostOS/phase1h3/scratch/state_test`
- **Full Java Compilation (`--release 8` vs `android-34/android.jar`):** `PASSED` (`0` errors)
- **External `DiagActivity` Security Test (`phase1h1/tests/test-external-diag.sh`):** `PASSED` (`Permission Denial ... not exported from uid 10663`)
