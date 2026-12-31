# opendal-java-nio

[![Maven Central](https://img.shields.io/maven-central/v/io.github.opendal-contrib/opendal-java-nio.svg)](https://central.sonatype.com/artifact/io.github.opendal-contrib/opendal-java-nio)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)

JDK NIO.2 `FileSystemProvider` for [Apache OpenDAL™](https://opendal.apache.org/) (community-supported).

> **Note:** This project is an independent community project developed, released, and maintained by the `opendal-contrib` community outside the Apache Software Foundation (ASF). It is not an Apache Software Foundation release, and it does not include source code from Apache OpenDAL; it integrates with Apache OpenDAL as an external dependency. The Apache OpenDAL PMC does not maintain, audit, endorse, provide user support, or handle security/CVE reports for this project. Apache, Apache OpenDAL, and OpenDAL are trademarks or registered trademarks of The Apache Software Foundation.

## Overview

`opendal-java-nio` bridges standard `java.nio.file` APIs (`Files`, `Path`, `FileSystems`, `SeekableByteChannel`, `DirectoryStream`) onto any storage backend supported by Apache OpenDAL™ (S3, GCS, Azure Blob, local filesystem, in-memory, SFTP, WebDAV, and more) using a single pure-Java NIO.2 provider.

- **Java 17 baseline**, zero runtime dependencies beyond the lightweight `org.apache.opendal:opendal:0.51.0` Java API JAR.
- **No forced fat native JAR**: downstream applications select only the OpenDAL platform native classifier they need (instead of pulling the ~200 MB `all` classifier transitively).
- **Random-access read-only `SeekableByteChannel`**: backed by OpenDAL's reusable `OperatorReader`, making indexed binary formats (Parquet, ZIP, ORC, custom indices) work directly over object storage.
- **Sequential streaming writes**: `newOutputStream` and write-only `newByteChannel` stream directly through `OperatorOutputStream`, explicitly rejecting unsupported random-access write combinations.
- **Standard NIO exception mapping**: translates `OpenDALException.Code` into `NoSuchFileException`, `FileAlreadyExistsException`, `AccessDeniedException`, `DirectoryNotEmptyException`, `NotDirectoryException`, and `IOException`.
- **Auto-discovered via `ServiceLoader`**: registered under the `opendal` URI scheme via `META-INF/services/java.nio.file.spi.FileSystemProvider`.

## Requirements

- **Java 17+** (CI verifies JDK 17 on Ubuntu and macOS, and JDK 21 on Ubuntu)
- **Apache OpenDAL Java Binding [`0.51.0`](https://central.sonatype.com/artifact/org.apache.opendal/opendal/0.51.0)** ([API docs](https://opendal.apache.org/docs/java/); the `org.apache.opendal:opendal` artifact published on Maven Central; add the matching native classifier at runtime)

## Installation

`opendal-java-nio` is published to [Maven Central](https://central.sonatype.com/artifact/io.github.opendal-contrib/opendal-java-nio) under `io.github.opendal-contrib:opendal-java-nio`. It depends only on the platform-independent `org.apache.opendal:opendal` API JAR — add the matching OpenDAL native classifier for your target platform(s):

### Maven (recommended: platform-specific native JAR)

```xml
<build>
  <extensions>
    <extension>
      <groupId>kr.motd.maven</groupId>
      <artifactId>os-maven-plugin</artifactId>
      <version>1.7.1</version>
    </extension>
  </extensions>
</build>

<dependencies>
  <dependency>
    <groupId>io.github.opendal-contrib</groupId>
    <artifactId>opendal-java-nio</artifactId>
    <version>0.1.0</version>
  </dependency>

  <!-- Native JNI library for the current OS/architecture -->
  <dependency>
    <groupId>org.apache.opendal</groupId>
    <artifactId>opendal</artifactId>
    <version>0.51.0</version>
    <classifier>${os.detected.classifier}</classifier>
    <scope>runtime</scope>
  </dependency>
</dependencies>
```

### Gradle

```groovy
plugins {
    id "com.google.osdetector" version "1.7.3"
}

dependencies {
    implementation "io.github.opendal-contrib:opendal-java-nio:0.1.0"
    runtimeOnly "org.apache.opendal:opendal:0.51.0:${osdetector.classifier}"
}
```

On musl-based Linux distributions (such as Alpine), use `linux-x86_64-musl` or `linux-aarch_64-musl` instead of the detected glibc classifier. If you explicitly need a single cross-platform runtime bundle and accept the ~200 MB download size, you may substitute `<classifier>all</classifier>`.

## Quick Start

Because `OpenDALFileSystemProvider` is auto-discovered by `ServiceLoader`, you interact with it directly through standard `java.nio.file` APIs:

```java
import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

URI uri = URI.create("opendal://memory/");
try (FileSystem fs = FileSystems.newFileSystem(uri, Map.of())) {
    Path file = fs.getPath("/greetings/hello.txt");
    Files.writeString(file, "Hello from OpenDAL NIO!");
    System.out.println(Files.readString(file));
}
```

## Common Usage

### Connecting to Storage Services

Every OpenDAL service works with the same URI pattern (`opendal://<service>?...`), passing OpenDAL's service configuration keys via URI query parameters and/or the `env` map (see [OpenDAL Services](https://opendal.apache.org/services) for all service keys). Pass credentials in `env` so secrets never appear in `Path.toUri()`.

#### Amazon S3 (or S3-compatible services such as MinIO / R2)

```java
URI uri = URI.create("opendal://s3?bucket=my-bucket&region=us-east-1");
Map<String, Object> env = Map.of(
        "access_key_id", System.getenv("AWS_ACCESS_KEY_ID"),
        "secret_access_key", System.getenv("AWS_SECRET_ACCESS_KEY"));

// For MinIO / R2 / custom endpoints, also add "endpoint" to env or query
try (FileSystem fs = FileSystems.newFileSystem(uri, env)) {
    Path file = fs.getPath("/data/hello.txt");
    Files.writeString(file, "stored in S3");
}
```

#### Local filesystem (`fs`)

```java
// Pass "root" via env (recommended on Windows or when paths contain special characters)
try (FileSystem fs = FileSystems.newFileSystem(
        URI.create("opendal://fs/"),
        Map.of("root", "/tmp/opendal-demo"))) {
    Files.createDirectories(fs.getPath("/a/b"));
    Files.writeString(fs.getPath("/a/b/note.txt"), "stored via opendal fs");
}
```

#### Multiple independent instances with `alias@`

```java
try (FileSystem primary = FileSystems.newFileSystem(URI.create("opendal://primary@memory/"), Map.of());
     FileSystem backup = FileSystems.newFileSystem(URI.create("opendal://backup@memory/"), Map.of())) {
    Files.writeString(primary.getPath("/item.txt"), "hello");
    Files.copy(primary.getPath("/item.txt"), backup.getPath("/item.txt"));
}
```

#### Wrapping a pre-configured `Operator` (custom layers)

If you already built an `Operator` with OpenDAL layers (such as `RetryLayer`, `TimeoutLayer`, or `LoggingLayer`), pass it via `OpenDALFileSystemProvider.ENV_OPERATOR`. The provider duplicates the native handle (`Operator#duplicate()`) so closing the `FileSystem` does not dispose your original `Operator`:

```java
import io.github.opendalcontrib.nio.OpenDALFileSystemProvider;
import org.apache.opendal.Operator;

try (Operator op = Operator.of("memory", Map.of());
     FileSystem fs = FileSystems.newFileSystem(
             URI.create("opendal://custom@memory/"),
             Map.of(OpenDALFileSystemProvider.ENV_OPERATOR, op))) {
    Files.writeString(fs.getPath("/hello.txt"), "layered");
}
```

### Resolving Paths by URI

Once a `FileSystem` is open, any part of your application can look it up with `FileSystems.getFileSystem(uri)` or resolve a `Path` directly with `Path.of(uri)`:

```java
URI fsUri = URI.create("opendal://s3?bucket=my-bucket&region=us-east-1");
try (FileSystem fs = FileSystems.newFileSystem(fsUri, env)) {
    // Resolve a file path from its full URI (matches the open FileSystem's key)
    Path p = Path.of(URI.create("opendal://s3/warehouse/table.parquet?bucket=my-bucket&region=us-east-1"));
    byte[] data = Files.readAllBytes(p);
}
```

### Streaming Reads and Writes

```java
// Streaming write (default: CREATE + TRUNCATE_EXISTING + WRITE)
try (OutputStream out = Files.newOutputStream(fs.getPath("/exports/report.csv"))) {
    out.write("id,value\n1,42\n".getBytes(StandardCharsets.UTF_8));
}

// Streaming read
try (InputStream in = Files.newInputStream(fs.getPath("/exports/report.csv"))) {
    in.transferTo(System.out);
}
```

### Random-Access Reads (`SeekableByteChannel` & ZIP Archives)

Read-only `Files.newByteChannel(path)` returns a random-access `SeekableByteChannel` backed by OpenDAL's reusable `OperatorReader`, enabling footer/index reads without downloading the whole object:

```java
Path parquet = fs.getPath("/warehouse/part-000.parquet");
try (SeekableByteChannel ch = Files.newByteChannel(parquet, StandardOpenOption.READ)) {
    // Read the last 8 bytes (e.g., Parquet footer length + magic)
    ch.position(Math.max(0, ch.size() - 8));
    ByteBuffer tail = ByteBuffer.allocate(8);
    while (tail.hasRemaining() && ch.read(tail) > 0) {
        // fill buffer
    }
    tail.flip();
}
```

Standard JDK libraries built on `SeekableByteChannel` work directly on OpenDAL paths — for example, opening a `.zip` stored in object storage with JDK's built-in ZIP filesystem:

```java
Path remoteZip = fs.getPath("/archives/dataset.zip");
try (FileSystem zipFs = FileSystems.newFileSystem(remoteZip, (ClassLoader) null)) {
    String manifest = Files.readString(zipFs.getPath("/manifest.json"));
}
```

### Listing, Walking, and Glob Matching

```java
// Direct children with a filter
try (DirectoryStream<Path> stream = Files.newDirectoryStream(
        fs.getPath("/warehouse"), p -> p.getFileName().toString().endsWith(".parquet"))) {
    for (Path entry : stream) {
        System.out.println(entry);
    }
}

// Recursive walk + glob PathMatcher
PathMatcher matcher = fs.getPathMatcher("glob:/warehouse/**/*.parquet");
try (Stream<Path> paths = Files.walk(fs.getPath("/warehouse"))) {
    paths.filter(Files::isRegularFile)
            .filter(matcher::matches)
            .forEach(System.out::println);
}
```

### Copying and Moving Across Local Disk and OpenDAL

```java
// Upload or move from the default local filesystem to OpenDAL
Path localFile = Path.of("/tmp/export.parquet");
Path remoteFile = fs.getPath("/warehouse/export.parquet");
Files.createDirectories(remoteFile.getParent());
Files.copy(localFile, remoteFile, StandardCopyOption.REPLACE_EXISTING);

// Move back from OpenDAL to local disk (or vice versa)
Files.move(remoteFile, Path.of("/tmp/downloaded.parquet"), StandardCopyOption.REPLACE_EXISTING);
```

### Reading OpenDAL Metadata (`OpenDALFileAttributes`)

In addition to standard `BasicFileAttributes`, you can request `OpenDALFileAttributes` to inspect object-storage metadata such as ETag, MIME content type, MD5, version, and user metadata:

```java
import io.github.opendalcontrib.nio.OpenDALFileAttributes;

OpenDALFileAttributes attrs = Files.readAttributes(file, OpenDALFileAttributes.class);
long size = attrs.size();
String etag = attrs.etag();
String contentType = attrs.contentType();
Map<String, String> userMeta = attrs.userMetadata();
```

## URI Format & Lifecycle

```text
opendal://[alias@]<service>[/path][?key=value&...]
```

- **`<service>`**: OpenDAL service scheme (e.g. `s3`, `gcs`, `azblob`, `fs`, `memory`, `sftp`, `gcs_grpc`). Case-insensitive; normalized to lowercase. Ports (`host:port`) and `#fragments` are rejected; pass endpoints via query or `env` (`endpoint=...`). For object stores such as S3, the URI `/path` is always the path inside the configured bucket/root (`bucket=...` must be provided via query or `env`). On Windows, pass local `fs` roots via `env`; `OpenDALPath` always uses `/` as its separator.
- **`alias@` (optional)**: Disambiguates multiple independent `FileSystem` instances that share the same service and URI query parameters (e.g. `opendal://primary@memory/` and `opendal://secondary@memory/`).
- **Query + `env` merging**:
  - URI query parameters supply base OpenDAL configuration properties (RFC 3986 percent-decoded in strict UTF-8; `+` is preserved literally; duplicate query keys are rejected).
  - Entries in the `env` map passed to `FileSystems.newFileSystem(uri, env)` supply additional properties (such as credentials) without exposing them in `Path.toUri()`. Conflicting values for the same key between URI query and `env` throw `IllegalArgumentException` so `Path.toUri()` never contradicts the active backend target.
  - When `OpenDALFileSystemProvider.ENV_OPERATOR` is passed, the URI's `<service>` must match the operator's scheme and no URI query parameters or extra `env` entries may be combined with it.
- **Caching & closing**:
  - `FileSystems.newFileSystem(uri, env)` and `FileSystems.getFileSystem(uri)` require a root URI (empty or `/` path); `Path.of(uri)` accepts any file or directory path within an open `FileSystem`.
  - `FileSystems.newFileSystem(uri, env)` throws `FileSystemAlreadyExistsException` if an open instance already exists for that key; `getFileSystem(uri)` and `Path.of(uri)` throw `FileSystemNotFoundException` if none is open.
  - `FileSystem.close()` is idempotent, removes the instance from the provider cache, closes open readers/directory streams, **aborts** any uncommitted open write streams/channels (instead of committing partial objects), and disposes the underlying native `Operator`.

## Support Matrix

| Capability / API | Status | Notes |
| --- | --- | --- |
| `Files.newInputStream`, `Files.readAllBytes`, `Files.readString` | Supported | Streaming reads via `OperatorInputStream`. |
| `Files.newOutputStream`, `Files.write`, `Files.writeString` | Supported | Streaming writes via `OperatorOutputStream`. Supports `CREATE`, `CREATE_NEW`, `TRUNCATE_EXISTING`, `WRITE`; creating nested keys does not require pre-creating parent directories. Overwriting an existing file without `TRUNCATE_EXISTING` or `APPEND` throws `UnsupportedOperationException` to prevent silent data truncation. `CREATE_NEW` uses conditional `ifNotExists` where supported by the backend (otherwise best-effort pre-check; some backends enforce `ifNotExists` on close). |
| `StandardOpenOption.APPEND` | Backend-dependent | Supported when `Capability.writeCanAppend` is `true` (e.g. `fs`); throws `UnsupportedOperationException` otherwise (e.g. `memory`). |
| `Files.newByteChannel` (read-only) | Supported | Random-access `SeekableByteChannel` backed by reusable `OperatorReader` (supports arbitrary seeks, including beyond EOF). Captures file size at open; does not pin an immutable snapshot if the underlying object is concurrently replaced. |
| `Files.newByteChannel` (write-only) | Supported (sequential) | Streams sequentially; seeking to a different position or calling `truncate` throws `UnsupportedOperationException`. |
| `Files.newByteChannel` (`READ` + `WRITE`/`APPEND`) | Unsupported | `READ` + `WRITE` throws `UnsupportedOperationException`; `READ` + `APPEND` throws `IllegalArgumentException` per JDK spec. |
| `BasicFileAttributes` / `BasicFileAttributeView` / `OpenDALFileAttributes` | Supported (read-only) | Maps OpenDAL `Metadata` (exposing `etag`, `contentType`, `contentMd5`, `version`, `userMetadata` on `OpenDALFileAttributes`). `BasicFileAttributeView.setTimes` is a best-effort no-op on existing paths (preserving backend-managed timestamps so cross-provider `Files.move` and `COPY_ATTRIBUTES` succeed); `Files.setAttribute` throws `UnsupportedOperationException`. |
| `Files.newDirectoryStream`, `Files.list`, `Files.walk`, `Files.find` | Supported | Supports `DirectoryStream.Filter`. Currently backed by eager `Operator.list` behind an internal `OpenDALDirectoryLister` cursor boundary (also used for non-empty directory checks during delete/move); planned to switch to streaming listing once [apache/opendal#10170](https://github.com/apache/opendal/issues/10170) lands. |
| `Files.createDirectory`, `Files.createDirectories` | Supported | Requires parent directory to exist (enabling standard `Files.createDirectories` recursion). |
| `Files.delete`, `Files.deleteIfExists` | Supported | Throws `NoSuchFileException` / returns `false` if missing; throws `DirectoryNotEmptyException` on non-empty directories. |
| `Files.copy` | Supported | Uses server-side `Operator.copy` when same `FileSystem` and backend supports it; otherwise streams across backends. Supports `REPLACE_EXISTING` and best-effort `COPY_ATTRIBUTES` (including cross-provider local ↔ OpenDAL copies). |
| `Files.move` | Supported | Uses `Operator.rename` for same-FS regular files when supported; falls back to copy+delete for non-rename backends, cross-FS moves, and directory trees (deleting only copied files and empty directories). Cross-provider local ↔ OpenDAL `Files.move` works via JDK `CopyMoveHelper` with best-effort `setTimes`. `ATOMIC_MOVE` always throws `AtomicMoveNotSupportedException` because OpenDAL `rename` does not guarantee POSIX atomicity across all backends. |
| `Files.checkAccess`, `Files.isSameFile`, `FileStore`, `PathMatcher` | Supported | Supports `glob:` and `regex:` matchers. |
| Symbolic links / hard links (`createSymbolicLink`, `createLink`, `readSymbolicLink`) | Unsupported | Throws `UnsupportedOperationException`. |
| `FileChannel` (`FileLock`, `MappedByteBuffer`), `AsynchronousFileChannel` | Unsupported | Throws `UnsupportedOperationException`; use `Files.newByteChannel` instead. |
| `WatchService`, `UserPrincipalLookupService`, POSIX/DOS/ACL attribute views | Unsupported | Throws `UnsupportedOperationException` (`getFileAttributeView` returns `null` for unsupported views per JDK contract). |
| `DELETE_ON_CLOSE`, `SPARSE`, `SYNC`, `DSYNC`, creation `FileAttribute<?>...` | Unsupported | Throws `UnsupportedOperationException`. |

## Exception Mapping

All mapped `IOException` instances preserve the original `OpenDALException` as their cause (`getCause()`):

| `OpenDALException.Code` | Mapped Exception |
| --- | --- |
| `NotFound` | `NoSuchFileException` |
| `AlreadyExists` | `FileAlreadyExistsException` |
| `PermissionDenied` | `AccessDeniedException` |
| `NotADirectory` | `NotDirectoryException` |
| `IsADirectory`, `IsSameFile`, `Conflict` | `FileSystemException` |
| `ConditionNotMatch` | `FileAlreadyExistsException` (for `CREATE_NEW`), otherwise `FileSystemException` |
| `Unsupported` | `UnsupportedOperationException` |
| `Unexpected` (non-empty dir delete) | `DirectoryNotEmptyException` |
| `RateLimited`, `RangeNotSatisfied`, `ChecksumMismatch`, `ConfigInvalid`, `Unexpected` | `IOException` (`ConfigInvalid` / `Unsupported` during `newFileSystem` throw `IllegalArgumentException`) |

## Development

Build, format, test, and verify Javadoc using the included Maven Wrapper (Java 17+):

```bash
# Run unit and backend tests (memory + fs)
./mvnw test

# Apply Palantir Java code formatting
./mvnw spotless:apply

# Full verification (format check, compile with -Werror, tests, package, Javadoc)
./mvnw spotless:check verify javadoc:javadoc
```

To override the detected OpenDAL native classifier (for example on musl Linux):

```bash
./mvnw test -Dopendal.native.classifier=linux-x86_64-musl
```

## License

Licensed under the [Apache License, Version 2.0](LICENSE). See [NOTICE](NOTICE) for attribution and independent community maintenance information.
