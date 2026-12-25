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
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.util.Locale;
import org.apache.opendal.OpenDALException;

/**
 * Translates {@link OpenDALException} instances and their {@link OpenDALException.Code} values
 * into standard {@code java.nio.file} / {@code java.io} exceptions.
 */
final class OpenDALExceptionMapper {
    private OpenDALExceptionMapper() {}

    /**
     * Maps an {@link OpenDALException} thrown by a filesystem operation.
     *
     * <p>{@link OpenDALException.Code#Unsupported} throws {@link UnsupportedOperationException}
     * directly because NIO providers signal unsupported backend capabilities with that runtime
     * exception. All other codes return a checked {@link IOException} with the original
     * {@link OpenDALException} attached as its cause.
     */
    static IOException map(OpenDALException ex, String file, String other) {
        return map(ex, file, other, false);
    }

    static IOException map(OpenDALException ex, String file, String other, boolean createNew) {
        OpenDALException.Code code = ex.getCode();
        if (code == null) {
            return new IOException(ex.getMessage(), ex);
        }
        String message = ex.getMessage();
        switch (code) {
            case Unsupported:
                throw new UnsupportedOperationException(
                        message != null ? message : "Operation is not supported by the OpenDAL backend", ex);
            case NotFound:
                return withCause(new NoSuchFileException(file, other, message), ex);
            case AlreadyExists:
                return withCause(new FileAlreadyExistsException(file, other, message), ex);
            case PermissionDenied:
                return withCause(new AccessDeniedException(file, other, message), ex);
            case NotADirectory:
                return withCause(new NotDirectoryException(file), ex);
            case IsADirectory:
                return withCause(
                        new FileSystemException(file, other, message != null ? message : "Path is a directory"), ex);
            case IsSameFile:
                return withCause(new FileSystemException(file, other, message), ex);
            case ConditionNotMatch:
                if (createNew) {
                    return withCause(new FileAlreadyExistsException(file, other, message), ex);
                }
                return withCause(new FileSystemException(file, other, message), ex);
            case Conflict:
                return withCause(new FileSystemException(file, other, message), ex);
            case RateLimited:
            case RangeNotSatisfied:
            case ChecksumMismatch:
            case ConfigInvalid:
                return new IOException(formatMessage(code, file, message), ex);
            case Unexpected:
                if (isDirectoryNotEmptyMessage(message)) {
                    return withCause(new DirectoryNotEmptyException(file), ex);
                }
                return new IOException(formatMessage(code, file, message), ex);
            default:
                return new IOException(formatMessage(code, file, message), ex);
        }
    }

    /**
     * Maps an {@link OpenDALException} thrown while creating a new {@link OpenDALFileSystem}.
     */
    static RuntimeException mapNewFileSystemFailure(OpenDALException ex, String service) {
        OpenDALException.Code code = ex.getCode();
        if (code == OpenDALException.Code.ConfigInvalid || code == OpenDALException.Code.Unsupported) {
            return new IllegalArgumentException(
                    "Invalid or unsupported OpenDAL configuration for service '" + service + "': " + ex.getMessage(),
                    ex);
        }
        return null;
    }

    private static IOException withCause(IOException ioe, Throwable cause) {
        ioe.initCause(cause);
        return ioe;
    }

    private static String formatMessage(OpenDALException.Code code, String file, String message) {
        StringBuilder sb = new StringBuilder();
        sb.append("OpenDAL error [").append(code).append("]");
        if (file != null && !file.isEmpty()) {
            sb.append(" on '").append(file).append("'");
        }
        if (message != null && !message.isEmpty()) {
            sb.append(": ").append(message);
        }
        return sb.toString();
    }

    private static boolean isDirectoryNotEmptyMessage(String message) {
        if (message == null) {
            return false;
        }
        return message.toLowerCase(Locale.ROOT).contains("directory not empty");
    }
}
