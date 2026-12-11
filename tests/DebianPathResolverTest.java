package com.ghost.ghostos.runtime;

import java.io.File;
import java.io.FileWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** Host-side security tests using only disposable temporary rootfs directories. */
public final class DebianPathResolverTest {
    private static int passed;
    private static int failed;

    private static void check(String name, boolean value) {
        if (value) { passed++; System.out.println("PASS: " + name); }
        else { failed++; System.out.println("FAIL: " + name); }
    }

    private static void rejects(String name, DebianPathResolver r, String path,
            DebianPathResolver.LinkMode mode, boolean require) {
        try { r.resolve(path, mode, require); check(name, false); }
        catch (Exception expected) { check(name, true); }
    }

    private static void write(File f, String value) throws Exception {
        f.getParentFile().mkdirs();
        try (FileWriter w = new FileWriter(f)) { w.write(value); }
    }

    public static void main(String[] args) throws Exception {
        Path temp = Files.createTempDirectory("ghostos-resolver-");
        File root = temp.resolve("rootfs").toFile();
        File outside = temp.resolve("outside").toFile();
        root.mkdirs();
        outside.mkdirs();
        write(new File(root, "etc/hosts"), "127.0.0.1 localhost\n");
        write(new File(root, "inside.txt"), "inside\n");
        write(new File(outside, "secret.txt"), "secret\n");
        DebianPathResolver resolver = new DebianPathResolver(root);

        check("root_maps_to_canonical_rootfs", resolver.resolve("/",
            DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, true).getFile().equals(root.getCanonicalFile()));
        check("nested_path", resolver.resolve("/etc/hosts",
            DebianPathResolver.LinkMode.FOLLOW_FINAL_SYMLINK, true).getFile().isFile());
        check("nonexistent_destination_allowed", !resolver.resolve("/new.txt",
            DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, false).exists());
        check("existing_destination_detected", resolver.resolve("/inside.txt",
            DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, true).exists());

        rejects("relative_path", resolver, "etc/hosts", DebianPathResolver.LinkMode.FOLLOW_FINAL_SYMLINK, true);
        rejects("relative_traversal", resolver, "../outside/secret.txt", DebianPathResolver.LinkMode.FOLLOW_FINAL_SYMLINK, true);
        rejects("absolute_host_path", resolver, root.getCanonicalPath(), DebianPathResolver.LinkMode.FOLLOW_FINAL_SYMLINK, true);
        rejects("rootfs_parent", resolver, root.getCanonicalFile().getParent(), DebianPathResolver.LinkMode.FOLLOW_FINAL_SYMLINK, true);
        rejects("dot_component", resolver, "/etc/./hosts", DebianPathResolver.LinkMode.FOLLOW_FINAL_SYMLINK, true);
        rejects("dot_dot_component", resolver, "/etc/../inside.txt", DebianPathResolver.LinkMode.FOLLOW_FINAL_SYMLINK, true);
        rejects("empty_component", resolver, "/etc//hosts", DebianPathResolver.LinkMode.FOLLOW_FINAL_SYMLINK, true);
        rejects("nul_filename", resolver, "/bad\u0000name", DebianPathResolver.LinkMode.FOLLOW_FINAL_SYMLINK, false);
        rejects("nonexistent_required", resolver, "/missing.txt", DebianPathResolver.LinkMode.FOLLOW_FINAL_SYMLINK, true);

        Files.createSymbolicLink(root.toPath().resolve("inside-link"), Paths.get("inside.txt"));
        Files.createSymbolicLink(root.toPath().resolve("outside-link"), outside.toPath());
        Files.createSymbolicLink(root.toPath().resolve("dangling-link"), Paths.get("no-such-target"));
        Files.createSymbolicLink(root.toPath().resolve("loop-a"), Paths.get("loop-b"));
        Files.createSymbolicLink(root.toPath().resolve("loop-b"), Paths.get("loop-a"));

        DebianPathResolver.ResolvedPath insideNoFollow = resolver.resolve("/inside-link",
            DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, true);
        check("inside_symlink_no_follow_preserves_link", insideNoFollow.isSymbolicLink()
            && insideNoFollow.getFile().toPath().equals(root.toPath().resolve("inside-link")));
        DebianPathResolver.ResolvedPath insideFollow = resolver.resolve("/inside-link",
            DebianPathResolver.LinkMode.FOLLOW_FINAL_SYMLINK, true);
        check("inside_symlink_follow_stays_inside", !insideFollow.isSymbolicLink()
            && insideFollow.getFile().getCanonicalFile().equals(new File(root, "inside.txt").getCanonicalFile()));
        rejects("outside_symlink_follow_rejected", resolver, "/outside-link",
            DebianPathResolver.LinkMode.FOLLOW_FINAL_SYMLINK, true);
        DebianPathResolver.ResolvedPath outsideNoFollow = resolver.resolve("/outside-link",
            DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, true);
        check("outside_symlink_no_follow_targets_link", outsideNoFollow.isSymbolicLink());
        DebianPathResolver.ResolvedPath dangling = resolver.resolve("/dangling-link",
            DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, true);
        check("dangling_symlink_explicit_no_follow", dangling.isSymbolicLink() && dangling.exists());
        rejects("dangling_symlink_follow_rejected", resolver, "/dangling-link",
            DebianPathResolver.LinkMode.FOLLOW_FINAL_SYMLINK, true);
        rejects("symlink_loop_follow_rejected", resolver, "/loop-a",
            DebianPathResolver.LinkMode.FOLLOW_FINAL_SYMLINK, true);

        try {
            resolver.validateForMutation("/", DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, true);
            check("root_mutation_rejected", false);
        } catch (Exception expected) {
            check("root_mutation_rejected", true);
        }
        check("symlink_delete_validation_does_not_follow", resolver.validateForMutation("/outside-link",
            DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, true).isSymbolicLink());
        check("new_rename_destination_validated_independently", !resolver.validateForMutation("/renamed.txt",
            DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, false).exists());
        rejects("root_parent_mutation_rejected", resolver, root.getCanonicalPath(),
            DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, true);

        FileManagerState initial = FileManagerState.initial();
        check("initial_file_manager_state", initial.getSection() == FileStorageSection.DEBIAN
            && "/".equals(initial.getDebianPath()));

        System.out.println("RESULT: " + passed + " passed, " + failed + " failed");
        if (failed != 0) throw new AssertionError("Resolver failures: " + failed);
    }
}
