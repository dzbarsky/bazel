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

package com.google.devtools.build.lib.skyframe;

import static com.google.common.truth.Truth.assertThat;

import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.analysis.BlazeDirectories;
import com.google.devtools.build.lib.analysis.ConfiguredRuleClassProvider.BundledFileSystem;
import com.google.devtools.build.lib.analysis.ServerDirectories;
import com.google.devtools.build.lib.cmdline.LabelConstants;
import com.google.devtools.build.lib.pkgcache.PathPackageLocator;
import com.google.devtools.build.lib.skyframe.ExternalFilesHelper.ExternalFileAction;
import com.google.devtools.build.lib.skyframe.ExternalFilesHelper.FileType;
import com.google.devtools.build.lib.testutil.ManualClock;
import com.google.devtools.build.lib.testutil.TestConstants;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.RootedPath;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link ExternalFilesHelper}. */
@RunWith(JUnit4.class)
public final class ExternalFilesHelperTest {
  private final ManualClock clock = new ManualClock();
  private final FileSystem fs = new InMemoryFileSystem(clock, DigestHashFunction.SHA256);
  private final Path pkgRoot = fs.getPath("/workspace");
  private final Root srcRoot = Root.fromPath(pkgRoot);
  private final Path outputBase = fs.getPath("/outputroot/user/outputBase");
  private final Path repoContentsCache = fs.getPath("/cache/repo_contents");
  private final AtomicReference<PathPackageLocator> pkgLocator =
      new AtomicReference<>(
          new PathPackageLocator(
              outputBase,
              ImmutableList.of(srcRoot),
              BazelSkyframeExecutorConstants.BUILD_FILES_BY_PRIORITY));
  private final AtomicReference<Path> repoContentsCacheRef =
      new AtomicReference<>(repoContentsCache);
  private final BlazeDirectories directories =
      new BlazeDirectories(
          new ServerDirectories(pkgRoot, outputBase, outputBase.getParentDirectory()),
          pkgRoot,
          TestConstants.PRODUCT_NAME);
  private final ExternalFilesHelper helper =
      ExternalFilesHelper.createForTesting(
          pkgLocator,
          ExternalFileAction.DEPEND_ON_EXTERNAL_PKG_FOR_EXTERNAL_REPO_PATHS,
          directories,
          repoContentsCacheRef::get);

  @Test
  public void uniformRoots_classifiedConsistentlyAcrossRepeatedLookups() {
    Root bundledRoot = Root.fromPath(new BundledFileSystem().getPath("/builtins"));
    Root externalRepoRoot =
        Root.fromPath(outputBase.getRelative(LabelConstants.EXTERNAL_REPOSITORY_LOCATION));
    Root specificRepoRoot =
        Root.fromPath(
            outputBase.getRelative(LabelConstants.EXTERNAL_REPOSITORY_LOCATION).getChild("repo"));
    Root moduleExtCacheRoot =
        Root.fromPath(outputBase.getRelative(LabelConstants.MODULE_EXTENSION_CACHE_DIRECTORY));
    Root execRoot = Root.fromPath(outputBase.getChild("execroot"));
    Root repoCacheEntryRoot = Root.fromPath(repoContentsCache.getRelative("hash123/uuid456"));
    Root otherRoot = Root.fromPath(fs.getPath("/usr/local"));

    // Query each root twice to exercise both cold classification and cached lookup.
    for (int i = 0; i < 2; i++) {
      assertThat(
              helper.getAndNoteFileType(
                  RootedPath.toRootedPath(bundledRoot, PathFragment.create("a/b.bzl"))))
          .isEqualTo(FileType.BUNDLED);
      assertThat(
              helper.getAndNoteFileType(
                  RootedPath.toRootedPath(srcRoot, PathFragment.create("pkg/BUILD"))))
          .isEqualTo(FileType.INTERNAL);
      assertThat(
              helper.getAndNoteFileType(
                  RootedPath.toRootedPath(externalRepoRoot, PathFragment.create("foo/BUILD"))))
          .isEqualTo(FileType.EXTERNAL_REPO);
      assertThat(
              helper.getAndNoteFileType(
                  RootedPath.toRootedPath(specificRepoRoot, PathFragment.create("sub/file.txt"))))
          .isEqualTo(FileType.EXTERNAL_REPO);
      assertThat(
              helper.getAndNoteFileType(
                  RootedPath.toRootedPath(moduleExtCacheRoot, PathFragment.create("ext/data"))))
          .isEqualTo(FileType.EXTERNAL_OTHER);
      assertThat(
              helper.getAndNoteFileType(
                  RootedPath.toRootedPath(execRoot, PathFragment.create("out/bin"))))
          .isEqualTo(FileType.OUTPUT);
      assertThat(
              helper.getAndNoteFileType(
                  RootedPath.toRootedPath(repoCacheEntryRoot, PathFragment.create("src/lib.cc"))))
          .isEqualTo(FileType.EXTERNAL_OTHER);
      assertThat(
              helper.getAndNoteFileType(
                  RootedPath.toRootedPath(otherRoot, PathFragment.create("include/header.h"))))
          .isEqualTo(FileType.EXTERNAL_OTHER);
    }
  }

  @Test
  public void ambiguousRoots_classifyEachChildByFullPath() {
    Root outputBaseRoot = Root.fromPath(outputBase);
    Root outputBaseParentRoot = Root.fromPath(outputBase.getParentDirectory());
    Root absRoot = Root.absoluteRoot(fs);
    Root cacheRoot = Root.fromPath(repoContentsCache);
    Root cacheHashRoot = Root.fromPath(repoContentsCache.getChild("hash123"));

    for (int i = 0; i < 2; i++) {
      // Root.fromPath(outputBase) spans OUTPUT, EXTERNAL_REPO, and module-extension EXTERNAL_OTHER.
      assertThat(
              helper.getAndNoteFileType(
                  RootedPath.toRootedPath(outputBaseRoot, PathFragment.EMPTY_FRAGMENT)))
          .isEqualTo(FileType.OUTPUT);
      assertThat(
              helper.getAndNoteFileType(
                  RootedPath.toRootedPath(outputBaseRoot, PathFragment.create("execroot/file"))))
          .isEqualTo(FileType.OUTPUT);
      assertThat(
              helper.getAndNoteFileType(
                  RootedPath.toRootedPath(
                      outputBaseRoot,
                      LabelConstants.EXTERNAL_REPOSITORY_LOCATION.getRelative("repo/file"))))
          .isEqualTo(FileType.EXTERNAL_REPO);
      assertThat(
              helper.getAndNoteFileType(
                  RootedPath.toRootedPath(
                      outputBaseRoot,
                      LabelConstants.MODULE_EXTENSION_CACHE_DIRECTORY.getRelative("ext/file"))))
          .isEqualTo(FileType.EXTERNAL_OTHER);

      // Ancestor of outputBase spans EXTERNAL_OTHER, OUTPUT, and EXTERNAL_REPO.
      assertThat(
              helper.getAndNoteFileType(
                  RootedPath.toRootedPath(outputBaseParentRoot, PathFragment.create("sibling"))))
          .isEqualTo(FileType.EXTERNAL_OTHER);
      assertThat(
              helper.getAndNoteFileType(
                  RootedPath.toRootedPath(
                      outputBaseParentRoot, PathFragment.create("outputBase/execroot/a"))))
          .isEqualTo(FileType.OUTPUT);
      assertThat(
              helper.getAndNoteFileType(
                  RootedPath.toRootedPath(
                      outputBaseParentRoot,
                      PathFragment.create("outputBase")
                          .getRelative(LabelConstants.EXTERNAL_REPOSITORY_LOCATION)
                          .getRelative("repo/a"))))
          .isEqualTo(FileType.EXTERNAL_REPO);

      // AbsoluteRoot spans every file type outside package roots.
      assertThat(
              helper.getAndNoteFileType(
                  RootedPath.toRootedPath(absRoot, repoContentsCache.asFragment())))
          .isEqualTo(FileType.REPO_CONTENTS_CACHE_DIRS);
      assertThat(
              helper.getAndNoteFileType(
                  RootedPath.toRootedPath(
                      absRoot, repoContentsCache.getChild("hash123").asFragment())))
          .isEqualTo(FileType.REPO_CONTENTS_CACHE_DIRS);
      assertThat(
              helper.getAndNoteFileType(
                  RootedPath.toRootedPath(
                      absRoot, repoContentsCache.getRelative("hash123/uuid456").asFragment())))
          .isEqualTo(FileType.EXTERNAL_OTHER);
      assertThat(
              helper.getAndNoteFileType(
                  RootedPath.toRootedPath(
                      absRoot,
                      outputBase
                          .getRelative(LabelConstants.EXTERNAL_REPOSITORY_LOCATION)
                          .getChild("r")
                          .asFragment())))
          .isEqualTo(FileType.EXTERNAL_REPO);

      // Repo contents cache root and 1-segment child root mix REPO_CONTENTS_CACHE_DIRS and
      // EXTERNAL_OTHER.
      assertThat(
              helper.getAndNoteFileType(
                  RootedPath.toRootedPath(cacheRoot, PathFragment.EMPTY_FRAGMENT)))
          .isEqualTo(FileType.REPO_CONTENTS_CACHE_DIRS);
      assertThat(
              helper.getAndNoteFileType(
                  RootedPath.toRootedPath(cacheRoot, PathFragment.create("hash123"))))
          .isEqualTo(FileType.REPO_CONTENTS_CACHE_DIRS);
      assertThat(
              helper.getAndNoteFileType(
                  RootedPath.toRootedPath(cacheRoot, PathFragment.create("hash123/uuid456"))))
          .isEqualTo(FileType.EXTERNAL_OTHER);
      assertThat(
              helper.getAndNoteFileType(
                  RootedPath.toRootedPath(cacheHashRoot, PathFragment.EMPTY_FRAGMENT)))
          .isEqualTo(FileType.REPO_CONTENTS_CACHE_DIRS);
      assertThat(
              helper.getAndNoteFileType(
                  RootedPath.toRootedPath(cacheHashRoot, PathFragment.create("uuid456"))))
          .isEqualTo(FileType.EXTERNAL_OTHER);
    }
  }

  @Test
  public void uplevelRelativePath_bypassesUniformRootCache() {
    Root execRoot = Root.fromPath(outputBase.getChild("execroot"));
    // Warm the uniform root cache for execRoot -> OUTPUT.
    assertThat(
            helper.getAndNoteFileType(
                RootedPath.toRootedPath(execRoot, PathFragment.create("out/file"))))
        .isEqualTo(FileType.OUTPUT);

    // An uplevel relative path escapes execRoot into external/ and must classify as EXTERNAL_REPO.
    assertThat(
            helper.getAndNoteFileType(
                RootedPath.toRootedPath(
                    execRoot,
                    PathFragment.create("..")
                        .getRelative(LabelConstants.EXTERNAL_REPOSITORY_LOCATION)
                        .getRelative("repo/file"))))
        .isEqualTo(FileType.EXTERNAL_REPO);
  }

  @Test
  public void cacheInvalidates_whenPackageLocatorOrOutputBaseOrRepoCacheChanges() {
    Root externalDirRoot =
        Root.fromPath(outputBase.getRelative(LabelConstants.EXTERNAL_REPOSITORY_LOCATION));
    RootedPath repoFile = RootedPath.toRootedPath(externalDirRoot, PathFragment.create("r/f"));
    assertThat(helper.getAndNoteFileType(repoFile)).isEqualTo(FileType.EXTERNAL_REPO);

    // Updating PathPackageLocator with a different outputBase (even with identical pathEntries,
    // which PathPackageLocator.equals() ignores) must invalidate the cache.
    Path newOutputBase = fs.getPath("/other_output_base");
    pkgLocator.set(
        new PathPackageLocator(
            newOutputBase,
            ImmutableList.of(srcRoot),
            BazelSkyframeExecutorConstants.BUILD_FILES_BY_PRIORITY));
    assertThat(helper.getAndNoteFileType(repoFile)).isEqualTo(FileType.EXTERNAL_OTHER);
    assertThat(
            helper.getAndNoteFileType(
                RootedPath.toRootedPath(
                    Root.fromPath(
                        newOutputBase.getRelative(LabelConstants.EXTERNAL_REPOSITORY_LOCATION)),
                    PathFragment.create("r/f"))))
        .isEqualTo(FileType.EXTERNAL_REPO);

    // Updating PathPackageLocator with null outputBase must classify as EXTERNAL_OTHER.
    pkgLocator.set(
        new PathPackageLocator(
            /* outputBase= */ null,
            ImmutableList.of(srcRoot),
            BazelSkyframeExecutorConstants.BUILD_FILES_BY_PRIORITY));
    assertThat(
            helper.getAndNoteFileType(
                RootedPath.toRootedPath(
                    Root.fromPath(
                        newOutputBase.getRelative(LabelConstants.EXTERNAL_REPOSITORY_LOCATION)),
                    PathFragment.create("r/f"))))
        .isEqualTo(FileType.EXTERNAL_OTHER);

    // Updating repoContentsCachePathSupplier must invalidate the cache.
    Root cacheDirRoot = Root.fromPath(fs.getPath("/new_cache"));
    RootedPath cacheChild = RootedPath.toRootedPath(cacheDirRoot, PathFragment.create("hash"));
    assertThat(helper.getAndNoteFileType(cacheChild)).isEqualTo(FileType.EXTERNAL_OTHER);
    repoContentsCacheRef.set(fs.getPath("/new_cache"));
    assertThat(helper.getAndNoteFileType(cacheChild))
        .isEqualTo(FileType.REPO_CONTENTS_CACHE_DIRS);
  }

  @Test
  public void cloneWithFreshExternalFilesKnowledge_preservesClassificationAndResetsKnowledge() {
    Root externalRepoRoot =
        Root.fromPath(
            outputBase.getRelative(LabelConstants.EXTERNAL_REPOSITORY_LOCATION).getChild("repo"));
    RootedPath repoFile = RootedPath.toRootedPath(externalRepoRoot, PathFragment.create("BUILD"));
    assertThat(helper.getAndNoteFileType(repoFile)).isEqualTo(FileType.EXTERNAL_REPO);
    assertThat(helper.getExternalFilesKnowledge().anyFilesInExternalReposSeen).isTrue();

    ExternalFilesHelper cloned = helper.cloneWithFreshExternalFilesKnowledge();
    assertThat(cloned.getExternalFilesKnowledge().anyFilesInExternalReposSeen).isFalse();
    assertThat(cloned.getAndNoteFileType(repoFile)).isEqualTo(FileType.EXTERNAL_REPO);
    assertThat(cloned.getExternalFilesKnowledge().anyFilesInExternalReposSeen).isTrue();
  }
}
