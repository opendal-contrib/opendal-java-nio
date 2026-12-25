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
import java.util.Objects;
import org.apache.opendal.OpenDALException;
import org.apache.opendal.OperatorInputStream;

/**
 * {@link InputStream} wrapper around {@link OperatorInputStream} that maps
 * {@link OpenDALException} to standard {@link IOException} types and registers with
 * {@link OpenDALFileSystem} for clean shutdown.
 */
final class OpenDALInputStream extends InputStream {
    private final OpenDALFileSystem fileSystem;
    private final OperatorInputStream delegate;
    private final String path;
    private volatile boolean closed;

    OpenDALInputStream(OpenDALFileSystem fileSystem, OperatorInputStream delegate, String path) {
        this.fileSystem = Objects.requireNonNull(fileSystem, "fileSystem");
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.path = Objects.requireNonNull(path, "path");
        this.fileSystem.registerResource(this);
    }

    @Override
    public synchronized int read() throws IOException {
        ensureOpen();
        try {
            return delegate.read();
        } catch (OpenDALException ex) {
            throw OpenDALExceptionMapper.map(ex, path, null);
        } catch (IllegalStateException ex) {
            throw new IOException("Stream closed", ex);
        }
    }

    @Override
    public synchronized int read(byte[] b, int off, int len) throws IOException {
        Objects.requireNonNull(b, "b");
        Objects.checkFromIndexSize(off, len, b.length);
        ensureOpen();
        if (len == 0) {
            return 0;
        }
        try {
            return delegate.read(b, off, len);
        } catch (OpenDALException ex) {
            throw OpenDALExceptionMapper.map(ex, path, null);
        } catch (IllegalStateException ex) {
            throw new IOException("Stream closed", ex);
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
            throw OpenDALExceptionMapper.map(ex, path, null);
        } finally {
            fileSystem.unregisterResource(this);
        }
    }

    private void ensureOpen() throws IOException {
        if (closed) {
            throw new IOException("Stream closed");
        }
    }
}
