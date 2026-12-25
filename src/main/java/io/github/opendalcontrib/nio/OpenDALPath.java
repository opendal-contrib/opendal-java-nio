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

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.ProviderMismatchException;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;

/**
 * POSIX-style {@link Path} implementation for {@link OpenDALFileSystem}.
 *
 * <p>Uses {@code '/'} as the sole path separator. Redundant consecutive slashes and trailing
 * slashes (except for the root path {@code "/"}) are collapsed on construction, matching standard
 * JDK Unix {@link Path} behavior.
 */
public final class OpenDALPath implements Path {
    static final String SEPARATOR = "/";

    private final OpenDALFileSystem fileSystem;
    private final boolean absolute;
    private final List<String> names;
    private final String rawPath;

    private OpenDALPath(OpenDALFileSystem fileSystem, boolean absolute, List<String> names) {
        this.fileSystem = Objects.requireNonNull(fileSystem, "fileSystem");
        this.absolute = absolute;
        this.names = Collections.unmodifiableList(names);
        this.rawPath = buildString(absolute, names);
    }

    static OpenDALPath parse(OpenDALFileSystem fileSystem, String first, String... more) {
        Objects.requireNonNull(first, "first");
        StringBuilder joined = new StringBuilder(first);
        if (more != null) {
            for (String segment : more) {
                Objects.requireNonNull(segment, "more element");
                if (segment.isEmpty()) {
                    continue;
                }
                if (joined.length() > 0 && joined.charAt(joined.length() - 1) != '/') {
                    joined.append('/');
                }
                joined.append(segment);
            }
        }
        return parseSingle(fileSystem, joined.toString());
    }

    static OpenDALPath parseSingle(OpenDALFileSystem fileSystem, String input) {
        Objects.requireNonNull(input, "input");
        int nul = input.indexOf('\0');
        if (nul >= 0) {
            throw new InvalidPathException(input, "NUL character is not allowed in path", nul);
        }
        if (input.isEmpty()) {
            return new OpenDALPath(fileSystem, false, List.of(""));
        }
        boolean absolute = input.charAt(0) == '/';
        List<String> parts = new ArrayList<>();
        int start = 0;
        int len = input.length();
        while (start < len) {
            while (start < len && input.charAt(start) == '/') {
                start++;
            }
            if (start >= len) {
                break;
            }
            int end = start;
            while (end < len && input.charAt(end) != '/') {
                end++;
            }
            parts.add(input.substring(start, end));
            start = end;
        }
        if (!absolute && parts.isEmpty()) {
            parts.add("");
        }
        return new OpenDALPath(fileSystem, absolute, parts);
    }

    static OpenDALPath root(OpenDALFileSystem fileSystem) {
        return new OpenDALPath(fileSystem, true, List.of());
    }

    private static String buildString(boolean absolute, List<String> names) {
        if (absolute) {
            if (names.isEmpty()) {
                return SEPARATOR;
            }
            return SEPARATOR + String.join(SEPARATOR, names);
        }
        return String.join(SEPARATOR, names);
    }

    boolean isRoot() {
        return absolute && names.isEmpty();
    }

    boolean isEmpty() {
        return !absolute && names.size() == 1 && names.get(0).isEmpty();
    }

    /**
     * Converts this path into the OpenDAL object key used for file operations (no leading slash).
     * Root resolves to {@code "/"}.
     */
    String toOpenDALFileKey() {
        OpenDALPath normalized = toAbsolutePath().normalize();
        if (normalized.isRoot()) {
            return SEPARATOR;
        }
        return String.join(SEPARATOR, normalized.names);
    }

    /**
     * Converts this path into the OpenDAL directory key (with trailing slash).
     * Root resolves to {@code "/"}.
     */
    String toOpenDALDirKey() {
        OpenDALPath normalized = toAbsolutePath().normalize();
        if (normalized.isRoot()) {
            return SEPARATOR;
        }
        return String.join(SEPARATOR, normalized.names) + SEPARATOR;
    }

    @Override
    public OpenDALFileSystem getFileSystem() {
        return fileSystem;
    }

    @Override
    public boolean isAbsolute() {
        return absolute;
    }

    @Override
    public OpenDALPath getRoot() {
        return absolute ? fileSystem.rootPath() : null;
    }

    @Override
    public OpenDALPath getFileName() {
        if (names.isEmpty()) {
            return null;
        }
        return new OpenDALPath(fileSystem, false, List.of(names.get(names.size() - 1)));
    }

    @Override
    public OpenDALPath getParent() {
        if (names.isEmpty()) {
            return null;
        }
        if (names.size() == 1) {
            return absolute ? fileSystem.rootPath() : null;
        }
        return new OpenDALPath(fileSystem, absolute, names.subList(0, names.size() - 1));
    }

    @Override
    public int getNameCount() {
        return names.size();
    }

    @Override
    public OpenDALPath getName(int index) {
        if (index < 0 || index >= names.size()) {
            throw new IllegalArgumentException("Name index " + index + " out of bounds for name count " + names.size());
        }
        return new OpenDALPath(fileSystem, false, List.of(names.get(index)));
    }

    @Override
    public OpenDALPath subpath(int beginIndex, int endIndex) {
        if (beginIndex < 0 || beginIndex >= names.size() || endIndex <= beginIndex || endIndex > names.size()) {
            throw new IllegalArgumentException(
                    "Invalid subpath range [" + beginIndex + ", " + endIndex + ") for name count " + names.size());
        }
        return new OpenDALPath(fileSystem, false, names.subList(beginIndex, endIndex));
    }

    @Override
    public boolean startsWith(Path other) {
        Objects.requireNonNull(other, "other");
        if (!(other instanceof OpenDALPath that) || !this.fileSystem.equals(that.fileSystem)) {
            return false;
        }
        if (this.absolute != that.absolute) {
            return false;
        }
        if (that.isRoot()) {
            return this.absolute;
        }
        if (that.isEmpty()) {
            return this.isEmpty();
        }
        if (that.names.size() > this.names.size()) {
            return false;
        }
        for (int i = 0; i < that.names.size(); i++) {
            if (!this.names.get(i).equals(that.names.get(i))) {
                return false;
            }
        }
        return true;
    }

    @Override
    public boolean endsWith(Path other) {
        Objects.requireNonNull(other, "other");
        if (!(other instanceof OpenDALPath that) || !this.fileSystem.equals(that.fileSystem)) {
            return false;
        }
        if (that.absolute) {
            return this.absolute && this.names.equals(that.names);
        }
        if (that.isEmpty()) {
            return this.isEmpty();
        }
        if (that.names.size() > this.names.size()) {
            return false;
        }
        int offset = this.names.size() - that.names.size();
        for (int i = 0; i < that.names.size(); i++) {
            if (!this.names.get(offset + i).equals(that.names.get(i))) {
                return false;
            }
        }
        return true;
    }

    @Override
    public OpenDALPath normalize() {
        if (isRoot() || isEmpty()) {
            return this;
        }
        Deque<String> stack = new ArrayDeque<>(names.size());
        for (String name : names) {
            if (name.isEmpty() || ".".equals(name)) {
                continue;
            }
            if ("..".equals(name)) {
                if (!stack.isEmpty() && !"..".equals(stack.peekLast())) {
                    stack.removeLast();
                } else if (!absolute) {
                    stack.addLast("..");
                }
            } else {
                stack.addLast(name);
            }
        }
        if (!absolute && stack.isEmpty()) {
            return new OpenDALPath(fileSystem, false, List.of(""));
        }
        return new OpenDALPath(fileSystem, absolute, new ArrayList<>(stack));
    }

    @Override
    public OpenDALPath resolve(Path other) {
        OpenDALPath that = checkPath(other);
        if (that.absolute) {
            return that;
        }
        if (that.isEmpty()) {
            return this;
        }
        if (this.isEmpty()) {
            return that;
        }
        List<String> combined = new ArrayList<>(this.names.size() + that.names.size());
        combined.addAll(this.names);
        combined.addAll(that.names);
        return new OpenDALPath(fileSystem, this.absolute, combined);
    }

    @Override
    public OpenDALPath relativize(Path other) {
        OpenDALPath that = checkPath(other);
        if (this.absolute != that.absolute) {
            throw new IllegalArgumentException(
                    "Cannot relativize paths of different types: '" + this + "' and '" + that + "'");
        }
        OpenDALPath normBase = this.normalize();
        OpenDALPath normTarget = that.normalize();
        if (normBase.equals(normTarget)) {
            return new OpenDALPath(fileSystem, false, List.of(""));
        }
        List<String> baseNames = normBase.isEmpty() ? List.of() : normBase.names;
        List<String> targetNames = normTarget.isEmpty() ? List.of() : normTarget.names;

        int common = 0;
        int minLen = Math.min(baseNames.size(), targetNames.size());
        while (common < minLen && baseNames.get(common).equals(targetNames.get(common))) {
            common++;
        }

        if (common < baseNames.size() && "..".equals(baseNames.get(common))) {
            throw new IllegalArgumentException(
                    "Cannot relativize '" + that + "' against '" + this + "' with unresolved '..' segments");
        }

        List<String> result = new ArrayList<>();
        for (int i = common; i < baseNames.size(); i++) {
            result.add("..");
        }
        for (int i = common; i < targetNames.size(); i++) {
            result.add(targetNames.get(i));
        }
        if (result.isEmpty()) {
            result.add("");
        }
        return new OpenDALPath(fileSystem, false, result);
    }

    @Override
    public URI toUri() {
        OpenDALPath normalized = toAbsolutePath().normalize();
        return fileSystem.key().toUri(normalized.rawPath);
    }

    @Override
    public OpenDALPath toAbsolutePath() {
        if (absolute) {
            return this;
        }
        if (isEmpty()) {
            return fileSystem.rootPath();
        }
        return new OpenDALPath(fileSystem, true, names);
    }

    @Override
    public OpenDALPath toRealPath(LinkOption... options) throws IOException {
        OpenDALFileSystemProvider.validateLinkOptions(options);
        OpenDALPath normalized = toAbsolutePath().normalize();
        fileSystem.provider().statExisting(normalized);
        return normalized;
    }

    @Override
    public File toFile() {
        throw new UnsupportedOperationException("OpenDALPath is not backed by the default local FileSystem");
    }

    @Override
    public WatchKey register(WatchService watcher, WatchEvent.Kind<?>[] events, WatchEvent.Modifier... modifiers) {
        throw new UnsupportedOperationException("WatchService is not supported by OpenDALFileSystem");
    }

    @Override
    public Iterator<Path> iterator() {
        return new Iterator<>() {
            private int index = 0;

            @Override
            public boolean hasNext() {
                return index < names.size();
            }

            @Override
            public Path next() {
                if (index >= names.size()) {
                    throw new NoSuchElementException();
                }
                return getName(index++);
            }
        };
    }

    @Override
    public int compareTo(Path other) {
        Objects.requireNonNull(other, "other");
        if (!(other instanceof OpenDALPath that)) {
            throw new ClassCastException(
                    "Cannot compare OpenDALPath with " + other.getClass().getName());
        }
        if (!this.fileSystem.equals(that.fileSystem)) {
            int fsCmp = this.fileSystem.toString().compareTo(that.fileSystem.toString());
            if (fsCmp != 0) {
                return fsCmp;
            }
            return Long.compare(this.fileSystem.instanceId(), that.fileSystem.instanceId());
        }
        return this.rawPath.compareTo(that.rawPath);
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof OpenDALPath other)) {
            return false;
        }
        return this.fileSystem.equals(other.fileSystem) && this.rawPath.equals(other.rawPath);
    }

    @Override
    public int hashCode() {
        return Objects.hash(fileSystem, rawPath);
    }

    @Override
    public String toString() {
        return rawPath;
    }

    private OpenDALPath checkPath(Path other) {
        Objects.requireNonNull(other, "other");
        if (!(other instanceof OpenDALPath that)) {
            throw new ProviderMismatchException(
                    "Expected OpenDALPath, got " + other.getClass().getName());
        }
        if (!this.fileSystem.equals(that.fileSystem)) {
            throw new ProviderMismatchException("Paths belong to different OpenDALFileSystem instances");
        }
        return that;
    }

    static OpenDALPath checkProviderPath(Path path) {
        Objects.requireNonNull(path, "path");
        if (!(path instanceof OpenDALPath openDALPath)) {
            throw new ProviderMismatchException(
                    "Expected OpenDALPath, got " + path.getClass().getName());
        }
        return openDALPath;
    }

    static OpenDALPath checkSameFileSystem(FileSystem fs, Path path) {
        OpenDALPath openDALPath = checkProviderPath(path);
        if (!openDALPath.fileSystem.equals(fs)) {
            throw new ProviderMismatchException("Path belongs to a different OpenDALFileSystem");
        }
        return openDALPath;
    }
}
