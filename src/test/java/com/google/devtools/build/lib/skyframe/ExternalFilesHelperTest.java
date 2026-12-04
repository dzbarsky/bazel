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
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.analysis.BlazeDirectories;
import com.google.devtools.build.lib.analysis.ServerDirectories;
import com.google.devtools.build.lib.cmdline.LabelConstants;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.pkgcache.PathPackageLocator;
import com.google.devtools.build.lib.skyframe.ExternalFilesHelper.ExternalFileAction;
import com.google.devtools.build.lib.skyframe.ExternalFilesHelper.ExternalFilesKnowledge;
import com.google.devtools.build.lib.skyframe.ExternalFilesHelper.FileType;
import com.google.devtools.build.lib.skyframe.ExternalFilesHelper.NonexistentImmutableExternalFileException;
import com.google.devtools.build.lib.testutil.ManualClock;
import com.google.devtools.build.lib.testutil.TestConstants;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.RootedPath;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.build.skyframe.SkyFunction;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Unit tests for {@link ExternalFilesHelper}. */
@RunWith(JUnit4.class)
public final class ExternalFilesHelperTest {
  private final ManualClock clock = new ManualClock();
  private final FileSystem fs = new InMemoryFileSystem(clock, DigestHashFunction.SHA256);
  private final Path pkgRoot = fs.getPath("/testroot");
  private final Root srcRoot = Root.fromPath(pkgRoot);
  private final Path outputBase = fs.getPath("/outputroot/user/outputBase");
  private final Path repoContentsCache = fs.getPath("/cache/repos/v1/contents");
  private final AtomicReference<PathPackageLocator> pkgLocator =
      new AtomicReference<>(
          new PathPackageLocator(
              outputBase,
              ImmutableList.of(srcRoot),
              BazelSkyframeExecutorConstants.BUILD_FILES_BY_PRIORITY));
  private final BlazeDirectories directories =
      new BlazeDirectories(
          new ServerDirectories(pkgRoot, outputBase, outputBase.getParentDirectory()),
          pkgRoot,
          TestConstants.PRODUCT_NAME);

  private ExternalFilesHelper createHelper(ExternalFileAction action) {
    return ExternalFilesHelper.createForTesting(
        pkgLocator, action, directories, () -> repoContentsCache);
  }

  @Test
  public void outputBaseItself_classifiedAsExternalRepo_notOutput() {
    ExternalFilesHelper helper =
        createHelper(ExternalFileAction.DEPEND_ON_EXTERNAL_PKG_FOR_EXTERNAL_REPO_PATHS);

    RootedPath outputBaseRooted =
        RootedPath.toRootedPath(Root.fromPath(outputBase), PathFragment.EMPTY_FRAGMENT);
    RootedPath outputBaseAbsolute =
        RootedPath.toRootedPath(Root.absoluteRoot(fs), outputBase.asFragment());

    assertThat(helper.getAndNoteFileType(outputBaseRooted)).isEqualTo(FileType.EXTERNAL_REPO);
    assertThat(helper.getAndNoteFileType(outputBaseAbsolute)).isEqualTo(FileType.EXTERNAL_REPO);
    assertThat(helper.getExternalRepoName(outputBaseRooted)).isNull();
    assertThat(helper.getExternalRepoName(outputBaseAbsolute)).isNull();

    ExternalFilesKnowledge knowledge = helper.getExternalFilesKnowledge();
    assertThat(knowledge.outputFilesSeen).isEmpty();
    assertThat(knowledge.tooManyOutputFilesSeen).isFalse();
    assertThat(knowledge.anyFilesInExternalReposSeen).isTrue();
  }

  @Test
  public void externalRepoPaths_classifiedAsExternalRepo() throws Exception {
    ExternalFilesHelper helper =
        createHelper(ExternalFileAction.DEPEND_ON_EXTERNAL_PKG_FOR_EXTERNAL_REPO_PATHS);

    RootedPath externalRoot =
        RootedPath.toRootedPath(
            Root.fromPath(outputBase), LabelConstants.EXTERNAL_REPOSITORY_LOCATION);
    RootedPath repoFile =
        RootedPath.toRootedPath(
            Root.fromPath(outputBase),
            LabelConstants.EXTERNAL_REPOSITORY_LOCATION.getRelative("foo/bar.bzl"));

    assertThat(helper.getAndNoteFileType(externalRoot)).isEqualTo(FileType.EXTERNAL_REPO);
    assertThat(helper.getExternalRepoName(externalRoot)).isNull();

    assertThat(helper.getAndNoteFileType(repoFile)).isEqualTo(FileType.EXTERNAL_REPO);
    assertThat(helper.getExternalRepoName(repoFile)).isEqualTo(RepositoryName.create("foo"));
  }

  @Test
  public void outputFiles_trackedUpToLimit_reseeingDoesNotOverflow() {
    ExternalFilesHelper helper =
        createHelper(ExternalFileAction.DEPEND_ON_EXTERNAL_PKG_FOR_EXTERNAL_REPO_PATHS);

    Root outputBaseRoot = Root.fromPath(outputBase);
    RootedPath first = RootedPath.toRootedPath(outputBaseRoot, PathFragment.create("linkTarget"));
    assertThat(helper.getAndNoteFileType(first)).isEqualTo(FileType.OUTPUT);

    for (int i = 1; i < ExternalFilesHelper.MAX_EXTERNAL_FILES_TO_TRACK; i++) {
      RootedPath p =
          RootedPath.toRootedPath(
              outputBaseRoot, PathFragment.create("execroot/ws/bazel-out/file_" + i));
      assertThat(helper.getAndNoteFileType(p)).isEqualTo(FileType.OUTPUT);
    }

    ExternalFilesKnowledge atLimit = helper.getExternalFilesKnowledge();
    assertThat(atLimit.outputFilesSeen).hasSize(ExternalFilesHelper.MAX_EXTERNAL_FILES_TO_TRACK);
    assertThat(atLimit.tooManyOutputFilesSeen).isFalse();

    // Re-seeing an already tracked output file at the cap must not trip tooManyOutputFilesSeen.
    assertThat(helper.getAndNoteFileType(first)).isEqualTo(FileType.OUTPUT);
    assertThat(helper.getExternalFilesKnowledge().tooManyOutputFilesSeen).isFalse();

    // One more distinct output file exceeds the cap and falls back to full-graph scan.
    RootedPath overflow =
        RootedPath.toRootedPath(outputBaseRoot, PathFragment.create("execroot/ws/bazel-out/extra"));
    assertThat(helper.getAndNoteFileType(overflow)).isEqualTo(FileType.OUTPUT);
    ExternalFilesKnowledge afterOverflow = helper.getExternalFilesKnowledge();
    assertThat(afterOverflow.tooManyOutputFilesSeen).isTrue();
    assertThat(afterOverflow.outputFilesSeen)
        .hasSize(ExternalFilesHelper.MAX_EXTERNAL_FILES_TO_TRACK);
  }

  @Test
  public void externalOtherFiles_includingModextwd_trackedUpToLimit() {
    ExternalFilesHelper helper =
        createHelper(ExternalFileAction.DEPEND_ON_EXTERNAL_PKG_FOR_EXTERNAL_REPO_PATHS);

    RootedPath modextwdFile =
        RootedPath.toRootedPath(
            Root.fromPath(outputBase),
            LabelConstants.MODULE_EXTENSION_CACHE_DIRECTORY.getRelative("ext/data"));
    assertThat(helper.getAndNoteFileType(modextwdFile)).isEqualTo(FileType.EXTERNAL_OTHER);

    Root absRoot = Root.absoluteRoot(fs);
    for (int i = 1; i < ExternalFilesHelper.MAX_EXTERNAL_FILES_TO_TRACK; i++) {
      RootedPath p = RootedPath.toRootedPath(absRoot, PathFragment.create("/external/file_" + i));
      assertThat(helper.getAndNoteFileType(p)).isEqualTo(FileType.EXTERNAL_OTHER);
    }

    ExternalFilesKnowledge atLimit = helper.getExternalFilesKnowledge();
    assertThat(atLimit.externalOtherFilesSeen)
        .hasSize(ExternalFilesHelper.MAX_EXTERNAL_FILES_TO_TRACK);
    assertThat(atLimit.tooManyExternalOtherFilesSeen).isFalse();

    // Re-seeing an already tracked path at the cap must not trip tooManyExternalOtherFilesSeen.
    assertThat(helper.getAndNoteFileType(modextwdFile)).isEqualTo(FileType.EXTERNAL_OTHER);
    assertThat(helper.getExternalFilesKnowledge().tooManyExternalOtherFilesSeen).isFalse();

    RootedPath overflow = RootedPath.toRootedPath(absRoot, PathFragment.create("/external/extra"));
    assertThat(helper.getAndNoteFileType(overflow)).isEqualTo(FileType.EXTERNAL_OTHER);
    assertThat(helper.getExternalFilesKnowledge().tooManyExternalOtherFilesSeen).isTrue();
  }

  @Test
  public void repoContentsCachePaths_classifiedByDepth_andTrackedSeparatelyFromExternalOther() {
    ExternalFilesHelper helper =
        createHelper(ExternalFileAction.DEPEND_ON_EXTERNAL_PKG_FOR_EXTERNAL_REPO_PATHS);

    Root absRoot = Root.absoluteRoot(fs);
    RootedPath cacheRoot = RootedPath.toRootedPath(absRoot, repoContentsCache.asFragment());
    RootedPath hashDir =
        RootedPath.toRootedPath(absRoot, repoContentsCache.getRelative("abc123").asFragment());
    RootedPath entryDir =
        RootedPath.toRootedPath(
            absRoot, repoContentsCache.getRelative("abc123/uuid-0").asFragment());
    RootedPath fileInsideEntry =
        RootedPath.toRootedPath(
            absRoot, repoContentsCache.getRelative("abc123/uuid-0/BUILD.bazel").asFragment());

    assertThat(helper.getAndNoteFileType(cacheRoot)).isEqualTo(FileType.REPO_CONTENTS_CACHE_DIRS);
    assertThat(helper.getAndNoteFileType(hashDir)).isEqualTo(FileType.REPO_CONTENTS_CACHE_DIRS);
    assertThat(helper.getAndNoteFileType(entryDir)).isEqualTo(FileType.REPO_CONTENTS_CACHE_ENTRY);
    assertThat(helper.getAndNoteFileType(fileInsideEntry)).isEqualTo(FileType.EXTERNAL_OTHER);

    // Adding more than MAX_EXTERNAL_FILES_TO_TRACK depth-2 entries must NOT trip
    // tooManyExternalOtherFilesSeen.
    int totalEntries = ExternalFilesHelper.MAX_EXTERNAL_FILES_TO_TRACK + 50;
    for (int i = 1; i < totalEntries; i++) {
      RootedPath entry =
          RootedPath.toRootedPath(
              absRoot, repoContentsCache.getRelative("hash_" + i + "/uuid_" + i).asFragment());
      assertThat(helper.getAndNoteFileType(entry)).isEqualTo(FileType.REPO_CONTENTS_CACHE_ENTRY);
    }

    ExternalFilesKnowledge knowledge = helper.getExternalFilesKnowledge();
    assertThat(knowledge.repoContentsCacheEntriesSeen).hasSize(totalEntries);
    assertThat(knowledge.externalOtherFilesSeen).containsExactly(fileInsideEntry);
    assertThat(knowledge.tooManyExternalOtherFilesSeen).isFalse();
    assertThat(knowledge.outputFilesSeen).isEmpty();
    assertThat(knowledge.tooManyOutputFilesSeen).isFalse();
  }

  @Test
  public void maybeHandleExternalFile_assumeNonExistentAndImmutable() throws Exception {
    ExternalFilesHelper helper =
        createHelper(ExternalFileAction.ASSUME_NON_EXISTENT_AND_IMMUTABLE_FOR_EXTERNAL_PATHS);
    SkyFunction.Environment env = mock(SkyFunction.Environment.class);

    RootedPath outputBasePath =
        RootedPath.toRootedPath(Root.fromPath(outputBase), PathFragment.EMPTY_FRAGMENT);
    RootedPath outputFile =
        RootedPath.toRootedPath(Root.fromPath(outputBase), PathFragment.create("linkTarget"));
    RootedPath cacheEntry =
        RootedPath.toRootedPath(
            Root.absoluteRoot(fs), repoContentsCache.getRelative("hash/uuid").asFragment());
    RootedPath externalOther =
        RootedPath.toRootedPath(Root.absoluteRoot(fs), PathFragment.create("/other/file"));
    RootedPath externalRepoFile =
        RootedPath.toRootedPath(
            Root.fromPath(outputBase),
            LabelConstants.EXTERNAL_REPOSITORY_LOCATION.getRelative("foo/bar"));

    assertThrows(
        NonexistentImmutableExternalFileException.class,
        () -> helper.maybeHandleExternalFile(outputBasePath, env));
    assertThrows(
        NonexistentImmutableExternalFileException.class,
        () -> helper.maybeHandleExternalFile(outputFile, env));
    assertThrows(
        NonexistentImmutableExternalFileException.class,
        () -> helper.maybeHandleExternalFile(cacheEntry, env));
    assertThrows(
        NonexistentImmutableExternalFileException.class,
        () -> helper.maybeHandleExternalFile(externalOther, env));
    assertThrows(
        IllegalStateException.class, () -> helper.maybeHandleExternalFile(externalRepoFile, env));
    verifyNoInteractions(env);
  }

  @Test
  public void maybeHandleExternalFile_outputBaseAndCacheEntry_noRepoDependency() throws Exception {
    ExternalFilesHelper helper =
        createHelper(ExternalFileAction.DEPEND_ON_EXTERNAL_PKG_FOR_EXTERNAL_REPO_PATHS);
    SkyFunction.Environment env = mock(SkyFunction.Environment.class);

    RootedPath outputBasePath =
        RootedPath.toRootedPath(Root.fromPath(outputBase), PathFragment.EMPTY_FRAGMENT);
    RootedPath cacheEntry =
        RootedPath.toRootedPath(
            Root.absoluteRoot(fs), repoContentsCache.getRelative("hash/uuid").asFragment());

    assertThat(helper.maybeHandleExternalFile(outputBasePath, env))
        .isEqualTo(FileType.EXTERNAL_REPO);
    assertThat(helper.maybeHandleExternalFile(cacheEntry, env))
        .isEqualTo(FileType.REPO_CONTENTS_CACHE_ENTRY);
    verifyNoInteractions(env);
  }

  @Test
  public void cloneWithFreshExternalFilesKnowledge_resetsAllTrackedState() {
    ExternalFilesHelper helper =
        createHelper(ExternalFileAction.DEPEND_ON_EXTERNAL_PKG_FOR_EXTERNAL_REPO_PATHS);

    Root outputBaseRoot = Root.fromPath(outputBase);
    Root absRoot = Root.absoluteRoot(fs);
    helper.getAndNoteFileType(
        RootedPath.toRootedPath(outputBaseRoot, PathFragment.EMPTY_FRAGMENT));
    helper.getAndNoteFileType(
        RootedPath.toRootedPath(absRoot, repoContentsCache.getRelative("hash/uuid").asFragment()));
    for (int i = 0; i <= ExternalFilesHelper.MAX_EXTERNAL_FILES_TO_TRACK; i++) {
      helper.getAndNoteFileType(
          RootedPath.toRootedPath(outputBaseRoot, PathFragment.create("out_" + i)));
      helper.getAndNoteFileType(
          RootedPath.toRootedPath(absRoot, PathFragment.create("/ext_" + i)));
    }

    ExternalFilesKnowledge fresh =
        helper.cloneWithFreshExternalFilesKnowledge().getExternalFilesKnowledge();
    assertThat(fresh.outputFilesSeen).isEmpty();
    assertThat(fresh.tooManyOutputFilesSeen).isFalse();
    assertThat(fresh.externalOtherFilesSeen).isEmpty();
    assertThat(fresh.tooManyExternalOtherFilesSeen).isFalse();
    assertThat(fresh.repoContentsCacheEntriesSeen).isEmpty();
    assertThat(fresh.anyFilesInExternalReposSeen).isFalse();
  }
}
