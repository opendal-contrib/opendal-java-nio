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
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.AccessMode;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.CopyOption;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.FileSystemAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileAttributeView;
import java.nio.file.spi.FileSystemProvider;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import org.apache.opendal.Capability;
import org.apache.opendal.Entry;
import org.apache.opendal.ListOptions;
import org.apache.opendal.Metadata;
import org.apache.opendal.OpenDALException;
import org.apache.opendal.Operator;
import org.apache.opendal.OperatorInputStream;
import org.apache.opendal.OperatorOutputStream;
import org.apache.opendal.OperatorReader;
import org.apache.opendal.WriteOptions;

/**
 * JDK NIO.2 {@link FileSystemProvider} for Apache OpenDAL, registered under the {@code opendal}
 * URI scheme via {@code META-INF/services/java.nio.file.spi.FileSystemProvider}.
 *
 * <h2>URI format and configuration merging</h2>
 * <pre>{@code
 * opendal://[alias@]<service>[/path][?key=value&...]
 * }</pre>
 * <ul>
 *   <li>{@code <service>} is the OpenDAL service scheme (e.g. {@code s3}, {@code gcs},
 *       {@code azblob}, {@code fs}, {@code memory}).</li>
 *   <li>Optional {@code alias@} disambiguates multiple independent {@link FileSystem} instances
 *       sharing the same service and URI query (for example {@code opendal://a@memory/} and
 *       {@code opendal://b@memory/}).</li>
 *   <li>URI query parameters supply base OpenDAL configuration properties; entries in the
 *       {@code env} map passed to {@link #newFileSystem(URI, Map)} supply additional properties
 *       (such as credentials) without exposing them in {@link Path#toUri()}. Conflicting values
 *       for the same key between URI query and {@code env} are rejected with
 *       {@link IllegalArgumentException}.</li>
 *   <li>To wrap a pre-configured {@link Operator} (for example one with custom layers), pass it
 *       under {@link #ENV_OPERATOR} with a URI whose service scheme matches the operator's scheme
 *       and no extra config keys in {@code env}. The provider duplicates the native handle so the
 *       caller retains independent ownership of its {@link Operator}.</li>
 * </ul>
 */
public final class OpenDALFileSystemProvider extends FileSystemProvider {
    /** Default URI scheme registered by this provider ({@value}). */
    public static final String SCHEME = "opendal";

    /**
     * Optional {@code env} key accepting a pre-configured {@link Operator}.
     *
     * <p>When present, the provider calls {@link Operator#duplicate()} so closing the returned
     * {@link FileSystem} does not dispose the caller's original {@link Operator}.
     */
    public static final String ENV_OPERATOR = "opendal.nio.operator";

    private static final int STREAM_COPY_BUFFER_BYTES = 64 * 1024;
    private static final ListOptions RECURSIVE_LIST =
            ListOptions.builder().recursive(true).build();

    private final ConcurrentHashMap<OpenDALUriSpec.FileSystemKey, OpenDALFileSystem> fileSystems =
            new ConcurrentHashMap<>();
    private final Map<Operator, UUID> prebuiltOperatorIds = Collections.synchronizedMap(new WeakHashMap<>());
    private final OpenDALDirectoryLister directoryLister;

    /** Creates a new {@code OpenDALFileSystemProvider} using the default directory lister. */
    public OpenDALFileSystemProvider() {
        this(EagerDirectoryLister.INSTANCE);
    }

    OpenDALFileSystemProvider(OpenDALDirectoryLister directoryLister) {
        this.directoryLister = Objects.requireNonNull(directoryLister, "directoryLister");
    }

    @Override
    public String getScheme() {
        return SCHEME;
    }

    @Override
    public FileSystem newFileSystem(URI uri, Map<String, ?> env) throws IOException {
        OpenDALUriSpec.ParsedUri parsed = OpenDALUriSpec.parse(uri, true);
        OpenDALUriSpec.FileSystemKey key = parsed.key();
        if (fileSystems.containsKey(key)) {
            throw new FileSystemAlreadyExistsException("FileSystem already exists for URI: " + key.toUri("/"));
        }

        CreatedOperator created = createOperator(key, env);
        final OpenDALFileSystem fs;
        try {
            fs = new OpenDALFileSystem(this, key, created.operator(), created.backingStoreId());
        } catch (Throwable t) {
            created.operator().close();
            throw t;
        }
        OpenDALFileSystem existing = fileSystems.putIfAbsent(key, fs);
        if (existing != null) {
            fs.closeOperatorOnly();
            throw new FileSystemAlreadyExistsException("FileSystem already exists for URI: " + key.toUri("/"));
        }
        return fs;
    }

    @Override
    public FileSystem getFileSystem(URI uri) {
        OpenDALUriSpec.ParsedUri parsed = OpenDALUriSpec.parse(uri, true);
        OpenDALFileSystem fs = fileSystems.get(parsed.key());
        if (fs == null || !fs.isOpen()) {
            throw new FileSystemNotFoundException(
                    "No open FileSystem for URI: " + parsed.key().toUri("/"));
        }
        return fs;
    }

    @Override
    public Path getPath(URI uri) {
        OpenDALUriSpec.ParsedUri parsed = OpenDALUriSpec.parse(uri, false);
        OpenDALFileSystem fs = fileSystems.get(parsed.key());
        if (fs == null || !fs.isOpen()) {
            throw new FileSystemNotFoundException(
                    "No open FileSystem for URI: " + parsed.key().toUri("/"));
        }
        return fs.getPath(parsed.path());
    }

    void removeFileSystem(OpenDALUriSpec.FileSystemKey key, OpenDALFileSystem fs) {
        fileSystems.remove(key, fs);
    }

    private record CreatedOperator(Operator operator, UUID backingStoreId) {}

    private CreatedOperator createOperator(OpenDALUriSpec.FileSystemKey key, Map<String, ?> env) throws IOException {
        Map<String, ?> safeEnv = (env == null) ? Collections.emptyMap() : env;
        if (safeEnv.containsKey(ENV_OPERATOR)) {
            if (safeEnv.size() > 1 || !key.queryParams().isEmpty()) {
                throw new IllegalArgumentException("Environment key '" + ENV_OPERATOR
                        + "' cannot be combined with URI query parameters or" + " additional env properties");
            }
            Object prebuilt = safeEnv.get(ENV_OPERATOR);
            if (!(prebuilt instanceof Operator sourceOperator)) {
                throw new IllegalArgumentException(
                        "Environment key '" + ENV_OPERATOR + "' must be an org.apache.opendal.Operator");
            }
            String actualScheme = sourceOperator.info != null ? sourceOperator.info.scheme : null;
            if (actualScheme == null || !actualScheme.equalsIgnoreCase(key.service())) {
                throw new IllegalArgumentException("URI service scheme '" + key.service()
                        + "' does not match pre-built Operator scheme '" + actualScheme + "'");
            }
            UUID backingStoreId;
            synchronized (prebuiltOperatorIds) {
                backingStoreId = prebuiltOperatorIds.computeIfAbsent(sourceOperator, ignored -> UUID.randomUUID());
            }
            try {
                return new CreatedOperator(sourceOperator.duplicate(), backingStoreId);
            } catch (OpenDALException ex) {
                RuntimeException mapped = OpenDALExceptionMapper.mapNewFileSystemFailure(ex, key.service());
                if (mapped != null) {
                    throw mapped;
                }
                throw OpenDALExceptionMapper.map(ex, key.toUri("/").toString(), null);
            }
        }

        Map<String, String> config = new HashMap<>(key.queryParams());
        for (Map.Entry<String, ?> entry : safeEnv.entrySet()) {
            String propKey = entry.getKey();
            if (propKey == null || propKey.isEmpty()) {
                throw new IllegalArgumentException("Environment configuration keys must be non-empty strings");
            }
            Object value = entry.getValue();
            if (value == null) {
                throw new IllegalArgumentException("Null value for configuration key '" + propKey + "'");
            }
            String strValue = value.toString();
            String existingQueryVal = key.queryParams().get(propKey);
            if (existingQueryVal != null && !existingQueryVal.equals(strValue)) {
                throw new IllegalArgumentException(
                        "Configuration key '" + propKey + "' has conflicting values between URI query and env");
            }
            config.put(propKey, strValue);
        }

        try {
            return new CreatedOperator(Operator.of(key.service(), config), UUID.randomUUID());
        } catch (OpenDALException ex) {
            RuntimeException mapped = OpenDALExceptionMapper.mapNewFileSystemFailure(ex, key.service());
            if (mapped != null) {
                throw mapped;
            }
            throw OpenDALExceptionMapper.map(ex, key.toUri("/").toString(), null);
        }
    }

    @Override
    public InputStream newInputStream(Path path, OpenOption... options) throws IOException {
        OpenDALPath p = OpenDALPath.checkProviderPath(path);
        OpenDALFileSystem fs = p.getFileSystem();
        Operator op = fs.operator();

        if (options != null) {
            for (OpenOption opt : options) {
                Objects.requireNonNull(opt, "option");
                if (opt != StandardOpenOption.READ && opt != LinkOption.NOFOLLOW_LINKS) {
                    throw new UnsupportedOperationException("Unsupported open option for InputStream: " + opt);
                }
            }
        }

        OpenDALFileAttributes attrs = statExisting(p);
        if (attrs.isDirectory()) {
            throw new FileSystemException(p.toString(), null, "Cannot open InputStream on a directory");
        }

        String fileKey = p.toOpenDALFileKey();
        try {
            OperatorInputStream stream = op.createInputStream(fileKey);
            return new OpenDALInputStream(fs, stream, p.toString());
        } catch (OpenDALException ex) {
            throw OpenDALExceptionMapper.map(ex, p.toString(), null);
        }
    }

    @Override
    public OutputStream newOutputStream(Path path, OpenOption... options) throws IOException {
        OpenDALPath p = OpenDALPath.checkProviderPath(path);
        Set<StandardOpenOption> opts = EnumSet.noneOf(StandardOpenOption.class);
        if (options == null || options.length == 0) {
            opts.add(StandardOpenOption.CREATE);
            opts.add(StandardOpenOption.TRUNCATE_EXISTING);
            opts.add(StandardOpenOption.WRITE);
        } else {
            for (OpenOption opt : options) {
                Objects.requireNonNull(opt, "option");
                if (opt == StandardOpenOption.READ) {
                    throw new IllegalArgumentException("READ option is not allowed for newOutputStream");
                }
                if (opt == LinkOption.NOFOLLOW_LINKS) {
                    continue;
                }
                if (!(opt instanceof StandardOpenOption std)) {
                    throw new UnsupportedOperationException("Unsupported open option: " + opt);
                }
                opts.add(std);
            }
            opts.add(StandardOpenOption.WRITE);
        }
        return openOutputStream(p, opts, true).stream();
    }

    @Override
    public SeekableByteChannel newByteChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs)
            throws IOException {
        OpenDALPath p = OpenDALPath.checkProviderPath(path);
        Objects.requireNonNull(options, "options");
        OpenDALFileSystem fs = p.getFileSystem();
        fs.ensureOpen();

        rejectFileAttributes(attrs);

        Set<StandardOpenOption> stdOptions = EnumSet.noneOf(StandardOpenOption.class);
        for (OpenOption opt : options) {
            Objects.requireNonNull(opt, "option");
            if (opt == LinkOption.NOFOLLOW_LINKS) {
                continue;
            }
            if (!(opt instanceof StandardOpenOption std)) {
                throw new UnsupportedOperationException("Unsupported open option: " + opt);
            }
            stdOptions.add(std);
        }

        validateUnsupportedCommonOptions(stdOptions);

        boolean read = stdOptions.contains(StandardOpenOption.READ);
        boolean write = stdOptions.contains(StandardOpenOption.WRITE);
        boolean append = stdOptions.contains(StandardOpenOption.APPEND);

        if (read && append) {
            throw new IllegalArgumentException("READ and APPEND cannot be combined");
        }
        if (read && write) {
            throw new UnsupportedOperationException(
                    "Read-write SeekableByteChannel is not supported; open either read-only or write-only");
        }

        if (!write && !append) {
            // Per StandardOpenOption specification, CREATE, CREATE_NEW, and TRUNCATE_EXISTING
            // are ignored when opening a file for read-only access.
            return openReadOnlyChannel(p);
        }

        OpenedOutput opened = openOutputStream(p, stdOptions, false);
        try {
            return new OpenDALWriteOnlyByteChannel(fs, opened.stream(), opened.initialPosition());
        } catch (Throwable t) {
            try {
                opened.stream().abortOnShutdown();
            } catch (Throwable suppressed) {
                t.addSuppressed(suppressed);
            }
            throw t;
        }
    }

    private OpenDALReadOnlyByteChannel openReadOnlyChannel(OpenDALPath path) throws IOException {
        OpenDALFileSystem fs = path.getFileSystem();
        Operator op = fs.operator();
        OpenDALFileAttributes attrs = statExisting(path);
        if (attrs.isDirectory()) {
            throw new FileSystemException(path.toString(), null, "Cannot open SeekableByteChannel on a directory");
        }
        String fileKey = path.toOpenDALFileKey();
        try {
            OperatorReader reader = op.createReader(fileKey);
            return new OpenDALReadOnlyByteChannel(fs, reader, path.toString(), attrs.size());
        } catch (OpenDALException ex) {
            throw OpenDALExceptionMapper.map(ex, path.toString(), null);
        }
    }

    private record OpenedOutput(OpenDALOutputStream stream, long initialPosition) {}

    private OpenedOutput openOutputStream(
            OpenDALPath path, Set<StandardOpenOption> opts, boolean registerStreamWithFileSystem) throws IOException {
        OpenDALFileSystem fs = path.getFileSystem();
        Operator op = fs.operator();

        validateUnsupportedCommonOptions(opts);

        boolean append = opts.contains(StandardOpenOption.APPEND);
        boolean truncate = opts.contains(StandardOpenOption.TRUNCATE_EXISTING);
        boolean create = opts.contains(StandardOpenOption.CREATE);
        boolean createNew = opts.contains(StandardOpenOption.CREATE_NEW);

        if (append && truncate) {
            throw new IllegalArgumentException("APPEND and TRUNCATE_EXISTING cannot be combined");
        }

        if (path.toAbsolutePath().normalize().isRoot()) {
            throw new FileSystemException(path.toString(), null, "Cannot open root directory for writing");
        }

        if (append && !op.info.capability.writeCanAppend) {
            throw new UnsupportedOperationException(
                    "Backend '" + fs.serviceScheme() + "' does not support APPEND mode");
        }

        OpenDALFileAttributes existing = statOptional(path);
        if (createNew) {
            if (existing != null) {
                throw new FileAlreadyExistsException(path.toString());
            }
        } else {
            if (existing != null && existing.isDirectory()) {
                throw new FileSystemException(path.toString(), null, "Target path is a directory");
            }
            if (existing == null && !create) {
                throw new NoSuchFileException(path.toString());
            }
            if (existing != null && !truncate && !append) {
                throw new UnsupportedOperationException(
                        "Overwriting an existing file without TRUNCATE_EXISTING or APPEND is not supported by OpenDAL");
            }
        }

        WriteOptions.WriteOptionsBuilder builder = WriteOptions.builder();
        if (append) {
            builder.append(true);
        }
        if (createNew && op.info.capability.writeWithIfNotExists) {
            builder.ifNotExists(true);
        }

        long initialPosition = (append && existing != null) ? existing.size() : 0L;
        String fileKey = path.toOpenDALFileKey();
        try {
            OperatorOutputStream raw = op.createOutputStream(fileKey, builder.build());
            return new OpenedOutput(
                    new OpenDALOutputStream(fs, raw, path.toString(), createNew, registerStreamWithFileSystem),
                    initialPosition);
        } catch (OpenDALException ex) {
            throw OpenDALExceptionMapper.map(ex, path.toString(), null, createNew);
        }
    }

    private static void validateUnsupportedCommonOptions(Set<StandardOpenOption> opts) {
        if (opts.contains(StandardOpenOption.DELETE_ON_CLOSE)) {
            throw new UnsupportedOperationException("DELETE_ON_CLOSE is not supported");
        }
        if (opts.contains(StandardOpenOption.SPARSE)) {
            throw new UnsupportedOperationException("SPARSE files are not supported");
        }
        if (opts.contains(StandardOpenOption.SYNC) || opts.contains(StandardOpenOption.DSYNC)) {
            throw new UnsupportedOperationException("SYNC/DSYNC durability options are not supported");
        }
    }

    @Override
    public DirectoryStream<Path> newDirectoryStream(Path dir, DirectoryStream.Filter<? super Path> filter)
            throws IOException {
        OpenDALPath p = OpenDALPath.checkProviderPath(dir);
        OpenDALFileSystem fs = p.getFileSystem();
        Operator op = fs.operator();

        OpenDALFileAttributes attrs = statExisting(p);
        if (!attrs.isDirectory()) {
            throw new NotDirectoryException(p.toString());
        }

        String dirKey = p.toOpenDALDirKey();
        OpenDALDirectoryLister.ListingCursor cursor = directoryLister.open(op, dirKey, p.toString());
        return new OpenDALDirectoryStream(fs, p, dirKey, filter, cursor);
    }

    @Override
    public void createDirectory(Path dir, FileAttribute<?>... attrs) throws IOException {
        OpenDALPath p = OpenDALPath.checkProviderPath(dir);
        OpenDALFileSystem fs = p.getFileSystem();
        Operator op = fs.operator();

        rejectFileAttributes(attrs);

        OpenDALPath normalized = p.toAbsolutePath().normalize();
        if (normalized.isRoot()) {
            throw new FileAlreadyExistsException(p.toString());
        }
        if (statOptional(normalized) != null) {
            throw new FileAlreadyExistsException(p.toString());
        }

        OpenDALPath parent = normalized.getParent();
        if (parent != null && !parent.isRoot()) {
            OpenDALFileAttributes parentAttrs = statOptional(parent);
            if (parentAttrs == null) {
                throw new NoSuchFileException(parent.toString());
            }
            if (!parentAttrs.isDirectory()) {
                throw new FileSystemException(p.toString(), parent.toString(), "Parent path is not a directory");
            }
        }

        try {
            op.createDir(normalized.toOpenDALDirKey());
        } catch (OpenDALException ex) {
            throw OpenDALExceptionMapper.map(ex, p.toString(), null);
        }
    }

    @Override
    public void delete(Path path) throws IOException {
        if (!deleteIfExists(path)) {
            throw new NoSuchFileException(path.toString());
        }
    }

    @Override
    public boolean deleteIfExists(Path path) throws IOException {
        OpenDALPath p = OpenDALPath.checkProviderPath(path);
        OpenDALFileSystem fs = p.getFileSystem();
        Operator op = fs.operator();

        OpenDALPath normalized = p.toAbsolutePath().normalize();
        if (normalized.isRoot()) {
            if (hasDirectChildren(op, "/", "/")) {
                throw new DirectoryNotEmptyException("/");
            }
            throw new FileSystemException("/", null, "Cannot delete root directory");
        }

        OpenDALFileAttributes attrs = statOptional(normalized);
        if (attrs == null) {
            return false;
        }

        if (attrs.isDirectory()) {
            String dirKey = normalized.toOpenDALDirKey();
            if (hasDirectChildren(op, dirKey, p.toString())) {
                throw new DirectoryNotEmptyException(p.toString());
            }
            try {
                op.delete(dirKey);
            } catch (OpenDALException ex) {
                if (ex.getCode() == OpenDALException.Code.NotFound) {
                    return false;
                }
                throw OpenDALExceptionMapper.map(ex, p.toString(), null);
            }
        } else {
            try {
                op.delete(normalized.toOpenDALFileKey());
            } catch (OpenDALException ex) {
                if (ex.getCode() == OpenDALException.Code.NotFound) {
                    return false;
                }
                throw OpenDALExceptionMapper.map(ex, p.toString(), null);
            }
        }
        return true;
    }

    @Override
    public void copy(Path source, Path target, CopyOption... options) throws IOException {
        OpenDALPath src = OpenDALPath.checkProviderPath(source);
        OpenDALPath dst = OpenDALPath.checkProviderPath(target);
        OpenDALFileSystem srcFs = src.getFileSystem();
        OpenDALFileSystem dstFs = dst.getFileSystem();
        Operator srcOp = srcFs.operator();
        Operator dstOp = dstFs.operator();

        boolean replaceExisting = false;
        if (options != null) {
            for (CopyOption opt : options) {
                Objects.requireNonNull(opt, "option");
                if (opt == StandardCopyOption.REPLACE_EXISTING) {
                    replaceExisting = true;
                } else if (opt == StandardCopyOption.COPY_ATTRIBUTES || opt == LinkOption.NOFOLLOW_LINKS) {
                    // Accepted best-effort (OpenDAL has no symlinks and basic times are backend-managed).
                } else {
                    throw new UnsupportedOperationException("Unsupported copy option: " + opt);
                }
            }
        }

        OpenDALFileAttributes srcAttrs = statExisting(src);
        if (isSameUnderlyingPath(src, dst)) {
            return;
        }

        ensureTargetParentIsDirectory(dst);
        prepareTargetForWrite(dst, dstOp, replaceExisting, srcAttrs.isDirectory());

        if (srcAttrs.isDirectory()) {
            String dstDirKey = dst.toOpenDALDirKey();
            if (statOptional(dst) == null) {
                try {
                    dstOp.createDir(dstDirKey);
                } catch (OpenDALException ex) {
                    throw OpenDALExceptionMapper.map(ex, dst.toString(), null);
                }
            }
            return;
        }

        copyRegularFile(src, dst, srcFs, dstFs, srcOp, dstOp);
    }

    @Override
    public void move(Path source, Path target, CopyOption... options) throws IOException {
        OpenDALPath src = OpenDALPath.checkProviderPath(source);
        OpenDALPath dst = OpenDALPath.checkProviderPath(target);
        OpenDALFileSystem srcFs = src.getFileSystem();
        OpenDALFileSystem dstFs = dst.getFileSystem();
        Operator srcOp = srcFs.operator();
        Operator dstOp = dstFs.operator();

        boolean replaceExisting = false;
        boolean atomicMove = false;
        if (options != null) {
            for (CopyOption opt : options) {
                Objects.requireNonNull(opt, "option");
                if (opt == StandardCopyOption.REPLACE_EXISTING) {
                    replaceExisting = true;
                } else if (opt == StandardCopyOption.ATOMIC_MOVE) {
                    atomicMove = true;
                } else if (opt == LinkOption.NOFOLLOW_LINKS) {
                    // No-op: OpenDAL has no symlinks.
                } else {
                    throw new UnsupportedOperationException("Unsupported move option: " + opt);
                }
            }
        }

        OpenDALFileAttributes srcAttrs = statExisting(src);
        if (isSameUnderlyingPath(src, dst)) {
            return;
        }

        OpenDALPath srcNorm = src.toAbsolutePath().normalize();
        OpenDALPath dstNorm = dst.toAbsolutePath().normalize();
        if (srcNorm.isRoot()) {
            throw new FileSystemException(src.toString(), dst.toString(), "Cannot move root directory");
        }
        if (srcAttrs.isDirectory() && isSameOrDescendantUnderlyingPath(dstNorm, srcNorm)) {
            throw new FileSystemException(
                    src.toString(), dst.toString(), "Cannot move a directory into its own descendant");
        }

        if (atomicMove) {
            throw new AtomicMoveNotSupportedException(
                    src.toString(),
                    dst.toString(),
                    "ATOMIC_MOVE is not supported because OpenDAL rename does not guarantee atomic semantics across"
                            + " backends");
        }

        boolean sameFs = srcFs.equals(dstFs);
        ensureTargetParentIsDirectory(dst);
        prepareTargetForWrite(dst, dstOp, replaceExisting, srcAttrs.isDirectory());

        if (srcAttrs.isRegularFile()) {
            if (sameFs && srcOp.info.capability.rename) {
                try {
                    srcOp.rename(srcNorm.toOpenDALFileKey(), dstNorm.toOpenDALFileKey());
                    return;
                } catch (OpenDALException ex) {
                    throw OpenDALExceptionMapper.map(ex, src.toString(), dst.toString());
                }
            }
            copyRegularFile(srcNorm, dstNorm, srcFs, dstFs, srcOp, dstOp);
            try {
                srcOp.delete(srcNorm.toOpenDALFileKey());
            } catch (OpenDALException ex) {
                throw OpenDALExceptionMapper.map(ex, src.toString(), null);
            }
            return;
        }

        moveDirectoryTree(srcNorm, dstNorm, srcFs, dstFs, srcOp, dstOp);
    }

    private void prepareTargetForWrite(OpenDALPath dst, Operator dstOp, boolean replaceExisting, boolean sourceIsDir)
            throws IOException {
        OpenDALPath dstNorm = dst.toAbsolutePath().normalize();
        if (dstNorm.isRoot()) {
            throw new FileAlreadyExistsException(dst.toString());
        }
        OpenDALFileAttributes dstAttrs = statOptional(dstNorm);
        if (dstAttrs == null) {
            return;
        }
        if (!replaceExisting) {
            throw new FileAlreadyExistsException(dst.toString());
        }
        if (dstAttrs.isDirectory()) {
            String dstDirKey = dstNorm.toOpenDALDirKey();
            if (hasDirectChildren(dstOp, dstDirKey, dst.toString())) {
                throw new DirectoryNotEmptyException(dst.toString());
            }
            if (!sourceIsDir) {
                try {
                    dstOp.delete(dstDirKey);
                } catch (OpenDALException ex) {
                    throw OpenDALExceptionMapper.map(ex, dst.toString(), null);
                }
            }
        } else if (sourceIsDir) {
            try {
                dstOp.delete(dstNorm.toOpenDALFileKey());
            } catch (OpenDALException ex) {
                throw OpenDALExceptionMapper.map(ex, dst.toString(), null);
            }
        }
    }

    private void ensureTargetParentIsDirectory(OpenDALPath dst) throws IOException {
        OpenDALPath dstNorm = dst.toAbsolutePath().normalize();
        OpenDALPath parent = dstNorm.getParent();
        if (parent == null || parent.isRoot()) {
            return;
        }
        OpenDALFileAttributes parentAttrs = statOptional(parent);
        if (parentAttrs == null) {
            throw new NoSuchFileException(parent.toString());
        }
        if (!parentAttrs.isDirectory()) {
            throw new FileSystemException(dst.toString(), parent.toString(), "Target parent is not a directory");
        }
    }

    private void copyRegularFile(
            OpenDALPath src,
            OpenDALPath dst,
            OpenDALFileSystem srcFs,
            OpenDALFileSystem dstFs,
            Operator srcOp,
            Operator dstOp)
            throws IOException {
        String srcKey = src.toOpenDALFileKey();
        String dstKey = dst.toOpenDALFileKey();
        if (srcFs.equals(dstFs) && srcOp.info.capability.copy) {
            try {
                srcOp.copy(srcKey, dstKey);
                return;
            } catch (OpenDALException ex) {
                throw OpenDALExceptionMapper.map(ex, src.toString(), dst.toString());
            }
        }
        streamCopy(srcOp, srcKey, src.toString(), dstOp, dstKey, dst.toString());
    }

    private void moveDirectoryTree(
            OpenDALPath srcDir,
            OpenDALPath dstDir,
            OpenDALFileSystem srcFs,
            OpenDALFileSystem dstFs,
            Operator srcOp,
            Operator dstOp)
            throws IOException {
        String srcDirKey = srcDir.toOpenDALDirKey();
        String dstDirKey = dstDir.toOpenDALDirKey();

        try {
            dstOp.createDir(dstDirKey);
        } catch (OpenDALException ex) {
            throw OpenDALExceptionMapper.map(ex, dstDir.toString(), null);
        }

        final List<Entry> entries;
        try {
            entries = srcOp.list(srcDirKey, RECURSIVE_LIST);
        } catch (OpenDALException ex) {
            throw OpenDALExceptionMapper.map(ex, srcDir.toString(), null);
        }

        boolean sameFs = srcFs.equals(dstFs);
        boolean canServerCopy = sameFs && srcOp.info.capability.copy;
        List<String> copiedFiles = new ArrayList<>();
        List<String> sourceDirs = new ArrayList<>();

        for (Entry entry : entries) {
            String entryKey = entry.path.startsWith("/") ? entry.path.substring(1) : entry.path;
            if (entryKey.equals(srcDirKey)) {
                continue;
            }
            if (!entryKey.startsWith(srcDirKey)) {
                throw new FileSystemException(
                        srcDir.toString(),
                        dstDir.toString(),
                        "Unexpected listing entry '" + entry.path + "' outside source directory '" + srcDirKey + "'");
            }
            String relative = entryKey.substring(srcDirKey.length());
            if (relative.isEmpty()) {
                continue;
            }
            String targetKey = dstDirKey + relative;
            if (entry.metadata.isDir() || relative.endsWith("/")) {
                String normalizedSrcDir = entryKey.endsWith("/") ? entryKey : entryKey + "/";
                String normalizedDstDir = targetKey.endsWith("/") ? targetKey : targetKey + "/";
                sourceDirs.add(normalizedSrcDir);
                try {
                    dstOp.createDir(normalizedDstDir);
                } catch (OpenDALException ex) {
                    throw OpenDALExceptionMapper.map(ex, dstDir.toString(), null);
                }
            } else {
                if (canServerCopy) {
                    try {
                        srcOp.copy(entryKey, targetKey);
                    } catch (OpenDALException ex) {
                        throw OpenDALExceptionMapper.map(ex, srcDir.toString(), dstDir.toString());
                    }
                } else {
                    streamCopy(srcOp, entryKey, srcDir.toString(), dstOp, targetKey, dstDir.toString());
                }
                copiedFiles.add(entryKey);
            }
        }

        // Delete only the exact files copied from the snapshot so concurrent writes into the
        // source directory after listing are never silently lost.
        for (String copiedFile : copiedFiles) {
            try {
                srcOp.delete(copiedFile);
            } catch (OpenDALException ex) {
                if (ex.getCode() != OpenDALException.Code.NotFound) {
                    throw OpenDALExceptionMapper.map(ex, srcDir.toString(), null);
                }
            }
        }

        sourceDirs.add(srcDirKey);
        sourceDirs.sort(Comparator.comparingInt(String::length).reversed());
        for (String dirKeyToDelete : sourceDirs) {
            if (hasDirectChildren(srcOp, dirKeyToDelete, srcDir.toString())) {
                throw new DirectoryNotEmptyException(srcDir.toString());
            }
            try {
                srcOp.delete(dirKeyToDelete);
            } catch (OpenDALException ex) {
                if (ex.getCode() != OpenDALException.Code.NotFound) {
                    throw OpenDALExceptionMapper.map(ex, srcDir.toString(), null);
                }
            }
        }
    }

    private static void streamCopy(
            Operator srcOp, String srcKey, String srcDisplay, Operator dstOp, String dstKey, String dstDisplay)
            throws IOException {
        OperatorInputStream in = null;
        OperatorOutputStream out = null;
        boolean committed = false;
        Throwable primary = null;
        try {
            in = srcOp.createInputStream(srcKey);
            out = dstOp.createOutputStream(dstKey);
            byte[] buf = new byte[STREAM_COPY_BUFFER_BYTES];
            int n;
            while ((n = in.read(buf, 0, buf.length)) != -1) {
                out.write(buf, 0, n);
            }
            out.close();
            committed = true;
        } catch (OpenDALException ex) {
            primary = OpenDALExceptionMapper.map(ex, srcDisplay, dstDisplay);
        } catch (IllegalStateException ex) {
            primary = new IOException("Stream closed during copy", ex);
        } catch (Throwable t) {
            primary = t;
        } finally {
            if (out != null && !committed) {
                try {
                    out.abort();
                } catch (Throwable abortFailure) {
                    if (primary != null) {
                        primary.addSuppressed(abortFailure);
                    } else {
                        primary = abortFailure;
                    }
                }
            }
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable closeFailure) {
                    if (primary != null) {
                        primary.addSuppressed(closeFailure);
                    } else {
                        primary = closeFailure;
                    }
                }
            }
        }
        if (primary != null) {
            if (primary instanceof IOException ioe) {
                throw ioe;
            }
            if (primary instanceof RuntimeException re) {
                throw re;
            }
            if (primary instanceof Error err) {
                throw err;
            }
            throw new IOException("Copy failed", primary);
        }
    }

    private boolean hasDirectChildren(Operator op, String dirKey, String displayPath) throws IOException {
        String dirPrefix = "/".equals(dirKey) ? "" : dirKey;
        try (OpenDALDirectoryLister.ListingCursor cursor = directoryLister.open(op, dirKey, displayPath)) {
            while (cursor.hasNext()) {
                Entry entry = cursor.next();
                if (OpenDALDirectoryStream.extractDirectChildName(entry.path, dirPrefix) != null) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean mayShareBackingStore(OpenDALFileSystem fs1, OpenDALFileSystem fs2) {
        if (fs1.equals(fs2) || fs1.backingStoreId().equals(fs2.backingStoreId())) {
            return true;
        }
        String scheme1 = fs1.operatorInfo().scheme;
        String scheme2 = fs2.operatorInfo().scheme;
        if (!Objects.equals(scheme1, scheme2)) {
            return false;
        }
        // Independent Operator.of("memory", ...) instances never share state; shared memory
        // instances created via ENV_OPERATOR are already matched by backingStoreId above.
        if ("memory".equalsIgnoreCase(scheme1)) {
            return false;
        }
        return Objects.equals(fs1.operatorInfo().name, fs2.operatorInfo().name);
    }

    private static String effectiveStoragePath(OpenDALPath path) {
        OpenDALFileSystem fs = path.getFileSystem();
        String root = fs.operatorInfo().root;
        String normalizedRoot = (root == null || root.isEmpty()) ? "/" : root.replace('\\', '/');
        if (!normalizedRoot.startsWith("/")) {
            normalizedRoot = "/" + normalizedRoot;
        }
        while (normalizedRoot.length() > 1 && normalizedRoot.endsWith("/")) {
            normalizedRoot = normalizedRoot.substring(0, normalizedRoot.length() - 1);
        }
        String rel = path.toAbsolutePath().normalize().toString();
        if ("/".equals(normalizedRoot)) {
            return rel;
        }
        if ("/".equals(rel)) {
            return normalizedRoot;
        }
        return normalizedRoot + rel;
    }

    private static boolean isSameUnderlyingPath(OpenDALPath p1, OpenDALPath p2) {
        OpenDALFileSystem fs1 = p1.getFileSystem();
        OpenDALFileSystem fs2 = p2.getFileSystem();
        if (!mayShareBackingStore(fs1, fs2)) {
            return false;
        }
        return effectiveStoragePath(p1).equals(effectiveStoragePath(p2));
    }

    private static boolean isSameOrDescendantUnderlyingPath(OpenDALPath candidate, OpenDALPath ancestor) {
        OpenDALFileSystem fs1 = candidate.getFileSystem();
        OpenDALFileSystem fs2 = ancestor.getFileSystem();
        if (!mayShareBackingStore(fs1, fs2)) {
            return false;
        }
        String candEff = effectiveStoragePath(candidate);
        String ancEff = effectiveStoragePath(ancestor);
        if (candEff.equals(ancEff)) {
            return true;
        }
        String prefix = "/".equals(ancEff) ? "/" : ancEff + "/";
        return candEff.startsWith(prefix);
    }

    @Override
    public boolean isSameFile(Path path, Path path2) throws IOException {
        OpenDALPath p1 = OpenDALPath.checkProviderPath(path);
        Objects.requireNonNull(path2, "path2");
        p1.getFileSystem().ensureOpen();
        if (p1.equals(path2)) {
            return true;
        }
        if (!(path2 instanceof OpenDALPath p2)) {
            return false;
        }
        if (!p1.getFileSystem().equals(p2.getFileSystem())) {
            return false;
        }
        statExisting(p1);
        statExisting(p2);
        return p1.toAbsolutePath().normalize().equals(p2.toAbsolutePath().normalize());
    }

    @Override
    public boolean isHidden(Path path) throws IOException {
        OpenDALPath p = OpenDALPath.checkProviderPath(path);
        p.getFileSystem().ensureOpen();
        return false;
    }

    @Override
    public FileStore getFileStore(Path path) throws IOException {
        OpenDALPath p = OpenDALPath.checkProviderPath(path);
        statExisting(p);
        return p.getFileSystem().fileStore();
    }

    @Override
    public void checkAccess(Path path, AccessMode... modes) throws IOException {
        OpenDALPath p = OpenDALPath.checkProviderPath(path);
        OpenDALFileSystem fs = p.getFileSystem();
        Operator op = fs.operator();
        OpenDALFileAttributes attrs = statExisting(p);

        if (modes == null || modes.length == 0) {
            return;
        }
        Capability cap = op.info.capability;
        for (AccessMode mode : modes) {
            Objects.requireNonNull(mode, "mode");
            switch (mode) {
                case READ:
                    if (attrs.isDirectory() ? !cap.list : !cap.read) {
                        throw new AccessDeniedException(p.toString());
                    }
                    break;
                case WRITE:
                    if (!cap.write) {
                        throw new AccessDeniedException(p.toString());
                    }
                    break;
                case EXECUTE:
                    if (!attrs.isDirectory() || !cap.list) {
                        throw new AccessDeniedException(p.toString());
                    }
                    break;
                default:
                    throw new UnsupportedOperationException("Unsupported AccessMode: " + mode);
            }
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public <V extends FileAttributeView> V getFileAttributeView(Path path, Class<V> type, LinkOption... options) {
        OpenDALPath p = OpenDALPath.checkProviderPath(path);
        Objects.requireNonNull(type, "type");
        validateLinkOptions(options);
        if (type == BasicFileAttributeView.class || type == OpenDALFileAttributeView.class) {
            return (V) new OpenDALFileAttributeView(p);
        }
        return null;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <A extends BasicFileAttributes> A readAttributes(Path path, Class<A> type, LinkOption... options)
            throws IOException {
        OpenDALPath p = OpenDALPath.checkProviderPath(path);
        Objects.requireNonNull(type, "type");
        validateLinkOptions(options);
        if (type == BasicFileAttributes.class || type == OpenDALFileAttributes.class) {
            return (A) statExisting(p);
        }
        throw new UnsupportedOperationException("Unsupported file attributes type: " + type.getName());
    }

    @Override
    public Map<String, Object> readAttributes(Path path, String attributes, LinkOption... options) throws IOException {
        OpenDALPath p = OpenDALPath.checkProviderPath(path);
        Objects.requireNonNull(attributes, "attributes");
        validateLinkOptions(options);

        String view = OpenDALFileAttributeView.VIEW_NAME;
        String spec = attributes;
        int colon = attributes.indexOf(':');
        if (colon >= 0) {
            view = attributes.substring(0, colon);
            spec = attributes.substring(colon + 1);
        }
        if (!OpenDALFileAttributeView.VIEW_NAME.equals(view)) {
            throw new UnsupportedOperationException("Unsupported file attribute view: " + view);
        }
        if (spec.isEmpty()) {
            throw new IllegalArgumentException("Empty attribute list: " + attributes);
        }

        OpenDALFileAttributes attrs = statExisting(p);
        String[] requested = spec.split(",", -1);
        boolean readAll = false;
        for (String name : requested) {
            if ("*".equals(name)) {
                readAll = true;
            } else if (!isKnownBasicAttribute(name)) {
                throw new IllegalArgumentException("Unknown basic file attribute: '" + name + "'");
            }
        }

        List<String> names = readAll
                ? Arrays.asList(
                        "lastModifiedTime",
                        "lastAccessTime",
                        "creationTime",
                        "size",
                        "isRegularFile",
                        "isDirectory",
                        "isSymbolicLink",
                        "isOther",
                        "fileKey")
                : Arrays.asList(requested);

        Map<String, Object> result = new LinkedHashMap<>();
        for (String name : names) {
            result.put(name, readBasicAttributeValue(attrs, name));
        }
        return Collections.unmodifiableMap(result);
    }

    private static boolean isKnownBasicAttribute(String name) {
        return switch (name) {
            case "lastModifiedTime",
                    "lastAccessTime",
                    "creationTime",
                    "size",
                    "isRegularFile",
                    "isDirectory",
                    "isSymbolicLink",
                    "isOther",
                    "fileKey" -> true;
            default -> false;
        };
    }

    private static Object readBasicAttributeValue(OpenDALFileAttributes attrs, String name) {
        return switch (name) {
            case "lastModifiedTime" -> attrs.lastModifiedTime();
            case "lastAccessTime" -> attrs.lastAccessTime();
            case "creationTime" -> attrs.creationTime();
            case "size" -> attrs.size();
            case "isRegularFile" -> attrs.isRegularFile();
            case "isDirectory" -> attrs.isDirectory();
            case "isSymbolicLink" -> attrs.isSymbolicLink();
            case "isOther" -> attrs.isOther();
            case "fileKey" -> attrs.fileKey();
            default -> throw new IllegalArgumentException("Unknown basic file attribute: '" + name + "'");
        };
    }

    @Override
    public void setAttribute(Path path, String attribute, Object value, LinkOption... options) throws IOException {
        OpenDALPath p = OpenDALPath.checkProviderPath(path);
        p.getFileSystem().ensureOpen();
        Objects.requireNonNull(attribute, "attribute");
        validateLinkOptions(options);
        throw new UnsupportedOperationException("Setting file attribute '" + attribute + "' is not supported");
    }

    static void validateLinkOptions(LinkOption... options) {
        if (options != null) {
            for (LinkOption option : options) {
                Objects.requireNonNull(option, "LinkOption must not be null");
            }
        }
    }

    @Override
    public FileChannel newFileChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs) {
        throw new UnsupportedOperationException(
                "FileChannel (locking and memory mapping) is not supported; use Files.newByteChannel instead");
    }

    @Override
    public AsynchronousFileChannel newAsynchronousFileChannel(
            Path path, Set<? extends OpenOption> options, ExecutorService executor, FileAttribute<?>... attrs) {
        throw new UnsupportedOperationException("AsynchronousFileChannel is not supported by OpenDALFileSystem");
    }

    @Override
    public void createSymbolicLink(Path link, Path target, FileAttribute<?>... attrs) {
        throw new UnsupportedOperationException("Symbolic links are not supported by OpenDALFileSystem");
    }

    @Override
    public void createLink(Path link, Path existing) {
        throw new UnsupportedOperationException("Hard links are not supported by OpenDALFileSystem");
    }

    @Override
    public Path readSymbolicLink(Path link) {
        throw new UnsupportedOperationException("Symbolic links are not supported by OpenDALFileSystem");
    }

    OpenDALFileAttributes statExisting(OpenDALPath path) throws IOException {
        OpenDALFileAttributes attrs = statOptional(path);
        if (attrs == null) {
            throw new NoSuchFileException(path.toString());
        }
        return attrs;
    }

    OpenDALFileAttributes statOptional(OpenDALPath path) throws IOException {
        OpenDALFileSystem fs = path.getFileSystem();
        Operator op = fs.operator();
        OpenDALPath normalized = path.toAbsolutePath().normalize();

        if (normalized.isRoot()) {
            try {
                Metadata meta = op.stat("/");
                if (meta != null && meta.isDir()) {
                    return new OpenDALFileAttributes(meta);
                }
                return OpenDALFileAttributes.syntheticRootDirectory();
            } catch (OpenDALException ex) {
                if (ex.getCode() == OpenDALException.Code.NotFound
                        || ex.getCode() == OpenDALException.Code.Unsupported) {
                    return OpenDALFileAttributes.syntheticRootDirectory();
                }
                throw OpenDALExceptionMapper.map(ex, normalized.toString(), null);
            }
        }

        String fileKey = normalized.toOpenDALFileKey();
        try {
            return new OpenDALFileAttributes(op.stat(fileKey));
        } catch (OpenDALException ex) {
            if (ex.getCode() != OpenDALException.Code.NotFound && ex.getCode() != OpenDALException.Code.IsADirectory) {
                throw OpenDALExceptionMapper.map(ex, path.toString(), null);
            }
        }

        String dirKey = normalized.toOpenDALDirKey();
        try {
            return new OpenDALFileAttributes(op.stat(dirKey));
        } catch (OpenDALException ex) {
            if (ex.getCode() == OpenDALException.Code.NotFound) {
                return null;
            }
            throw OpenDALExceptionMapper.map(ex, path.toString(), null);
        }
    }

    private static void rejectFileAttributes(FileAttribute<?>... attrs) {
        if (attrs != null && attrs.length > 0) {
            throw new UnsupportedOperationException(
                    "FileAttribute creation parameters (such as POSIX permissions) are not supported");
        }
    }
}
