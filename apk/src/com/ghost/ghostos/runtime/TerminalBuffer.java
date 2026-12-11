package com.ghost.ghostos.runtime;

import android.graphics.Color;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;

import java.util.ArrayList;
import java.util.List;

/**
 * Bounded ANSI/VT100-aware terminal line buffer.
 * Handles \r line overwrites, \b backspace, \t tabs, CSI colors (SGR),
 * erase-in-line (EL), erase-in-display (ED), cursor movement, and OSC title sequences
 * without leaving raw escape artifacts in the UI TextView.
 */
public final class TerminalBuffer {
    public static final int DEFAULT_MAX_LINES = 450;
    public static final int DEFAULT_MAX_CHARS = 262144;
    public static final int DEFAULT_SCREEN_ROWS = 28;

    private static final int ESC_NONE = 0;
    private static final int ESC_START = 1;
    private static final int ESC_CSI = 2;
    private static final int ESC_OSC = 3;
    private static final int ESC_OSC_ESC = 4;
    private static final int ESC_CHARSET = 5;

    private static final int[] ANSI_STANDARD = {
        Color.rgb(30, 30, 30),      // 30 black (slightly visible on #000)
        Color.rgb(224, 92, 92),     // 31 red
        Color.rgb(110, 175, 135),   // 32 green (matches GhostOS prompt)
        Color.rgb(229, 192, 123),   // 33 yellow
        Color.rgb(97, 175, 239),    // 34 blue
        Color.rgb(198, 120, 221),   // 35 magenta
        Color.rgb(86, 182, 194),    // 36 cyan
        Color.rgb(220, 220, 220)    // 37 white
    };

    private static final int[] ANSI_BRIGHT = {
        Color.rgb(120, 120, 120),   // 90 bright black
        Color.rgb(255, 110, 110),   // 91 bright red
        Color.rgb(135, 215, 160),   // 92 bright green
        Color.rgb(245, 210, 130),   // 93 bright yellow
        Color.rgb(130, 195, 255),   // 94 bright blue
        Color.rgb(220, 150, 245),   // 95 bright magenta
        Color.rgb(115, 215, 225),   // 96 bright cyan
        Color.WHITE                 // 97 bright white
    };

    private static final class Line {
        final StringBuilder chars = new StringBuilder();
        final List<Integer> colors = new ArrayList<>();

        void setCharAt(int col, char ch, int color) {
            while (chars.length() < col) {
                chars.append(' ');
                colors.add(Color.WHITE);
            }
            if (col == chars.length()) {
                chars.append(ch);
                colors.add(color);
            } else {
                chars.setCharAt(col, ch);
                colors.set(col, color);
            }
        }

        void eraseFrom(int col) {
            if (col < chars.length()) {
                chars.setLength(col);
                while (colors.size() > col) {
                    colors.remove(colors.size() - 1);
                }
            }
        }

        void eraseTo(int col) {
            int limit = Math.min(col + 1, chars.length());
            for (int i = 0; i < limit; i++) {
                chars.setCharAt(i, ' ');
                colors.set(i, Color.WHITE);
            }
        }

        void dropPrefix(int count) {
            int remove = Math.max(0, Math.min(count, chars.length()));
            if (remove == 0) return;
            chars.delete(0, remove);
            colors.subList(0, remove).clear();
        }

        void clear() {
            chars.setLength(0);
            colors.clear();
        }

        void deleteChars(int col, int count) {
            if (col >= chars.length() || count <= 0) return;
            int end = Math.min(chars.length(), col + count);
            chars.delete(col, end);
            for (int i = end - 1; i >= col; i--) {
                colors.remove(i);
            }
        }

        void insertSpaces(int col, int count) {
            if (count <= 0) return;
            while (chars.length() < col) {
                chars.append(' ');
                colors.add(Color.WHITE);
            }
            for (int i = 0; i < count; i++) {
                chars.insert(col, ' ');
                colors.add(col, Color.WHITE);
            }
        }
    }

    private final int maxLines;
    private List<Line> lines = new ArrayList<>();
    private List<Line> savedPrimaryLines;
    private int savedPrimaryCursorRow;
    private int savedPrimaryCursorCol;
    private int screenRows = DEFAULT_SCREEN_ROWS;
    private boolean alternateScreen = false;
    private int cursorRow = 0;
    private int cursorCol = 0;
    private int currentColor = Color.WHITE;
    private long discardedChars = 0;

    private int escState = ESC_NONE;
    private final StringBuilder escBuf = new StringBuilder();
    private boolean carriageReturnPending = false;

    public TerminalBuffer() {
        this(DEFAULT_MAX_LINES);
    }

    public TerminalBuffer(int maxLines) {
        this.maxLines = Math.max(50, maxLines);
        this.lines.add(new Line());
    }

    public synchronized void clear() {
        lines.clear();
        lines.add(new Line());
        savedPrimaryLines = null;
        alternateScreen = false;
        cursorRow = 0;
        cursorCol = 0;
        currentColor = Color.WHITE;
        discardedChars = 0;
        escState = ESC_NONE;
        escBuf.setLength(0);
        carriageReturnPending = false;
    }

    public synchronized boolean isAlternateScreen() {
        return alternateScreen;
    }

    public synchronized void resizeScreenRows(int rows) {
        screenRows = Math.max(12, Math.min(100, rows));
        if (alternateScreen) {
            while (lines.size() > screenRows) lines.remove(lines.size() - 1);
            while (lines.size() < screenRows) lines.add(new Line());
            cursorRow = Math.max(0, Math.min(screenRows - 1, cursorRow));
        }
    }

    private void setAlternateScreen(boolean enabled) {
        if (enabled == alternateScreen) return;
        if (enabled) {
            savedPrimaryLines = lines;
            savedPrimaryCursorRow = cursorRow;
            savedPrimaryCursorCol = cursorCol;
            lines = new ArrayList<>();
            for (int i = 0; i < screenRows; i++) lines.add(new Line());
            cursorRow = 0;
            cursorCol = 0;
            alternateScreen = true;
        } else if (savedPrimaryLines != null) {
            lines = savedPrimaryLines;
            savedPrimaryLines = null;
            cursorRow = Math.max(0, Math.min(lines.size() - 1, savedPrimaryCursorRow));
            cursorCol = savedPrimaryCursorCol;
            alternateScreen = false;
        } else {
            alternateScreen = false;
        }
    }

    public synchronized void append(String text) {
        append(text, -1);
    }

    /**
     * Appends text to the buffer. If overrideColor != -1, temporarily uses that color
     * for non-ANSI spans (e.g. local error messages).
     */
    public synchronized void append(String text, int overrideColor) {
        if (text == null || text.isEmpty()) return;
        int savedColor = currentColor;
        if (overrideColor != -1) {
            currentColor = overrideColor;
        }
        try {
            int len = text.length();
            for (int i = 0; i < len; i++) {
                processChar(text.charAt(i));
            }
        } finally {
            if (overrideColor != -1) {
                currentColor = savedColor;
            }
        }
    }

    private void processChar(char ch) {
        switch (escState) {
            case ESC_START:
                if (ch == '[') {
                    escState = ESC_CSI;
                    escBuf.setLength(0);
                } else if (ch == ']') {
                    escState = ESC_OSC;
                    escBuf.setLength(0);
                } else if (ch == '(' || ch == ')' || ch == '*' || ch == '+') {
                    escState = ESC_CHARSET;
                } else {
                    escState = ESC_NONE;
                }
                return;

            case ESC_CHARSET:
                escState = ESC_NONE;
                return;

            case ESC_OSC:
                if (ch == '\u0007') {
                    escState = ESC_NONE;
                    escBuf.setLength(0);
                } else if (ch == '\u001b') {
                    escState = ESC_OSC_ESC;
                } else if (escBuf.length() < 512) {
                    escBuf.append(ch);
                }
                return;

            case ESC_OSC_ESC:
                if (ch == '\\') {
                    escState = ESC_NONE;
                    escBuf.setLength(0);
                } else {
                    escState = ESC_OSC;
                }
                return;

            case ESC_CSI:
                if (ch >= 0x40 && ch <= 0x7E) {
                    handleCsi(escBuf.toString(), ch);
                    // Keep a pending carriage return across formatting and erase
                    // sequences so the next printable progress update overwrites
                    // the current row instead of appending another row.
                    escState = ESC_NONE;
                    escBuf.setLength(0);
                } else if (escBuf.length() < 128) {
                    escBuf.append(ch);
                } else {
                    // Malformed / overly long CSI sequence — abort
                    escState = ESC_NONE;
                    escBuf.setLength(0);
                }
                return;

            case ESC_NONE:
            default:
                break;
        }

        if (ch == '\u001b') {
            escState = ESC_START;
            return;
        }
        if (ch == '\r') {
            cursorCol = 0;
            carriageReturnPending = true;
            return;
        }
        if (ch == '\n') {
            // A CRLF ends the current line; preserve its contents. If printable
            // output follows CR instead, treat it as a progress-line rewrite.
            carriageReturnPending = false;
            newline();
            return;
        }
        if (ch == '\b') {
            if (cursorCol > 0) cursorCol--;
            return;
        }
        if (ch == '\t') {
            int nextTab = ((cursorCol / 8) + 1) * 8;
            while (cursorCol < nextTab) {
                ensureLine(cursorRow).setCharAt(cursorCol++, ' ', currentColor);
            }
            return;
        }
        if (ch == '\u0007' || (ch < 0x20 && ch != '\t')) {
            return;
        }

        if (carriageReturnPending) {
            ensureLine(cursorRow).eraseFrom(cursorCol);
            carriageReturnPending = false;
        }

        ensureLine(cursorRow).setCharAt(cursorCol++, ch, currentColor);
        if ((cursorCol & 255) == 0) trimIfNeeded();
    }

    private Line ensureLine(int row) {
        boolean added = false;
        while (lines.size() <= row) {
            lines.add(new Line());
            added = true;
        }
        if (added) trimIfNeeded();
        if (cursorRow >= lines.size()) {
            cursorRow = lines.size() - 1;
        }
        return lines.get(cursorRow);
    }

    private void newline() {
        cursorCol = 0;
        if (alternateScreen) {
            if (cursorRow >= screenRows - 1) {
                if (!lines.isEmpty()) lines.remove(0);
                lines.add(new Line());
                cursorRow = screenRows - 1;
            } else {
                cursorRow++;
            }
            return;
        }
        cursorRow++;
        if (cursorRow >= lines.size()) {
            lines.add(new Line());
            trimIfNeeded();
        }
    }

    private void trimIfNeeded() {
        while (lines.size() > maxLines) {
            Line dropped = lines.remove(0);
            discardedChars += dropped.chars.length() + 1L;
            if (cursorRow > 0) cursorRow--;
        }
        long bufferedChars = 0L;
        for (Line line : lines) bufferedChars += line.chars.length() + 1L;
        while (bufferedChars > DEFAULT_MAX_CHARS && !lines.isEmpty()) {
            Line oldest = lines.get(0);
            long excess = bufferedChars - DEFAULT_MAX_CHARS;
            if (lines.size() > 1 && excess >= oldest.chars.length() + 1L) {
                int removed = oldest.chars.length() + 1;
                lines.remove(0);
                discardedChars += removed;
                bufferedChars -= removed;
                if (cursorRow > 0) cursorRow--;
            } else {
                int remove = (int) Math.min(oldest.chars.length(), excess);
                oldest.dropPrefix(remove);
                discardedChars += remove;
                bufferedChars -= remove;
                if (cursorRow == 0) cursorCol = Math.max(0, cursorCol - remove);
                if (remove == 0) break;
            }
        }
    }

    private void handleCsi(String params, char cmd) {
        if (params.startsWith("?")) {
            String modes = params.substring(1);
            if ((cmd == 'h' || cmd == 'l')
                    && (modes.equals("1049") || modes.equals("1047") || modes.equals("47"))) {
                setAlternateScreen(cmd == 'h');
            }
            return;
        }
        switch (cmd) {
            case 'm':
                handleSgr(params);
                break;
            case 'K': {
                int mode = parseSingleParam(params, 0);
                Line line = ensureLine(cursorRow);
                if (mode == 0) {
                    line.eraseFrom(cursorCol);
                } else if (mode == 1) {
                    line.eraseTo(cursorCol);
                } else if (mode == 2) {
                    line.clear();
                    cursorCol = 0;
                }
                break;
            }
            case 'J': {
                int mode = parseSingleParam(params, 0);
                if (mode == 2 || mode == 3) {
                    lines.clear();
                    int clearRows = alternateScreen ? screenRows : 1;
                    for (int i = 0; i < clearRows; i++) lines.add(new Line());
                    cursorRow = 0;
                    cursorCol = 0;
                } else if (mode == 0) {
                    ensureLine(cursorRow).eraseFrom(cursorCol);
                    while (lines.size() > cursorRow + 1) {
                        lines.remove(lines.size() - 1);
                    }
                } else if (mode == 1) {
                    ensureLine(cursorRow).eraseTo(cursorCol);
                    for (int r = 0; r < cursorRow; r++) {
                        lines.get(r).clear();
                    }
                }
                break;
            }
            case 'H':
            case 'f': {
                int[] rc = parseTwoParams(params, 1, 1);
                int row1Based = Math.max(1, rc[0]);
                int col1Based = Math.max(1, rc[1]);
                int baseRow = alternateScreen ? 0 : Math.max(0, lines.size() - screenRows);
                cursorRow = Math.min(alternateScreen ? screenRows - 1 : lines.size() - 1,
                    baseRow + (row1Based - 1));
                ensureLine(cursorRow);
                cursorCol = col1Based - 1;
                break;
            }
            case 'G': {
                int col1Based = Math.max(1, parseSingleParam(params, 1));
                cursorCol = col1Based - 1;
                break;
            }
            case 'A': {
                int n = Math.max(1, parseSingleParam(params, 1));
                cursorRow = Math.max(alternateScreen ? 0 : 0, cursorRow - n);
                break;
            }
            case 'B': {
                int n = Math.max(1, parseSingleParam(params, 1));
                cursorRow += n;
                if (alternateScreen) cursorRow = Math.min(screenRows - 1, cursorRow);
                else ensureLine(cursorRow);
                break;
            }
            case 'C': {
                int n = Math.max(1, parseSingleParam(params, 1));
                cursorCol += n;
                break;
            }
            case 'D': {
                int n = Math.max(1, parseSingleParam(params, 1));
                cursorCol = Math.max(0, cursorCol - n);
                break;
            }
            case 'P': {
                int n = Math.max(1, parseSingleParam(params, 1));
                ensureLine(cursorRow).deleteChars(cursorCol, n);
                break;
            }
            case '@': {
                int n = Math.max(1, parseSingleParam(params, 1));
                ensureLine(cursorRow).insertSpaces(cursorCol, n);
                break;
            }
            default:
                break;
        }
    }

    private void handleSgr(String params) {
        if (params.isEmpty()) {
            currentColor = Color.WHITE;
            return;
        }
        String[] parts = params.split(";", -1);
        for (int i = 0; i < parts.length; i++) {
            int code = parseIntSafe(parts[i], 0);
            if (code == 0 || code == 39) {
                currentColor = Color.WHITE;
            } else if (code >= 30 && code <= 37) {
                currentColor = ANSI_STANDARD[code - 30];
            } else if (code >= 90 && code <= 97) {
                currentColor = ANSI_BRIGHT[code - 90];
            } else if (code == 38 && i + 1 < parts.length) {
                int mode = parseIntSafe(parts[i + 1], -1);
                if (mode == 5 && i + 2 < parts.length) {
                    int idx = parseIntSafe(parts[i + 2], 7);
                    currentColor = color256(idx);
                    i += 2;
                } else if (mode == 2 && i + 4 < parts.length) {
                    int r = clamp255(parseIntSafe(parts[i + 2], 255));
                    int g = clamp255(parseIntSafe(parts[i + 3], 255));
                    int b = clamp255(parseIntSafe(parts[i + 4], 255));
                    currentColor = Color.rgb(r, g, b);
                    i += 4;
                }
            } else if (code == 48 && i + 1 < parts.length) {
                int mode = parseIntSafe(parts[i + 1], -1);
                if (mode == 5 && i + 2 < parts.length) {
                    i += 2;
                } else if (mode == 2 && i + 4 < parts.length) {
                    i += 4;
                }
            }
        }
    }

    private static int color256(int idx) {
        if (idx < 0) return Color.WHITE;
        if (idx < 8) return ANSI_STANDARD[idx];
        if (idx < 16) return ANSI_BRIGHT[idx - 8];
        if (idx < 232) {
            int c = idx - 16;
            int r = (c / 36) * 51;
            int g = ((c / 6) % 6) * 51;
            int b = (c % 6) * 51;
            return Color.rgb(r, g, b);
        }
        int gray = 8 + (idx - 232) * 10;
        return Color.rgb(gray, gray, gray);
    }

    private static int clamp255(int v) {
        return Math.max(0, Math.min(255, v));
    }

    private static int parseSingleParam(String params, int def) {
        if (params == null || params.isEmpty()) return def;
        return parseIntSafe(params, def);
    }

    private static int[] parseTwoParams(String params, int def1, int def2) {
        if (params == null || params.isEmpty()) return new int[]{def1, def2};
        String[] parts = params.split(";", -1);
        int p1 = parts.length > 0 ? parseIntSafe(parts[0], def1) : def1;
        int p2 = parts.length > 1 ? parseIntSafe(parts[1], def2) : def2;
        return new int[]{p1, p2};
    }

    private static int parseIntSafe(String s, int def) {
        if (s == null || s.isEmpty()) return def;
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /** Returns the cursor offset in the same text layout produced by toSpannable(). */
    public synchronized int getCursorTextOffset() {
        long offset = 0L;
        if (!alternateScreen && discardedChars > 0) {
            String banner = "[... earlier terminal output discarded; "
                + (discardedChars / 1024) + " KB / " + discardedChars + " chars omitted]\n";
            offset += banner.length();
        }
        int row = Math.max(0, Math.min(cursorRow, lines.size() - 1));
        for (int r = 0; r < row; r++) offset += lines.get(r).chars.length() + 1L;
        offset += Math.min(cursorCol, lines.get(row).chars.length());
        return (int) Math.min(Integer.MAX_VALUE, offset);
    }

    public synchronized SpannableStringBuilder toSpannable() {
        SpannableStringBuilder sb = new SpannableStringBuilder();
        if (!alternateScreen && discardedChars > 0) {
            String banner = "[... earlier terminal output discarded; "
                + (discardedChars / 1024) + " KB / " + discardedChars + " chars omitted]\n";
            sb.append(banner);
            sb.setSpan(new ForegroundColorSpan(Color.rgb(229, 192, 123)),
                0, banner.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }

        int lineCount = lines.size();
        for (int r = 0; r < lineCount; r++) {
            Line line = lines.get(r);
            int len = line.chars.length();
            if (len > 0) {
                int baseOffset = sb.length();
                sb.append(line.chars);
                int runStart = 0;
                int runColor = line.colors.get(0);
                for (int c = 1; c < len; c++) {
                    int colColor = line.colors.get(c);
                    if (colColor != runColor) {
                        sb.setSpan(new ForegroundColorSpan(runColor),
                            baseOffset + runStart, baseOffset + c, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        runStart = c;
                        runColor = colColor;
                    }
                }
                sb.setSpan(new ForegroundColorSpan(runColor),
                    baseOffset + runStart, baseOffset + len, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            if (r < lineCount - 1) {
                sb.append('\n');
            }
        }
        return sb;
    }
}
