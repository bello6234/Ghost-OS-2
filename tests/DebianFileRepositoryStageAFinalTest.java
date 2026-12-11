package com.ghost.ghostos.runtime;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicReference;

/** Deterministic Stage A reliability tests supported by the current repository API. */
public final class DebianFileRepositoryStageAFinalTest {
    private static int passed;
    private static int failed;
    private static void check(String n, boolean ok) { if (ok) { passed++; System.out.println("PASS: " + n); } else { failed++; System.out.println("FAIL: " + n); } }
    private static void write(File f, String s) throws Exception { f.getParentFile().mkdirs(); try (FileOutputStream o = new FileOutputStream(f)) { o.write(s.getBytes(StandardCharsets.UTF_8)); } }
    private static void rejects(String n, RunnableWithException r) { try { r.run(); check(n, false); } catch (Exception e) { check(n, true); } }
    private interface RunnableWithException { void run() throws Exception; }

    public static void main(String[] args) throws Exception {
        Path temp = Files.createTempDirectory("ghostos-stagea-final-");
        File root = temp.resolve("rootfs").toFile(); root.mkdirs();
        write(new File(root, "src.txt"), "source-content");
        write(new File(root, "dest.txt"), "original-content");
        DebianFileRepository repo = new DebianFileRepository(new DebianPathResolver(root));
        try {
            progressCallbackDoesNotCorrupt(repo, root);
            concurrentDestinationIsConsistent(repo, root);
            unrelatedOperationsComplete(repo, root);
            replacementFailurePreservesDestination(repo, root);
            recursiveCancellationCleansOwnedDestination(repo, root);
            growingReadIsBounded(root);
            publicationFailurePreservesDestination(root);
            executorSaturationRejectsAndRecovers(root);
            singleFileCancellationIsStaged(root);
        } finally { repo.close(); }
        System.out.println("RESULT: " + passed + " passed, " + failed + " failed");
        if (failed != 0) throw new AssertionError("Stage A failures: " + failed);
    }

    private static void progressCallbackDoesNotCorrupt(DebianFileRepository repo, File root) throws Exception {
        DebianFileOperations.OperationContext ctx = new DebianFileOperations.OperationContext((a,b,p) -> { throw new IllegalStateException("observer"); }, 1);
        repo.copy("/src.txt", "/callback-copy.txt", DebianFileOperations.SymlinkPolicy.PRESERVE_INTERNAL, ctx);
        check("callback_failure_source_intact", new File(root, "src.txt").isFile());
        check("callback_failure_destination_valid", "source-content".equals(new String(Files.readAllBytes(new File(root, "callback-copy.txt").toPath()), StandardCharsets.UTF_8)));
    }

    private static void concurrentDestinationIsConsistent(DebianFileRepository repo, File root) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        AtomicReference<Throwable> a = new AtomicReference<>(), b = new AtomicReference<>();
        Thread t1 = new Thread(() -> runCopy(repo, "/src.txt", "/same-destination.txt", barrier, a));
        Thread t2 = new Thread(() -> runCopy(repo, "/src.txt", "/same-destination.txt", barrier, b));
        t1.start(); t2.start(); t1.join(); t2.join();
        File destination = new File(root, "same-destination.txt");
        check("concurrent_destination_single_result", destination.isFile());
        check("concurrent_destination_no_partial_data", "source-content".equals(new String(Files.readAllBytes(destination.toPath()), StandardCharsets.UTF_8)));
    }

    private static void runCopy(DebianFileRepository repo, String s, String d, CyclicBarrier barrier, AtomicReference<Throwable> error) {
        try { barrier.await(); repo.copy(s, d); } catch (Throwable t) { error.set(t); }
    }

    private static void unrelatedOperationsComplete(DebianFileRepository repo, File root) throws Exception {
        Files.createDirectories(new File(root, "one").toPath());
        Files.createDirectories(new File(root, "two").toPath());
        Future<?> f1 = repo.listAsync("/one"); Future<?> f2 = repo.listAsync("/two");
        f1.get(); f2.get();
        check("unrelated_operations_complete", true);
    }

    private static void replacementFailurePreservesDestination(DebianFileRepository repo, File root) throws Exception {
        rejects("existing_destination_copy_rejected_without_replacement", () -> repo.copy("/src.txt", "/dest.txt"));
        check("existing_destination_preserved", "original-content".equals(new String(Files.readAllBytes(new File(root, "dest.txt").toPath()), StandardCharsets.UTF_8)));
    }

    private static void recursiveCancellationCleansOwnedDestination(DebianFileRepository repo, File root) throws Exception {
        File source = new File(root, "large-tree"); source.mkdirs();
        for (int i = 0; i < 32; i++) write(new File(source, "f" + i), "data");
        DebianFileOperations.OperationContext[] holder = new DebianFileOperations.OperationContext[1];
        holder[0] = new DebianFileOperations.OperationContext((done,total,path) -> { if (done >= 1) holder[0].cancel(); }, 32);
        rejects("recursive_copy_cancellation", () -> repo.copy("/large-tree", "/cancelled-tree", DebianFileOperations.SymlinkPolicy.PRESERVE_INTERNAL, holder[0]));
        check("cancelled_copy_not_published", !new File(root, "cancelled-tree").exists());
        check("cancelled_copy_source_intact", new File(source, "f31").isFile());
    }

    private static void growingReadIsBounded(File root) throws Exception {
        ThreadPoolExecutor executor = executor();
        DebianFileRepository repo = new DebianFileRepository(new DebianPathResolver(root), executor,
            path -> new InputStream() {
                private int remaining = 32 * 1024;
                public int read() { if (remaining-- <= 0) return -1; return 'x'; }
                public int read(byte[] b, int o, int l) { if (remaining <= 0) return -1; int n = Math.min(l, remaining); java.util.Arrays.fill(b, o, o+n, (byte)'x'); remaining -= n; return n; }
            }, (s,d) -> { });
        try { rejects("growing_read_rejected_at_limit", () -> repo.readText("/src.txt", 1024)); }
        finally { repo.close(); }
    }

    private static void publicationFailurePreservesDestination(File root) throws Exception {
        ThreadPoolExecutor executor = executor();
        DebianFileRepository repo = new DebianFileRepository(new DebianPathResolver(root), executor,
            path -> Files.newInputStream(path), (s,d) -> { throw new java.io.IOException("injected publication failure"); });
        try {
            rejects("injected_publication_failure", () -> repo.createFile("/dest.txt", true));
            check("publication_failure_preserves_source", "source-content".equals(new String(Files.readAllBytes(new File(root, "src.txt").toPath()), StandardCharsets.UTF_8)));
            check("publication_failure_preserves_existing_destination", "original-content".equals(new String(Files.readAllBytes(new File(root, "dest.txt").toPath()), StandardCharsets.UTF_8)));
            try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(root.toPath(), ".ghostos-copy-*")) { check("publication_failure_cleans_stage", !ds.iterator().hasNext()); }
        } finally { repo.close(); }
    }

    private static void executorSaturationRejectsAndRecovers(File root) throws Exception {
        ThreadPoolExecutor executor = executor();
        CountDownLatch release = new CountDownLatch(1);
        java.util.ArrayList<Future<?>> blockers = new java.util.ArrayList<>();
        for (int i = 0; i < 6; i++) blockers.add(executor.submit(() -> { release.await(); return null; }));
        DebianFileRepository repo = new DebianFileRepository(new DebianPathResolver(root), executor,
            path -> Files.newInputStream(path), (s,d) -> { });
        try {
            rejects("executor_queue_rejection", () -> repo.listAsync("/"));
            release.countDown();
            for (Future<?> blocker : blockers) blocker.get();
            check("executor_recovers_after_release", repo.listAsync("/").get() != null);
        } finally { release.countDown(); repo.close(); }
    }

    private static void singleFileCancellationIsStaged(File root) throws Exception {
        File large = new File(root, "large.bin");
        byte[] data = new byte[1024 * 1024];
        try (FileOutputStream out = new FileOutputStream(large)) { out.write(data); }
        ThreadPoolExecutor executor = executor();
        DebianFileRepository repo = new DebianFileRepository(new DebianPathResolver(root), executor,
            path -> Files.newInputStream(path), (s,d) -> { });
        DebianFileOperations.OperationContext[] ref = new DebianFileOperations.OperationContext[1];
        ref[0] = new DebianFileOperations.OperationContext((done,total,path) -> { if (done >= 1) ref[0].cancel(); }, 128);
        try {
            rejects("single_file_copy_cancellation", () -> repo.copy("/large.bin", "/large-copy.bin", DebianFileOperations.SymlinkPolicy.PRESERVE_INTERNAL, ref[0]));
            check("single_file_cancel_not_published", !new File(root, "large-copy.bin").exists());
            check("single_file_cancel_source_intact", large.length() == data.length);
        } finally { repo.close(); }
    }

    private static ThreadPoolExecutor executor() {
        return new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(4));
    }
}
