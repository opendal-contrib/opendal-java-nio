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

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Parses and formats {@code opendal://[alias@]<service>[/path][?key=value&...]} URIs.
 *
 * <p>The service scheme is parsed from {@link URI#getRawAuthority()} rather than
 * {@link URI#getHost()} so OpenDAL service names containing underscores (such as {@code gcs_grpc}
 * or {@code ceph_rgw}) are accepted without loss.
 */
final class OpenDALUriSpec {
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private OpenDALUriSpec() {}

    record FileSystemKey(String service, String alias, Map<String, String> queryParams) {
        FileSystemKey {
            Objects.requireNonNull(service, "service");
            queryParams = Collections.unmodifiableMap(new TreeMap<>(queryParams));
        }

        String rawAuthority() {
            if (alias == null || alias.isEmpty()) {
                return service;
            }
            return percentEncode(alias, false) + "@" + service;
        }

        String canonicalRawQuery() {
            if (queryParams.isEmpty()) {
                return null;
            }
            StringBuilder sb = new StringBuilder();
            boolean first = true;
            for (Map.Entry<String, String> entry : queryParams.entrySet()) {
                if (!first) {
                    sb.append('&');
                }
                first = false;
                sb.append(percentEncode(entry.getKey(), false));
                sb.append('=');
                sb.append(percentEncode(entry.getValue(), false));
            }
            return sb.toString();
        }

        URI toUri(String normalizedAbsolutePath) {
            StringBuilder sb = new StringBuilder();
            sb.append(OpenDALFileSystemProvider.SCHEME).append("://").append(rawAuthority());
            sb.append(encodeAbsolutePath(normalizedAbsolutePath));
            String query = canonicalRawQuery();
            if (query != null) {
                sb.append('?').append(query);
            }
            return URI.create(sb.toString());
        }
    }

    record ParsedUri(FileSystemKey key, String path) {}

    static ParsedUri parse(URI uri, boolean requireRootPath) {
        Objects.requireNonNull(uri, "uri");
        if (!uri.isAbsolute()) {
            throw new IllegalArgumentException("URI must be absolute: " + uri);
        }
        if (uri.isOpaque()) {
            throw new IllegalArgumentException("URI must be hierarchical (opendal://<service>/...): " + uri);
        }
        String scheme = uri.getScheme();
        if (scheme == null || !scheme.equalsIgnoreCase(OpenDALFileSystemProvider.SCHEME)) {
            throw new IllegalArgumentException("URI scheme must be '" + OpenDALFileSystemProvider.SCHEME + "': " + uri);
        }
        if (uri.getRawFragment() != null) {
            throw new IllegalArgumentException("URI fragment is not supported: " + uri);
        }

        String rawAuthority = uri.getRawAuthority();
        if (rawAuthority == null || rawAuthority.isEmpty()) {
            throw new IllegalArgumentException(
                    "URI authority must specify an OpenDAL service scheme (e.g. opendal://memory/): " + uri);
        }

        String alias = null;
        String rawService = rawAuthority;
        int atIndex = rawAuthority.indexOf('@');
        if (atIndex >= 0) {
            if (rawAuthority.indexOf('@', atIndex + 1) >= 0) {
                throw new IllegalArgumentException("Invalid URI authority (multiple '@'): " + uri);
            }
            String rawAlias = rawAuthority.substring(0, atIndex);
            if (rawAlias.isEmpty()) {
                throw new IllegalArgumentException("Empty instance alias before '@' in URI authority: " + uri);
            }
            alias = percentDecode(rawAlias);
            rawService = rawAuthority.substring(atIndex + 1);
        }

        if (rawService.contains(":")) {
            throw new IllegalArgumentException(
                    "Port is not supported in URI authority; pass endpoint as a query or env property instead: " + uri);
        }
        String service = percentDecode(rawService).toLowerCase(Locale.ROOT);
        if (!isValidServiceName(service)) {
            throw new IllegalArgumentException("Invalid OpenDAL service scheme '" + service + "' in URI: " + uri);
        }

        String rawPath = uri.getRawPath();
        String decodedPath = (rawPath == null || rawPath.isEmpty()) ? "/" : percentDecode(rawPath);
        if (decodedPath.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("URI path must not contain NUL characters: " + uri);
        }
        if (requireRootPath && !"/".equals(decodedPath)) {
            throw new IllegalArgumentException("FileSystem URI path must be empty or '/': " + uri);
        }

        Map<String, String> queryParams = parseRawQuery(uri.getRawQuery());
        return new ParsedUri(new FileSystemKey(service, alias, queryParams), decodedPath);
    }

    private static boolean isValidServiceName(String service) {
        if (service.isEmpty()) {
            return false;
        }
        for (int i = 0; i < service.length(); i++) {
            char c = service.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    static Map<String, String> parseRawQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, String> params = new TreeMap<>();
        int start = 0;
        while (start <= rawQuery.length()) {
            int amp = rawQuery.indexOf('&', start);
            String pair = (amp < 0) ? rawQuery.substring(start) : rawQuery.substring(start, amp);
            if (!pair.isEmpty()) {
                int eq = pair.indexOf('=');
                final String rawKey;
                final String rawValue;
                if (eq < 0) {
                    rawKey = pair;
                    rawValue = "";
                } else {
                    rawKey = pair.substring(0, eq);
                    rawValue = pair.substring(eq + 1);
                }
                String key = percentDecode(rawKey);
                if (key.isEmpty()) {
                    throw new IllegalArgumentException("Empty query parameter key in URI query: " + rawQuery);
                }
                if (params.containsKey(key)) {
                    throw new IllegalArgumentException("Duplicate query parameter '" + key + "' in URI query");
                }
                params.put(key, percentDecode(rawValue));
            }
            if (amp < 0) {
                break;
            }
            start = amp + 1;
        }
        return params;
    }

    private static String encodeAbsolutePath(String path) {
        if (path == null || path.isEmpty() || "/".equals(path)) {
            return "/";
        }
        StringBuilder sb = new StringBuilder(path.length() + 16);
        int start = path.startsWith("/") ? 1 : 0;
        while (start <= path.length()) {
            int slash = path.indexOf('/', start);
            String segment = (slash < 0) ? path.substring(start) : path.substring(start, slash);
            if (!segment.isEmpty()) {
                sb.append('/').append(percentEncode(segment, true));
            }
            if (slash < 0) {
                break;
            }
            start = slash + 1;
        }
        return sb.length() == 0 ? "/" : sb.toString();
    }

    /**
     * Percent-decodes RFC 3986 escape sequences using UTF-8 without turning {@code '+'} into space.
     */
    static String percentDecode(String input) {
        int pct = input.indexOf('%');
        if (pct < 0) {
            return input;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(input.length());
        int len = input.length();
        int i = 0;
        while (i < len) {
            int nextPct = input.indexOf('%', i);
            int runEnd = (nextPct < 0) ? len : nextPct;
            if (runEnd > i) {
                byte[] utf8 = input.substring(i, runEnd).getBytes(StandardCharsets.UTF_8);
                out.write(utf8, 0, utf8.length);
            }
            if (nextPct < 0) {
                break;
            }
            if (nextPct + 2 >= len) {
                throw new IllegalArgumentException("Incomplete percent-encoding in URI component: " + input);
            }
            int hi = Character.digit(input.charAt(nextPct + 1), 16);
            int lo = Character.digit(input.charAt(nextPct + 2), 16);
            if (hi < 0 || lo < 0) {
                throw new IllegalArgumentException("Invalid percent-encoding in URI component: " + input);
            }
            out.write((hi << 4) | lo);
            i = nextPct + 3;
        }
        try {
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(out.toByteArray()))
                    .toString();
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException("Malformed UTF-8 percent-encoding in URI component: " + input, ex);
        }
    }

    static String percentEncode(String input, boolean pathSegment) {
        byte[] bytes = input.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(bytes.length + 8);
        for (byte b : bytes) {
            int unsigned = b & 0xFF;
            if (isUnreserved(unsigned) || (pathSegment && isPathSegmentSafe(unsigned))) {
                sb.append((char) unsigned);
            } else {
                sb.append('%').append(HEX[(unsigned >>> 4) & 0x0F]).append(HEX[unsigned & 0x0F]);
            }
        }
        return sb.toString();
    }

    private static boolean isUnreserved(int b) {
        return (b >= 'A' && b <= 'Z')
                || (b >= 'a' && b <= 'z')
                || (b >= '0' && b <= '9')
                || b == '-'
                || b == '.'
                || b == '_'
                || b == '~';
    }

    private static boolean isPathSegmentSafe(int b) {
        return b == ':' || b == '@' || b == '!' || b == '$' || b == '&' || b == '\'' || b == '(' || b == ')' || b == '*'
                || b == '+' || b == ',' || b == ';' || b == '=';
    }
}
