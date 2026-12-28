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

import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * {@link PathMatcher} implementation supporting standard {@code glob:} and {@code regex:}
 * syntaxes over POSIX-style {@link OpenDALPath} strings.
 */
final class OpenDALPathMatcher implements PathMatcher {
    private static final String REGEX_META = ".^$+{[]|()*?";
    private final Pattern pattern;

    private OpenDALPathMatcher(Pattern pattern) {
        this.pattern = pattern;
    }

    static PathMatcher compile(String syntaxAndPattern) {
        Objects.requireNonNull(syntaxAndPattern, "syntaxAndPattern");
        int colon = syntaxAndPattern.indexOf(':');
        if (colon <= 0) {
            throw new IllegalArgumentException(
                    "Invalid syntaxAndPattern (expected 'glob:<pattern>' or 'regex:<pattern>'): " + syntaxAndPattern);
        }
        String syntax = syntaxAndPattern.substring(0, colon);
        String expr = syntaxAndPattern.substring(colon + 1);
        if ("glob".equalsIgnoreCase(syntax)) {
            return new OpenDALPathMatcher(Pattern.compile(toRegexFromGlob(expr), Pattern.DOTALL));
        }
        if ("regex".equalsIgnoreCase(syntax)) {
            return new OpenDALPathMatcher(Pattern.compile(expr));
        }
        throw new UnsupportedOperationException("Unsupported PathMatcher syntax: " + syntax);
    }

    @Override
    public boolean matches(Path path) {
        Objects.requireNonNull(path, "path");
        return pattern.matcher(path.toString()).matches();
    }

    static String toRegexFromGlob(String glob) {
        StringBuilder regex = new StringBuilder("^");
        boolean inGroup = false;
        int i = 0;
        int len = glob.length();
        while (i < len) {
            char c = glob.charAt(i++);
            switch (c) {
                case '\\':
                    if (i == len) {
                        throw new PatternSyntaxException("No character to escape", glob, i - 1);
                    }
                    char next = glob.charAt(i++);
                    if (isRegexMeta(next) || next == '\\') {
                        regex.append('\\');
                    }
                    regex.append(next);
                    break;
                case '/':
                    regex.append('/');
                    break;
                case '[':
                    regex.append("[[^/]&&[");
                    if (i < len && glob.charAt(i) == '^') {
                        regex.append("\\^");
                        i++;
                    } else {
                        if (i < len && glob.charAt(i) == '!') {
                            regex.append('^');
                            i++;
                        }
                        if (i < len && glob.charAt(i) == '-') {
                            regex.append('-');
                            i++;
                        }
                    }
                    boolean hasRangeStart = false;
                    char last = 0;
                    boolean closed = false;
                    while (i < len) {
                        c = glob.charAt(i++);
                        if (c == ']') {
                            closed = true;
                            break;
                        }
                        if (c == '/') {
                            throw new PatternSyntaxException(
                                    "Explicit '/' not allowed in character class", glob, i - 1);
                        }
                        if (c == '\\' || c == '[' || (c == '&' && i < len && glob.charAt(i) == '&')) {
                            regex.append('\\');
                        }
                        regex.append(c);
                        if (c == '-') {
                            if (!hasRangeStart) {
                                throw new PatternSyntaxException("Invalid range", glob, i - 1);
                            }
                            if (i >= len || (c = glob.charAt(i++)) == ']') {
                                closed = (c == ']');
                                break;
                            }
                            if (c == '/') {
                                throw new PatternSyntaxException(
                                        "Explicit '/' not allowed in character class", glob, i - 1);
                            }
                            if (c < last) {
                                throw new PatternSyntaxException("Invalid range", glob, i - 3);
                            }
                            if (c == '\\' || c == '[' || (c == '&' && i < len && glob.charAt(i) == '&')) {
                                regex.append('\\');
                            }
                            regex.append(c);
                            hasRangeStart = false;
                        } else {
                            hasRangeStart = true;
                            last = c;
                        }
                    }
                    if (!closed) {
                        throw new PatternSyntaxException("Missing ']'", glob, len - 1);
                    }
                    regex.append("]]");
                    break;
                case '{':
                    if (inGroup) {
                        throw new PatternSyntaxException("Cannot nest groups", glob, i - 1);
                    }
                    regex.append("(?:(?:");
                    inGroup = true;
                    break;
                case '}':
                    if (inGroup) {
                        regex.append("))");
                        inGroup = false;
                    } else {
                        regex.append('}');
                    }
                    break;
                case ',':
                    if (inGroup) {
                        regex.append(")|(?:");
                    } else {
                        regex.append(',');
                    }
                    break;
                case '*':
                    if (i < len && glob.charAt(i) == '*') {
                        regex.append(".*");
                        i++;
                    } else {
                        regex.append("[^/]*");
                    }
                    break;
                case '?':
                    regex.append("[^/]");
                    break;
                default:
                    if (isRegexMeta(c)) {
                        regex.append('\\');
                    }
                    regex.append(c);
                    break;
            }
        }
        if (inGroup) {
            throw new PatternSyntaxException("Missing '}'", glob, len - 1);
        }
        return regex.append('$').toString();
    }

    private static boolean isRegexMeta(char c) {
        return REGEX_META.indexOf(c) >= 0;
    }
}
