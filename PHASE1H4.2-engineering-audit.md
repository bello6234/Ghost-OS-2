# GHOSTOS — PHASE 1H.4.2 ENGINEERING AUDIT

**Scope:** Read-only source and local test audit of `/data/data/com.termux/files/home/GhostOS/phase1h3/apk/`.
**Changes made during the audit:** None. The APK was not built or installed, the Debian rootfs was not modified, and no Redmi 14C device interaction was performed.

## 1. Executive Summary

The source implements a persistent Debian Bash session on a real PTY, launched through PRoot and registered with `ProcessSupervisor`. Runtime generation checks, process reaping, the runtime lock, and the non-exported service provide a sound ownership model on the code paths inspected.

This is **not a complete VT100/xterm terminal**. Input and display cover common shell use, while several advertised controls and terminal behaviors are incomplete. The Activity also discards shell output while it has no listener, and a recreated Activity starts with a fresh display buffer rather than restoring the existing session transcript. These are confirmed lifecycle and usability gaps.

Local controller and supervisor tests passed. They do not exercise the Android service, JNI PTY, PRoot shell, terminal UI, or device lifecycle. Physical-device behavior therefore remains unverified.

## 2. Architecture Trace

```text
MainActivity
  ├─ binds to RuntimeService; attaches state and shell listeners
  ├─ Start/Stop actions call RuntimeService lifecycle methods
  └─ entering Terminal asks RuntimeService to ensure a shell
        └─ command executor checks RUNNING and reads runtime generation
              └─ ProotRuntime → ProotLauncher
                    ├─ starts PtyProcess with /bin/bash --login -i in PRoot
                    └─ registers it as ProcessKind.SESSION with ProcessSupervisor
                          ├─ assigns session ID and generation
                          ├─ reaper waits for exit and invokes completion callback
                          └─ stop drains registered processes
        ├─ PTY reader thread forwards output to current shell listeners
        └─ single-thread executor forwards input bytes to the active PTY
```

`MainActivity.onStart()` binds to the service and registers listeners; `onStop()` unregisters them. The runtime shell itself is owned by `RuntimeService`, not by the Activity. The service calls `RuntimeController`, which uses `ProcessSupervisor` for process ownership and termination.

Relevant source: [MainActivity.java](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/MainActivity.java:195), [RuntimeService.java](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/RuntimeService.java:182), [ProotRuntime.java](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/ProotRuntime.java:57), [ProotLauncher.java](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/ProotLauncher.java:118).

## 3. PTY Lifecycle Assessment

- **Registration and identity — verified in source:** `ProotLauncher.startInteractiveShell()` starts `/bin/bash --login -i`, then registers its `PtyProcess` with `ProcessSupervisor` as a `SESSION`, passing the runtime generation. The supervisor assigns a session ID and rejects stale generations or ineligible runtime states. Registration failure triggers forced termination and a wait.
- **Duplicate Terminal entry — guarded in source:** `RuntimeService.ensureShellSession()` returns if a live shell exists or one is already starting. This prevents normal repeated Terminal entry from creating duplicate shells.
- **Stop and reaping — verified in source:** `stopAndDrain()` moves the runtime to `STOPPING`, blocks new registrations through lifecycle eligibility, terminates supervised processes, and completes stop only after confirmed termination. `ProcessSupervisor` removes entries after `waitFor()` confirms exit. The PTY wrapper has its own waiter for the native child.
- **Descendants — partially verified:** PRoot is launched with `--kill-on-exit`; PTY termination sends signals through the native process wrapper. This is intended to clean up guest children, but descendant behavior was not tested on-device.
- **Stale PIDs and restart — verified in source, not on-device:** Host PIDs are not persisted. On controller construction, persisted transitional states are treated as stopped with recovery pending; the code explicitly avoids trusting old PIDs. Whether a killed Android process leaves any PRoot-related child behind was not established by these source checks.
- **PTY file descriptors — source path identified:** `PtyProcess.closeMaster()` closes the adopted PTY descriptor; the reader closes it when the read loop ends. Descriptor cleanup and repeated open/close behavior were not exercised on a device.

The implementation creates the PTY process just before registering it. Normal registration rejection has explicit cleanup, but the brief pre-registration interval has not been stress-tested.

## 4. Terminal Compatibility Matrix

| Capability | Assessment | Evidence and limits |
|---|---|---|
| Persistent Bash, CWD and shell variables | Implemented in source; not runtime-tested here | One `/bin/bash --login -i` PTY is retained by `RuntimeService`. |
| Interactive stdin and confirmation prompts | Implemented in source; not PTY-tested here | Text input and key bytes are written to the active PTY. |
| Enter, Backspace, arrows, Home/End, Page Up/Down, Tab, Escape | Partially supported | Common key codes map to CR, DEL, or ANSI sequences. IME and device-keyboard behavior was not verified. |
| Ctrl+C and Ctrl+D | Partially supported | Control-byte mapping exists; actual signal behavior depends on PTY line discipline and was not tested. |
| Ctrl modifier | Implemented for listed control bytes; not device-tested | The latched modifier maps supported keys to control bytes. |
| Alt modifier | **Not implemented in input path** | ALT toggles its visual latch, but the key path does not use `altLatched` to alter input. |
| ANSI foreground colors | Partially supported | Standard, bright, 256-color, and RGB foreground SGR are parsed. |
| ANSI background colors | Unsupported | Background SGR parameters are consumed but not rendered. |
| Carriage return, newline, backspace and tab | Implemented in parser; not UI-tested here | Parser handles CR overwrite behavior, line breaks, backspace movement, and tab expansion. |
| Cursor positioning and editing | Partial | Supports selected CSI operations such as CUP/HVP, CHA, cursor movement, erase, insert/delete characters. It is not a complete VT implementation. |
| Alternate screen | Partial | DEC `?47`, `?1047`, and `?1049` are handled. |
| Cursor visibility/style and broader VT modes | Unsupported or unverified | Private mode handling is limited; cursor hide/show and many terminal modes are not modeled. |
| Terminal resize | Implemented in source; not tested | View dimensions are used to resize the PTY. Primary-screen layout is still rendered as a wrapping `TextView`, not a fixed terminal grid. |
| Scroll preservation | Implemented in source; not UI-tested here | Flush logic follows output only when near the bottom and avoids updating while selection is active. |
| Text selection and clipboard | Implemented in source; not device-tested here | Output is selectable and a Paste action is added. Long-press handles and copy behavior depend on Android UI behavior. |
| Blinking cursor | Implemented as a UI overlay; not device-tested here | It uses the parser cursor offset, blinks while input has focus, and does not implement full DEC cursor semantics. |

The parser’s supported operations are in [TerminalBuffer.java](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/TerminalBuffer.java:212) and [TerminalBuffer.java](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/TerminalBuffer.java:353). Nothing inspected establishes complete VT100 or xterm compatibility.

## 5. Android Lifecycle Assessment

- `RuntimeService` enters foreground when started and returns `START_NOT_STICKY`. The manifest declares a `specialUse` foreground service, marks it non-exported, and declares the associated foreground-service permissions.
- The Activity binds in `onStart()` and removes listeners and unbinds in `onStop()`. That does not itself stop the service-owned shell.
- The service’s `onDestroy()` calls `stopAndDrain(2000L)` for `STARTING`, `RECOVERING`, or `RUNNING`; the user-initiated stop path runs `stopAndDrain(5000L)` on the lifecycle executor.
- The Activity creates a new `TerminalBuffer` and static welcome text in `onCreate()`. The service does not retain or expose a transcript snapshot. After Activity recreation, the existing shell may continue, but prior visible output is not restored.
- While the Activity is stopped, it unregisters as a shell listener. The service’s PTY reader continues reading and sends output only to current listeners. Consequently, output produced during that interval is not available in the recreated Activity.
- These lifecycle conclusions are source-based; rotation, backgrounding, process death and reopening were not exercised.

Relevant sources: [MainActivity.java](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/MainActivity.java:215), [MainActivity.java](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/MainActivity.java:284), [RuntimeService.java](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/RuntimeService.java:138), [AndroidManifest.xml](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/AndroidManifest.xml:25).

## 6. Security Assessment

- The service is `exported="false"` and returns a local binder. The diagnostic Activity is also non-exported. The launcher Activity is exported as the app entry point.
- The inspected command API routes guest arguments through PRoot; it does not execute host-shell command text or accept external Intent command extras.
- PRoot targets the configured rootfs and intentionally binds `/dev`, `/proc`, and `/sys`; it sets a guest working directory and uses `--kill-on-exit`.
- `RuntimeState` creates `runtime.lock` under app-private `filesDir`; its release method releases the file lock without deleting the file. `RuntimeController` acquires the lock before starting, retains it when a managed process may still be alive, and avoids trusting persisted host PIDs after restart.
- The native library directory contains `libghostpty.so`, `libproot-loader.so`, and `libproot.so`. Their presence and sizes were inspected; there was no baseline hash to prove historical immutability.
- No arbitrary exported command-execution interface or broad process-name kill mechanism was found in the inspected paths.

Relevant sources: [AndroidManifest.xml](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/AndroidManifest.xml:15), [ProotLauncher.java](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/ProotLauncher.java:60), [RuntimeState.java](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/RuntimeState.java:41), [RuntimeController.java](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/RuntimeController.java:249).

## 7. Findings

### F-1 — Terminal transcript is lost while Activity is stopped or recreated

**Severity: MEDIUM**

**Evidence:** `MainActivity.onStop()` removes the shell listener. `RuntimeService.readPtyLoop()` forwards chunks only to listeners currently registered. Each new Activity constructs a fresh `TerminalBuffer` and appends the welcome text; the service exposes no transcript replay or snapshot.

**Behavior:** Shell state can persist while output produced in the background or before Activity recreation is absent from the visible terminal.

**Reproduction:** Start the runtime and shell, run a command with output, background GhostOS until `onStop()`, run a command through an already active session if possible, then foreground or recreate the Activity. Compare the visible buffer with the shell’s current state.

**Recommended correction:** Retain a bounded output transcript or terminal state in the service/session owner and replay it when a listener attaches.

Source: [MainActivity.java](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/MainActivity.java:284), [RuntimeService.java](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/RuntimeService.java:249), [MainActivity.java](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/MainActivity.java:114).

### F-2 — ALT key changes appearance but does not modify input

**Severity: MEDIUM**

**Evidence:** The ALT button toggles `altLatched`, and `updateModifierKeys()` changes its color. The key handler checks `ctrlLatched`, then maps key codes; it never checks `altLatched`.

**Behavior:** The ALT key appears latched but does not produce Alt-modified input.

**Reproduction:** In Terminal, tap ALT and then a letter using an input method that routes the key event through the Activity. Inspect bytes received by a shell program that reads raw input.

**Recommended correction:** Apply and clear the Alt latch in the same input path used for Ctrl, and verify both soft-keyboard and hardware-keyboard behavior.

Source: [MainActivity.java](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/MainActivity.java:693), [MainActivity.java](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/MainActivity.java:776).

### F-3 — Terminal buffer is bounded by line count, not total text size

**Severity: MEDIUM**

**Evidence:** `TerminalBuffer` caps the number of lines at 450, but each line uses an unconstrained `StringBuilder`. Every UI flush converts the full buffer to a new `SpannableStringBuilder`; flushes are scheduled at 50 ms intervals.

**Behavior:** A command emitting an extremely long line can grow memory without the line cap. Repeated full-buffer conversion can also make rendering expensive for large output.

**Reproduction:** Emit a very large single line, followed by sustained output, while monitoring UI responsiveness and memory. This was not run in this audit.

**Recommended correction:** Bound total buffered characters or bytes, and avoid rebuilding the complete styled transcript for every flush.

Source: [TerminalBuffer.java](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/TerminalBuffer.java:17), [TerminalBuffer.java](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/TerminalBuffer.java:343), [MainActivity.java](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/MainActivity.java:108), [MainActivity.java](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/MainActivity.java:1228).

### F-4 — Queued input is associated with whichever shell is active when the write runs

**Severity: LOW**

**Evidence:** `sendShellBytes()` queues a task on a single-thread executor. The task looks up `activeShellSession` only after it begins executing; it does not capture or validate the session ID at enqueue time.

**Behavior:** If queued writes remain while a shell is stopped and another is started, bytes queued for the earlier session could be delivered to the newer session.

**Reproduction:** Generate a rapid sequence of input writes, stop the shell while writes are queued, immediately start a new shell, and check whether any queued bytes appear there. Not executed.

**Recommended correction:** Bind each queued write to the originating session ID and discard it if that session is no longer active.

Source: [RuntimeService.java](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/RuntimeService.java:266).

### Additional compatibility limitation — partial terminal emulation

**Severity: INFORMATIONAL**

The parser covers common colors, line operations, selected cursor movement, and alternate screen. It does not implement a full terminal grid or broad VT/xterm behavior. Interactive programs such as editors may therefore render incorrectly even when PTY input reaches Bash. A device run with nano or vim is needed to characterize the practical impact.

Source: [TerminalBuffer.java](/data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/TerminalBuffer.java:353).

## 8. Test Results

**Executed locally:** The existing JVM test sources for lifecycle, process supervision, and audit behavior were compiled against Android stubs and run with separate disposable directories under Termux temporary storage.

- `RuntimeLifecycleTest`: **78 passed, 0 failed**
- `ProcessSupervisorTest`: **102 passed, 0 failed**
- `AuditTest`: **86 passed, 0 failed**

These results cover the controller/state/supervisor test scope. They do **not** test `RuntimeService`, JNI PTY creation, PRoot, shell input/output, terminal rendering, or Android lifecycle integration.

**Not executed:** PTY startup, persistent `cd`, interactive prompts, Ctrl+C, repeated Terminal entry, screen recreation, background/foreground, runtime stop/restart with an active shell, large output, selection/copy, or APK build/install. No Redmi 14C or emulator result is claimed.

## 9. Phase 1H.4.2 Acceptance Decision

**CONDITIONALLY APPROVED**

The audited source has a coherent supervised PTY architecture, generation-aware process registration, controlled runtime stop, and appropriate app-private and non-exported service boundaries. The controller and supervisor test suites passed.

Approval is conditional because several user-facing gaps are confirmed in source, and the requested interactive and Android lifecycle behaviors have not been verified on a device. This decision does not establish that the reported APK works on the Redmi 14C.

## 10. Recommended Next Steps

1. Preserve terminal output or buffer state across Activity stop/recreation.
2. Implement or remove the currently visual-only ALT latch.
3. Bound total terminal-buffer size and reduce full-buffer UI rebuilds for large output.
4. Associate queued PTY writes with their originating session.
5. On the target device, verify shell persistence, interactive prompts, Ctrl+C, nano/vim rendering, selection/copy, backgrounding/reopening, stop/restart cleanup, and large-output responsiveness.
6. Build and install only after those changes are reviewed and authorized.
