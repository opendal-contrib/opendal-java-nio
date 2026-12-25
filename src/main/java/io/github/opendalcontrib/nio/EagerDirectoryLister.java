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
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import org.apache.opendal.Entry;
import org.apache.opendal.ListOptions;
import org.apache.opendal.OpenDALException;
import org.apache.opendal.Operator;

/**
 * Eager {@link OpenDALDirectoryLister} implementation backed by
 * {@link Operator#list(String, ListOptions)} with {@code recursive = false}.
 */
final class EagerDirectoryLister implements OpenDALDirectoryLister {
    static final EagerDirectoryLister INSTANCE = new EagerDirectoryLister();
    private static final ListOptions NON_RECURSIVE =
            ListOptions.builder().recursive(false).build();

    private EagerDirectoryLister() {}

    @Override
    public ListingCursor open(Operator operator, String dirKey, String displayPath) throws IOException {
        final List<Entry> entries;
        try {
            entries = operator.list(dirKey, NON_RECURSIVE);
        } catch (OpenDALException ex) {
            throw OpenDALExceptionMapper.map(ex, displayPath, null);
        }
        Iterator<Entry> iterator = entries.iterator();
        return new ListingCursor() {
            private volatile boolean closed;

            @Override
            public boolean hasNext() {
                return !closed && iterator.hasNext();
            }

            @Override
            public Entry next() {
                if (closed || !iterator.hasNext()) {
                    throw new NoSuchElementException();
                }
                return iterator.next();
            }

            @Override
            public void close() {
                closed = true;
            }
        };
    }
}
