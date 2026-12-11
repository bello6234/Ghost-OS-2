# Phase 1H.4.1 Report: UI Stability Remediation

**Date:** 2026-12-10  
**Build Artifact:** [GhostOS-runtime-1h4-debug.apk](file:///data/data/com.termux/files/home/GhostOS/phase1h3/apk/GhostOS-runtime-1h4-debug.apk)  
**Test Target:** `emulator-5554` (`2409BRN2CA` / Android 16 API 36, `arm64-v8a`, UID `10663`) + Termux JVM regression suites.

---

## 1. ANR Diagnosis & Root Cause (Task A)

- **Observed Failure:** Running `apt list` triggered `WindowManager: ANR in Window{... com.ghost.ghostos.runtime.MainActivity}` (`Input dispatching timed out ... Waited 10000ms`).
- **Dropbox Stack Trace (`data_app_anr`):**
  - `"main" prio=5 tid=1 Runnable` blocked inside `android.text.StaticLayout.generate` <- `DynamicLayout.reflow` <- `TextView.setText` <- `MainActivity.appendTerminalSpan` (`MainActivity.java:631`) <- `MainActivity$2.onCompleted` (`MainActivity.java:586`).
- **Root Causes Identified:**
  1. **Main-thread layout of ~1 MB text in `MainActivity`:** `termBuffer` was an unbounded `SpannableStringBuilder`, and `appendTerminalSpan()` called `termOutputView.setText(termBuffer)` on the Android main thread. Delivering ~1 MB of `apt list` output in a single `onCompleted` callback forced `TextView` (`DynamicLayout`/`StaticLayout`/`MeasuredParagraph`) to synchronously measure and lay out 15,000+ lines on the UI thread (>10s).
  2. **Silent truncation & pipe stop in `ProotLauncher`:** `copyBounded()` stopped reading at `MAX_OUTPUT_BYTES` (1 MB) without draining remaining pipe bytes or emitting a truncation notice, and only returned output after process exit.

### Remediation Implemented
- **`ProotLauncher.java` & `ProotRuntime.java` & `RuntimeService.java`:**
  - Added `ProotLauncher.OutputListener` (`onStdout`, `onStderr`) and `RuntimeService.CommandCallback.onOutput(String chunk, boolean isStderr)` so stdout/stderr chunks stream off-thread (`commandExecutor` / `ghostos-err-*` thread) as they arrive.
  - Updated `ProotLauncher.copyBounded(...)` to drain remaining pipe bytes after `MAX_OUTPUT_BYTES` (preventing child pipe stall) and emit an explicit truncation notice (`[... output truncated at 1024 KB capture limit; <N> bytes discarded ...]`).
- **`MainActivity.java`:**
  - Replaced `termOutputView.setText(termBuffer)` rebuilds with `TextView.BufferType.EDITABLE` + incremental `Editable.append(...)` / `Editable.delete(...)`.
  - Added a thread-safe `ArrayDeque<OutputSpan>` queue coalescing UI updates every `60ms` (`UI_FLUSH_INTERVAL_MS`), capped at `MAX_TERMINAL_CHARS = 24_000` (`TRIM_TARGET_CHARS = 18_000`).
  - Older output discarded (either in the queue or from the front of `Editable`) is explicitly reported at the top of the terminal view (`[... earlier terminal output discarded; <N> KB / <M> chars omitted]`).
  - Preserved separate stdout (`TEXT_PRIMARY`) and stderr (`ACCENT_RED`) styling, command cancellation (`Cancel` button + `activeCommandSessionId`), and `uiHandler.removeCallbacksAndMessages(null)` in `onDestroy()`.

---

## 2. `DiagActivity` Lifecycle Diagnosis & Fix (Task B)

- **Observed Exception (`data_app_crash`):**
  `java.lang.IllegalStateException: Activity {com.ghost.ghostos.runtime/com.ghost.ghostos.runtime.DiagActivity} did not call finish() prior to onResume() completing` (recorded at `2026-12-10 03:58:30` from pre-1H.1 exported invocation tests).
- **Root Cause:** `DiagActivity` uses `android:theme="@android:style/Theme.NoDisplay"`, which requires `isFinishing()` to be `true` before `Activity.performResume()` completes. If `DiagActivity` is resumed/recreated or `onResume()` is reached without `finish()` having completed, Android throws `IllegalStateException`.
- **Fix in [DiagActivity.java](file:///data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/DiagActivity.java):**
  - Guarded `onCreate()`, `onStart()`, and `onResume()` with `if (!isFinishing()) { finish(); }` (called before `super.onResume()`).
  - Preserved `android:exported="false"`, `android:theme="@android:style/Theme.NoDisplay"`, no launcher intent filter, and no external `test_cmd` input in [AndroidManifest.xml](file:///data/data/com.termux/files/home/GhostOS/phase1h3/apk/AndroidManifest.xml).

---

## 3. Regression Test Results (Task C)

| # | Test Case | Result | Evidence |
|---|---|---|---|
| 1 | `apt list` substantial output | **PASSED** | Completed cleanly (`0` ANRs); top banner showed `[... earlier terminal output discarded; 1006 KB / 1030850 chars omitted]`; screenshot `1h41-apt-list.png` |
| 2 | `apt update` prolonged execution | **PASSED** | Streamed stdout + red stderr warnings incrementally; completed `[exit=0 • 99281ms]`; screenshot `1h41-apt-update.png` |
| 3 | Invalid command with stderr | **PASSED** | `nonexistent_cmd_xyz` -> `/bin/bash: line 1: nonexistent_cmd_xyz: command not found [exit=127 • 174ms]` |
| 4 | Command cancellation | **PASSED** | `sleep 20` enabled `Cancel` button (`enabled=true`); tapping `Cancel` terminated process and re-enabled `Execute` |
| 5 | Repeated commands without UI freeze | **PASSED** | `echo REPEAT_1` (`112ms`), `echo REPEAT_2` (`85ms`) executed back-to-back smoothly |
| 6 | Large output followed by another command | **PASSED** | `echo AFTER_LARGE_OK` immediately after `apt list` succeeded (`[exit=0 • 177ms]`) |
| 7 | Activity background/foreground transitions | **PASSED** | `KEYCODE_HOME` -> `am start -W MainActivity` (`HOT`, `252ms`) preserved state and UI responsiveness |
| 8 | Start and stop Debian with responsive UI | **PASSED** | `Stop Debian` -> `STOPPED`; `Start Debian` -> `RUNNING` |
| 9 | `DiagActivity` external invocation rejection | **PASSED** | `test-external-diag.sh`: `SecurityException: Permission Denial ... not exported from uid 10663`, `RESULT: PASS - rejected, marker absent` |
| 10 | Lifecycle & process-supervision suites | **PASSED** | `RuntimeStateTest` `12/12`, `RuntimeLifecycleTest` `78/78`, `AuditTest` `86/86`, `ProcessSupervisorTest` `102/102` (**278/278 PASSED**) |

- **Logcat Check:** `0` ANRs and `0` `DiagActivity` crashes after remediation.

---

## 4. Protected Baseline Hashes (Unchanged)

- `phase1g/apk/GhostOS-runtime-1g-debug.apk`: `5c4c45548be4faa6d6273a79a1dbde7db30469ad7ead1a4246cb616c9769729d`
- `phase1g/apk/GhostOS-runtime-1g.apk`: `61c5d358b12944635eedb5b44292f0ee08894ea19bc163b066cf618af5b2da44`
- `phase1h1/apk/GhostOS-runtime-1h1-debug.apk`: `5ee0afa911831b2ab3392d421b2174a3668962a129fbed6899603047c38e9139`
- `phase1h3/apk/jniLibs/arm64-v8a/libproot-loader.so`: `6ec168f952f3f8dd95da467f0757e863cfda2c0b08ca20b3dba45a2a4dae96b6`
- `phase1h3/apk/jniLibs/arm64-v8a/libproot.so`: `9900b3a93860cc85518a5733334dfd330b77c12f92ecbe5a27aeec3c1802c823`
- `phase1g/rootfs-1g.tar.gz`: `f6dc13dc645dac18dd14775016672836ef203cbbe976db3e18b4f4d2fa186f6b`
