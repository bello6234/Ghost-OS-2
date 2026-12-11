# Phase 1H.3.2 Report: Process Ownership & Supervision

**Date:** 2026-12-10
**Milestone:** Phase 1H.3.2 — `ProcessSupervisor`
**Status:** COMPLETE

---

## 1. Architecture & Ownership Boundaries

- **`ProcessSupervisor`** ([ProcessSupervisor.java](file:///data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/ProcessSupervisor.java)) is the centralized registry and termination manager for guest processes started by GhostOS.
- **No Circular Dependencies:** `ProcessSupervisor` reads `(state, generation)` exclusively via `ProcessSupervisor.LifecycleAuthority` (`() -> new LifecycleSnapshot(getState(), getGeneration())`) and **never** mutates `RuntimeController` lifecycle state directly.
- **No External Process Adoption:** Only `java.lang.Process` handles registered via `registerProcess(...)` are managed. Unknown/external processes are never adopted, no persisted host PIDs are trusted across restarts, and broad process-name matching (`killall`, `pkill`) is never used.

---

## 2. Session ID Design & Generation Enforcement

- **Session IDs:** Monotonically increasing `"sess-1"`, `"sess-2"`, ... via `AtomicLong nextSessionSeq`.
- **Eligible States:** Registration is allowed only in `STARTING`, `RECOVERING`, and `RUNNING`. `STOPPED`, `STOPPING`, and `FAILED` always reject registration.
- **Duplicate Prevention:** `IdentityHashMap<Process, String> activeByProcess` rejects duplicate registration of the same `Process` instance.
- **Generation Safety:**
  - `registerProcess(...)` rejects `expectedGeneration <= 0` or `expectedGeneration != currentSnapshot.generation`.
  - Reaper threads suppress `CompletionCallback.onProcessExited(...)` if `authority.getLifecycleSnapshot().generation != entry.info.generation`, preventing stale-generation callbacks from mutating a newer generation.

---

## 3. Termination & Reaping Guarantees / Limitations

1. **Controlled Escalation:** `terminateProcess` / `terminateAll` sends graceful `process.destroy()` (`SIGTERM`), waits up to `graceTimeoutMs`, escalates to `process.destroyForcibly()` (`SIGKILL`), and confirms exit via `process.waitFor(DEFAULT_FORCE_WAIT_MS, MILLISECONDS)`.
2. **Confirmed Cleanup Only:** Entries are removed from `activeBySession` / `activeByProcess` **only** after `waitFor()` confirms `!process.isAlive()`. If a process refuses to die, it remains in the active registry, `TerminationResult.allTerminated` returns `false`, and `RuntimeController` keeps `runtime.lock` held.
3. **RuntimeController Integration ([RuntimeController.java](file:///data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/RuntimeController.java)):**
   - `stopAndDrain(graceTimeoutMs)` transitions to `STOPPING` (blocking new registrations), calls `processSupervisor.terminateAll(graceTimeoutMs)` outside the `RuntimeController` monitor (preventing reaper deadlock), and calls `completeStop()` only if `allTerminated == true`.
   - `completeStop()` rejects if `processSupervisor.getActiveCount() > 0`.
   - `fail()` retains `runtime.lock` if `guestProcessMayBeAlive || processSupervisor.getActiveCount() > 0`.
   - `confirmFailureGuestStopped()` rejects while `processSupervisor.getActiveCount() > 0`.
4. **Limitation:** `java.lang.Process` does not natively wait on detached grandchild process groups if a guest daemon ignores `--kill-on-exit` or forks into a new session; `--kill-on-exit` on `libproot.so` + Android UID process-group isolation remain the primary child-reaping boundary until Phase 1H.3.5.

---

## 4. Package-Manager Serialization (`dpkg_in_progress`)

- `ProcessSupervisor` maintains an exclusive package-manager slot (`packageManagerActive`, `packageManagerGeneration`, `packageManagerSessionId`) enforced both in `registerProcess(..., PACKAGE_MANAGER, ...)` and `tryAcquirePackageManagerSlot(gen)`.
- `RuntimeController.beginPackageManagerOperation()` acquires the slot and persists `dpkg_in_progress = true` with generation CAS protection.
- `RuntimeController.completePackageManagerOperation(generation, clearDpkgFlag)` rejects stale-generation calls, releases the slot, and clears `dpkg_in_progress` only for the matching active generation.
- **Recovery after process death (deferred to Phase 1H.3.5):** On restart, `ProcessSupervisor` starts empty (`activeCount == 0`, `packageManagerActive == false`), while `state.json` preserves `dpkg_in_progress = true` and sets `recoveryPending = true` so Phase 1H.3.5 `RECOVERING` can run `dpkg --configure -a` and `dpkg --audit` before clearing the flag. No automatic `dpkg` repair or rootfs modification is performed in 1H.3.2.

---

## 5. Verification Results

- **`ProcessSupervisorTest`:** `102/102 PASSED` (`0 FAILED`)
- **`RuntimeLifecycleTest`:** `78/78 PASSED` (`0 FAILED`)
- **`AuditTest`:** `86/86 PASSED` (`0 FAILED`)
- **`RuntimeStateTest`:** `12/12 PASSED` (`0 FAILED`)
- **Full Java Compilation (`javac --release 8` vs `android-34/android.jar`):** `PASSED` (`0` errors)
- **External `DiagActivity` Security Test (`test-external-diag.sh`):** `PASSED` (`Permission Denial ... not exported from uid 10663`)
