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

import java.io.IOException;
import java.nio.file.ClosedFileSystemException;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.WatchService;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.opendal.Operator;
import org.apache.opendal.OperatorInfo;

/**
 * {@link FileSystem} implementation backed by an Apache OpenDAL {@link Operator}.
 *
 * <p>Closing an {@code OpenDALFileSystem} closes all open streams, channels, and directory streams
 * created from it, removes it from its {@link OpenDALFileSystemProvider} cache, and disposes the
 * underlying native {@link Operator}. Repeated {@link #close()} calls are idempotent.
 */
public final class OpenDALFileSystem extends FileSystem {
    private static final Set<String> SUPPORTED_VIEWS = Set.of(OpenDALFileAttributeView.VIEW_NAME);
    private static final AtomicLong INSTANCE_ID_GENERATOR = new AtomicLong();

    private final long instanceId = INSTANCE_ID_GENERATOR.incrementAndGet();
    private final UUID backingStoreId;
    private final OpenDALFileSystemProvider provider;
    private final OpenDALUriSpec.FileSystemKey key;
    private final Operator operator;
    private final OpenDALFileStore fileStore;
    private final OpenDALPath rootPath;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Set<AutoCloseable> openResources = ConcurrentHashMap.newKeySet();

    OpenDALFileSystem(
            OpenDALFileSystemProvider provider,
            OpenDALUriSpec.FileSystemKey key,
            Operator operator,
            UUID backingStoreId) {
        this.provider = Objects.requireNonNull(provider, "provider");
        this.key = Objects.requireNonNull(key, "key");
        this.operator = Objects.requireNonNull(operator, "operator");
        this.backingStoreId = Objects.requireNonNull(backingStoreId, "backingStoreId");
        this.fileStore = new OpenDALFileStore(key, operator.info);
        this.rootPath = OpenDALPath.root(this);
    }

    UUID backingStoreId() {
        return backingStoreId;
    }

    OpenDALUriSpec.FileSystemKey key() {
        return key;
    }

    OpenDALPath rootPath() {
        return rootPath;
    }

    OpenDALFileStore fileStore() {
        return fileStore;
    }

    Operator operator() {
        ensureOpen();
        return operator;
    }

    long instanceId() {
        return instanceId;
    }

    void ensureOpen() {
        if (closed.get()) {
            throw new ClosedFileSystemException();
        }
    }

    /**
     * Marker for write-side resources that should abort uncommitted uploads instead of committing
     * partial data when torn down by {@link OpenDALFileSystem#close()}.
     */
    interface AbortableResource extends java.io.Closeable {
        void abortOnShutdown() throws IOException;
    }

    void registerResource(AutoCloseable resource) {
        openResources.add(resource);
        if (closed.get()) {
            openResources.remove(resource);
            try {
                closeForShutdown(resource);
            } catch (Exception ignored) {
                // Best-effort cleanup; ClosedFileSystemException takes precedence.
            }
            throw new ClosedFileSystemException();
        }
    }

    private static void closeForShutdown(AutoCloseable resource) throws Exception {
        if (resource instanceof AbortableResource abortable) {
            abortable.abortOnShutdown();
        } else {
            resource.close();
        }
    }

    void unregisterResource(AutoCloseable resource) {
        openResources.remove(resource);
    }

    void closeOperatorOnly() {
        if (closed.compareAndSet(false, true)) {
            operator.close();
        }
    }

    /**
     * Returns the OpenDAL service scheme (for example {@code "s3"}, {@code "fs"}, or {@code "memory"}).
     *
     * @return the OpenDAL service scheme
     */
    public String serviceScheme() {
        return key.service();
    }

    OperatorInfo operatorInfo() {
        return operator.info;
    }

    @Override
    public OpenDALFileSystemProvider provider() {
        return provider;
    }

    @Override
    public void close() throws IOException {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        IOException failure = null;
        try {
            provider.removeFileSystem(key, this);
            List<AutoCloseable> snapshot = new ArrayList<>(openResources);
            openResources.clear();
            for (AutoCloseable resource : snapshot) {
                try {
                    closeForShutdown(resource);
                } catch (IOException ex) {
                    if (failure == null) {
                        failure = ex;
                    } else {
                        failure.addSuppressed(ex);
                    }
                } catch (Exception ex) {
                    IOException wrapped = new IOException("Failed to close resource during FileSystem shutdown", ex);
                    if (failure == null) {
                        failure = wrapped;
                    } else {
                        failure.addSuppressed(wrapped);
                    }
                }
            }
        } finally {
            try {
                operator.close();
            } catch (RuntimeException ex) {
                IOException wrapped = new IOException("Failed to close OpenDAL Operator", ex);
                if (failure == null) {
                    failure = wrapped;
                } else {
                    failure.addSuppressed(wrapped);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    @Override
    public boolean isOpen() {
        return !closed.get();
    }

    @Override
    public boolean isReadOnly() {
        return fileStore.isReadOnly();
    }

    @Override
    public String getSeparator() {
        return OpenDALPath.SEPARATOR;
    }

    @Override
    public Iterable<Path> getRootDirectories() {
        return Collections.singletonList(rootPath);
    }

    @Override
    public Iterable<FileStore> getFileStores() {
        return Collections.singletonList(fileStore);
    }

    @Override
    public Set<String> supportedFileAttributeViews() {
        return SUPPORTED_VIEWS;
    }

    @Override
    public OpenDALPath getPath(String first, String... more) {
        return OpenDALPath.parse(this, first, more);
    }

    @Override
    public PathMatcher getPathMatcher(String syntaxAndPattern) {
        return OpenDALPathMatcher.compile(syntaxAndPattern);
    }

    @Override
    public UserPrincipalLookupService getUserPrincipalLookupService() {
        throw new UnsupportedOperationException("UserPrincipalLookupService is not supported by OpenDALFileSystem");
    }

    @Override
    public WatchService newWatchService() {
        throw new UnsupportedOperationException("WatchService is not supported by OpenDALFileSystem");
    }

    @Override
    public String toString() {
        return key.toUri("/").toString();
    }
}
