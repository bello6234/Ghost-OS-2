# Phase 1H.3.3 Integration Report: APK Debian Runtime Integration

**Date:** 2026-12-10
**Build Artifact:** [GhostOS-runtime-1h3-debug.apk](file:///data/data/com.termux/files/home/GhostOS/phase1h3/apk/GhostOS-runtime-1h3-debug.apk) (`SHA-256: 10704aeb5ee0f44196bb612c7d178690c66c7bd86352184663dced6919038817`)
**Test Target:** Android Emulator `emulator-5554` (Android 16 API 36, `arm64-v8a`, app UID `10663`) + Termux JVM regression suites. *(Physical device Redmi 14C `2409BRN2CA` not connected in this session — distinguished clearly below.)*

---

## 1. Architecture Integrated

- **`RuntimeService`** ([RuntimeService.java](file:///data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/RuntimeService.java)): Non-exported `specialUse` foreground service (`START_NOT_STICKY`) using `RuntimeController.getInstance()` as the single lifecycle authority and `ProcessSupervisor` as the single process registry.
- **`ProotLauncher` / `ProotRuntime`** ([ProotLauncher.java](file:///data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/ProotLauncher.java), [ProotRuntime.java](file:///data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/ProotRuntime.java)): Added `execGuestSupervised(...)` registering every spawned PRoot process with `ProcessSupervisor`, capturing stdout/stderr separately (1 MB cap each), enforcing timeout/cancellation via `ProcessSupervisor.terminateProcess(...)`.
- **`RootfsProvisioner`** ([RootfsProvisioner.java](file:///data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/RootfsProvisioner.java)): Validates `filesDir/rootfs` (`READY` / `MISSING_ROOTFS` / `INCOMPLETE_ROOTFS`), checks free space, and provides `resolveSafeEntryPath(...)` path-traversal protection. **Blocker documented:** `rootfs-1g.tar.gz` (~82 MB) is not yet bundled inside the APK, so fresh installs report `MISSING_ROOTFS` honestly rather than pretending a manual push is automatic.
- **`MainActivity`** ([MainActivity.java](file:///data/data/com.termux/files/home/GhostOS/phase1h3/apk/src/com/ghost/ghostos/runtime/MainActivity.java)): Binds to `RuntimeService` via `LocalBinder`, displays real rootfs + `RuntimeController` state, provides Start/Stop/Reset, command input, Execute/Cancel/Clear, and separate stdout/stderr display.
- **`AndroidManifest.xml`** ([AndroidManifest.xml](file:///data/data/com.termux/files/home/GhostOS/phase1h3/apk/AndroidManifest.xml)): Declares `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`, `POST_NOTIFICATIONS`, and non-exported `.RuntimeService` (`foregroundServiceType="specialUse"` + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`).

---

## 2. Device-Level Verification (`emulator-5554`, UID `10663`)

| Check | Result | Evidence |
|---|---|---|
| APK install (`adb install -r`) | **PASSED** | `Success` (existing `files/rootfs` preserved) |
| External `DiagActivity` invocation (`uid=2000`) | **PASSED** | `SecurityException: Permission Denial ... not exported from uid 10663` |
| External `RuntimeService` invocation (`uid=2000`) | **PASSED** | `Error: Requires permission not exported from uid 10663` |
| Initial launch (`MainActivity`) | **PASSED** | `Rootfs [READY]: Debian rootfs valid (Debian 13.8)`, `Runtime: STOPPED | gen=0 | active=0` |
| Start Debian (`RuntimeService` FGS) | **PASSED** | `isForeground=true foregroundId=1001 types=0x40000000` (`specialUse`), `actions=1` (Stop); readiness probe `id -u && uname -m` succeeded; `Runtime: RUNNING | gen=1 | active=0`; `state.json` `"state": "RUNNING"` |
| `id && uname -m` in Debian | **PASSED** | `uid=0(root) gid=0(root) ...`, `aarch64`, `[exit=0 in 188ms]` |
| `cat /etc/os-release; pwd; ls /; dpkg --audit` | **PASSED** | `PRETTY_NAME="Debian GNU/Linux 13 (trixie)"`, `DEBIAN_VERSION_FULL=13.8`, `/root`, rootfs dirs, `[exit=0 in 416ms]` |
| Error / stderr separation | **PASSED** | Non-existent command showed `[stderr]` + `[exit=127 in 220ms]` |
| Stop Debian (`stopAndDrain`) | **PASSED** | `Runtime: STOPPED | gen=1 | active=0`, `isForeground` cleared, `state.json` `"state": "STOPPED"`, `"recovery_required": false` |
| App force-stop & reopen persistence | **PASSED** | `am force-stop` -> relaunch `MainActivity` restored `Rootfs [READY]` and `Runtime: STOPPED | gen=1 | active=0` |

*Not tested on physical Redmi 14C (`2409BRN2CA`) in this session (device not attached).*

---

## 3. Regression Suites (Host/Termux JVM)

- **`ProcessSupervisorTest`:** `102/102 PASSED` (`0 FAILED`)
- **`RuntimeLifecycleTest`:** `78/78 PASSED` (`0 FAILED`)
- **`AuditTest`:** `86/86 PASSED` (`0 FAILED`)
- **`RuntimeStateTest`:** `12/12 PASSED` (`0 FAILED`)
- **Full Java Compilation (`javac --release 8` vs `android-34/android.jar`):** `PASSED` (`0` errors)

---

## 4. Protected Baseline Hashes (Unchanged)

- `phase1g/apk/GhostOS-runtime-1g.apk`: `61c5d358b12944635eedb5b44292f0ee08894ea19bc163b066cf618af5b2da44`
- `phase1g/apk/GhostOS-runtime-1g-debug.apk`: `5c4c45548be4faa6d6273a79a1dbde7db30469ad7ead1a4246cb616c9769729d`
- `phase1h1/apk/GhostOS-runtime-1h1-debug.apk`: `5ee0afa911831b2ab3392d421b2174a3668962a129fbed6899603047c38e9139`
- `phase1h2/apk/GhostOS-runtime-1h2-debug.apk` & `phase1h3/apk/apk/GhostOS-runtime-1h2-debug.apk`: `bcb1dd07378d70b00453b90d41b2346f553e6ccfaa21ec4f3ad3858218dee5b5`
- `phase1g/rootfs-1g.tar.gz`: `f6dc13dc645dac18dd14775016672836ef203cbbe976db3e18b4f4d2fa186f6b`
- `phase1h3/apk/jniLibs/arm64-v8a/libproot.so`: `9900b3a93860cc85518a5733334dfd330b77c12f92ecbe5a27aeec3c1802c823`
- `phase1h3/apk/jniLibs/arm64-v8a/libproot-loader.so`: `6ec168f952f3f8dd95da467f0757e863cfda2c0b08ca20b3dba45a2a4dae96b6`
