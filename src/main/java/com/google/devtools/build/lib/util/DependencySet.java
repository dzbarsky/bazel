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

import static java.nio.charset.StandardCharsets.ISO_8859_1;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Ascii;
import com.google.common.base.Preconditions;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.protobuf.ByteString;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.Nullable;

/**
 * Representation of a set of file dependencies for a given output file. There are generally one
 * input dependency and a bunch of include dependencies. The files are stored as {@code Path}s and
 * may be relative or absolute.
 *
 * <p>The serialized format read and written is equivalent and compatible with the ".d" file
 * produced by the -MM for a given out (.o) file.
 *
 * <p>The file format looks like:
 *
 * <pre>
 * {outfile}:  \
 *  {infile} \
 *   {include} \
 *   ... \
 *   {include}
 * </pre>
 *
 * @see "http://gcc.gnu.org/onlinedocs/gcc-4.2.1/gcc/Preprocessor-Options.html#Preprocessor-Options"
 */
public final class DependencySet {

  // Bounded 2-way set-associative cache of already-normalized, non-uplevel PathFragments on Unix.
  // Header paths repeat heavily across C++ .d files in a build; matching directly against raw
  // ISO-8859-1 bytes avoids allocating intermediate Strings and PathFragments on cache hits.
  private static final int PATH_CACHE_BUCKETS = 1 << 13; // 8,192 buckets x 2 ways = 16,384 slots
  private static final int PATH_CACHE_BUCKET_MASK = PATH_CACHE_BUCKETS - 1;
  private static final int MAX_CACHED_PATH_LENGTH = 512;
  private static final AtomicReferenceArray<PathFragment> PATH_CACHE =
      new AtomicReferenceArray<>(PATH_CACHE_BUCKETS * 2);

  /**
   * The dependent files that this DependencySet embodies, in the order in which they were added.
   * Relative paths are relative to {@link #root}.
   *
   * <p>These are deliberately not stored as {@link Path}s: almost all dependencies in a .d file are
   * relative, and turning each of them into an absolute {@link Path} only for the consumer to make
   * it relative again is a measurable cost in large C++ builds.
   */
  private final ArrayList<PathFragment> dependencies = new ArrayList<>();

  private final Path root;
  private String outputFileName;

  /** Get output file name for which dependencies are included in this DependencySet. */
  public String getOutputFileName() {
    return outputFileName;
  }

  public void setOutputFileName(String outputFileName) {
    this.outputFileName = outputFileName;
  }

  /** Constructs a new empty DependencySet instance. */
  public DependencySet(Path root) {
    this.root = root;
  }

  /**
   * Gets an unmodifiable view of the dependencies of this DependencySet instance. A dependency is
   * relative to the root of this DependencySet if and only if its {@link PathFragment} is relative.
   * Relative dependencies never start with an uplevel reference.
   */
  public Collection<PathFragment> getDependencies() {
    return Collections.unmodifiableCollection(dependencies);
  }

  /**
   * Adds a given collection of dependencies in Path form to this DependencySet instance. Paths are
   * converted to root-relative
   */
  @VisibleForTesting // only called from DependencySetTest
  public void addDependencies(Collection<Path> deps) {
    for (Path d : deps) {
      Preconditions.checkArgument(d.startsWith(root));
      dependencies.add(d.asFragment());
    }
  }

  /** Adds a given dependency to this DependencySet instance. */
  private void addDependency(String dep) {
    PathFragment depPath = PathFragment.create(translatePath(dep));
    if (depPath.containsUplevelReferences()) {
      // The path may escape the root, so resolve it against the root.
      depPath = root.asFragment().getRelative(depPath);
    }
    dependencies.add(depPath);
  }

  private void addDependencyFromBytes(byte[] bytes, int start, int len) {
    if (OS.getCurrent() != OS.WINDOWS && len <= MAX_CACHED_PATH_LENGTH) {
      int hash = hashBytes(bytes, start, len);
      int base = (hash & PATH_CACHE_BUCKET_MASK) << 1;
      PathFragment c0 = PATH_CACHE.getAcquire(base);
      if (c0 != null && matchesIso88591(c0.getPathString(), bytes, start, len)) {
        dependencies.add(c0);
        return;
      }
      PathFragment c1 = PATH_CACHE.getAcquire(base + 1);
      if (c1 != null && matchesIso88591(c1.getPathString(), bytes, start, len)) {
        dependencies.add(c1);
        return;
      }
      String dep = new String(bytes, start, len, ISO_8859_1);
      PathFragment depPath = PathFragment.create(dep);
      if (depPath.containsUplevelReferences()) {
        depPath = root.asFragment().getRelative(depPath);
      } else if (depPath.getPathString().equals(dep)) {
        cachePathFragment(base, hash, c0, c1, depPath);
      }
      dependencies.add(depPath);
      return;
    }
    addDependency(new String(bytes, start, len, ISO_8859_1));
  }

  @Nullable
  private byte[] addDependencyFromByteBuffer(
      ByteBuffer buf, int start, int len, @Nullable byte[] scratch) {
    if (OS.getCurrent() != OS.WINDOWS && len <= MAX_CACHED_PATH_LENGTH) {
      int hash = hashByteBuffer(buf, start, len);
      int base = (hash & PATH_CACHE_BUCKET_MASK) << 1;
      PathFragment c0 = PATH_CACHE.getAcquire(base);
      if (c0 != null && matchesIso88591(c0.getPathString(), buf, start, len)) {
        dependencies.add(c0);
        return scratch;
      }
      PathFragment c1 = PATH_CACHE.getAcquire(base + 1);
      if (c1 != null && matchesIso88591(c1.getPathString(), buf, start, len)) {
        dependencies.add(c1);
        return scratch;
      }
      scratch = ensureScratchCapacityForOverwrite(scratch, len);
      buf.get(start, scratch, 0, len);
      String dep = new String(scratch, 0, len, ISO_8859_1);
      PathFragment depPath = PathFragment.create(dep);
      if (depPath.containsUplevelReferences()) {
        depPath = root.asFragment().getRelative(depPath);
      } else if (depPath.getPathString().equals(dep)) {
        cachePathFragment(base, hash, c0, c1, depPath);
      }
      dependencies.add(depPath);
      return scratch;
    }
    scratch = ensureScratchCapacityForOverwrite(scratch, len);
    buf.get(start, scratch, 0, len);
    addDependency(new String(scratch, 0, len, ISO_8859_1));
    return scratch;
  }

  private static void cachePathFragment(
      int base, int hash, @Nullable PathFragment c0, @Nullable PathFragment c1, PathFragment val) {
    if (c0 == null) {
      PATH_CACHE.setRelease(base, val);
    } else if (c1 == null) {
      PATH_CACHE.setRelease(base + 1, val);
    } else {
      PATH_CACHE.setRelease(base + ((hash >>> 13) & 1), val);
    }
  }

  private static int hashBytes(byte[] bytes, int start, int len) {
    int h = 0;
    for (int i = 0; i < len; i++) {
      h = 31 * h + (bytes[start + i] & 0xFF);
    }
    return mixHash(h);
  }

  private static int hashByteBuffer(ByteBuffer buf, int start, int len) {
    int h = 0;
    for (int i = 0; i < len; i++) {
      h = 31 * h + (buf.get(start + i) & 0xFF);
    }
    return mixHash(h);
  }

  private static int mixHash(int h) {
    h ^= (h >>> 16);
    h *= 0x7feb352d;
    h ^= (h >>> 15);
    return h;
  }

  private static boolean matchesIso88591(String s, byte[] bytes, int start, int len) {
    if (s.length() != len) {
      return false;
    }
    for (int i = 0; i < len; i++) {
      if (s.charAt(i) != (bytes[start + i] & 0xFF)) {
        return false;
      }
    }
    return true;
  }

  private static boolean matchesIso88591(String s, ByteBuffer buf, int start, int len) {
    if (s.length() != len) {
      return false;
    }
    for (int i = 0; i < len; i++) {
      if (s.charAt(i) != (buf.get(start + i) & 0xFF)) {
        return false;
      }
    }
    return true;
  }

  private static byte[] ensureScratchCapacity(@Nullable byte[] scratch, int needed) {
    if (scratch == null) {
      return new byte[Math.max(256, needed)];
    }
    if (scratch.length < needed) {
      return Arrays.copyOf(scratch, Math.max(scratch.length << 1, needed));
    }
    return scratch;
  }

  private static byte[] ensureScratchCapacityForOverwrite(@Nullable byte[] scratch, int needed) {
    if (scratch == null || scratch.length < needed) {
      return new byte[Math.max(256, needed)];
    }
    return scratch;
  }

  private String translatePath(String path) {
    if (OS.getCurrent() != OS.WINDOWS) {
      return path;
    }
    return WindowsPath.removeWorkspace(WindowsPath.translateWindowsPath(path));
  }

  /** Reads a dotd file into this DependencySet instance. */
  public DependencySet read(Path dotdFile) throws IOException {
    byte[] content = FileSystemUtils.readContent(dotdFile);
    try {
      return process(content);
    } catch (IOException e) {
      throw new IOException("Error processing " + dotdFile + ": " + e.getMessage());
    }
  }

  /**
   * Parses a .d file from a {@link ByteString} without copying its backing bytes into an
   * intermediate {@code byte[]}.
   *
   * <p>Performance-critical! In large C++ builds there are lots of .d files to read, and some of
   * them reach into hundreds of kilobytes.
   */
  @CanIgnoreReturnValue
  public DependencySet process(ByteString content) throws IOException {
    final int n = content.size();
    if (n == 0) {
      return this;
    }
    if (content.byteAt(n - 1) != '\n') {
      throw new IOException("File does not end in a newline");
      // From now on, we can safely peek ahead one character when not at a newline.
    }
    dependencies.ensureCapacity(dependencies.size() + Math.min(n / 64, 4096));
    List<ByteBuffer> buffers = content.asReadOnlyByteBufferList();
    if (buffers.size() == 1) {
      processByteBuffer(buffers.get(0));
    } else {
      processByteBuffers(buffers);
    }
    return this;
  }

  /**
   * Parses a .d file without mutating {@code content}.
   *
   * <p>Performance-critical! In large C++ builds there are lots of .d files to read, and some of
   * them reach into hundreds of kilobytes.
   */
  @CanIgnoreReturnValue
  public DependencySet process(byte[] content) throws IOException {
    final int n = content.length;
    if (n == 0) {
      return this;
    }
    if (content[n - 1] != '\n') {
      throw new IOException("File does not end in a newline");
      // From now on, we can safely peek ahead one character when not at a newline.
    }
    dependencies.ensureCapacity(dependencies.size() + Math.min(n / 64, 4096));
    // Track contiguous unescaped slices [sliceStart, sliceEnd) in content[] without copying; only
    // spill into scratch when a token contains an escape or skipped character mid-token.
    byte[] scratch = null;
    int scratchLen = -1;
    int sliceStart = 0;
    int sliceEnd = 0;
    // Have we seen a leading "mumble.o:" on this line yet?  If not, we ignore
    // any dependencies we parse.  This is bug-for-bug compatibility with our
    // MSVC wrapper, which generates invalid .d files :(
    boolean sawTarget = false;
    for (int r = 0; r < n; ) {
      final int charPos = r;
      final byte c = content[r++];
      switch (c) {
        case ' ':
          // If we haven't yet seen the colon delimiting the target name,
          // keep scanning.  We do this to cope with "foo.o : \" which is
          // valid Makefile syntax produced by the cuda compiler.
          if (sawTarget) {
            if (scratchLen > 0) {
              addDependencyFromBytes(scratch, 0, scratchLen);
              scratchLen = -1;
              sliceStart = 0;
              sliceEnd = 0;
            } else if (sliceStart < sliceEnd) {
              addDependencyFromBytes(content, sliceStart, sliceEnd - sliceStart);
              sliceStart = 0;
              sliceEnd = 0;
            }
          }
          continue;

        case '\r':
          // Ignore, should be followed by a \n.
          continue;

        case '\n':
          // This closes a filename.
          // (Arguably if !sawTarget && tokenLen > 0 we should report an error,
          // as that suggests the .d file is malformed.)
          if (sawTarget) {
            if (scratchLen > 0) {
              addDependencyFromBytes(scratch, 0, scratchLen);
            } else if (sliceStart < sliceEnd) {
              addDependencyFromBytes(content, sliceStart, sliceEnd - sliceStart);
            }
          }
          scratchLen = -1;
          sliceStart = 0;
          sliceEnd = 0;
          sawTarget = false; // reset for new line
          continue;

        case ':':
          // Normally this indicates the target name, but it might be part of a
          // filename on Windows.  Peek ahead at the next character.
          switch (content[r]) {
            case ' ':
            case '\n':
            case '\r':
              if (scratchLen > 0) {
                outputFileName = new String(scratch, 0, scratchLen, ISO_8859_1);
                scratchLen = -1;
                sliceStart = 0;
                sliceEnd = 0;
                sawTarget = true;
              } else if (sliceStart < sliceEnd) {
                outputFileName = new String(content, sliceStart, sliceEnd - sliceStart, ISO_8859_1);
                sliceStart = 0;
                sliceEnd = 0;
                sawTarget = true;
              }
              continue;
            default:
              break; // copy a colon to filename
          }
          break;

        case '\\':
          // Peek ahead at the next character.
          switch (content[r]) {
            // Backslashes are taken literally except when followed by whitespace.
            // See the Windows tests for some of the nonsense we have to tolerate.
            case ' ':
              if (scratchLen < 0) {
                int sliceLen = sliceEnd - sliceStart;
                scratch = ensureScratchCapacity(scratch, sliceLen + 1);
                if (sliceLen > 0) {
                  System.arraycopy(content, sliceStart, scratch, 0, sliceLen);
                }
                scratchLen = sliceLen;
              } else {
                scratch = ensureScratchCapacity(scratch, scratchLen + 1);
              }
              scratch[scratchLen++] = ' '; // copy a space to the filename
              ++r; // skip over the space
              continue;
            case '\n':
              ++r; // skip over the newline
              continue;
            case '\r':
              // One backslash can escape \r\n, so peek one more character.
              if (content[++r] == '\n') {
                ++r;
              }
              continue;
            default:
              break; // copy a backslash to the filename
          }
          break;

        case '$':
          if (content[r] == '$') {
            if (scratchLen < 0) {
              int sliceLen = sliceEnd - sliceStart;
              scratch = ensureScratchCapacity(scratch, sliceLen + 1);
              if (sliceLen > 0) {
                System.arraycopy(content, sliceStart, scratch, 0, sliceLen);
              }
              scratchLen = sliceLen;
            } else {
              scratch = ensureScratchCapacity(scratch, scratchLen + 1);
            }
            scratch[scratchLen++] = '$';
            ++r;
            continue;
          }
          // I don't think this can ever happen, but fall through nevertheless...
          break;

        default:
          break;
      }

      if (scratchLen >= 0) {
        scratch = ensureScratchCapacity(scratch, scratchLen + 1);
        scratch[scratchLen++] = c;
      } else if (sliceStart == sliceEnd) {
        sliceStart = charPos;
        sliceEnd = charPos + 1;
      } else if (sliceEnd == charPos) {
        sliceEnd++;
      } else {
        int sliceLen = sliceEnd - sliceStart;
        scratch = ensureScratchCapacity(scratch, sliceLen + 1);
        System.arraycopy(content, sliceStart, scratch, 0, sliceLen);
        scratch[sliceLen] = c;
        scratchLen = sliceLen + 1;
      }
    }
    return this;
  }

  private void processByteBuffer(ByteBuffer buf) {
    final int limit = buf.limit();
    byte[] scratch = null;
    int scratchLen = -1;
    int sliceStart = 0;
    int sliceEnd = 0;
    boolean sawTarget = false;
    for (int r = buf.position(); r < limit; ) {
      final int charPos = r;
      final byte c = buf.get(r++);
      switch (c) {
        case ' ':
          if (sawTarget) {
            if (scratchLen > 0) {
              addDependencyFromBytes(scratch, 0, scratchLen);
              scratchLen = -1;
              sliceStart = 0;
              sliceEnd = 0;
            } else if (sliceStart < sliceEnd) {
              scratch =
                  addDependencyFromByteBuffer(buf, sliceStart, sliceEnd - sliceStart, scratch);
              sliceStart = 0;
              sliceEnd = 0;
            }
          }
          continue;

        case '\r':
          continue;

        case '\n':
          if (sawTarget) {
            if (scratchLen > 0) {
              addDependencyFromBytes(scratch, 0, scratchLen);
            } else if (sliceStart < sliceEnd) {
              scratch =
                  addDependencyFromByteBuffer(buf, sliceStart, sliceEnd - sliceStart, scratch);
            }
          }
          scratchLen = -1;
          sliceStart = 0;
          sliceEnd = 0;
          sawTarget = false;
          continue;

        case ':':
          switch (buf.get(r)) {
            case ' ':
            case '\n':
            case '\r':
              if (scratchLen > 0) {
                outputFileName = new String(scratch, 0, scratchLen, ISO_8859_1);
                scratchLen = -1;
                sliceStart = 0;
                sliceEnd = 0;
                sawTarget = true;
              } else if (sliceStart < sliceEnd) {
                int sliceLen = sliceEnd - sliceStart;
                scratch = ensureScratchCapacityForOverwrite(scratch, sliceLen);
                buf.get(sliceStart, scratch, 0, sliceLen);
                outputFileName = new String(scratch, 0, sliceLen, ISO_8859_1);
                sliceStart = 0;
                sliceEnd = 0;
                sawTarget = true;
              }
              continue;
            default:
              break;
          }
          break;

        case '\\':
          switch (buf.get(r)) {
            case ' ':
              if (scratchLen < 0) {
                int sliceLen = sliceEnd - sliceStart;
                scratch = ensureScratchCapacity(scratch, sliceLen + 1);
                if (sliceLen > 0) {
                  buf.get(sliceStart, scratch, 0, sliceLen);
                }
                scratchLen = sliceLen;
              } else {
                scratch = ensureScratchCapacity(scratch, scratchLen + 1);
              }
              scratch[scratchLen++] = ' ';
              ++r;
              continue;
            case '\n':
              ++r;
              continue;
            case '\r':
              if (buf.get(++r) == '\n') {
                ++r;
              }
              continue;
            default:
              break;
          }
          break;

        case '$':
          if (buf.get(r) == '$') {
            if (scratchLen < 0) {
              int sliceLen = sliceEnd - sliceStart;
              scratch = ensureScratchCapacity(scratch, sliceLen + 1);
              if (sliceLen > 0) {
                buf.get(sliceStart, scratch, 0, sliceLen);
              }
              scratchLen = sliceLen;
            } else {
              scratch = ensureScratchCapacity(scratch, scratchLen + 1);
            }
            scratch[scratchLen++] = '$';
            ++r;
            continue;
          }
          break;

        default:
          break;
      }

      if (scratchLen >= 0) {
        scratch = ensureScratchCapacity(scratch, scratchLen + 1);
        scratch[scratchLen++] = c;
      } else if (sliceStart == sliceEnd) {
        sliceStart = charPos;
        sliceEnd = charPos + 1;
      } else if (sliceEnd == charPos) {
        sliceEnd++;
      } else {
        int sliceLen = sliceEnd - sliceStart;
        scratch = ensureScratchCapacity(scratch, sliceLen + 1);
        buf.get(sliceStart, scratch, 0, sliceLen);
        scratch[sliceLen] = c;
        scratchLen = sliceLen + 1;
      }
    }
  }

  private void processByteBuffers(List<ByteBuffer> buffers) {
    final int numBuffers = buffers.size();
    int bufIdx = 0;
    while (bufIdx < numBuffers && !buffers.get(bufIdx).hasRemaining()) {
      bufIdx++;
    }
    if (bufIdx == numBuffers) {
      return;
    }

    ByteBuffer curBuf = buffers.get(bufIdx);
    int r = curBuf.position();
    int limit = curBuf.limit();

    byte[] scratch = null;
    int scratchLen = -1;
    int sliceStart = 0;
    int sliceEnd = 0;
    boolean sawTarget = false;

    while (true) {
      if (r == limit) {
        if (scratchLen < 0 && sliceStart < sliceEnd) {
          int sliceLen = sliceEnd - sliceStart;
          scratch = ensureScratchCapacity(scratch, sliceLen);
          curBuf.get(sliceStart, scratch, 0, sliceLen);
          scratchLen = sliceLen;
        }
        bufIdx++;
        while (bufIdx < numBuffers && !buffers.get(bufIdx).hasRemaining()) {
          bufIdx++;
        }
        if (bufIdx == numBuffers) {
          break;
        }
        curBuf = buffers.get(bufIdx);
        r = curBuf.position();
        limit = curBuf.limit();
        sliceStart = 0;
        sliceEnd = 0;
      }

      final int charPos = r;
      final byte c = curBuf.get(r++);
      switch (c) {
        case ' ':
          if (sawTarget) {
            if (scratchLen > 0) {
              addDependencyFromBytes(scratch, 0, scratchLen);
              scratchLen = -1;
              sliceStart = 0;
              sliceEnd = 0;
            } else if (sliceStart < sliceEnd) {
              scratch =
                  addDependencyFromByteBuffer(curBuf, sliceStart, sliceEnd - sliceStart, scratch);
              sliceStart = 0;
              sliceEnd = 0;
            }
          }
          continue;

        case '\r':
          continue;

        case '\n':
          if (sawTarget) {
            if (scratchLen > 0) {
              addDependencyFromBytes(scratch, 0, scratchLen);
            } else if (sliceStart < sliceEnd) {
              scratch =
                  addDependencyFromByteBuffer(curBuf, sliceStart, sliceEnd - sliceStart, scratch);
            }
          }
          scratchLen = -1;
          sliceStart = 0;
          sliceEnd = 0;
          sawTarget = false;
          continue;

        case ':':
          switch (peekNextByte(buffers, bufIdx, curBuf, r, limit)) {
            case ' ':
            case '\n':
            case '\r':
              if (scratchLen > 0) {
                outputFileName = new String(scratch, 0, scratchLen, ISO_8859_1);
                scratchLen = -1;
                sliceStart = 0;
                sliceEnd = 0;
                sawTarget = true;
              } else if (sliceStart < sliceEnd) {
                int sliceLen = sliceEnd - sliceStart;
                scratch = ensureScratchCapacityForOverwrite(scratch, sliceLen);
                curBuf.get(sliceStart, scratch, 0, sliceLen);
                outputFileName = new String(scratch, 0, sliceLen, ISO_8859_1);
                sliceStart = 0;
                sliceEnd = 0;
                sawTarget = true;
              }
              continue;
            default:
              break;
          }
          break;

        case '\\':
          switch (peekNextByte(buffers, bufIdx, curBuf, r, limit)) {
            case ' ':
              if (scratchLen < 0) {
                int sliceLen = sliceEnd - sliceStart;
                scratch = ensureScratchCapacity(scratch, sliceLen + 1);
                if (sliceLen > 0) {
                  curBuf.get(sliceStart, scratch, 0, sliceLen);
                }
                scratchLen = sliceLen;
              } else {
                scratch = ensureScratchCapacity(scratch, scratchLen + 1);
              }
              scratch[scratchLen++] = ' ';
              if (r < limit) {
                ++r;
              } else {
                bufIdx = nextNonEmptyBuffer(buffers, bufIdx + 1);
                curBuf = buffers.get(bufIdx);
                r = curBuf.position() + 1;
                limit = curBuf.limit();
                sliceStart = 0;
                sliceEnd = 0;
              }
              continue;
            case '\n':
              if (r < limit) {
                ++r;
              } else {
                if (scratchLen < 0 && sliceStart < sliceEnd) {
                  int sliceLen = sliceEnd - sliceStart;
                  scratch = ensureScratchCapacity(scratch, sliceLen);
                  curBuf.get(sliceStart, scratch, 0, sliceLen);
                  scratchLen = sliceLen;
                }
                bufIdx = nextNonEmptyBuffer(buffers, bufIdx + 1);
                curBuf = buffers.get(bufIdx);
                r = curBuf.position() + 1;
                limit = curBuf.limit();
                sliceStart = 0;
                sliceEnd = 0;
              }
              continue;
            case '\r':
              if (r < limit) {
                ++r;
              } else {
                if (scratchLen < 0 && sliceStart < sliceEnd) {
                  int sliceLen = sliceEnd - sliceStart;
                  scratch = ensureScratchCapacity(scratch, sliceLen);
                  curBuf.get(sliceStart, scratch, 0, sliceLen);
                  scratchLen = sliceLen;
                }
                bufIdx = nextNonEmptyBuffer(buffers, bufIdx + 1);
                curBuf = buffers.get(bufIdx);
                r = curBuf.position() + 1;
                limit = curBuf.limit();
                sliceStart = 0;
                sliceEnd = 0;
              }
              if (peekNextByte(buffers, bufIdx, curBuf, r, limit) == '\n') {
                if (r < limit) {
                  ++r;
                } else {
                  if (scratchLen < 0 && sliceStart < sliceEnd) {
                    int sliceLen = sliceEnd - sliceStart;
                    scratch = ensureScratchCapacity(scratch, sliceLen);
                    curBuf.get(sliceStart, scratch, 0, sliceLen);
                    scratchLen = sliceLen;
                  }
                  bufIdx = nextNonEmptyBuffer(buffers, bufIdx + 1);
                  curBuf = buffers.get(bufIdx);
                  r = curBuf.position() + 1;
                  limit = curBuf.limit();
                  sliceStart = 0;
                  sliceEnd = 0;
                }
              }
              continue;
            default:
              break;
          }
          break;

        case '$':
          if (peekNextByte(buffers, bufIdx, curBuf, r, limit) == '$') {
            if (scratchLen < 0) {
              int sliceLen = sliceEnd - sliceStart;
              scratch = ensureScratchCapacity(scratch, sliceLen + 1);
              if (sliceLen > 0) {
                curBuf.get(sliceStart, scratch, 0, sliceLen);
              }
              scratchLen = sliceLen;
            } else {
              scratch = ensureScratchCapacity(scratch, scratchLen + 1);
            }
            scratch[scratchLen++] = '$';
            if (r < limit) {
              ++r;
            } else {
              bufIdx = nextNonEmptyBuffer(buffers, bufIdx + 1);
              curBuf = buffers.get(bufIdx);
              r = curBuf.position() + 1;
              limit = curBuf.limit();
              sliceStart = 0;
              sliceEnd = 0;
            }
            continue;
          }
          break;

        default:
          break;
      }

      if (scratchLen >= 0) {
        scratch = ensureScratchCapacity(scratch, scratchLen + 1);
        scratch[scratchLen++] = c;
      } else if (sliceStart == sliceEnd) {
        sliceStart = charPos;
        sliceEnd = charPos + 1;
      } else if (sliceEnd == charPos) {
        sliceEnd++;
      } else {
        int sliceLen = sliceEnd - sliceStart;
        scratch = ensureScratchCapacity(scratch, sliceLen + 1);
        curBuf.get(sliceStart, scratch, 0, sliceLen);
        scratch[sliceLen] = c;
        scratchLen = sliceLen + 1;
      }
    }
  }

  private static byte peekNextByte(
      List<ByteBuffer> buffers, int bufIdx, ByteBuffer curBuf, int r, int limit) {
    if (r < limit) {
      return curBuf.get(r);
    }
    ByteBuffer next = buffers.get(nextNonEmptyBuffer(buffers, bufIdx + 1));
    return next.get(next.position());
  }

  private static int nextNonEmptyBuffer(List<ByteBuffer> buffers, int startIdx) {
    for (int i = startIdx, n = buffers.size(); i < n; i++) {
      if (buffers.get(i).hasRemaining()) {
        return i;
      }
    }
    throw new IllegalStateException("Unexpected end of ByteString buffers");
  }

  /**
   * Writes this DependencySet object for a specified output file under the root dir, and with a
   * given suffix.
   */
  public void write(Path outFile, String suffix) throws IOException {
    Path dotdFile =
        outFile.getRelative(FileSystemUtils.replaceExtension(outFile.asFragment(), suffix));

    try (PrintStream out = new PrintStream(dotdFile.getOutputStream())) {
      out.print(outFile.relativeTo(root) + ": ");
      for (PathFragment d : dependencies) {
        out.print(" \\\n  " + d.getPathString());
      }
      out.println();
    }
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof DependencySet dependencySet
        && dependencySet.dependencies.equals(dependencies);
  }

  @Override
  public int hashCode() {
    return dependencies.hashCode();
  }

  private static final class WindowsPath {
    private static final AtomicReference<String> UNIX_ROOT = new AtomicReference<>(null);

    private static final Pattern EXECROOT_BASE_HEADER_PATTERN =
        Pattern.compile(".*execroot[\\\\/](?<headerPath>.*)");

    private static String removeWorkspace(String path) {
      Matcher m = EXECROOT_BASE_HEADER_PATTERN.matcher(path);
      if (m.matches()) {
        path = "../" + m.group("headerPath");
      }
      return path;
    }

    private static String translateWindowsPath(String path) {
      int n = path.length();
      if (n == 0 || path.charAt(0) != '/') {
        return path;
      }
      if (n >= 2 && isAsciiLetter(path.charAt(1)) && (n == 2 || path.charAt(2) == '/')) {
        return Ascii.toUpperCase(path.charAt(1)) + ":/" + path.substring(2);
      } else {
        String unixRoot = getUnixRoot();
        return unixRoot + path;
      }
    }

    private static boolean isAsciiLetter(char c) {
      return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
    }

    private static String getUnixRoot() {
      String value = UNIX_ROOT.get();
      if (value == null) {
        String jvmFlag = "bazel.windows_unix_root";
        value = determineUnixRoot(jvmFlag);
        if (value == null) {
          throw new IllegalStateException(
              String.format(
                  "\"%1$s\" JVM flag is not set. Use the --host_jvm_args flag. "
                      + "For example: "
                      + "\"--host_jvm_args=-D%1$s=c:/msys64\".",
                  jvmFlag));
        }
        value = value.replace('\\', '/');
        if (value.length() > 3 && value.endsWith("/")) {
          value = value.substring(0, value.length() - 1);
        }
        UNIX_ROOT.set(value);
      }
      return value;
    }

    @Nullable
    private static String determineUnixRoot(String jvmArgName) {
      // Get the path from a JVM flag, if specified.
      String path = StringEncoding.platformToInternal(System.getProperty(jvmArgName));
      if (path == null) {
        return null;
      }
      path = path.trim();
      if (path.isEmpty()) {
        return null;
      }
      return path;
    }
  }
}
