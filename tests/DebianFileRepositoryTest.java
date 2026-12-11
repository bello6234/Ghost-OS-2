package com.ghost.ghostos.runtime;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.CancellationException;

/** Disposable-root tests for DebianFileRepository operations and safety policy. */
public final class DebianFileRepositoryTest {
    private static int passed;
    private static int failed;
    private static void check(String n, boolean v) { if (v) { passed++; System.out.println("PASS: " + n); } else { failed++; System.out.println("FAIL: " + n); } }
    private static void rejects(String n, RunnableWithException r) { try { r.run(); check(n, false); } catch (Exception e) { check(n, true); } }
    private interface RunnableWithException { void run() throws Exception; }
    private static void write(File f, byte[] b) throws Exception { f.getParentFile().mkdirs(); try (FileOutputStream o = new FileOutputStream(f)) { o.write(b); } }
    private static void write(File f, String s) throws Exception { write(f, s.getBytes(StandardCharsets.UTF_8)); }

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("ghostos-repository-");
        File root = tmp.resolve("rootfs").toFile();
        File outside = tmp.resolve("outside").toFile();
        root.mkdirs(); outside.mkdirs();
        write(new File(root, "etc/hosts"), "127.0.0.1 localhost\n");
        write(new File(root, "source/a.txt"), "alpha\n");
        write(new File(root, "source/sub/b.txt"), "beta\n");
        write(new File(outside, "secret.txt"), "secret\n");
        DebianFileRepository repo = new DebianFileRepository(new DebianPathResolver(root));
        try {
            List<DebianFileEntry> entries = repo.list("/source");
            check("list_directory", entries.size() == 2 && "a.txt".equals(entries.get(0).getName()));
            check("metadata_file", repo.metadata("/source/a.txt").isRegularFile());
            repo.createFile("/created.txt");
            check("create_file", new File(root, "created.txt").isFile());
            repo.createDirectory("/created-dir");
            check("create_directory", new File(root, "created-dir").isDirectory());
            rejects("create_existing_rejected", () -> repo.createFile("/created.txt"));
            repo.createFile("/created.txt", true);
            check("explicit_replace", new File(root, "created.txt").isFile());
            rejects("create_missing_parent_rejected", () -> repo.createFile("/missing/child.txt"));
            rejects("cross_boundary_source_rejected", () -> repo.metadata(root.getCanonicalPath()));
            rejects("root_delete_rejected", () -> repo.delete("/"));
            rejects("invalid_filename_rejected", () -> repo.createFile("/bad//name"));

            check("read_text", repo.readText("/etc/hosts", 100).contains("localhost"));
            rejects("text_limit", () -> repo.readText("/etc/hosts", 3));
            write(new File(root, "binary.bin"), new byte[]{1, 2, 0, 3});
            rejects("binary_rejected", () -> repo.readText("/binary.bin", 100));
            write(new File(root, "invalid.txt"), new byte[]{(byte) 0xc3, (byte) 0x28});
            rejects("invalid_utf8_rejected", () -> repo.readText("/invalid.txt", 100));

            repo.rename("/source/a.txt", "/source/renamed.txt");
            check("rename_file", new File(root, "source/renamed.txt").isFile());
            rejects("rename_existing_destination_rejected", () -> repo.rename("/source/renamed.txt", "/etc/hosts"));
            repo.copy("/source/renamed.txt", "/copied.txt");
            check("copy_file", new File(root, "copied.txt").isFile());
            repo.copy("/source", "/copied-dir");
            check("recursive_copy", new File(root, "copied-dir/sub/b.txt").isFile());
            rejects("copy_directory_into_itself", () -> repo.copy("/source", "/source/child"));
            rejects("move_directory_into_descendant", () -> repo.move("/source", "/source/sub/moved"));

            Files.createSymbolicLink(root.toPath().resolve("target.txt"), Paths.get("copied.txt"));
            repo.rename("/target.txt", "/renamed-link");
            check("rename_symlink_entry", Files.isSymbolicLink(root.toPath().resolve("renamed-link"))
                && new File(root, "copied.txt").isFile());
            repo.delete("/renamed-link");
            check("delete_symlink_preserves_target", !Files.exists(root.toPath().resolve("renamed-link"))
                && new File(root, "copied.txt").isFile());

            Files.createSymbolicLink(root.toPath().resolve("external-link"), outside.toPath());
            rejects("copy_external_symlink_rejected", () -> repo.copy("/external-link", "/bad-link"));
            check("partial_copy_cleanup", !Files.exists(root.toPath().resolve("bad-link")));
            Files.createSymbolicLink(root.toPath().resolve("tree-link"), Paths.get("source"));
            repo.delete("/tree-link");
            check("recursive_delete_does_not_follow_symlink", new File(root, "source/sub/b.txt").isFile());

            File cancelSource = new File(root, "cancel-source");
            for (int i = 0; i < 8; i++) write(new File(cancelSource, "f" + i), "x");
            final DebianFileOperations.OperationContext[] cancelRef = new DebianFileOperations.OperationContext[1];
            DebianFileOperations.OperationContext cancel = new DebianFileOperations.OperationContext(
                (done, total, path) -> { if (done >= 1) cancelRef[0].cancel(); }, 8);
            cancelRef[0] = cancel;
            rejects("recursive_copy_cancellation", () -> repo.copy("/cancel-source", "/cancel-dest",
                DebianFileOperations.SymlinkPolicy.PRESERVE_INTERNAL, cancel));
            check("cancelled_copy_cleanup", !Files.exists(root.toPath().resolve("cancel-dest")));

            rejects("recursive_delete_failure_reported", () -> repo.delete("/does-not-exist"));
        } finally { repo.close(); }
        System.out.println("RESULT: " + passed + " passed, " + failed + " failed");
        if (failed != 0) throw new AssertionError("Repository failures: " + failed);
    }
}
