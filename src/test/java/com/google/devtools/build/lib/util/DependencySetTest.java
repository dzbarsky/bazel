// Copyright 2014 The Bazel Authors. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//    http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
package com.google.devtools.build.lib.util;

import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.fail;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.Sets;
import com.google.devtools.build.lib.testutil.Scratch;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.protobuf.ByteString;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.Arrays;
import java.util.Collection;
import java.util.Set;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class DependencySetTest {

  private Scratch scratch = new Scratch();
  private FileSystem fileSystem = scratch.getFileSystem();
  private Path root = scratch.resolve("/");

  private DependencySet newDependencySet() {
    return new DependencySet(root);
  }

  @Test
  public void dotDParser_pathFragmentsAreRelativeToRootUnlessAbsoluteOrEscaping()
      throws Exception {
    Path execRoot = root.getRelative("execroot");
    DependencySet depset =
        new DependencySet(execRoot)
            .process(
                String.join(
                        "\n",
                        "bazel-out/k8-fastbuild/bin/pkg/_objs/foo/foo.o: \\",
                        " pkg/foo.cc pkg/../pkg2/foo.h /usr/include/stdio.h \\",
                        " ../external_repo/bar.h",
                        "")
                    .getBytes(ISO_8859_1));

    assertThat(depset.getDependencies())
        .containsExactly(
            PathFragment.create("pkg/foo.cc"),
            PathFragment.create("pkg2/foo.h"),
            PathFragment.create("/usr/include/stdio.h"),
            PathFragment.create("/external_repo/bar.h"))
        .inOrder();
  }

  @Test
  public void dotDParser_simple() throws Exception {
    PathFragment file1 = PathFragment.create("/usr/local/blah/blah/genhello/hello.cc");
    PathFragment file2 = PathFragment.create("/usr/local/blah/blah/genhello/hello.h");
    String filename = "hello.o";
    Path dotd = scratch.file("/tmp/foo.d",
        filename + ": \\",
        " " + file1 + " \\",
        " " + file2 + " ");
    DependencySet depset = newDependencySet().read(dotd);
    assertThat(depset.getDependencies()).containsExactlyElementsIn(Sets.newHashSet(file1, file2));
    assertThat(filename).isEqualTo(depset.getOutputFileName());
  }

  @Test
  public void dotDParser_simple_crlf() throws Exception {
    PathFragment file1 = PathFragment.create("/usr/local/blah/blah/genhello/hello.cc");
    PathFragment file2 = PathFragment.create("/usr/local/blah/blah/genhello/hello.h");
    String filename = "hello.o";
    Path dotd = scratch.file("/tmp/foo.d",
        filename + ": \\\r",
        " " + file1 + " \\\r",
        " " + file2 + " ");
    DependencySet depset = newDependencySet().read(dotd);
    assertThat(depset.getDependencies()).containsExactlyElementsIn(Sets.newHashSet(file1, file2));
    assertThat(filename).isEqualTo(depset.getOutputFileName());
  }

  @Test
  public void dotDParser_simple_cr() throws Exception {
    PathFragment file1 = PathFragment.create("/usr/local/blah/blah/genhello/hello.cc");
    PathFragment file2 = PathFragment.create("/usr/local/blah/blah/genhello/hello.h");
    String filename = "hello.o";
    Path dotd =
        scratch.file("/tmp/foo.d", filename + ": \\\r " + file1 + " \\\r " + file2 + " ");
    DependencySet depset = newDependencySet().read(dotd);
    assertThat(depset.getDependencies()).containsExactlyElementsIn(Sets.newHashSet(file1, file2));
    assertThat(filename).isEqualTo(depset.getOutputFileName());
  }

  @Test
  public void dotDParser_leading_crlf() throws Exception {
    PathFragment file1 = PathFragment.create("/usr/local/blah/blah/genhello/hello.cc");
    PathFragment file2 = PathFragment.create("/usr/local/blah/blah/genhello/hello.h");
    String filename = "hello.o";
    Path dotd =
        scratch.file(
            "/tmp/foo.d",
            "\r\n" + filename + ": \\\r\n " + file1 + " \\\r\n " + file2 + " ");
    DependencySet depset = newDependencySet().read(dotd);
    assertThat(depset.getDependencies()).containsExactlyElementsIn(Sets.newHashSet(file1, file2));
    assertThat(filename).isEqualTo(depset.getOutputFileName());
  }

  @Test
  public void dotDParser_oddFormatting() throws Exception {
    PathFragment file1 = PathFragment.create("/usr/local/blah/blah/genhello/hello.cc");
    PathFragment file2 = PathFragment.create("/usr/local/blah/blah/genhello/hello.h");
    PathFragment file3 = PathFragment.create("/usr/local/blah/blah/genhello/other.h");
    PathFragment file4 = PathFragment.create("/usr/local/blah/blah/genhello/onemore.h");
    String filename = "hello.o";
    Path dotd = scratch.file("/tmp/foo.d",
        filename + ": " + file1 + " \\",
        " " + file2 + "\\",
        " " + file3 + " " + file4);
    DependencySet depset = newDependencySet().read(dotd);
    assertThat(depset.getDependencies())
        .containsExactlyElementsIn(Sets.newHashSet(file1, file2, file3, file4));
    assertThat(filename).isEqualTo(depset.getOutputFileName());
  }

  @Test
  public void dotDParser_relativeFilenames() throws Exception {
    PathFragment file1 = PathFragment.create("hello.cc");
    PathFragment file2 = PathFragment.create("hello.h");
    String filename = "hello.o";
    Path dotd = scratch.file("/tmp/foo.d",
        filename + ": \\",
        " " + file1 + " \\",
        " " + file2 + " ");
    DependencySet depset = newDependencySet().read(dotd);
    assertThat(depset.getDependencies()).containsExactlyElementsIn(Sets.newHashSet(file1, file2));
    assertThat(filename).isEqualTo(depset.getOutputFileName());
  }

  @Test
  public void dotDParser_escapeDollar() throws Exception {
    Path dotd =
        scratch.file(
            "/tmp/foo.d",
            "hello.o: \\",
            " /usr/local/blah/$$blah/$$hello.cc \\",
            " /usr/local/blah/blah/hel$$$$lo.h \\",
            " /usr/local/blah/$$blah/hello.h");

    Set<PathFragment> expected =
        Sets.newHashSet(
            PathFragment.create("/usr/local/blah/$blah/$hello.cc"),
            PathFragment.create("/usr/local/blah/blah/hel$$lo.h"),
            PathFragment.create("/usr/local/blah/$blah/hello.h"));

    assertThat(newDependencySet().read(dotd).getDependencies()).containsExactlyElementsIn(expected);
  }

  @Test
  public void dotDParser_emptyFile() throws Exception {
    Path dotd = scratch.file("/tmp/empty.d");
    DependencySet depset = newDependencySet().read(dotd);
    Collection<PathFragment> headers = depset.getDependencies();
    if (!headers.isEmpty()) {
      fail("Not empty: " + headers.size() + " " + headers);
    }
    assertThat(depset.getOutputFileName()).isNull();
  }

  @Test
  public void dotDParser_multipleTargets() throws Exception {
    PathFragment file1 = PathFragment.create("/usr/local/blah/blah/genhello/hello.cc");
    PathFragment file2 = PathFragment.create("/usr/local/blah/blah/genhello/hello.h");
    Path dotd = scratch.file("/tmp/foo.d",
        "hello.o: \\",
        " " + file1,
        "hello2.o: \\",
        " " + file2);
    assertThat(newDependencySet().read(dotd).getDependencies())
        .containsExactlyElementsIn(Sets.newHashSet(file1, file2));
  }

  /*
   * Regression test: if gcc fails to execute remotely, and we retry locally, then the behavior
   * of gcc's DEPENDENCIES_OUTPUT option is to append, not overwrite, the .d file. As a result,
   * during retry, a second stanza is written to the file.
   *
   * We handle this by merging all of the stanzas.
   */
  @Test
  public void dotDParser_duplicateStanza() throws Exception {
    PathFragment file1 = PathFragment.create("/usr/local/blah/blah/genhello/hello.cc");
    PathFragment file2 = PathFragment.create("/usr/local/blah/blah/genhello/hello.h");
    PathFragment file3 = PathFragment.create("/usr/local/blah/blah/genhello/other.h");
    Path dotd = scratch.file("/tmp/foo.d",
        "hello.o: \\",
        " " + file1 + " \\",
        " " + file2 + " ",
        "hello.o: \\",
        " " + file1 + " \\",
        " " + file3 + " ");
    assertThat(newDependencySet().read(dotd).getDependencies())
        .containsExactly(file1, file1, file2, file3);
  }

  @Test
  public void dotDParser_errorOnNoTrailingNewline() throws Exception {
    Path file1 = fileSystem.getPath("/usr/local/blah/blah/genhello/hello.cc");
    Path dotd = scratch.file("/tmp/foo.d");
    FileSystemUtils.writeContent(
        dotd, ("hello.o: \\\n " + file1).getBytes(Charset.forName("UTF-8")));
    IOException e = assertThrows(IOException.class, () -> newDependencySet().read(dotd));
    assertThat(e).hasMessageThat().contains("File does not end in a newline");
  }

  /*
   * Test compatibility with --config=nvcc, which writes an extra space before the colon.
   */
  @Test
  public void dotDParser_spaceBeforeColon() throws Exception {
    PathFragment file1 = PathFragment.create("/usr/local/blah/blah/genhello/hello.cc");
    PathFragment file2 = PathFragment.create("/usr/local/blah/blah/genhello/hello.h");
    String filename = "hello.o";
    Path dotd = scratch.file("/tmp/foo.d",
        filename + " : \\",
        " " + file1 + " \\",
        " " + file2 + " ");
    DependencySet depset = newDependencySet().read(dotd);
    assertThat(depset.getDependencies()).containsExactlyElementsIn(Sets.newHashSet(file1, file2));
    assertThat(filename).isEqualTo(depset.getOutputFileName());
  }

  /*
   * Bug-for-bug compatibility with --config=msvc, which writes malformed .d files.
   */
  @Test
  public void dotDParser_missingBackslash() throws Exception {
    PathFragment file1 = PathFragment.create("/usr/local/blah/blah/genhello/hello.cc");
    PathFragment file2 = PathFragment.create("/usr/local/blah/blah/genhello/hello.h");
    String filename = "hello.o";
    Path dotd = scratch.file("/tmp/foo.d",
        filename + ": ",
        " " + file1 + " \\",
        " " + file2 + " ");
    DependencySet depset = newDependencySet().read(dotd);
    assertThat(depset.getDependencies()).isEmpty();
  }

  @Test
  public void writeSet() throws Exception {
    Path file1 = fileSystem.getPath("/usr/local/blah/blah/genhello/hello.cc");
    Path file2 = fileSystem.getPath("/usr/local/blah/blah/genhello/hello.h");
    Path file3 = fileSystem.getPath("/usr/local/blah/blah/genhello/other.h");
    String filename = "/usr/local/blah/blah/genhello/hello.o";

    DependencySet depSet1 = newDependencySet();
    depSet1.addDependencies(ImmutableList.of(file1, file2, file3));
    depSet1.setOutputFileName(filename);

    Path outfile = scratch.resolve(filename);
    Path dotd = scratch.resolve("/usr/local/blah/blah/genhello/hello.d");
    dotd.getParentDirectory().createDirectoryAndParents();
    depSet1.write(outfile, ".d");

    String dotdContents = FileSystemUtils.readContentAsLatin1(dotd);
    String expected =
        "usr/local/blah/blah/genhello/hello.o:  \\\n"
            + "  /usr/local/blah/blah/genhello/hello.cc \\\n"
            + "  /usr/local/blah/blah/genhello/hello.h \\\n"
            + "  /usr/local/blah/blah/genhello/other.h\n";
    assertThat(dotdContents).isEqualTo(expected);
    assertThat(depSet1.getOutputFileName()).isEqualTo(filename);
  }

  @Test
  public void writeReadSet() throws Exception {
    String filename = "/usr/local/blah/blah/genhello/hello.d";
    Path file1 = fileSystem.getPath("/usr/local/blah/blah/genhello/hello.cc");
    Path file2 = fileSystem.getPath("/usr/local/blah/blah/genhello/hello.h");
    Path file3 = fileSystem.getPath("/usr/local/blah/blah/genhello/other.h");
    DependencySet depSet1 = newDependencySet();
    depSet1.addDependencies(ImmutableList.of(file1, file2, file3));
    depSet1.setOutputFileName(filename);

    Path dotd = scratch.resolve(filename);
    dotd.getParentDirectory().createDirectoryAndParents();
    depSet1.write(dotd, ".d");

    DependencySet depSet2 = newDependencySet().read(dotd);
    assertThat(depSet2).isEqualTo(depSet1);
    // due to how pic.d files are written, absolute paths are changed into relatives
    assertThat("/" + depSet2.getOutputFileName()).isEqualTo(depSet1.getOutputFileName());
  }

  @Test
  public void dotDParser_byteString_singleAndMultiChunkAndNonMutatingByteArray() throws Exception {
    Path execRoot = root.getRelative("execroot");
    String dotdText =
        "hello.o : \\\r\n"
            + "  pkg/foo.cc pkg/../pkg2/foo.h pkg//dup/bar.h \\\n"
            + "  /usr/include/stdio.h ../external_repo/bar.h \\\r"
            + "  dir/my\\ file.h dir/$$foo/bar$$$$baz.h dir/lit\\slash.h \\\n"
            + "  split_\\\n"
            + "name.h\r\n"
            + "hello2.o: second/other.h\n";
    byte[] rawBytes = dotdText.getBytes(ISO_8859_1);
    byte[] rawBytesCopy = Arrays.copyOf(rawBytes, rawBytes.length);

    DependencySet fromArray = new DependencySet(execRoot).process(rawBytes);
    // process(byte[]) must not mutate the caller's array.
    assertThat(rawBytes).isEqualTo(rawBytesCopy);

    ImmutableList<PathFragment> expectedDeps =
        ImmutableList.of(
            PathFragment.create("pkg/foo.cc"),
            PathFragment.create("pkg2/foo.h"),
            PathFragment.create("pkg/dup/bar.h"),
            PathFragment.create("/usr/include/stdio.h"),
            PathFragment.create("/external_repo/bar.h"),
            PathFragment.create("dir/my file.h"),
            PathFragment.create("dir/$foo/bar$$baz.h"),
            PathFragment.create("dir/lit\\slash.h"),
            PathFragment.create("split_name.h"),
            PathFragment.create("second/other.h"));
    assertThat(fromArray.getDependencies()).containsExactlyElementsIn(expectedDeps).inOrder();
    assertThat(fromArray.getOutputFileName()).isEqualTo("hello2.o");

    // Flat single-buffer ByteString.
    ByteString flat = ByteString.copyFrom(rawBytes);
    DependencySet fromFlat = new DependencySet(execRoot).process(flat);
    assertThat(fromFlat.getDependencies()).containsExactlyElementsIn(expectedDeps).inOrder();
    assertThat(fromFlat.getOutputFileName()).isEqualTo("hello2.o");

    // Multi-chunk RopeByteString split at every possible 2-way boundary.
    for (int split = 1; split < rawBytes.length; split++) {
      ByteString chunked =
          ByteString.copyFrom(rawBytes, 0, split)
              .concat(ByteString.copyFrom(rawBytes, split, rawBytes.length - split));
      DependencySet fromChunked = new DependencySet(execRoot).process(chunked);
      assertThat(fromChunked.getDependencies()).containsExactlyElementsIn(expectedDeps).inOrder();
      assertThat(fromChunked.getOutputFileName()).isEqualTo("hello2.o");
    }

    // Extreme multi-chunk RopeByteString with 1-byte chunks (plus empty chunks interleaved)
    // to exercise every escape, colon, CRLF, and token across chunk boundaries.
    ByteString oneByteChunks = ByteString.EMPTY;
    for (int i = 0; i < rawBytes.length; i++) {
      oneByteChunks = oneByteChunks.concat(ByteString.copyFrom(rawBytes, i, 1));
    }
    DependencySet fromOneByteChunks = new DependencySet(execRoot).process(oneByteChunks);
    assertThat(fromOneByteChunks.getDependencies())
        .containsExactlyElementsIn(expectedDeps)
        .inOrder();
    assertThat(fromOneByteChunks.getOutputFileName()).isEqualTo("hello2.o");
  }

  @Test
  public void dotDParser_byteString_emptyAndMissingNewline() throws Exception {
    DependencySet empty = newDependencySet().process(ByteString.EMPTY);
    assertThat(empty.getDependencies()).isEmpty();
    assertThat(empty.getOutputFileName()).isNull();

    ByteString noNewline = ByteString.copyFromUtf8("hello.o: foo.cc");
    IOException e = assertThrows(IOException.class, () -> newDependencySet().process(noNewline));
    assertThat(e).hasMessageThat().contains("File does not end in a newline");
  }

  @Test
  public void dotDParser_pathCache_handlesNormalizedUnnormalizedAndDifferentRoots()
      throws Exception {
    Path execRoot1 = root.getRelative("execroot1");
    Path execRoot2 = root.getRelative("execroot2");
    ByteString dotd =
        ByteString.copyFromUtf8(
            "out.o: pkg/cached_header.h pkg//cached_header.h pkg/./cached_header.h "
                + "../escaped/header.h\n");

    DependencySet first = new DependencySet(execRoot1).process(dotd);
    DependencySet second = new DependencySet(execRoot2).process(dotd);

    assertThat(first.getDependencies())
        .containsExactly(
            PathFragment.create("pkg/cached_header.h"),
            PathFragment.create("pkg/cached_header.h"),
            PathFragment.create("pkg/cached_header.h"),
            PathFragment.create("/escaped/header.h"))
        .inOrder();
    assertThat(second.getDependencies())
        .containsExactly(
            PathFragment.create("pkg/cached_header.h"),
            PathFragment.create("pkg/cached_header.h"),
            PathFragment.create("pkg/cached_header.h"),
            PathFragment.create("/escaped/header.h"))
        .inOrder();

    // Uplevel path staying under different roots must resolve against each root independently.
    Path deepRoot1 = root.getRelative("a/b/root1");
    Path deepRoot2 = root.getRelative("x/y/root2");
    ByteString uplevelDotd = ByteString.copyFromUtf8("out.o: ../sibling/h.h\n");
    assertThat(new DependencySet(deepRoot1).process(uplevelDotd).getDependencies())
        .containsExactly(PathFragment.create("/a/b/sibling/h.h"));
    assertThat(new DependencySet(deepRoot2).process(uplevelDotd).getDependencies())
        .containsExactly(PathFragment.create("/x/y/sibling/h.h"));
  }
}
