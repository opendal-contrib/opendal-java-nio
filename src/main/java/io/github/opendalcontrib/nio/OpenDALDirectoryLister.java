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
import org.apache.opendal.Entry;
import org.apache.opendal.Operator;

/**
 * Internal boundary for listing direct children of a directory.
 *
 * <p>OpenDAL Java 0.51.0 only exposes eager {@link Operator#list(String, org.apache.opendal.ListOptions)}.
 * Isolating directory listing behind this closeable cursor interface allows swapping in a
 * streaming native lister cleanly once upstream
 * <a href="https://github.com/apache/opendal/issues/10170">apache/opendal#10170</a> lands.
 */
interface OpenDALDirectoryLister {
    ListingCursor open(Operator operator, String dirKey, String displayPath) throws IOException;

    interface ListingCursor extends AutoCloseable {
        boolean hasNext() throws IOException;

        Entry next() throws IOException;

        @Override
        void close() throws IOException;
    }
}
