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

/**
 * Community-maintained unofficial JDK NIO.2 {@link java.nio.file.spi.FileSystemProvider}
 * implementation backed by Apache OpenDAL.
 *
 * <p>The provider registers under the {@code opendal} URI scheme:
 * <pre>{@code
 * opendal://[alias@]<service>[/path][?key=value&...]
 * }</pre>
 *
 * <p>For example:
 * <pre>{@code
 * URI uri = URI.create("opendal://s3?bucket=my-bucket&region=us-east-1");
 * Map<String, Object> env = Map.of(
 *     "access_key_id", "...",
 *     "secret_access_key", "...");
 * try (FileSystem fs = FileSystems.newFileSystem(uri, env)) {
 *     Path file = fs.getPath("/data/hello.txt");
 *     Files.writeString(file, "hello");
 * }
 * }</pre>
 */
package io.github.opendalcontrib.nio;
