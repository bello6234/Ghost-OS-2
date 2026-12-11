package com.ghost.ghostos.runtime;

/** Focused host-side regression checks for the bounded ANSI terminal buffer. */
public final class TerminalBufferTest {
    private static int passed;
    private static int failed;

    private static void check(String name, boolean value) {
        if (value) { passed++; System.out.println("PASS: " + name); }
        else { failed++; System.out.println("FAIL: " + name); }
    }

    private static String text(TerminalBuffer b) { return b.toSpannable().toString(); }

    public static void main(String[] args) {
        TerminalBuffer b = new TerminalBuffer(450);
        StringBuilder longLine = new StringBuilder();
        b.append("OLD-OUTPUT-MARKER\n");
        for (int i = 0; i < 270000; i++) longLine.append('x');
        b.append(longLine.toString());
        String rendered = text(b);
        check("character_limit", rendered.length() <= TerminalBuffer.DEFAULT_MAX_CHARS + 100);
        check("old_output_trimmed", !rendered.contains("OLD-OUTPUT-MARKER"));
        check("omission_marker", rendered.contains("earlier terminal output discarded")
                && rendered.contains("chars omitted"));
        check("cursor_offset_in_range", b.getCursorTextOffset() >= 0
                && b.getCursorTextOffset() <= rendered.length());

        b.clear();
        for (int i = 0; i < 600; i++) b.append("line-" + i + "\n");
        rendered = text(b);
        check("line_limit", !rendered.contains("line-0\n") && rendered.contains("line-599"));
        check("repeated_trim_cursor_valid", b.getCursorTextOffset() <= rendered.length());

        b.clear();
        b.append("\u001b[31mred\u001b[0m plain\n");
        b.append("\u001b[32mgreen");
        rendered = text(b);
        check("ansi_state_after_chunked_input", rendered.contains("red plain") && rendered.endsWith("green"));

        b.clear();
        b.append("prefix\r\u001b[2Kafter");
        check("erase_and_cr", text(b).contains("after"));

        System.out.println("RESULT: " + passed + " passed, " + failed + " failed");
        if (failed != 0) throw new AssertionError("TerminalBuffer regression failures: " + failed);
    }
}
