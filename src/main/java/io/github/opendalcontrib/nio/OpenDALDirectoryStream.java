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
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import org.apache.opendal.Entry;

/**
 * {@link DirectoryStream} implementation backed by an {@link OpenDALDirectoryLister.ListingCursor}.
 *
 * <p>Filters out the directory's own self-entry (which some OpenDAL backends return), deduplicates
 * child names, resolves each entry against the original {@code dir} {@link Path}, and enforces the
 * JDK single-iterator and post-close contracts.
 */
final class OpenDALDirectoryStream implements DirectoryStream<Path> {
    private final OpenDALFileSystem fileSystem;
    private final OpenDALPath dir;
    private final String dirPrefix;
    private final DirectoryStream.Filter<? super Path> filter;
    private final OpenDALDirectoryLister.ListingCursor cursor;

    private boolean iteratorCreated;
    private volatile boolean closed;

    OpenDALDirectoryStream(
            OpenDALFileSystem fileSystem,
            OpenDALPath dir,
            String dirKey,
            DirectoryStream.Filter<? super Path> filter,
            OpenDALDirectoryLister.ListingCursor cursor) {
        this.fileSystem = Objects.requireNonNull(fileSystem, "fileSystem");
        this.dir = Objects.requireNonNull(dir, "dir");
        this.dirPrefix = "/".equals(dirKey) ? "" : dirKey;
        this.filter = filter;
        this.cursor = Objects.requireNonNull(cursor, "cursor");
        this.fileSystem.registerResource(this);
    }

    @Override
    public synchronized Iterator<Path> iterator() {
        if (closed) {
            throw new IllegalStateException("DirectoryStream is closed");
        }
        if (iteratorCreated) {
            throw new IllegalStateException("DirectoryStream iterator already obtained");
        }
        iteratorCreated = true;
        return new EntryIterator();
    }

    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        try {
            cursor.close();
        } finally {
            fileSystem.unregisterResource(this);
        }
    }

    private final class EntryIterator implements Iterator<Path> {
        private final Set<String> seenChildNames = new HashSet<>();
        private Path nextPath;
        private boolean finished;

        @Override
        public boolean hasNext() {
            synchronized (OpenDALDirectoryStream.this) {
                if (nextPath != null) {
                    return true;
                }
                if (closed || finished) {
                    return false;
                }
            }
            Path fetched = fetchNext();
            synchronized (OpenDALDirectoryStream.this) {
                if (nextPath != null) {
                    return true;
                }
                if (fetched == null) {
                    finished = true;
                    return false;
                }
                nextPath = fetched;
                return true;
            }
        }

        @Override
        public Path next() {
            synchronized (OpenDALDirectoryStream.this) {
                if (nextPath != null) {
                    Path current = nextPath;
                    nextPath = null;
                    return current;
                }
            }
            if (!hasNext()) {
                throw new NoSuchElementException();
            }
            synchronized (OpenDALDirectoryStream.this) {
                if (nextPath == null) {
                    throw new NoSuchElementException();
                }
                Path current = nextPath;
                nextPath = null;
                return current;
            }
        }

        private Path fetchNext() {
            while (true) {
                final Path candidate;
                synchronized (OpenDALDirectoryStream.this) {
                    if (closed) {
                        return null;
                    }
                    final Entry entry;
                    try {
                        if (!cursor.hasNext()) {
                            return null;
                        }
                        entry = cursor.next();
                    } catch (IOException ex) {
                        throw new DirectoryIteratorException(ex);
                    }

                    String childName = extractDirectChildName(entry.path, dirPrefix);
                    if (childName == null || !seenChildNames.add(childName)) {
                        continue;
                    }
                    candidate = dir.resolve(childName);
                }

                if (filter != null) {
                    try {
                        if (!filter.accept(candidate)) {
                            continue;
                        }
                    } catch (IOException ex) {
                        throw new DirectoryIteratorException(ex);
                    }
                }
                if (closed) {
                    return null;
                }
                return candidate;
            }
        }
    }

    static String extractDirectChildName(String rawEntryPath, String dirPrefix) {
        if (rawEntryPath == null || rawEntryPath.isEmpty()) {
            return null;
        }
        String normalized = stripLeadingSlashes(rawEntryPath);
        if (normalized.isEmpty()) {
            return null;
        }
        if (!dirPrefix.isEmpty()) {
            if (normalized.equals(dirPrefix) || !normalized.startsWith(dirPrefix)) {
                return null;
            }
            normalized = stripLeadingSlashes(normalized.substring(dirPrefix.length()));
        }
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.isEmpty()) {
            return null;
        }
        int slash = normalized.indexOf('/');
        String childName = slash >= 0 ? normalized.substring(0, slash) : normalized;
        if (childName.isEmpty() || ".".equals(childName) || "..".equals(childName)) {
            return null;
        }
        return childName;
    }

    private static String stripLeadingSlashes(String value) {
        int i = 0;
        while (i < value.length() && value.charAt(i) == '/') {
            i++;
        }
        return i == 0 ? value : value.substring(i);
    }
}
