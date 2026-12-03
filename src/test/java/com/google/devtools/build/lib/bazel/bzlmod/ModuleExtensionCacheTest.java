// Copyright 2026 The Bazel Authors. All rights reserved.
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
//

package com.google.devtools.build.lib.bazel.bzlmod;

import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.testutil.ManualClock;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import net.starlark.java.eval.Dict;
import net.starlark.java.eval.Starlark;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link ModuleExtensionCache}. */
@RunWith(JUnit4.class)
public final class ModuleExtensionCacheTest {

  private ManualClock clock;
  private AtomicInteger inputStreamReads;
  private Path outputBase;
  private ModuleExtensionCache cache;
  private ModuleExtensionId extensionId;
  private ModuleExtensionEvalFactors evalFactors;

  @Before
  public void setUp() throws Exception {
    clock = new ManualClock();
    inputStreamReads = new AtomicInteger();
    var fs =
        new InMemoryFileSystem(clock, DigestHashFunction.SHA256) {
          @Override
          public synchronized InputStream getInputStream(PathFragment path) throws IOException {
            inputStreamReads.incrementAndGet();
            return super.getInputStream(path);
          }
        };
    outputBase = fs.getPath("/outputBase");
    outputBase.getRelative("module_extension_cache").createDirectoryAndParents();
    cache = new ModuleExtensionCache();
    extensionId =
        ModuleExtensionId.create(
            Label.parseCanonicalUnchecked("//:ext.bzl"), "ext", Optional.empty());
    evalFactors = ModuleExtensionEvalFactors.create("linux", "x86_64");
  }

  private BazelLockFileValue lockfileWithDigest(byte digestByte) throws Exception {
    LockFileModuleExtension extension =
        LockFileModuleExtension.builder()
            .setBzlTransitiveDigest(new byte[] {digestByte})
            .setUsagesDigest(new byte[] {4, 5, 6})
            .setRecordedInputs(ImmutableList.of())
            .setGeneratedRepoSpecs(ImmutableMap.of())
            .setModuleExtensionMetadata(
                LockfileModuleExtensionMetadata.of(
                    ModuleExtensionMetadata.create(
                        Starlark.NONE,
                        Starlark.NONE,
                        /* reproducible= */ true,
                        /* factsObj= */ Dict.empty())))
            .build();
    return BazelLockFileValue.builder()
        .setModuleExtensions(ImmutableMap.of(extensionId, ImmutableMap.of(evalFactors, extension)))
        .build();
  }

  @Test
  public void readMissingFileReturnsEmptyLockfile() {
    assertThat(cache.read(outputBase, extensionId)).isEqualTo(BazelLockFileValue.EMPTY_LOCKFILE);
    assertThat(inputStreamReads.get()).isEqualTo(0);
  }

  @Test
  public void writeThenReadUsesInMemoryCacheWhenFileMetadataUnchanged() throws Exception {
    BazelLockFileValue expected = lockfileWithDigest((byte) 1);

    cache.write(outputBase, extensionId, expected);

    assertThat(cache.read(outputBase, extensionId)).isEqualTo(expected);
    assertThat(inputStreamReads.get()).isEqualTo(0);
  }

  @Test
  public void readReloadsWhenTimestampChangesAndCachesUpdatedMetadata() throws Exception {
    BazelLockFileValue expected = lockfileWithDigest((byte) 1);
    cache.write(outputBase, extensionId, expected);
    Path cacheFile = ModuleExtensionCache.hiddenLockfilePath(outputBase, extensionId);

    clock.advanceMillis(10);
    cacheFile.setLastModifiedTimeNanos(200_000_000_000L);

    assertThat(cache.read(outputBase, extensionId)).isEqualTo(expected);
    assertThat(inputStreamReads.get()).isEqualTo(1);

    // Subsequent read with the new timestamp hits the in-memory cache again.
    assertThat(cache.read(outputBase, extensionId)).isEqualTo(expected);
    assertThat(inputStreamReads.get()).isEqualTo(1);
  }

  @Test
  public void readDetectsExternalModification() throws Exception {
    BazelLockFileValue first = lockfileWithDigest((byte) 1);
    BazelLockFileValue second = lockfileWithDigest((byte) 2);
    cache.write(outputBase, extensionId, first);
    Path cacheFile = ModuleExtensionCache.hiddenLockfilePath(outputBase, extensionId);

    clock.advanceMillis(10);
    ModuleExtensionCache.writeLockfile(cacheFile, second);

    assertThat(cache.read(outputBase, extensionId)).isEqualTo(second);
    assertThat(inputStreamReads.get()).isEqualTo(1);
  }

  @Test
  public void readDetectsExternalDeletion() throws Exception {
    BazelLockFileValue expected = lockfileWithDigest((byte) 1);
    cache.write(outputBase, extensionId, expected);
    Path cacheFile = ModuleExtensionCache.hiddenLockfilePath(outputBase, extensionId);

    assertThat(cacheFile.delete()).isTrue();

    assertThat(cache.read(outputBase, extensionId)).isEqualTo(BazelLockFileValue.EMPTY_LOCKFILE);
  }

  @Test
  public void readCorruptFileReturnsEmptyLockfile() throws Exception {
    Path cacheFile = ModuleExtensionCache.hiddenLockfilePath(outputBase, extensionId);
    FileSystemUtils.writeContent(cacheFile, UTF_8, "{not valid json");

    assertThat(cache.read(outputBase, extensionId)).isEqualTo(BazelLockFileValue.EMPTY_LOCKFILE);
  }

  @Test
  public void deleteRemovesFileAndEvictsCacheEntry() throws Exception {
    BazelLockFileValue expected = lockfileWithDigest((byte) 1);
    cache.write(outputBase, extensionId, expected);
    Path cacheFile = ModuleExtensionCache.hiddenLockfilePath(outputBase, extensionId);

    cache.delete(cacheFile);

    assertThat(cacheFile.exists()).isFalse();
    assertThat(cache.read(outputBase, extensionId)).isEqualTo(BazelLockFileValue.EMPTY_LOCKFILE);
  }
}
