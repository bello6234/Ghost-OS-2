package com.ghost.ghostos.runtime;

/** Replaceable runtime boundary: the rest of GhostOS only talks to this interface. */
public interface DebianRuntime {
    final class Result {
        public final int exitCode; public final String stdout; public final String stderr; public final long millis;
        public Result(int c, String o, String e, long ms) { exitCode = c; stdout = o; stderr = e; millis = ms; }
    }
    /** Host (Android) execution, no guest. */
    Result execHost(String... argv) throws Exception;
    /** Guest (Debian) execution inside the rootfs. */
    Result execGuest(String... argv) throws Exception;
    /** Lifecycle: verifies binaries/rootfs are in place. */
    boolean isReady();
    String describe();
}
