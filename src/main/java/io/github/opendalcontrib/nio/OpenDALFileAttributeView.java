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
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.util.Objects;

/**
 * {@link BasicFileAttributeView} implementation backed by OpenDAL {@code stat}.
 */
public final class OpenDALFileAttributeView implements BasicFileAttributeView {
    static final String VIEW_NAME = "basic";

    private final OpenDALPath path;

    OpenDALFileAttributeView(OpenDALPath path) {
        this.path = Objects.requireNonNull(path, "path");
    }

    @Override
    public String name() {
        return VIEW_NAME;
    }

    @Override
    public OpenDALFileAttributes readAttributes() throws IOException {
        return path.getFileSystem().provider().statExisting(path);
    }

    @Override
    public void setTimes(FileTime lastModifiedTime, FileTime lastAccessTime, FileTime creationTime) throws IOException {
        path.getFileSystem().ensureOpen();
        if (lastModifiedTime == null && lastAccessTime == null && creationTime == null) {
            return;
        }
        throw new UnsupportedOperationException("Setting file timestamps is not supported by OpenDAL");
    }
}
