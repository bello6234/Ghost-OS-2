# GhostOS (`Ghost-OS-2`)

Archived snapshot of **GhostOS** (Phase 1H.4 / 1H.4.2), an Android runtime launcher (`com.ghost.ghostos.runtime`) built on a Redmi 14C (ARM64) using Termux without a desktop PC or Gradle.

## What Works & Architecture

- **Debian 13 (Trixie) ARM64 Userspace via PRoot:** Interactive PTY `bash` shell (`root@localhost`), package management (`apt`), and CLI file navigation (`nnn`).
- **Native Android Runtime Shell:** Compiled directly in Termux (`build-apk-1h4-debug.sh`) with Home, Terminal, Files, Settings, and VNC views.
- **VNC Display Bridge (`VncView.java`):** Connects over loopback (`127.0.0.1:5901`) to `Xtigervnc` / `vncserver :1` running lightweight X11 apps (`openbox`, `thunar`) inside the Debian rootfs.

## Key Technical Lesson

A full Linux desktop GUI (such as Openbox + Thunar over X11/Xtigervnc) cannot run as a standalone native Android APK without display/framebuffer bridging or building a custom native Android UI. VNC (`127.0.0.1:5901`) bridges the X11 session into `VncView.java`.

## Known State at Archive (Phase 1H.4.2)

- `Xtigervnc` / `vncserver :1` listens on `127.0.0.1:5901` (`-SecurityTypes None`, `-localhost yes`, `-depth 24`).
- `VncView.java` surfaces socket connection and RFB handshake status/errors instead of hanging silently on `Connecting to 127.0.0.1:5901...`.
- Remaining RFB / framebuffer / `SetPixelFormat` details and phase notes are documented in the repository (`PHASE1H4.2-*`, `PHASE_1H42A_*`, `PHASE_1H5_*`, and `tests/`).

## How to Restore & Build Later

1. Clone the repository in Termux:
   ```bash
   git clone https://github.com/bello6234/Ghost-OS-2.git
   cd Ghost-OS-2
   ```

2. Build and install the APK from Termux (outside the PRoot Debian shell):
   ```bash
   ./apk/build-apk-1h4-debug.sh
   adb install -r ./apk/GhostOS-runtime-1h4-debug.apk
   adb shell am start -n com.ghost.ghostos.runtime/.MainActivity
   ```

3. Inside the GhostOS Debian PTY terminal, start display :1:
   ```bash
   vncserver -kill :1 2>/dev/null || true
   vncserver :1 -geometry 720x1600 -depth 24 -localhost yes -SecurityTypes None
   ```

   Then open VNC in GhostOS and tap Reconnect.

## Ideas & Contributions

Feel free to fork this repo, open an issue, or submit a pull request if you want to build on this:
- Improve `VncView.java` framebuffer handling, encodings, or input mapping.
- Refine the Termux APK build pipeline or PRoot Debian setup scripts.
- Take the runtime or UI in a completely new direction.
