package com.ghost.ghostos.runtime;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Future;

/** Safe Java filesystem repository rooted at one Debian rootfs. */
public final class DebianFileRepository implements AutoCloseable {
    interface InputStreamOpener { InputStream open(Path path) throws IOException; }
    interface PublicationFailure { void beforePublish(Path staged, Path destination) throws IOException; }
    private final DebianPathResolver resolver;
    private final ThreadPoolExecutor ioExecutor;
    private final Object mutationLock = new Object();
    private final InputStreamOpener inputStreamOpener;
    private final PublicationFailure publicationFailure;

    public DebianFileRepository(DebianPathResolver resolver) {
        this(resolver, new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(4), r -> {
                Thread t = new Thread(r, "ghostos-debian-file-io");
                t.setDaemon(true);
                return t;
            }, (r, executor) -> { throw new RejectedExecutionException("Debian file operation queue is busy"); }),
            path -> Files.newInputStream(path, StandardOpenOption.READ), (staged, destination) -> { });
    }

    DebianFileRepository(DebianPathResolver resolver, ThreadPoolExecutor executor,
            InputStreamOpener opener, PublicationFailure failure) {
        if (resolver == null) throw new IllegalArgumentException("resolver is null");
        if (executor == null || opener == null || failure == null) throw new IllegalArgumentException("test seam is null");
        this.resolver = resolver;
        this.ioExecutor = executor;
        this.inputStreamOpener = opener;
        this.publicationFailure = failure;
    }

    public List<DebianFileEntry> list(String guestPath) throws IOException {
        File dir = resolver.resolve(guestPath, DebianPathResolver.LinkMode.FOLLOW_FINAL_SYMLINK, true).getFile();
        if (!dir.isDirectory()) throw new IOException("not a directory: " + guestPath);
        List<DebianFileEntry> result = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir.toPath())) {
            for (Path child : stream) {
                String childName = child.getFileName().toString();
                String childGuest = joinGuest(guestPath, childName);
                resolver.resolve(childGuest, DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, true);
                result.add(metadataForHostEntry(child, guestPath));
            }
        }
        Collections.sort(result, Comparator.comparing(DebianFileEntry::getName));
        return result;
    }

    public DebianFileEntry metadata(String guestPath) throws IOException {
        DebianPathResolver.ResolvedPath resolved = resolver.resolve(guestPath,
            DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, true);
        return metadataForHostEntry(resolved.getFile().toPath(), parentGuest(guestPath));
    }

    public void createFile(String guestPath) throws IOException {
        createFile(guestPath, false);
    }

    public void createFile(String guestPath, boolean replaceExisting) throws IOException {
        synchronized (mutationLock) {
            DebianPathResolver.ResolvedPath target = resolver.validateForMutation(guestPath,
                DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, false);
            if (target.exists() && !replaceExisting) throw new IOException("destination exists: " + guestPath);
            if (target.exists() && Files.isDirectory(target.getFile().toPath(), LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("destination is a directory: " + guestPath);
            }
            Path parent = target.getFile().toPath().getParent();
            Path staged = Files.createTempFile(parent, ".ghostos-create-", ".tmp");
            boolean owned = true;
            try {
                resolver.validateForMutation(guestPath, DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, false);
                publicationFailure.beforePublish(staged, target.getFile().toPath());
                publishStaged(staged, target.getFile().toPath(), replaceExisting);
                owned = false;
            } finally {
                if (owned) Files.deleteIfExists(staged);
            }
        }
    }

    public void createDirectory(String guestPath) throws IOException {
        synchronized (mutationLock) {
        DebianPathResolver.ResolvedPath target = resolver.validateForMutation(guestPath,
            DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, false);
        if (target.exists()) throw new IOException("destination exists: " + guestPath);
        resolver.validateForMutation(guestPath, DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, false);
        if (!target.getFile().mkdir()) throw new IOException("could not create directory: " + guestPath);
        }
    }

    public String readText(String guestPath, long maxBytes) throws IOException {
        if (maxBytes <= 0) throw new IOException("text size limit must be positive");
        DebianPathResolver.ResolvedPath resolved = resolver.resolve(guestPath,
            DebianPathResolver.LinkMode.FOLLOW_FINAL_SYMLINK, true);
        Path path = resolved.getFile().toPath();
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("not a regular file");
        ByteArrayOutputStream bytesOut = new ByteArrayOutputStream((int) Math.min(maxBytes, 8192L));
        byte[] buffer = new byte[8192];
        long total = 0;
        try (InputStream input = inputStreamOpener.open(path)) {
            int count;
            while ((count = input.read(buffer)) != -1) {
                total += count;
                if (total > maxBytes) throw new IOException("text file exceeds limit: " + maxBytes);
                bytesOut.write(buffer, 0, count);
            }
        }
        byte[] bytes = bytesOut.toByteArray();
        int suspicious = 0;
        for (byte b : bytes) {
            int value = b & 0xff;
            if (value == 0) throw new IOException("binary file detected");
            if (value < 0x09 || (value > 0x0d && value < 0x20)) suspicious++;
        }
        if (bytes.length > 0 && suspicious * 100L > bytes.length * 2L) {
            throw new IOException("binary file detected");
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new IOException("invalid UTF-8 text", e);
        }
    }

    public void rename(String source, String destination) throws IOException {
        synchronized (mutationLock) {
        DebianPathResolver.ResolvedPath src = resolver.validateForMutation(source,
            DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, true);
        DebianPathResolver.ResolvedPath dst = resolver.validateForMutation(destination,
            DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, false);
        if (dst.exists()) throw new IOException("destination exists: " + destination);
        rejectDirectoryDescendant(src.getFile(), dst.getFile(), destination);
        resolver.validateForMutation(source, DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, true);
        resolver.validateForMutation(destination, DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, false);
        Files.move(src.getFile().toPath(), dst.getFile().toPath());
        }
    }

    public void copy(String source, String destination) throws IOException {
        copy(source, destination, DebianFileOperations.SymlinkPolicy.PRESERVE_INTERNAL,
            new DebianFileOperations.OperationContext());
    }

    public void copy(String source, String destination, DebianFileOperations.SymlinkPolicy policy,
            DebianFileOperations.OperationContext context) throws IOException {
        synchronized (mutationLock) {
        if (policy == null || context == null) throw new IOException("copy policy/context is null");
        DebianPathResolver.ResolvedPath src = resolver.resolve(source,
            DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, true);
        DebianPathResolver.ResolvedPath dst = resolver.validateForMutation(destination,
            DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, false);
        if (dst.exists()) throw new IOException("destination exists: " + destination);
        rejectDirectoryDescendant(src.getFile(), dst.getFile(), destination);
        Path destinationPath = dst.getFile().toPath();
        Path parent = destinationPath.getParent();
        Path staged = null;
        boolean owned = false;
        try {
            BasicFileAttributes sourceAttributes = Files.readAttributes(src.getFile().toPath(),
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (sourceAttributes.isDirectory()) {
                staged = Files.createTempDirectory(parent, ".ghostos-copy-");
                Files.deleteIfExists(staged);
            } else {
                staged = Files.createTempFile(parent, ".ghostos-copy-", ".tmp");
                Files.deleteIfExists(staged);
            }
            owned = true;
            copyEntry(src.getFile().toPath(), staged, source, destination, policy, context);
            resolver.validateForMutation(destination, DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, false);
            publicationFailure.beforePublish(staged, destinationPath);
            publishStaged(staged, destinationPath, false);
            owned = false;
        } catch (RuntimeException e) {
            throw e;
        } catch (IOException e) {
            throw e;
        } finally {
            if (owned && staged != null) cleanupOwned(staged);
        }
        }
    }

    public void move(String source, String destination) throws IOException {
        rename(source, destination);
    }

    public void delete(String guestPath) throws IOException {
        synchronized (mutationLock) {
        DebianPathResolver.ResolvedPath target = resolver.validateForMutation(guestPath,
            DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, true);
        deleteEntry(target.getFile().toPath(), guestPath, new DebianFileOperations.OperationContext());
        }
    }

    public void delete(String guestPath, DebianFileOperations.OperationContext context) throws IOException {
        synchronized (mutationLock) {
        DebianPathResolver.ResolvedPath target = resolver.validateForMutation(guestPath,
            DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, true);
        deleteEntry(target.getFile().toPath(), guestPath, context);
        }
    }

    public Future<List<DebianFileEntry>> listAsync(String guestPath) {
        return ioExecutor.submit(() -> list(guestPath));
    }

    private void copyEntry(Path source, Path destination, String sourceGuest, String destinationGuest,
            DebianFileOperations.SymlinkPolicy policy,
            DebianFileOperations.OperationContext context) throws IOException {
        context.checkCancelled();
        resolver.resolve(sourceGuest, DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, true);
        BasicFileAttributes a = Files.readAttributes(source, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (a.isSymbolicLink()) {
            if (policy == DebianFileOperations.SymlinkPolicy.REJECT) throw new IOException("symlink copy rejected");
            Path target = Files.readSymbolicLink(source);
            Path absoluteTarget = source.getParent().resolve(target).normalize();
            if (!isInsideExistingOrLexical(absoluteTarget)) throw new IOException("symlink target escapes rootfs");
            Files.createSymbolicLink(destination, target);
            context.progressed(destination.toString());
        } else if (a.isDirectory()) {
            Files.createDirectory(destination);
            try (DirectoryStream<Path> children = Files.newDirectoryStream(source)) {
                for (Path child : children) {
                    String childName = child.getFileName().toString();
                    copyEntry(child, destination.resolve(childName), joinGuest(sourceGuest, childName),
                        joinGuest(destinationGuest, childName), policy, context);
                }
            }
            context.progressed(destination.toString());
        } else if (a.isRegularFile()) {
            byte[] buffer = new byte[8192];
            try (InputStream input = inputStreamOpener.open(source);
                 OutputStream output = Files.newOutputStream(destination, StandardOpenOption.CREATE_NEW,
                     StandardOpenOption.WRITE)) {
                int count;
                while ((count = input.read(buffer)) != -1) {
                    context.checkCancelled();
                    output.write(buffer, 0, count);
                    context.progressed(destination.toString());
                }
            }
            context.progressed(destination.toString());
        } else {
            throw new IOException("unsupported filesystem entry: " + source);
        }
    }

    private void deleteEntry(Path path, String guestPath, DebianFileOperations.OperationContext context) throws IOException {
        context.checkCancelled();
        resolver.validateForMutation(guestPath, DebianPathResolver.LinkMode.NO_FOLLOW_FINAL_SYMLINK, true);
        if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            Files.delete(path);
            context.progressed(path.toString());
            return;
        }
        try (DirectoryStream<Path> children = Files.newDirectoryStream(path)) {
            for (Path child : children) deleteEntry(child, joinGuest(guestPath, child.getFileName().toString()), context);
        }
        Files.delete(path);
        context.progressed(path.toString());
    }

    private boolean isInsideExistingOrLexical(Path path) throws IOException {
        Path root = resolver.getRootfs().toPath();
        Path parent = path.getParent();
        if (parent == null) return false;
        Path parentReal = parent.toRealPath();
        if (!parentReal.startsWith(root)) return false;
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return path.toRealPath().startsWith(root);
        return true;
    }

    private void rejectDirectoryDescendant(File source, File destination, String destinationGuest)
            throws IOException {
        if (!source.isDirectory() || Files.isSymbolicLink(source.toPath())) return;
        Path src = source.getCanonicalFile().toPath();
        Path dstParent = destination.getParentFile().getCanonicalFile().toPath();
        if (dstParent.startsWith(src) || destination.getCanonicalFile().toPath().startsWith(src)) {
            throw new IOException("directory destination is inside source: " + destinationGuest);
        }
    }

    /** Publishes only an entry owned by this operation; destination is never deleted first. */
    private void publishStaged(Path staged, Path destination, boolean replaceExisting) throws IOException {
        try {
            if (replaceExisting) {
                Files.move(staged, destination, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.move(staged, destination, StandardCopyOption.ATOMIC_MOVE);
            }
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            // Explicit fallback: same-filesystem move is attempted without atomicity.
            if (replaceExisting) Files.move(staged, destination, StandardCopyOption.REPLACE_EXISTING);
            else Files.move(staged, destination);
        }
    }

    private void cleanupOwned(Path path) {
        try { if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) deleteOwned(path); }
        catch (Exception ignored) { }
    }

    private void deleteOwned(Path path) throws IOException {
        if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(path);
            return;
        }
        try (DirectoryStream<Path> children = Files.newDirectoryStream(path)) {
            for (Path child : children) deleteOwned(child);
        }
        Files.deleteIfExists(path);
    }

    private String joinGuest(String parent, String child) {
        return "/".equals(parent) ? "/" + child : parent + "/" + child;
    }

    private DebianFileEntry metadataForHostEntry(Path path, String parentGuest) throws IOException {
        BasicFileAttributes a = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        String name = path.getFileName().toString();
        String guest = "/".equals(parentGuest) ? "/" + name : parentGuest + "/" + name;
        return new DebianFileEntry(guest, name, a.isDirectory(), a.isRegularFile(), a.isSymbolicLink(),
            name.startsWith("."), a.size(), a.lastModifiedTime().toMillis(), path.toFile().canRead(), path.toFile().canWrite());
    }

    private String parentGuest(String guestPath) {
        int slash = guestPath.lastIndexOf('/');
        return slash <= 0 ? "/" : guestPath.substring(0, slash);
    }

    @Override public void close() { ioExecutor.shutdownNow(); }
}
