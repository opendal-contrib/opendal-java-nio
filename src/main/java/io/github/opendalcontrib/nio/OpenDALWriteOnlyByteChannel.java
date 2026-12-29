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
import java.nio.channels.ClosedChannelException;
import java.nio.channels.NonReadableChannelException;
import java.nio.channels.SeekableByteChannel;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Sequential write-only {@link SeekableByteChannel} backed by {@link OpenDALOutputStream}.
 *
 * <p>Object storage writers do not support arbitrary in-place seeking or truncation; attempting
 * to seek to a different position or truncate throws {@link UnsupportedOperationException}.
 */
final class OpenDALWriteOnlyByteChannel implements SeekableByteChannel, OpenDALFileSystem.AbortableResource {
    private static final int DIRECT_BUFFER_CHUNK_BYTES = 64 * 1024;

    private final OpenDALFileSystem fileSystem;
    private final OpenDALOutputStream outputStream;
    private final Object lock = new Object();
    private final AtomicBoolean open = new AtomicBoolean(true);

    private long position;

    OpenDALWriteOnlyByteChannel(OpenDALFileSystem fileSystem, OpenDALOutputStream outputStream, long initialPosition) {
        this.fileSystem = Objects.requireNonNull(fileSystem, "fileSystem");
        this.outputStream = Objects.requireNonNull(outputStream, "outputStream");
        this.position = initialPosition;
        this.fileSystem.registerResource(this);
    }

    @Override
    public int read(ByteBuffer dst) throws IOException {
        Objects.requireNonNull(dst, "dst");
        ensureOpen();
        throw new NonReadableChannelException();
    }

    @Override
    public int write(ByteBuffer src) throws IOException {
        Objects.requireNonNull(src, "src");
        synchronized (lock) {
            ensureOpen();
            int remaining = src.remaining();
            if (remaining == 0) {
                return 0;
            }
            if (src.hasArray()) {
                outputStream.write(src.array(), src.arrayOffset() + src.position(), remaining);
                src.position(src.limit());
                position += remaining;
            } else {
                byte[] chunk = new byte[Math.min(remaining, DIRECT_BUFFER_CHUNK_BYTES)];
                int srcPos = src.position();
                int left = remaining;
                while (left > 0) {
                    int n = Math.min(left, chunk.length);
                    src.get(srcPos, chunk, 0, n);
                    outputStream.write(chunk, 0, n);
                    srcPos += n;
                    src.position(srcPos);
                    position += n;
                    left -= n;
                }
            }
            return remaining;
        }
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
            if (newPosition == position) {
                return this;
            }
            throw new UnsupportedOperationException(
                    "Random-access seeking is not supported on write-only OpenDAL channels");
        }
    }

    @Override
    public long size() throws IOException {
        synchronized (lock) {
            ensureOpen();
            return position;
        }
    }

    @Override
    public SeekableByteChannel truncate(long size) throws IOException {
        if (size < 0) {
            throw new IllegalArgumentException("Negative truncate size: " + size);
        }
        ensureOpen();
        throw new UnsupportedOperationException("Truncate is not supported on write-only OpenDAL channels");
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
                outputStream.close();
            } finally {
                fileSystem.unregisterResource(this);
            }
        }
    }

    @Override
    public void abortOnShutdown() throws IOException {
        if (!open.compareAndSet(true, false)) {
            return;
        }
        synchronized (lock) {
            try {
                outputStream.abortOnShutdown();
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
