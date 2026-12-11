# GhostOS Work Report

## Project

- Package: `com.ghost.ghostos.runtime`
- Project directory: `/data/data/com.termux/files/home/GhostOS/phase1h3/apk/`
- APK: `GhostOS-runtime-1h4-debug.apk`

## Terminal and Debian runtime

- Wired GhostOS to an interactive Debian 13 ARM64 shell through the app's PRoot runtime and PTY. The shell is persistent across commands, so shell state such as the working directory is maintained.
- Terminal input is forwarded to the active shell, including interactive responses and control/key input. The terminal keeps the black viewport, Debian prompt, two-row extra-keys bar, Home screen, and Quick Shade controls.
- Preserved terminal scroll position when the user scrolls away from the bottom, and retained selectable terminal output with clipboard actions.
- Terminal output is rendered through the app's ANSI-aware buffer, which handles carriage returns and a subset of ANSI/VT cursor and color sequences.
- The keyboard input target was changed from a 1×1 pixel view to a full-width row so Android can create a usable input connection. It was included in the installed APK. Keyboard visibility after a physical tap was not independently confirmed here.

## Blinking cursor

- Added terminal-buffer cursor-offset access and a blinking block cursor overlay in the terminal view.
- The overlay follows the cursor position represented by the terminal buffer and blinks while the Debian shell is active and the terminal input has focus. Arrow-key escape sequences continue to be sent to the shell.
- This is a UI cursor overlay on the existing partial terminal emulator; it is not a replacement for a full VT terminal emulator.

## Network and package-manager observations

- In the terminal output shared during this work, `apt update` succeeded after the CA bundle path was reported as `/etc/ssl/certs/ca-certificates.crt`.
- The later `apt install fastfetch` completed successfully, and `fastfetch` reported Debian GNU/Linux 13 (trixie), `aarch64`, and Bash.
- These are observations from the device output; this report does not claim a separate source-code change to the rootfs certificate or APT configuration.

## Build and installation

- Built with `build-apk-1h4-debug.sh` using a clean Termux library environment. The script reported:
  `SIGNED_OK: /data/data/com.termux/files/home/GhostOS/phase1h3/apk/GhostOS-runtime-1h4-debug.apk`
- Installed the APK on the connected device with `adb install -r`; installation reported `Success`.
- A subsequent attempt to relaunch the app through ADB was interrupted. The user later supplied terminal output from the running Debian shell.

## Termux feature comparison

I researched Termux features and listed possible additions, including configurable extra keys, a long-press terminal menu, text-size controls, multiple shell sessions, and broader terminal emulation. The user chose not to add that larger feature set, so no such additions were made as part of that comparison.

## Files changed for the recent cursor and keyboard work

- `src/com/ghost/ghostos/runtime/MainActivity.java`
- `src/com/ghost/ghostos/runtime/TerminalBuffer.java`
