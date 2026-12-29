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
import java.io.OutputStream;
import java.util.Objects;
import org.apache.opendal.OpenDALException;
import org.apache.opendal.OperatorOutputStream;

/**
 * {@link OutputStream} wrapper around {@link OperatorOutputStream} that translates
 * {@link OpenDALException} to standard {@link IOException} types and participates in
 * {@link OpenDALFileSystem} lifecycle tracking.
 */
final class OpenDALOutputStream extends OutputStream implements OpenDALFileSystem.AbortableResource {
    private final OpenDALFileSystem fileSystem;
    private final OperatorOutputStream delegate;
    private final String path;
    private final boolean createNew;
    private final boolean registeredWithFileSystem;
    private volatile boolean closed;

    OpenDALOutputStream(OpenDALFileSystem fileSystem, OperatorOutputStream delegate, String path, boolean createNew) {
        this(fileSystem, delegate, path, createNew, true);
    }

    OpenDALOutputStream(
            OpenDALFileSystem fileSystem,
            OperatorOutputStream delegate,
            String path,
            boolean createNew,
            boolean registerWithFileSystem) {
        this.fileSystem = Objects.requireNonNull(fileSystem, "fileSystem");
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.path = Objects.requireNonNull(path, "path");
        this.createNew = createNew;
        this.registeredWithFileSystem = registerWithFileSystem;
        if (registerWithFileSystem) {
            this.fileSystem.registerResource(this);
        }
    }

    @Override
    public synchronized void write(int b) throws IOException {
        ensureOpen();
        try {
            delegate.write(b);
        } catch (OpenDALException ex) {
            throw OpenDALExceptionMapper.map(ex, path, null, createNew);
        } catch (IllegalStateException ex) {
            throw new IOException("Stream closed or failed", ex);
        }
    }

    @Override
    public synchronized void write(byte[] b, int off, int len) throws IOException {
        Objects.requireNonNull(b, "b");
        Objects.checkFromIndexSize(off, len, b.length);
        ensureOpen();
        if (len == 0) {
            return;
        }
        try {
            delegate.write(b, off, len);
        } catch (OpenDALException ex) {
            throw OpenDALExceptionMapper.map(ex, path, null, createNew);
        } catch (IllegalStateException ex) {
            throw new IOException("Stream closed or failed", ex);
        }
    }

    @Override
    public synchronized void flush() throws IOException {
        ensureOpen();
        try {
            delegate.flush();
        } catch (OpenDALException ex) {
            throw OpenDALExceptionMapper.map(ex, path, null, createNew);
        } catch (IllegalStateException ex) {
            throw new IOException("Stream closed or failed", ex);
        }
    }

    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        try {
            delegate.close();
        } catch (OpenDALException ex) {
            throw OpenDALExceptionMapper.map(ex, path, null, createNew);
        } catch (IllegalStateException ex) {
            throw new IOException("Failed to close output stream", ex);
        } finally {
            if (registeredWithFileSystem) {
                fileSystem.unregisterResource(this);
            }
        }
    }

    @Override
    public synchronized void abortOnShutdown() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        try {
            delegate.abort();
        } catch (OpenDALException ex) {
            // Backends such as fs without atomic_write_dir report Unsupported on abort while
            // still disposing the native handle; do not fail FileSystem teardown on that.
            if (ex.getCode() != OpenDALException.Code.Unsupported) {
                throw OpenDALExceptionMapper.map(ex, path, null, createNew);
            }
        } catch (IllegalStateException ignored) {
            // Already disposed.
        } finally {
            if (registeredWithFileSystem) {
                fileSystem.unregisterResource(this);
            }
        }
    }

    private void ensureOpen() throws IOException {
        if (closed) {
            throw new IOException("Stream closed");
        }
    }
}
