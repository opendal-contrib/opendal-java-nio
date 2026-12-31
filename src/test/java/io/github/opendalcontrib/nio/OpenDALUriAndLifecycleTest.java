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
import java.net.URI;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.ClosedFileSystemException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystem;
import java.nio.file.FileSystemAlreadyExistsException;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.spi.FileSystemProvider;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.opendal.Entry;
import org.apache.opendal.Metadata;
import org.apache.opendal.Operator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OpenDALUriAndLifecycleTest {

    @Test
    void providerIsDiscoveredViaServiceLoader() {
        boolean found = FileSystemProvider.installedProviders().stream()
                .anyMatch(p -> OpenDALFileSystemProvider.SCHEME.equals(p.getScheme())
                        && p instanceof OpenDALFileSystemProvider);
        assertThat(found).isTrue();
    }

    @Test
    void lifecycleCacheCloseAndReopen() throws IOException {
        URI uri = URI.create("opendal://life-" + UUID.randomUUID() + "@memory/");
        URI uriWithoutSlash =
                URI.create(uri.toString().substring(0, uri.toString().length() - 1));

        assertThatThrownBy(() -> FileSystems.getFileSystem(uri)).isInstanceOf(FileSystemNotFoundException.class);
        assertThatThrownBy(() -> Paths.get(URI.create(uri + "file.txt")))
                .isInstanceOf(FileSystemNotFoundException.class);

        FileSystem fs = FileSystems.newFileSystem(uri, Map.of());
        assertThat(fs.isOpen()).isTrue();
        assertThat(FileSystems.getFileSystem(uri)).isSameAs(fs);
        assertThat(FileSystems.getFileSystem(uriWithoutSlash)).isSameAs(fs);

        assertThatThrownBy(() -> FileSystems.newFileSystem(uri, Map.of()))
                .isInstanceOf(FileSystemAlreadyExistsException.class);
        assertThatThrownBy(() -> FileSystems.newFileSystem(uriWithoutSlash, Map.of()))
                .isInstanceOf(FileSystemAlreadyExistsException.class);

        Path file = fs.getPath("/test.txt");
        Files.writeString(file, "payload");
        InputStream in = Files.newInputStream(file);
        SeekableByteChannel readCh = Files.newByteChannel(file, StandardOpenOption.READ);
        SeekableByteChannel writeCh = Files.newByteChannel(
                fs.getPath("/open-write.txt"),
                java.util.Set.of(
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE));
        DirectoryStream<Path> ds = Files.newDirectoryStream(fs.getPath("/"));

        fs.close();
        assertThat(fs.isOpen()).isFalse();
        // Idempotent repeated close
        fs.close();

        // Open resources (including write-only channel) were closed on FileSystem.close()
        assertThat(readCh.isOpen()).isFalse();
        assertThatThrownBy(readCh::position).isInstanceOf(ClosedChannelException.class);
        assertThat(writeCh.isOpen()).isFalse();
        assertThatThrownBy(writeCh::position).isInstanceOf(ClosedChannelException.class);
        assertThatThrownBy(() -> writeCh.write(java.nio.ByteBuffer.allocate(1)))
                .isInstanceOf(ClosedChannelException.class);
        assertThatThrownBy(in::read).isInstanceOf(IOException.class);
        assertThatThrownBy(ds::iterator).isInstanceOf(IllegalStateException.class);

        // Operations on closed FileSystem throw ClosedFileSystemException
        assertThatThrownBy(() -> Files.readString(file)).isInstanceOf(ClosedFileSystemException.class);
        assertThatThrownBy(() -> FileSystems.getFileSystem(uri)).isInstanceOf(FileSystemNotFoundException.class);

        // Re-creating a FileSystem with the same URI succeeds after close
        try (FileSystem reopened = FileSystems.newFileSystem(uri, Map.of())) {
            assertThat(reopened).isNotSameAs(fs);
            assertThat(reopened.isOpen()).isTrue();
            assertThat(Files.exists(reopened.getPath("/test.txt"))).isFalse();
        }
    }

    @Test
    void queryCanonicalizationEnvSecretsAndConflictRejection(@TempDir Path tempDir) throws IOException {
        Path rootA = tempDir.resolve("a+b");
        Path rootB = tempDir.resolve("other");
        Files.createDirectories(rootA);
        Files.createDirectories(rootB);

        String encodedA = OpenDALUriSpec.percentEncode(rootA.toString(), false);
        URI uri1 = URI.create("opendal://fs?root=" + encodedA + "&custom_key=1");
        URI uri2 = URI.create("opendal://fs?custom_key=1&root=" + encodedA);

        // Conflicting value between URI query and env is rejected so Path.toUri() stays truthful
        assertThatThrownBy(() -> FileSystems.newFileSystem(uri1, Map.of("root", rootB.toString())))
                .isInstanceOf(IllegalArgumentException.class);

        // Matching value or additional env-only credentials succeed, and env secrets never appear in toUri()
        try (FileSystem fs =
                FileSystems.newFileSystem(uri1, Map.of("root", rootA.toString(), "secret_token", "top-secret"))) {
            assertThat(FileSystems.getFileSystem(uri2)).isSameAs(fs);
            Path file = fs.getPath("/hello.txt");
            Files.writeString(file, "from-root-a");

            assertThat(Files.readString(rootA.resolve("hello.txt"))).isEqualTo("from-root-a");
            assertThat(file.toUri().toString()).doesNotContain("top-secret");
            assertThat(Paths.get(file.toUri())).isEqualTo(file);
        }
    }

    @Test
    void prebuiltOperatorValidationOwnershipAndSharedBackingStoreProtection(@TempDir Path tempDir) throws IOException {
        URI uri = URI.create("opendal://prebuilt-" + UUID.randomUUID() + "@memory/");
        try (Operator op = Operator.of("memory", Map.of())) {
            // Mismatched scheme or extra env/query options are rejected
            assertThatThrownBy(() -> FileSystems.newFileSystem(
                            URI.create("opendal://bad-scheme-" + UUID.randomUUID() + "@fs/"),
                            Map.of(OpenDALFileSystemProvider.ENV_OPERATOR, op)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> FileSystems.newFileSystem(
                            URI.create("opendal://extra-env-" + UUID.randomUUID() + "@memory/"),
                            Map.of(OpenDALFileSystemProvider.ENV_OPERATOR, op, "root", "/x")))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> FileSystems.newFileSystem(
                            URI.create("opendal://extra-q-" + UUID.randomUUID() + "@memory?root=/x"),
                            Map.of(OpenDALFileSystemProvider.ENV_OPERATOR, op)))
                    .isInstanceOf(IllegalArgumentException.class);

            op.write("seed.txt", "seeded");
            try (FileSystem fs = FileSystems.newFileSystem(uri, Map.of(OpenDALFileSystemProvider.ENV_OPERATOR, op))) {
                assertThat(Files.readString(fs.getPath("/seed.txt"))).isEqualTo("seeded");
                Files.writeString(fs.getPath("/added.txt"), "from-nio");
            }
            // Closing FileSystem must not dispose caller's Operator
            assertThat(new String(op.read("added.txt"))).isEqualTo("from-nio");

            // Two aliases wrapping the same Operator must NOT destroy data on self-move or descendant-dir move
            String raceId = UUID.randomUUID().toString();
            try (FileSystem a = FileSystems.newFileSystem(
                            URI.create("opendal://alias-a-" + raceId + "@memory/"),
                            Map.of(OpenDALFileSystemProvider.ENV_OPERATOR, op));
                    FileSystem b = FileSystems.newFileSystem(
                            URI.create("opendal://alias-b-" + raceId + "@memory/"),
                            Map.of(OpenDALFileSystemProvider.ENV_OPERATOR, op))) {
                Path src = a.getPath("/added.txt");
                Path dst = b.getPath("/added.txt");
                Files.move(src, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                assertThat(Files.readString(src)).isEqualTo("from-nio");

                Files.createDirectories(a.getPath("/shared-dir/sub"));
                Files.writeString(a.getPath("/shared-dir/file.txt"), "keep");
                assertThatThrownBy(() -> Files.move(a.getPath("/shared-dir"), b.getPath("/shared-dir/sub/moved")))
                        .isInstanceOf(java.nio.file.FileSystemException.class);
                assertThat(Files.readString(a.getPath("/shared-dir/file.txt"))).isEqualTo("keep");
            }
        }

        // Two fs FileSystems pointing to overlapping local roots also detect same underlying file
        Path nested = tempDir.resolve("sub");
        Files.createDirectories(nested);
        String fsId = UUID.randomUUID().toString();
        try (FileSystem parentFs = FileSystems.newFileSystem(
                        URI.create("opendal://p-" + fsId + "@fs/"), Map.of("root", tempDir.toString()));
                FileSystem childFs = FileSystems.newFileSystem(
                        URI.create("opendal://c-" + fsId + "@fs/"), Map.of("root", nested.toString()))) {
            Files.writeString(parentFs.getPath("/sub/overlap.txt"), "safe");
            Files.move(
                    parentFs.getPath("/sub/overlap.txt"),
                    childFs.getPath("/overlap.txt"),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            assertThat(Files.readString(childFs.getPath("/overlap.txt"))).isEqualTo("safe");
        }
    }

    @Test
    void invalidUrisAndConfigFailWithIllegalArgumentException() {
        assertThatThrownBy(() -> FileSystems.newFileSystem(URI.create("opendal://memory/sub"), Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FileSystems.newFileSystem(URI.create("opendal://memory:8080/"), Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FileSystems.newFileSystem(URI.create("opendal://memory/#frag"), Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FileSystems.newFileSystem(URI.create("opendal://no_such_service/"), Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FileSystems.newFileSystem(URI.create("opendal://fs/"), Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OpenDALUriSpec.parse(URI.create("opendal://s3?bucket=a&bucket=b"), true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OpenDALUriSpec.percentDecode("/bad%FFutf8"))
                .isInstanceOf(IllegalArgumentException.class);

        Map<String, Object> nullOperatorEnv = new java.util.HashMap<>();
        nullOperatorEnv.put(OpenDALFileSystemProvider.ENV_OPERATOR, null);
        assertThatThrownBy(() -> FileSystems.newFileSystem(
                        URI.create("opendal://null-op-" + UUID.randomUUID() + "@memory/"), nullOperatorEnv))
                .isInstanceOf(IllegalArgumentException.class);

        // Verify underscore service names are parsed cleanly from rawAuthority (not URI.getHost())
        OpenDALUriSpec.ParsedUri parsed =
                OpenDALUriSpec.parse(URI.create("opendal://alias@gcs_grpc/path/file.bin?bucket=b&k=a+b"), false);
        assertThat(parsed.key().service()).isEqualTo("gcs_grpc");
        assertThat(parsed.key().alias()).isEqualTo("alias");
        assertThat(parsed.key().queryParams()).containsEntry("bucket", "b").containsEntry("k", "a+b");
        assertThat(parsed.path()).isEqualTo("/path/file.bin");
    }

    @Test
    void concurrentNewFileSystemAllowsSingleWinner() throws Exception {
        URI uri = URI.create("opendal://race-" + UUID.randomUUID() + "@memory/");
        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger alreadyExists = new AtomicInteger();
        try {
            var futures = new java.util.ArrayList<Future<FileSystem>>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    try {
                        FileSystem fs = FileSystems.newFileSystem(uri, Map.of());
                        successes.incrementAndGet();
                        return fs;
                    } catch (FileSystemAlreadyExistsException ex) {
                        alreadyExists.incrementAndGet();
                        return null;
                    }
                }));
            }
            ready.await();
            go.countDown();
            FileSystem winner = null;
            for (Future<FileSystem> f : futures) {
                FileSystem fs = f.get();
                if (fs != null) {
                    winner = fs;
                }
            }
            assertThat(successes.get()).isEqualTo(1);
            assertThat(alreadyExists.get()).isEqualTo(threads - 1);
            assertThat(winner).isNotNull();
            winner.close();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void customDirectoryListerCursorIsClosedOnEarlyStreamClose() throws IOException {
        AtomicBoolean cursorClosed = new AtomicBoolean(false);
        OpenDALDirectoryLister lister = (op, dirKey, displayPath) -> new OpenDALDirectoryLister.ListingCursor() {
            private int idx = 0;

            @Override
            public boolean hasNext() {
                return !cursorClosed.get() && idx < 2;
            }

            @Override
            public Entry next() {
                idx++;
                Metadata meta = Metadata.builder()
                        .mode(Metadata.EntryMode.FILE)
                        .contentLength(1L)
                        .build();
                return new Entry("item-" + idx + ".txt", meta);
            }

            @Override
            public void close() {
                cursorClosed.set(true);
            }
        };

        OpenDALFileSystemProvider provider = new OpenDALFileSystemProvider(lister);
        URI uri = URI.create("opendal://cursor-" + UUID.randomUUID() + "@memory/");
        try (FileSystem fs = provider.newFileSystem(uri, Map.of())) {
            try (DirectoryStream<Path> ds = provider.newDirectoryStream(fs.getPath("/"), null)) {
                var it = ds.iterator();
                assertThat(it.hasNext()).isTrue();
                assertThat(it.next().toString()).isEqualTo("/item-1.txt");
            }
            assertThat(cursorClosed.get()).isTrue();
        }
    }

    @Test
    void directoryChildNameExtractionHandlesConsecutiveSlashesAndDotSegments() {
        assertThat(OpenDALDirectoryStream.extractDirectChildName("a//foo", "a/"))
                .isEqualTo("foo");
        assertThat(OpenDALDirectoryStream.extractDirectChildName("///a/b", "")).isEqualTo("a");
        assertThat(OpenDALDirectoryStream.extractDirectChildName("a/", "a/")).isNull();
        assertThat(OpenDALDirectoryStream.extractDirectChildName("a/.", "a/")).isNull();
        assertThat(OpenDALDirectoryStream.extractDirectChildName("a/..", "a/")).isNull();
        assertThat(OpenDALDirectoryStream.extractDirectChildName("other/x", "a/"))
                .isNull();
    }

    @Test
    void fileSystemCloseAbortsUncommittedWritersInsteadOfCommittingPartialObjects(@TempDir Path tempDir)
            throws IOException {
        // On memory backend (supports abort), unclosed OutputStream & SeekableByteChannel must NOT commit
        URI memUri = URI.create("opendal://abort-" + UUID.randomUUID() + "@memory/");
        try (Operator op = Operator.of("memory", Map.of())) {
            java.io.OutputStream unclosedOut;
            SeekableByteChannel unclosedCh;
            try (FileSystem fs =
                    FileSystems.newFileSystem(memUri, Map.of(OpenDALFileSystemProvider.ENV_OPERATOR, op))) {
                unclosedOut = Files.newOutputStream(fs.getPath("/partial-stream.txt"));
                unclosedOut.write("partial-1".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                unclosedOut.flush();

                unclosedCh = Files.newByteChannel(
                        fs.getPath("/partial-ch.txt"),
                        java.util.Set.of(
                                StandardOpenOption.CREATE,
                                StandardOpenOption.TRUNCATE_EXISTING,
                                StandardOpenOption.WRITE));
                unclosedCh.write(
                        java.nio.ByteBuffer.wrap("partial-2".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                // Neither unclosedOut nor unclosedCh is closed before fs.close()
            }
            assertThat(unclosedCh.isOpen()).isFalse();
            assertThatThrownBy(() -> unclosedOut.write(1)).isInstanceOf(IOException.class);
            assertThatThrownBy(() -> op.stat("partial-stream.txt"))
                    .isInstanceOf(org.apache.opendal.OpenDALException.class);
            assertThatThrownBy(() -> op.stat("partial-ch.txt")).isInstanceOf(org.apache.opendal.OpenDALException.class);
        }

        // On fs backend without atomic_write_dir (abort returns Unsupported), FileSystem.close() still succeeds cleanly
        URI fsUri = URI.create("opendal://abort-fs-" + UUID.randomUUID() + "@fs/");
        SeekableByteChannel unclosedFsCh;
        try (FileSystem fs = FileSystems.newFileSystem(fsUri, Map.of("root", tempDir.toString()))) {
            unclosedFsCh = Files.newByteChannel(
                    fs.getPath("/unclosed.txt"),
                    java.util.Set.of(
                            StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE));
            unclosedFsCh.write(java.nio.ByteBuffer.wrap("partial".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        }
        assertThat(unclosedFsCh.isOpen()).isFalse();
    }
}
