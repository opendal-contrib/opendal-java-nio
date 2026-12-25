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
import java.nio.ByteBuffer;
import java.nio.ReadOnlyBufferException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.SeekableByteChannel;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.opendal.OpenDALException;
import org.apache.opendal.OperatorReader;

/**
 * Random-access read-only {@link SeekableByteChannel} backed by a reusable {@link OperatorReader}.
 *
 * <p>Supports arbitrary {@link #position(long)} seeks (including seeking beyond EOF per the NIO
 * specification) and bounded range reads, enabling efficient reads for formats such as Parquet,
 * ZIP, and indexed binary files.
 */
final class OpenDALReadOnlyByteChannel implements SeekableByteChannel {
    private static final int MAX_READ_CHUNK_BYTES = 8 * 1024 * 1024;

    private final OpenDALFileSystem fileSystem;
    private final OperatorReader reader;
    private final String path;
    private final long size;
    private final Object lock = new Object();
    private final AtomicBoolean open = new AtomicBoolean(true);

    private long position = 0L;

    OpenDALReadOnlyByteChannel(OpenDALFileSystem fileSystem, OperatorReader reader, String path, long size) {
        this.fileSystem = Objects.requireNonNull(fileSystem, "fileSystem");
        this.reader = Objects.requireNonNull(reader, "reader");
        this.path = Objects.requireNonNull(path, "path");
        this.size = size;
        this.fileSystem.registerResource(this);
    }

    @Override
    public int read(ByteBuffer dst) throws IOException {
        Objects.requireNonNull(dst, "dst");
        synchronized (lock) {
            ensureOpen();
            if (dst.isReadOnly()) {
                throw new ReadOnlyBufferException();
            }
            if (!dst.hasRemaining()) {
                return 0;
            }
            if (position >= size) {
                return -1;
            }
            long remainingInFile = size - position;
            int toRead = (int) Math.min(Math.min(dst.remaining(), MAX_READ_CHUNK_BYTES), remainingInFile);
            final byte[] data;
            try {
                data = reader.read(position, toRead);
            } catch (OpenDALException ex) {
                throw OpenDALExceptionMapper.map(ex, path, null);
            } catch (IllegalStateException ex) {
                throw new ClosedChannelException();
            }
            if (data.length == 0) {
                return -1;
            }
            dst.put(data);
            position += data.length;
            return data.length;
        }
    }

    @Override
    public int write(ByteBuffer src) throws IOException {
        Objects.requireNonNull(src, "src");
        ensureOpen();
        throw new NonWritableChannelException();
    }

    @Override
    public long position() throws IOException {
        synchronized (lock) {
            ensureOpen();
            return position;
        }
    }

    @Override
    public SeekableByteChannel position(long newPosition) throws IOException {
        if (newPosition < 0) {
            throw new IllegalArgumentException("Negative channel position: " + newPosition);
        }
        synchronized (lock) {
            ensureOpen();
            this.position = newPosition;
            return this;
        }
    }

    @Override
    public long size() throws IOException {
        synchronized (lock) {
            ensureOpen();
            return size;
        }
    }

    @Override
    public SeekableByteChannel truncate(long newSize) throws IOException {
        if (newSize < 0) {
            throw new IllegalArgumentException("Negative truncate size: " + newSize);
        }
        ensureOpen();
        throw new NonWritableChannelException();
    }

    @Override
    public boolean isOpen() {
        return open.get();
    }

    @Override
    public void close() throws IOException {
        if (!open.compareAndSet(true, false)) {
            return;
        }
        synchronized (lock) {
            try {
                reader.close();
            } catch (OpenDALException ex) {
                throw OpenDALExceptionMapper.map(ex, path, null);
            } finally {
                fileSystem.unregisterResource(this);
            }
        }
    }

    private void ensureOpen() throws ClosedChannelException {
        if (!open.get()) {
            throw new ClosedChannelException();
        }
    }
}
