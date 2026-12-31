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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import org.apache.opendal.OpenDALException;
import org.junit.jupiter.api.Test;

class OpenDALExceptionMapperTest {

    @Test
    void mapsAllOpenDALExceptionCodesToStandardNioExceptions() {
        assertMapped(OpenDALException.Code.NotFound, NoSuchFileException.class);
        assertMapped(OpenDALException.Code.AlreadyExists, FileAlreadyExistsException.class);
        assertMapped(OpenDALException.Code.PermissionDenied, AccessDeniedException.class);
        assertMapped(OpenDALException.Code.NotADirectory, NotDirectoryException.class);
        assertMapped(OpenDALException.Code.IsADirectory, FileSystemException.class);
        assertMapped(OpenDALException.Code.IsSameFile, FileSystemException.class);
        assertMapped(OpenDALException.Code.ConditionNotMatch, FileSystemException.class);
        assertMapped(OpenDALException.Code.Conflict, FileSystemException.class);
        assertMapped(OpenDALException.Code.RateLimited, IOException.class);
        assertMapped(OpenDALException.Code.RangeNotSatisfied, IOException.class);
        assertMapped(OpenDALException.Code.ChecksumMismatch, IOException.class);
        assertMapped(OpenDALException.Code.ConfigInvalid, IOException.class);
        assertMapped(OpenDALException.Code.Unexpected, IOException.class);

        OpenDALException unsupported = new OpenDALException(OpenDALException.Code.Unsupported, "not supported");
        assertThatThrownBy(() -> OpenDALExceptionMapper.map(unsupported, "/a", null))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasCause(unsupported);

        OpenDALException condCreateNew =
                new OpenDALException(OpenDALException.Code.ConditionNotMatch, "key already exists");
        IOException mappedCreateNew = OpenDALExceptionMapper.map(condCreateNew, "/exists", null, true);
        assertThat(mappedCreateNew)
                .isInstanceOf(FileAlreadyExistsException.class)
                .hasCause(condCreateNew);

        OpenDALException dirNotEmpty = new OpenDALException(OpenDALException.Code.Unexpected, "directory not empty");
        IOException mappedNotEmpty = OpenDALExceptionMapper.map(dirNotEmpty, "/dir", null);
        assertThat(mappedNotEmpty)
                .isInstanceOf(DirectoryNotEmptyException.class)
                .hasCause(dirNotEmpty);
    }

    private static void assertMapped(OpenDALException.Code code, Class<? extends IOException> expectedType) {
        OpenDALException source = new OpenDALException(code, "boom " + code);
        IOException mapped = OpenDALExceptionMapper.map(source, "/path", "/other");
        assertThat(mapped).isInstanceOf(expectedType).hasCause(source);
    }
}
