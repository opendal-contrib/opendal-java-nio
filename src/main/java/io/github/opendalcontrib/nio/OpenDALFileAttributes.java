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

import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import org.apache.opendal.Metadata;

/**
 * {@link BasicFileAttributes} view over an OpenDAL {@link Metadata} snapshot.
 */
public final class OpenDALFileAttributes implements BasicFileAttributes {
    private static final FileTime EPOCH = FileTime.from(Instant.EPOCH);

    private final Metadata metadata;
    private final FileTime lastModifiedTime;

    OpenDALFileAttributes(Metadata metadata) {
        this.metadata = Objects.requireNonNull(metadata, "metadata");
        this.lastModifiedTime = metadata.lastModified != null ? FileTime.from(metadata.lastModified) : EPOCH;
    }

    static OpenDALFileAttributes syntheticRootDirectory() {
        Metadata rootMeta = Metadata.builder()
                .mode(Metadata.EntryMode.DIR)
                .contentLength(0L)
                .build();
        return new OpenDALFileAttributes(rootMeta);
    }

    @Override
    public FileTime lastModifiedTime() {
        return lastModifiedTime;
    }

    @Override
    public FileTime lastAccessTime() {
        return lastModifiedTime;
    }

    @Override
    public FileTime creationTime() {
        return lastModifiedTime;
    }

    @Override
    public boolean isRegularFile() {
        return metadata.isFile();
    }

    @Override
    public boolean isDirectory() {
        return metadata.isDir();
    }

    @Override
    public boolean isSymbolicLink() {
        return false;
    }

    @Override
    public boolean isOther() {
        return !isRegularFile() && !isDirectory();
    }

    @Override
    public long size() {
        return isDirectory() ? 0L : metadata.contentLength;
    }

    @Override
    public Object fileKey() {
        return null;
    }

    /**
     * Returns the OpenDAL entity tag (ETag), or {@code null} if unavailable.
     *
     * @return the ETag value, or {@code null}
     */
    public String etag() {
        return metadata.etag;
    }

    /**
     * Returns the OpenDAL MIME content type, or {@code null} if unavailable.
     *
     * @return the content type, or {@code null}
     */
    public String contentType() {
        return metadata.contentType;
    }

    /**
     * Returns the OpenDAL content MD5 digest, or {@code null} if unavailable.
     *
     * @return the content MD5 digest, or {@code null}
     */
    public String contentMd5() {
        return metadata.contentMd5;
    }

    /**
     * Returns the OpenDAL object version identifier, or {@code null} if unavailable.
     *
     * @return the object version, or {@code null}
     */
    public String version() {
        return metadata.version;
    }

    /**
     * Returns an unmodifiable view of user-defined metadata, or an empty map if absent.
     *
     * @return unmodifiable user metadata map
     */
    public Map<String, String> userMetadata() {
        return metadata.userMetadata == null
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(metadata.userMetadata);
    }

    /**
     * Returns the underlying OpenDAL {@link Metadata} object.
     *
     * @return the OpenDAL metadata
     */
    public Metadata metadata() {
        return metadata;
    }
}
