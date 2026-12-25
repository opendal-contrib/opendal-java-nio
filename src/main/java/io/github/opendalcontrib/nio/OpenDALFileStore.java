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
import java.nio.file.FileStore;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.FileAttributeView;
import java.nio.file.attribute.FileStoreAttributeView;
import java.util.Objects;
import org.apache.opendal.OperatorInfo;

/**
 * {@link FileStore} representation of an {@link OpenDALFileSystem} backend.
 */
public final class OpenDALFileStore extends FileStore {
    private final String name;
    private final String type;
    private final boolean readOnly;

    OpenDALFileStore(OpenDALUriSpec.FileSystemKey key, OperatorInfo info) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(info, "info");
        String backendName = info.name != null && !info.name.isEmpty() ? info.name : key.rawAuthority();
        this.name = backendName;
        this.type = OpenDALFileSystemProvider.SCHEME + ":" + info.scheme;
        this.readOnly = info.capability == null || !info.capability.write;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public String type() {
        return type;
    }

    @Override
    public boolean isReadOnly() {
        return readOnly;
    }

    @Override
    public long getTotalSpace() throws IOException {
        return Long.MAX_VALUE;
    }

    @Override
    public long getUsableSpace() throws IOException {
        return Long.MAX_VALUE;
    }

    @Override
    public long getUnallocatedSpace() throws IOException {
        return Long.MAX_VALUE;
    }

    @Override
    public boolean supportsFileAttributeView(Class<? extends FileAttributeView> type) {
        Objects.requireNonNull(type, "type");
        return type == BasicFileAttributeView.class || type == OpenDALFileAttributeView.class;
    }

    @Override
    public boolean supportsFileAttributeView(String name) {
        Objects.requireNonNull(name, "name");
        return OpenDALFileAttributeView.VIEW_NAME.equals(name);
    }

    @Override
    public <V extends FileStoreAttributeView> V getFileStoreAttributeView(Class<V> type) {
        Objects.requireNonNull(type, "type");
        return null;
    }

    @Override
    public Object getAttribute(String attribute) throws IOException {
        Objects.requireNonNull(attribute, "attribute");
        throw new UnsupportedOperationException("FileStore attribute '" + attribute + "' is not supported");
    }
}
