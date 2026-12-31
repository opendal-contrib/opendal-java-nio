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
import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.Paths;
import java.nio.file.ProviderMismatchException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OpenDALPathTest {
    private FileSystem fs;
    private FileSystem otherFs;

    @BeforeEach
    void setUp() throws IOException {
        String id = UUID.randomUUID().toString();
        fs = FileSystems.newFileSystem(URI.create("opendal://path1-" + id + "@memory?root=/r1"), Map.of());
        otherFs = FileSystems.newFileSystem(URI.create("opendal://path2-" + id + "@memory?root=/r2"), Map.of());
    }

    @AfterEach
    void tearDown() throws IOException {
        if (fs != null) {
            fs.close();
        }
        if (otherFs != null) {
            otherFs.close();
        }
    }

    @Test
    void rootAndEmptyPathSemantics() {
        Path root = fs.getPath("/");
        assertThat(root.isAbsolute()).isTrue();
        assertThat(root.getRoot()).isEqualTo(root);
        assertThat(root.getParent()).isNull();
        assertThat(root.getFileName()).isNull();
        assertThat(root.getNameCount()).isZero();
        assertThat(root.toString()).isEqualTo("/");
        assertThat(root.normalize()).isEqualTo(root);
        assertThat(root.toAbsolutePath()).isEqualTo(root);

        Path empty = fs.getPath("");
        assertThat(empty.isAbsolute()).isFalse();
        assertThat(empty.getRoot()).isNull();
        assertThat(empty.getParent()).isNull();
        assertThat(empty.getFileName()).isEqualTo(empty);
        assertThat(empty.getNameCount()).isEqualTo(1);
        assertThat(empty.getName(0)).isEqualTo(empty);
        assertThat(empty.toString()).isEmpty();
        assertThat(empty.normalize()).isEqualTo(empty);
        assertThat(empty.toAbsolutePath()).isEqualTo(root);
    }

    @Test
    void slashCollapsingAndVarargs() {
        assertThat(fs.getPath("///a//b///c/").toString()).isEqualTo("/a/b/c");
        assertThat(fs.getPath("/a", "b", "c").toString()).isEqualTo("/a/b/c");
        assertThat(fs.getPath("/a", "", "b/", "/c").toString()).isEqualTo("/a/b/c");
        assertThat(fs.getPath("a/b/").toString()).isEqualTo("a/b");
        assertThatThrownBy(() -> fs.getPath("/bad\0path")).isInstanceOf(InvalidPathException.class);
    }

    @Test
    void componentsParentFileNameSubpathAndIterator() {
        Path abs = fs.getPath("/a/b/c");
        assertThat(abs.getNameCount()).isEqualTo(3);
        assertThat(abs.getName(0).toString()).isEqualTo("a");
        assertThat(abs.getName(2).toString()).isEqualTo("c");
        assertThat(abs.getFileName().toString()).isEqualTo("c");
        assertThat(abs.getParent().toString()).isEqualTo("/a/b");
        assertThat(abs.getParent().getParent().toString()).isEqualTo("/a");
        assertThat(abs.getParent().getParent().getParent().toString()).isEqualTo("/");
        assertThat(abs.subpath(0, 2).toString()).isEqualTo("a/b");
        assertThat(abs.subpath(1, 3).isAbsolute()).isFalse();

        List<String> iterated = new ArrayList<>();
        abs.iterator().forEachRemaining(p -> iterated.add(p.toString()));
        assertThat(iterated).containsExactly("a", "b", "c");

        assertThat(fs.getPath("single").getParent()).isNull();
        assertThatThrownBy(() -> abs.getName(-1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> abs.getName(3)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> abs.subpath(1, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> abs.subpath(0, 4)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void normalizeSemantics() {
        assertThat(fs.getPath("/a/./b/../c").normalize().toString()).isEqualTo("/a/c");
        assertThat(fs.getPath("/..").normalize().toString()).isEqualTo("/");
        assertThat(fs.getPath("/a/../../b").normalize().toString()).isEqualTo("/b");
        assertThat(fs.getPath("../a/./b/..").normalize().toString()).isEqualTo("../a");
        assertThat(fs.getPath("a/..").normalize().toString()).isEmpty();
        assertThat(fs.getPath(".").normalize().toString()).isEmpty();
        assertThat(fs.getPath("./a").normalize().toString()).isEqualTo("a");
    }

    @Test
    void resolveAndResolveSibling() {
        assertThat(fs.getPath("/a/b").resolve("c/d").toString()).isEqualTo("/a/b/c/d");
        assertThat(fs.getPath("/a/b").resolve("/x/y").toString()).isEqualTo("/x/y");
        assertThat(fs.getPath("/a/b").resolve("").toString()).isEqualTo("/a/b");
        assertThat(fs.getPath("").resolve("a").toString()).isEqualTo("a");
        assertThat(fs.getPath("/a/b").resolveSibling("c").toString()).isEqualTo("/a/c");
        assertThat(fs.getPath("a").resolveSibling("c").toString()).isEqualTo("c");
        assertThat(fs.getPath("/").resolveSibling("c").toString()).isEqualTo("c");

        assertThatThrownBy(() -> fs.getPath("/a").resolve(otherFs.getPath("b")))
                .isInstanceOf(ProviderMismatchException.class);
    }

    @Test
    void relativizeSemantics() {
        assertThat(fs.getPath("/a/b").relativize(fs.getPath("/a/b/c/d")).toString())
                .isEqualTo("c/d");
        assertThat(fs.getPath("/a/b").relativize(fs.getPath("/a/b")).toString()).isEmpty();
        assertThat(fs.getPath("/a/b").relativize(fs.getPath("/c/d")).toString()).isEqualTo("../../c/d");
        assertThat(fs.getPath("a/b").relativize(fs.getPath("a/c")).toString()).isEqualTo("../c");
        assertThat(fs.getPath("/").relativize(fs.getPath("/a/b")).toString()).isEqualTo("a/b");
        assertThat(fs.getPath("/a/./b").relativize(fs.getPath("/a/c")).toString())
                .isEqualTo("../c");
        assertThat(fs.getPath("/a/b/..").relativize(fs.getPath("/a/c")).toString())
                .isEqualTo("c");
        assertThat(fs.getPath("..").relativize(fs.getPath("../a")).toString()).isEqualTo("a");
        assertThat(fs.getPath("..").relativize(fs.getPath("..")).toString()).isEmpty();

        assertThatThrownBy(() -> fs.getPath("/a").relativize(fs.getPath("a")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fs.getPath("..").relativize(fs.getPath("a")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fs.getPath("../..").relativize(fs.getPath("../a")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void startsWithAndEndsWith() {
        Path p = fs.getPath("/a/b/c");
        assertThat(p.startsWith(fs.getPath("/"))).isTrue();
        assertThat(p.startsWith(fs.getPath("/a"))).isTrue();
        assertThat(p.startsWith(fs.getPath("/a/b"))).isTrue();
        assertThat(p.startsWith(fs.getPath("/a/b/c"))).isTrue();
        assertThat(p.startsWith(fs.getPath("/a/bc"))).isFalse();
        assertThat(p.startsWith(fs.getPath("a"))).isFalse();
        assertThat(p.startsWith(otherFs.getPath("/a"))).isFalse();

        assertThat(p.endsWith(fs.getPath("c"))).isTrue();
        assertThat(p.endsWith(fs.getPath("b/c"))).isTrue();
        assertThat(p.endsWith(fs.getPath("/a/b/c"))).isTrue();
        assertThat(p.endsWith(fs.getPath("/c"))).isFalse();
        assertThat(p.endsWith(fs.getPath("bc"))).isFalse();
        assertThat(p.endsWith(otherFs.getPath("c"))).isFalse();
    }

    @Test
    void toUriRoundTripAndSpecialCharacters() {
        Path p = fs.getPath("/dir/hello world+100%25/文件.parquet");
        URI uri = p.toUri();
        assertThat(uri.getScheme()).isEqualTo("opendal");
        assertThat(uri.getRawQuery()).isEqualTo("root=%2Fr1");

        Path roundTripped = Paths.get(uri);
        assertThat(roundTripped).isEqualTo(p);
        assertThat(roundTripped.getFileSystem()).isSameAs(fs);

        Path relative = fs.getPath("sub/./file.txt");
        assertThat(Paths.get(relative.toUri())).isEqualTo(fs.getPath("/sub/file.txt"));

        // Non-BMP Unicode (surrogate pair) combined with %20 in the same URI segment
        String decoded = OpenDALUriSpec.percentDecode("/\uD83D\uDE80%20launch.txt");
        assertThat(decoded).isEqualTo("/\uD83D\uDE80 launch.txt");
    }

    @Test
    void compareToConsistentWithEqualsAcrossFileSystems() {
        Path p1 = fs.getPath("/same");
        Path p2 = otherFs.getPath("/same");
        assertThat(p1).isNotEqualTo(p2);
        assertThat(p1.compareTo(p2)).isNotZero();
        assertThat(Integer.signum(p1.compareTo(p2))).isEqualTo(-Integer.signum(p2.compareTo(p1)));

        var set = new java.util.TreeSet<Path>();
        set.add(p1);
        set.add(p2);
        assertThat(set).containsExactlyInAnyOrder(p1, p2);
        assertThatThrownBy(() -> p1.compareTo(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void toRealPathAndUnsupportedPathOperations() throws IOException {
        Path p = fs.getPath("/dir/../hello.txt");
        assertThatThrownBy(p::toRealPath).isInstanceOf(NoSuchFileException.class);

        Files.writeString(fs.getPath("/hello.txt"), "hi");
        assertThat(p.toRealPath()).isEqualTo(fs.getPath("/hello.txt"));

        assertThatThrownBy(p::toFile).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> p.register(null)).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void pathMatcherGlobAndRegex() {
        PathMatcher glob = fs.getPathMatcher("glob:/data/**/*.parquet");
        assertThat(glob.matches(fs.getPath("/data/2026/12/part-0.parquet"))).isTrue();
        assertThat(glob.matches(fs.getPath("/data/2026/12/part-0.csv"))).isFalse();

        PathMatcher singleStar = fs.getPathMatcher("glob:/data/*.{txt,md}");
        assertThat(singleStar.matches(fs.getPath("/data/readme.md"))).isTrue();
        assertThat(singleStar.matches(fs.getPath("/data/a/readme.md"))).isFalse();

        PathMatcher charClass = fs.getPathMatcher("glob:/part-[0-9]?.bin");
        assertThat(charClass.matches(fs.getPath("/part-4a.bin"))).isTrue();
        assertThat(charClass.matches(fs.getPath("/part-xa.bin"))).isFalse();

        // Range endpoint escaping for '[' and '\'
        PathMatcher escapedRangeEnd = fs.getPathMatcher("glob:/[A-\\].txt");
        assertThat(escapedRangeEnd.matches(fs.getPath("/[.txt"))).isTrue();
        assertThat(escapedRangeEnd.matches(fs.getPath("/\\.txt"))).isTrue();

        // Escaped glob wildcards match literal '*' and '?', and '**' matches newlines
        PathMatcher escapedStar = fs.getPathMatcher("glob:/file\\*.txt");
        assertThat(escapedStar.matches(fs.getPath("/file*.txt"))).isTrue();
        assertThat(escapedStar.matches(fs.getPath("/fileeee.txt"))).isFalse();

        PathMatcher escapedQuestion = fs.getPathMatcher("glob:/file\\?.txt");
        assertThat(escapedQuestion.matches(fs.getPath("/file?.txt"))).isTrue();
        assertThat(escapedQuestion.matches(fs.getPath("/filea.txt"))).isFalse();

        PathMatcher newlineGlob = fs.getPathMatcher("glob:/logs/**");
        assertThat(newlineGlob.matches(fs.getPath("/logs/line1\nline2.log"))).isTrue();

        PathMatcher regex = fs.getPathMatcher("regex:/logs/\\d{4}-\\d{2}\\.log");
        assertThat(regex.matches(fs.getPath("/logs/2026-12.log"))).isTrue();
        assertThat(regex.matches(fs.getPath("/logs/abcd-ef.log"))).isFalse();

        assertThatThrownBy(() -> fs.getPathMatcher("invalid")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fs.getPathMatcher("ant:**/*.java")).isInstanceOf(UnsupportedOperationException.class);
    }
}
