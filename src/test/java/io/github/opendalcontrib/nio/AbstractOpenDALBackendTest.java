/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.github.opendalcontrib.nio;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.NonReadableChannelException;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Shared behavioral contract test suite executed against both OpenDAL {@code memory} and {@code fs}
 * backends.
 */
abstract class AbstractOpenDALBackendTest {
    protected OpenDALFileSystem fs;

    protected abstract OpenDALFileSystem openFileSystem() throws IOException;

    @BeforeEach
    void setUp() throws IOException {
        fs = openFileSystem();
    }

    @AfterEach
    void tearDown() throws IOException {
        if (fs != null) {
            fs.close();
        }
    }

    @Test
    void basicWriteReadAndStreaming() throws IOException {
        Path file = fs.getPath("/hello.txt");
        Files.writeString(file, "Hello, OpenDAL NIO!");
        assertThat(Files.exists(file)).isTrue();
        assertThat(Files.isRegularFile(file)).isTrue();
        assertThat(Files.isDirectory(file)).isFalse();
        assertThat(Files.readString(file)).isEqualTo("Hello, OpenDAL NIO!");

        // Empty file
        Path empty = fs.getPath("/empty.bin");
        Files.write(empty, new byte[0]);
        assertThat(Files.size(empty)).isZero();
        assertThat(Files.readAllBytes(empty)).isEmpty();

        // Multi-chunk binary payload via OutputStream / InputStream
        byte[] payload = new byte[256 * 1024 + 37];
        new Random(42).nextBytes(payload);
        Path large = fs.getPath("/nested/bin/data.bin");
        try (OutputStream out = Files.newOutputStream(large)) {
            out.write(payload, 0, 100_000);
            out.write(payload, 100_000, payload.length - 100_000);
            out.flush();
        }
        try (InputStream in = Files.newInputStream(large)) {
            assertThat(in.readAllBytes()).isEqualTo(payload);
        }
    }

    @Test
    void openOptionsValidationAndSemantics() throws IOException {
        Path file = fs.getPath("/opts.txt");

        // Missing file without CREATE fails
        assertThatThrownBy(() -> Files.newOutputStream(file, StandardOpenOption.WRITE))
                .isInstanceOf(NoSuchFileException.class);

        // CREATE_NEW creates file once, then fails with FileAlreadyExistsException
        try (OutputStream out = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            out.write("v1".getBytes(StandardCharsets.UTF_8));
        }
        assertThatThrownBy(() -> Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))
                .isInstanceOf(FileAlreadyExistsException.class);

        // APPEND behavior matches backend capability
        if (fs.operatorInfo().capability.writeCanAppend) {
            try (OutputStream out = Files.newOutputStream(file, StandardOpenOption.APPEND)) {
                out.write("-v2".getBytes(StandardCharsets.UTF_8));
            }
            assertThat(Files.readString(file)).isEqualTo("v1-v2");
        } else {
            assertThatThrownBy(() -> Files.newOutputStream(file, StandardOpenOption.APPEND))
                    .isInstanceOf(UnsupportedOperationException.class);
        }

        // Unsupported or invalid combinations
        assertThatThrownBy(() -> Files.newByteChannel(file, Set.of(StandardOpenOption.READ, StandardOpenOption.WRITE)))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> Files.newByteChannel(file, Set.of(StandardOpenOption.READ, StandardOpenOption.APPEND)))
                .isInstanceOf(IllegalArgumentException.class);
        // Existing file without TRUNCATE_EXISTING or APPEND is rejected to avoid silent truncation
        assertThatThrownBy(() -> Files.newByteChannel(file, Set.of(StandardOpenOption.WRITE)))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> Files.newOutputStream(file, StandardOpenOption.CREATE))
                .isInstanceOf(UnsupportedOperationException.class);
        // Read-only channel ignores CREATE / CREATE_NEW / TRUNCATE_EXISTING per StandardOpenOption contract
        try (SeekableByteChannel ro = Files.newByteChannel(
                file,
                Set.of(
                        StandardOpenOption.READ,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.TRUNCATE_EXISTING))) {
            assertThat(ro.size()).isGreaterThan(0L);
        }
        assertThatThrownBy(() -> Files.newOutputStream(file, StandardOpenOption.DELETE_ON_CLOSE))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> Files.newOutputStream(file, StandardOpenOption.SYNC))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() ->
                        Files.newOutputStream(file, StandardOpenOption.APPEND, StandardOpenOption.TRUNCATE_EXISTING))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Files.newInputStream(fs.getPath("/missing.txt")))
                .isInstanceOf(NoSuchFileException.class);

        Path dir = fs.getPath("/a-dir");
        Files.createDirectory(dir);
        assertThatThrownBy(() -> Files.newInputStream(dir)).isInstanceOf(FileSystemException.class);
        assertThatThrownBy(() -> Files.newOutputStream(dir)).isInstanceOf(FileSystemException.class);
    }

    @Test
    void readOnlySeekableByteChannelRandomAccess() throws IOException {
        // Simulate an indexed / Parquet-like binary layout:
        // [4-byte magic][payload][4-byte footer length][4-byte magic]
        byte[] content = new byte[128 * 1024];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) (i * 31 + 7);
        }
        Path file = fs.getPath("/indexed.parquet");
        Files.write(file, content);

        try (SeekableByteChannel ch = Files.newByteChannel(file, StandardOpenOption.READ)) {
            assertThat(ch.isOpen()).isTrue();
            assertThat(ch.size()).isEqualTo(content.length);
            assertThat(ch.position()).isZero();

            // Read tail (footer) first
            int footerOffset = content.length - 64;
            ch.position(footerOffset);
            assertThat(ch.position()).isEqualTo(footerOffset);
            ByteBuffer footer = ByteBuffer.allocate(64);
            assertThat(readFully(ch, footer)).isEqualTo(64);
            assertThat(footer.array()).isEqualTo(slice(content, footerOffset, 64));

            // Seek back to start (header)
            ch.position(0);
            ByteBuffer header = ByteBuffer.allocate(16);
            assertThat(readFully(ch, header)).isEqualTo(16);
            assertThat(header.array()).isEqualTo(slice(content, 0, 16));

            // Seek to middle and read across buffer boundaries
            int midOffset = 70_000;
            ch.position(midOffset);
            ByteBuffer mid = ByteBuffer.allocate(10_000);
            assertThat(readFully(ch, mid)).isEqualTo(10_000);
            assertThat(mid.array()).isEqualTo(slice(content, midOffset, 10_000));

            // Read past EOF returns partial then -1
            ch.position(content.length - 10);
            ByteBuffer tail = ByteBuffer.allocate(32);
            assertThat(ch.read(tail)).isEqualTo(10);
            assertThat(ch.position()).isEqualTo(content.length);
            tail.clear();
            assertThat(ch.read(tail)).isEqualTo(-1);

            // Seeking beyond EOF is permitted by NIO contract; read returns -1
            ch.position(content.length + 500L);
            assertThat(ch.position()).isEqualTo(content.length + 500L);
            assertThat(ch.read(ByteBuffer.allocate(8))).isEqualTo(-1);

            // Negative position is rejected
            assertThatThrownBy(() -> ch.position(-1)).isInstanceOf(IllegalArgumentException.class);

            // Read-only channel rejects write, truncate, and read-only destination buffer
            assertThatThrownBy(() -> ch.read(ByteBuffer.allocate(8).asReadOnlyBuffer()))
                    .isInstanceOf(java.nio.ReadOnlyBufferException.class);
            assertThatThrownBy(() -> ch.write(ByteBuffer.allocate(4))).isInstanceOf(NonWritableChannelException.class);
            assertThatThrownBy(() -> ch.truncate(10)).isInstanceOf(NonWritableChannelException.class);
        }

        // Empty file returns -1 on first read
        Path empty = fs.getPath("/empty-seek.bin");
        Files.write(empty, new byte[0]);
        try (SeekableByteChannel ch = Files.newByteChannel(empty, StandardOpenOption.READ)) {
            assertThat(ch.size()).isZero();
            assertThat(ch.read(ByteBuffer.allocate(16))).isEqualTo(-1);
        }
    }

    @Test
    void writeOnlySeekableByteChannelSequentialAndRejectsRandomSeek() throws IOException {
        Path file = fs.getPath("/stream-write.bin");
        byte[] part1 = "hello-".getBytes(StandardCharsets.UTF_8);
        byte[] part2 = "direct-buffer".getBytes(StandardCharsets.UTF_8);

        SeekableByteChannel closedRef;
        try (SeekableByteChannel ch = Files.newByteChannel(
                file,
                Set.of(StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE))) {
            closedRef = ch;
            assertThat(ch.write(ByteBuffer.wrap(part1))).isEqualTo(part1.length);
            assertThat(ch.position()).isEqualTo(part1.length);
            assertThat(ch.size()).isEqualTo(part1.length);

            // Seeking to current position is a no-op
            assertThat(ch.position(part1.length)).isSameAs(ch);
            // Seeking anywhere else is rejected
            assertThatThrownBy(() -> ch.position(0)).isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> ch.position(part1.length + 5)).isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> ch.position(-1)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ch.truncate(0)).isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> ch.read(ByteBuffer.allocate(4))).isInstanceOf(NonReadableChannelException.class);

            // Write from direct ByteBuffer
            ByteBuffer direct = ByteBuffer.allocateDirect(part2.length);
            direct.put(part2).flip();
            assertThat(ch.write(direct)).isEqualTo(part2.length);
        }

        assertThat(closedRef.isOpen()).isFalse();
        assertThatThrownBy(() -> closedRef.write(ByteBuffer.allocate(1))).isInstanceOf(ClosedChannelException.class);
        assertThat(Files.readString(file)).isEqualTo("hello-direct-buffer");
    }

    @Test
    void attributesViewsAndFileStore() throws IOException {
        Path file = fs.getPath("/meta.txt");
        Files.writeString(file, "12345");

        BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
        assertThat(attrs.isRegularFile()).isTrue();
        assertThat(attrs.isDirectory()).isFalse();
        assertThat(attrs.isSymbolicLink()).isFalse();
        assertThat(attrs.isOther()).isFalse();
        assertThat(attrs.size()).isEqualTo(5L);
        assertThat(attrs.lastModifiedTime()).isNotNull();
        assertThat(attrs.lastAccessTime()).isNotNull();
        assertThat(attrs.creationTime()).isNotNull();

        OpenDALFileAttributes openAttrs = Files.readAttributes(file, OpenDALFileAttributes.class);
        assertThat(openAttrs.userMetadata()).isEmpty();

        Map<String, Object> allMap = Files.readAttributes(file, "basic:*");
        assertThat(allMap).containsKeys("size", "isRegularFile", "isDirectory", "lastModifiedTime");
        assertThat(allMap.get("size")).isEqualTo(5L);
        assertThatThrownBy(() -> allMap.put("size", 0L)).isInstanceOf(UnsupportedOperationException.class);

        Map<String, Object> subset = Files.readAttributes(file, "size,isDirectory");
        assertThat(subset).containsOnlyKeys("size", "isDirectory");
        assertThat(subset.get("isDirectory")).isEqualTo(false);

        Map<String, Object> wildcardInList = Files.readAttributes(file, "basic:size,*");
        assertThat(wildcardInList).containsKeys("size", "isRegularFile", "isDirectory", "lastModifiedTime");
        assertThatThrownBy(() -> Files.readAttributes(file, "basic:size,"))
                .isInstanceOf(IllegalArgumentException.class);

        BasicFileAttributeView view = Files.getFileAttributeView(file, BasicFileAttributeView.class);
        assertThat(view).isNotNull();
        assertThat(view.name()).isEqualTo("basic");
        view.setTimes(null, null, null);
        // Best-effort no-op on existing path; throws NoSuchFileException on missing path
        view.setTimes(FileTime.from(Instant.now()), null, null);
        BasicFileAttributeView missingView =
                Files.getFileAttributeView(fs.getPath("/no-such-meta.txt"), BasicFileAttributeView.class);
        assertThatThrownBy(() -> missingView.setTimes(FileTime.from(Instant.now()), null, null))
                .isInstanceOf(NoSuchFileException.class);

        assertThat(Files.getFileAttributeView(file, PosixFileAttributeView.class))
                .isNull();
        assertThatThrownBy(() -> Files.readAttributes(file, "posix:*"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> Files.readAttributes(file, "basic:nonexistent"))
                .isInstanceOf(IllegalArgumentException.class);

        FileStore store = Files.getFileStore(file);
        assertThat(store.type()).isEqualTo("opendal:" + fs.serviceScheme());
        assertThat(store.isReadOnly()).isFalse();
        assertThat(store.supportsFileAttributeView(BasicFileAttributeView.class))
                .isTrue();
        assertThat(store.supportsFileAttributeView("basic")).isTrue();
        assertThat(store.supportsFileAttributeView("posix")).isFalse();
    }

    @Test
    void directoriesListingWalkAndFilters() throws IOException {
        Path nestedDir = fs.getPath("/tree/a/b");
        assertThatThrownBy(() -> Files.createDirectory(nestedDir)).isInstanceOf(NoSuchFileException.class);

        Files.createDirectories(nestedDir);
        assertThat(Files.isDirectory(fs.getPath("/tree"))).isTrue();
        assertThat(Files.isDirectory(fs.getPath("/tree/a"))).isTrue();
        assertThat(Files.isDirectory(nestedDir)).isTrue();
        assertThatThrownBy(() -> Files.createDirectory(nestedDir)).isInstanceOf(FileAlreadyExistsException.class);

        Files.writeString(fs.getPath("/tree/root.txt"), "r");
        Files.writeString(fs.getPath("/tree/a/one.txt"), "1");
        Files.writeString(fs.getPath("/tree/a/two.log"), "2");
        Files.writeString(fs.getPath("/tree/a/b/three.txt"), "3");
        Files.createDirectory(fs.getPath("/tree/empty"));

        // Files.list on direct children
        try (Stream<Path> listed = Files.list(fs.getPath("/tree"))) {
            assertThat(listed.map(Path::toString).collect(Collectors.toSet()))
                    .containsExactlyInAnyOrder("/tree/a", "/tree/root.txt", "/tree/empty");
        }

        // Relative directory preserves relative resolved paths
        try (DirectoryStream<Path> rel = Files.newDirectoryStream(fs.getPath("tree/a"))) {
            List<String> names = new ArrayList<>();
            rel.forEach(p -> names.add(p.toString()));
            assertThat(names).containsExactlyInAnyOrder("tree/a/b", "tree/a/one.txt", "tree/a/two.log");
        }

        // DirectoryStream.Filter
        try (DirectoryStream<Path> filtered = Files.newDirectoryStream(
                fs.getPath("/tree/a"), p -> p.getFileName().toString().endsWith(".txt"))) {
            List<String> names = new ArrayList<>();
            filtered.forEach(p -> names.add(p.toString()));
            assertThat(names).containsExactly("/tree/a/one.txt");
            // Second iterator() call throws IllegalStateException
            assertThatThrownBy(filtered::iterator).isInstanceOf(IllegalStateException.class);
        }

        // Filter throwing IOException wraps in DirectoryIteratorException
        try (DirectoryStream<Path> failing = Files.newDirectoryStream(fs.getPath("/tree/a"), p -> {
            throw new IOException("filter failure");
        })) {
            assertThatThrownBy(() -> failing.iterator().hasNext())
                    .isInstanceOf(DirectoryIteratorException.class)
                    .hasCauseInstanceOf(IOException.class);
        }

        // Listing a regular file throws NotDirectoryException
        assertThatThrownBy(() -> Files.newDirectoryStream(fs.getPath("/tree/root.txt")))
                .isInstanceOf(NotDirectoryException.class);
        assertThatThrownBy(() -> Files.newDirectoryStream(fs.getPath("/no-such-dir")))
                .isInstanceOf(NoSuchFileException.class);

        // Files.walk traverses the entire tree cleanly
        try (Stream<Path> walked = Files.walk(fs.getPath("/tree"))) {
            Set<String> all = walked.map(Path::toString).collect(Collectors.toSet());
            assertThat(all)
                    .containsExactlyInAnyOrder(
                            "/tree",
                            "/tree/root.txt",
                            "/tree/empty",
                            "/tree/a",
                            "/tree/a/one.txt",
                            "/tree/a/two.log",
                            "/tree/a/b",
                            "/tree/a/b/three.txt");
        }
    }

    @Test
    void deleteAndDeleteIfExists() throws IOException {
        Path dir = fs.getPath("/del");
        Path file = dir.resolve("item.txt");
        Files.createDirectory(dir);
        Files.writeString(file, "bye");

        assertThatThrownBy(() -> Files.delete(dir)).isInstanceOf(DirectoryNotEmptyException.class);
        assertThat(Files.deleteIfExists(fs.getPath("/missing-del"))).isFalse();
        assertThatThrownBy(() -> Files.delete(fs.getPath("/missing-del"))).isInstanceOf(NoSuchFileException.class);

        Files.delete(file);
        assertThat(Files.exists(file)).isFalse();
        assertThat(Files.deleteIfExists(dir)).isTrue();
        assertThat(Files.exists(dir)).isFalse();
    }

    @Test
    void copyAndMoveWithinSameFileSystem() throws IOException {
        Path src = fs.getPath("/src.txt");
        Path dst = fs.getPath("/dst.txt");
        Files.writeString(src, "copy-me");

        // File copy
        Files.copy(src, dst);
        assertThat(Files.readString(dst)).isEqualTo("copy-me");
        assertThatThrownBy(() -> Files.copy(src, dst)).isInstanceOf(FileAlreadyExistsException.class);

        Files.writeString(src, "updated");
        Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
        assertThat(Files.readString(dst)).isEqualTo("updated");

        // Self-copy is a no-op
        Files.copy(src, fs.getPath("/./src.txt"));
        assertThat(Files.readString(src)).isEqualTo("updated");

        // Copy with ATOMIC_MOVE is unsupported
        assertThatThrownBy(() -> Files.copy(src, fs.getPath("/x.txt"), StandardCopyOption.ATOMIC_MOVE))
                .isInstanceOf(UnsupportedOperationException.class);

        // File move
        Path moved = fs.getPath("/moved.txt");
        Files.move(dst, moved);
        assertThat(Files.exists(dst)).isFalse();
        assertThat(Files.readString(moved)).isEqualTo("updated");

        // ATOMIC_MOVE is always rejected because OpenDAL rename does not guarantee atomicity across backends
        Path atomicTarget = fs.getPath("/atomic.txt");
        assertThatThrownBy(() -> Files.move(moved, atomicTarget, StandardCopyOption.ATOMIC_MOVE))
                .isInstanceOf(AtomicMoveNotSupportedException.class);

        // Directory copy creates an empty target dir
        Files.createDirectories(fs.getPath("/dir-src/sub"));
        Files.writeString(fs.getPath("/dir-src/sub/file.txt"), "inside");
        Files.copy(fs.getPath("/dir-src"), fs.getPath("/dir-copy"));
        assertThat(Files.isDirectory(fs.getPath("/dir-copy"))).isTrue();
        try (Stream<Path> s = Files.list(fs.getPath("/dir-copy"))) {
            assertThat(s).isEmpty();
        }

        // Directory move moves entire tree
        Files.move(fs.getPath("/dir-src"), fs.getPath("/dir-moved"));
        assertThat(Files.exists(fs.getPath("/dir-src"))).isFalse();
        assertThat(Files.readString(fs.getPath("/dir-moved/sub/file.txt"))).isEqualTo("inside");

        // Moving directory into its own descendant is rejected
        assertThatThrownBy(() -> Files.move(fs.getPath("/dir-moved"), fs.getPath("/dir-moved/sub/bad")))
                .isInstanceOf(FileSystemException.class);
        // Atomic move of directory is unsupported
        assertThatThrownBy(() ->
                        Files.move(fs.getPath("/dir-moved"), fs.getPath("/dir-atomic"), StandardCopyOption.ATOMIC_MOVE))
                .isInstanceOf(AtomicMoveNotSupportedException.class);
    }

    @Test
    void crossFileSystemCopyAndMove() throws IOException {
        URI peerUri = URI.create("opendal://peer-" + UUID.randomUUID() + "@memory/");
        try (FileSystem peer = FileSystems.newFileSystem(peerUri, Map.of())) {
            Path src = fs.getPath("/cross-src.txt");
            Path peerTarget = peer.getPath("/cross-copy.txt");
            Files.writeString(src, "across-backends");

            Files.copy(src, peerTarget);
            assertThat(Files.readString(peerTarget)).isEqualTo("across-backends");

            Path movedBack = fs.getPath("/cross-moved-back.txt");
            Files.move(peerTarget, movedBack);
            assertThat(Files.exists(peerTarget)).isFalse();
            assertThat(Files.readString(movedBack)).isEqualTo("across-backends");
        }
    }

    @Test
    void checkAccessIsSameFileAndUnsupportedPosixOperations() throws IOException {
        Path file = fs.getPath("/access.txt");
        Files.writeString(file, "ok");

        assertThat(Files.isReadable(file)).isTrue();
        assertThat(Files.isWritable(file)).isTrue();
        assertThat(Files.isExecutable(file)).isFalse();
        assertThat(Files.isHidden(file)).isFalse();

        assertThat(Files.isSameFile(file, fs.getPath("/./access.txt"))).isTrue();
        assertThat(Files.isSameFile(fs.getPath("/not-there"), fs.getPath("/not-there")))
                .isTrue();
        assertThatThrownBy(() -> Files.isSameFile(file, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> Files.isSameFile(file, fs.getPath("/not-there")))
                .isInstanceOf(NoSuchFileException.class);

        // Unsupported POSIX capabilities throw UnsupportedOperationException
        assertThatThrownBy(() -> Files.createSymbolicLink(fs.getPath("/sym"), file))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> Files.createLink(fs.getPath("/hard"), file))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> Files.readSymbolicLink(file)).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> FileChannel.open(file, StandardOpenOption.READ))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> AsynchronousFileChannel.open(file, StandardOpenOption.READ))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> fs.newWatchService()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> fs.getUserPrincipalLookupService()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> Files.setAttribute(file, "basic:lastModifiedTime", FileTime.from(Instant.now())))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> Files.createDirectory(
                        fs.getPath("/posix-dir"),
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxr-xr-x"))))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void jdkZipFileSystemReadsArchiveViaSeekableByteChannel() throws IOException {
        Path zipPath = fs.getPath("/archives/sample.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            zos.putNextEntry(new ZipEntry("a.txt"));
            zos.write("alpha-content".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("nested/b.txt"));
            zos.write("beta-content".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }

        // JDK's built-in ZipFileSystem opens zipPath with Files.newByteChannel(READ) and performs
        // random-access seeks to locate the EOCD and central directory.
        try (FileSystem zipFs = FileSystems.newFileSystem(zipPath, (ClassLoader) null)) {
            assertThat(Files.readString(zipFs.getPath("/a.txt"))).isEqualTo("alpha-content");
            assertThat(Files.readString(zipFs.getPath("/nested/b.txt"))).isEqualTo("beta-content");
        }
    }

    @Test
    void implicitDirectoriesWalkAndEarlyDirectoryStreamClose() throws IOException {
        // Write a deeply nested key directly without calling createDirectories first
        Files.writeString(fs.getPath("/implicit/sub/leaf1.txt"), "1");
        Files.writeString(fs.getPath("/implicit/sub/leaf2.txt"), "2");

        assertThat(Files.isDirectory(fs.getPath("/implicit"))).isTrue();
        assertThat(Files.isDirectory(fs.getPath("/implicit/sub"))).isTrue();

        try (Stream<Path> walked = Files.walk(fs.getPath("/implicit"))) {
            assertThat(walked.map(Path::toString).collect(Collectors.toSet()))
                    .containsExactlyInAnyOrder(
                            "/implicit", "/implicit/sub", "/implicit/sub/leaf1.txt", "/implicit/sub/leaf2.txt");
        }

        // Pre-fetched element from hasNext() before close() is still returned by next() per JDK contract
        final java.util.Iterator<Path> it;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(fs.getPath("/implicit/sub"))) {
            it = ds.iterator();
            assertThat(it.hasNext()).isTrue();
            // Do NOT consume before close()
        }
        assertThat(it.next()).isNotNull();
        assertThat(it.hasNext()).isFalse();
        assertThatThrownBy(it::next).isInstanceOf(java.util.NoSuchElementException.class);
    }

    @Test
    void defaultLocalFileSystemCopyAndTempFilesInterop(@org.junit.jupiter.api.io.TempDir Path localTemp)
            throws IOException {
        Path localSrc = localTemp.resolve("upload.txt");
        Files.writeString(localSrc, "from-local-disk");

        // Local -> OpenDAL copy (with COPY_ATTRIBUTES) and bidirectional cross-provider move
        Path remote = fs.getPath("/interop/upload.txt");
        Files.createDirectories(remote.getParent());
        Files.copy(localSrc, remote, StandardCopyOption.COPY_ATTRIBUTES);
        assertThat(Files.readString(remote)).isEqualTo("from-local-disk");

        Path localBack = localTemp.resolve("downloaded.txt");
        Files.move(remote, localBack);
        assertThat(Files.exists(remote)).isFalse();
        assertThat(Files.readString(localBack)).isEqualTo("from-local-disk");

        // Local -> OpenDAL move (new target and REPLACE_EXISTING via JDK CopyMoveHelper)
        Path movedRemote = fs.getPath("/interop/moved-from-local.txt");
        Files.move(localBack, movedRemote);
        assertThat(Files.exists(localBack)).isFalse();
        assertThat(Files.readString(movedRemote)).isEqualTo("from-local-disk");

        Path localUpdated = localTemp.resolve("updated.txt");
        Files.writeString(localUpdated, "replaced-from-local");
        Files.move(localUpdated, movedRemote, StandardCopyOption.REPLACE_EXISTING);
        assertThat(Files.exists(localUpdated)).isFalse();
        assertThat(Files.readString(movedRemote)).isEqualTo("replaced-from-local");

        // Files.createTempFile and Files.createTempDirectory work on OpenDALFileSystem
        Path tempDir = Files.createTempDirectory(fs.getPath("/interop"), "tmp-dir-");
        assertThat(Files.isDirectory(tempDir)).isTrue();
        Path tempFile = Files.createTempFile(tempDir, "tmp-", ".dat");
        assertThat(Files.isRegularFile(tempFile)).isTrue();
    }

    @Test
    void copyAndMoveReplaceTypeTransitionsAndParentValidation() throws IOException {
        Path file = fs.getPath("/f.txt");
        Path emptyDir = fs.getPath("/empty-target");
        Path nonEmptyDir = fs.getPath("/non-empty-target");
        Files.writeString(file, "content");
        Files.createDirectory(emptyDir);
        Files.createDirectory(nonEmptyDir);
        Files.writeString(nonEmptyDir.resolve("child.txt"), "c");

        // Replacing non-empty dir fails with DirectoryNotEmptyException
        assertThatThrownBy(() -> Files.copy(file, nonEmptyDir, StandardCopyOption.REPLACE_EXISTING))
                .isInstanceOf(DirectoryNotEmptyException.class);
        assertThatThrownBy(() -> Files.move(file, nonEmptyDir, StandardCopyOption.REPLACE_EXISTING))
                .isInstanceOf(DirectoryNotEmptyException.class);

        // Replacing empty dir with regular file via ATOMIC_MOVE is rejected as non-atomic
        Path atomicDirTarget = fs.getPath("/atomic-empty-dir");
        Files.createDirectory(atomicDirTarget);
        assertThatThrownBy(() -> Files.move(
                        file, atomicDirTarget, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE))
                .isInstanceOf(AtomicMoveNotSupportedException.class);

        // Replacing empty dir with regular file succeeds
        Files.copy(file, emptyDir, StandardCopyOption.REPLACE_EXISTING);
        assertThat(Files.isRegularFile(emptyDir)).isTrue();
        assertThat(Files.readString(emptyDir)).isEqualTo("content");

        // Creating directory under a regular file fails
        assertThatThrownBy(() -> Files.createDirectory(file.resolve("child"))).isInstanceOf(FileSystemException.class);
        // Copy to missing parent fails with NoSuchFileException
        assertThatThrownBy(() -> Files.copy(file, fs.getPath("/missing-parent/out.txt")))
                .isInstanceOf(NoSuchFileException.class);
    }

    private static int readFully(SeekableByteChannel ch, ByteBuffer dst) throws IOException {
        int total = 0;
        while (dst.hasRemaining()) {
            int n = ch.read(dst);
            if (n < 0) {
                break;
            }
            total += n;
        }
        return total;
    }

    private static byte[] slice(byte[] data, int offset, int length) {
        byte[] copy = new byte[length];
        System.arraycopy(data, offset, copy, 0, length);
        return copy;
    }
}
