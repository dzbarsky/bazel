// Copyright 2017 The Bazel Authors. All rights reserved.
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

package com.google.devtools.build.lib.exec;

import static com.google.common.truth.Truth.assertThat;
import static com.google.devtools.build.lib.cmdline.LabelConstants.MAIN_REPO_DIR_NAME;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.ArtifactRoot.RootType;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.FilesetOutputSymlink;
import com.google.devtools.build.lib.actions.util.ActionsTestUtil;
import com.google.devtools.build.lib.analysis.Runfiles;
import com.google.devtools.build.lib.analysis.config.BuildConfigurationValue.RunfileSymlinksMode;
import com.google.devtools.build.lib.analysis.util.FakeRunfilesTree;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.SymlinkTargetType;
import com.google.devtools.build.lib.vfs.Symlinks;
import com.google.devtools.build.lib.vfs.XattrProvider;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Unit tests for {@link SymlinkTreeHelper}. */
@RunWith(TestParameterInjector.class)
public final class SymlinkTreeHelperTest {

  private enum TreeType {
    RUNFILES,
    FILESET
  }

  private final SymlinkCountingFileSystem fs = new SymlinkCountingFileSystem(true);
  private final Path execRoot = fs.getPath("/execroot");
  private final ArtifactRoot outputRoot =
      ArtifactRoot.asDerivedRoot(execRoot, RootType.OUTPUT, "out");

  @Before
  public void setUp() throws Exception {
    outputRoot.getRoot().asPath().createDirectoryAndParents();
  }

  @Test
  public void processFilesetLinks() {
    Artifact target1 = ActionsTestUtil.createArtifact(outputRoot, "target1");
    Artifact target2 = ActionsTestUtil.createArtifact(outputRoot, "target2");
    FileArtifactValue metadata =
        FileArtifactValue.createForNormalFile(new byte[] {1, 2, 3, 4}, null, 10);
    FilesetOutputSymlink link1 =
        new FilesetOutputSymlink(PathFragment.create("from1"), target1, metadata);
    FilesetOutputSymlink link2 =
        new FilesetOutputSymlink(PathFragment.create("from2"), target2, metadata);

    Map<PathFragment, PathFragment> symlinks =
        SymlinkTreeHelper.processFilesetLinks(ImmutableList.of(link1, link2));
    assertThat(symlinks)
        .containsExactly(
            PathFragment.create(MAIN_REPO_DIR_NAME + "/from1"),
            target1.getPath().asFragment(),
            PathFragment.create(MAIN_REPO_DIR_NAME + "/from2"),
            target2.getPath().asFragment());
  }

  @Test
  public void createSymlinks(@TestParameter TreeType treeType, @TestParameter boolean replace)
      throws Exception {
    Path treeRoot = execRoot.getRelative("foo.runfiles");
    Path inputManifestPath = execRoot.getRelative("foo.runfiles_manifest");
    Path outputManifestPath = execRoot.getRelative("foo.runfiles/MANIFEST");
    SymlinkTreeHelper helper =
        new SymlinkTreeHelper(inputManifestPath, outputManifestPath, treeRoot);

    Artifact file = ActionsTestUtil.createArtifact(outputRoot, "file");
    Artifact symlink = ActionsTestUtil.createUnresolvedSymlinkArtifact(outputRoot, "symlink");

    FileSystemUtils.writeContent(file.getPath(), UTF_8, "content");
    FileSystemUtils.ensureSymbolicLink(symlink.getPath(), "/path/to/target");

    Path treeWorkspace = treeRoot.getRelative(MAIN_REPO_DIR_NAME);
    Path treeEmpty = treeWorkspace.getRelative("empty");
    Path treeFile = treeWorkspace.getRelative("file");
    Path treeSymlink = treeWorkspace.getRelative("symlink");
    Path treeMissing = treeWorkspace.getRelative("missing");

    if (replace) {
      treeEmpty.createDirectoryAndParents();
      treeFile.createDirectoryAndParents();
      treeSymlink.createDirectoryAndParents();
      treeMissing.createDirectoryAndParents();
      treeWorkspace.chmod(000);
    }

    switch (treeType) {
      case RUNFILES -> {
        HashMap<PathFragment, Artifact> symlinkMap = new HashMap<>();
        symlinkMap.put(PathFragment.create(MAIN_REPO_DIR_NAME + "/empty"), null);
        symlinkMap.put(PathFragment.create(MAIN_REPO_DIR_NAME + "/file"), file);
        symlinkMap.put(PathFragment.create(MAIN_REPO_DIR_NAME + "/symlink"), symlink);

        helper.createRunfilesSymlinks(symlinkMap);
      }
      case FILESET -> {
        HashMap<PathFragment, PathFragment> symlinkMap = new HashMap<>();
        symlinkMap.put(PathFragment.create(MAIN_REPO_DIR_NAME + "/empty"), null);
        symlinkMap.put(
            PathFragment.create(MAIN_REPO_DIR_NAME + "/file"), file.getPath().asFragment());
        symlinkMap.put(
            PathFragment.create(MAIN_REPO_DIR_NAME + "/symlink"),
            PathFragment.create("/path/to/target"));

        helper.createFilesetSymlinks(symlinkMap);
      }
    }

    assertThat(treeRoot.isDirectory()).isTrue();
    assertThat(treeWorkspace.isDirectory()).isTrue();
    assertThat(treeEmpty.isFile()).isTrue();
    assertThat(FileSystemUtils.readContent(treeEmpty)).isEmpty();
    assertThat(treeFile.isSymbolicLink()).isTrue();
    assertThat(treeFile.readSymbolicLink()).isEqualTo(file.getPath().asFragment());
    assertThat(treeSymlink.isSymbolicLink()).isTrue();
    assertThat(treeSymlink.readSymbolicLink()).isEqualTo(PathFragment.create("/path/to/target"));
    assertThat(treeMissing.exists()).isFalse();
  }

  /** An in-memory file system that records symlink creations and may claim not to support them. */
  private static final class SymlinkCountingFileSystem extends InMemoryFileSystem {
    private final boolean supportsSymlinks;
    private final AtomicInteger symlinksCreated = new AtomicInteger();

    SymlinkCountingFileSystem(boolean supportsSymlinks) {
      super(DigestHashFunction.SHA256);
      this.supportsSymlinks = supportsSymlinks;
    }

    @Override
    public boolean supportsSymbolicLinksNatively(PathFragment path) {
      return supportsSymlinks;
    }

    @Override
    public void createSymbolicLink(
        PathFragment linkPath, PathFragment targetFragment, SymlinkTargetType type)
        throws IOException {
      symlinksCreated.incrementAndGet();
      super.createSymbolicLink(linkPath, targetFragment, type);
    }
  }

  @Test
  public void updateRunfiles_replacesSymlinkRootWithoutModifyingTarget(
      @TestParameter RunfileSymlinksMode mode, @TestParameter boolean manifestMatches)
      throws Exception {
    Path elsewhere = execRoot.getChild("elsewhere");
    elsewhere.createDirectory();
    String original = manifestMatches ? inputManifestContent() : "different";
    FileSystemUtils.writeContent(elsewhere.getChild("MANIFEST"), UTF_8, original);
    FileSystemUtils.writeContent(elsewhere.getChild("data"), UTF_8, "keep me");
    execRoot.getChild("foo.runfiles").createSymbolicLink(elsewhere);

    updateAndCheckRunfiles(mode);

    assertThat(FileSystemUtils.readContent(elsewhere.getChild("MANIFEST"), UTF_8))
        .isEqualTo(original);
    assertThat(FileSystemUtils.readContent(elsewhere.getChild("data"), UTF_8)).isEqualTo("keep me");
  }

  @Test
  public void updateRunfiles_repairsReadOnlyRoot(@TestParameter RunfileSymlinksMode mode)
      throws Exception {
    Path root = execRoot.getChild("foo.runfiles");
    root.createDirectory();
    FileSystemUtils.createEmptyFile(root.getChild("MANIFEST"));
    root.chmod(0500);

    updateAndCheckRunfiles(mode);
  }

  @Test
  public void updateRunfiles_replacesNonemptyManifestDirectory(
      @TestParameter RunfileSymlinksMode mode) throws Exception {
    execRoot.getRelative("foo.runfiles/MANIFEST/subdir").createDirectoryAndParents();

    updateAndCheckRunfiles(mode);
  }

  private String inputManifestContent() {
    return "data " + outputRoot.getRoot().asPath().getChild("data") + "\n";
  }

  private void updateAndCheckRunfiles(RunfileSymlinksMode mode) throws Exception {
    Artifact target = ActionsTestUtil.createArtifact(outputRoot, "data");
    Artifact manifest = ActionsTestUtil.createArtifact(outputRoot, "foo.runfiles_manifest");
    Path inputManifest = manifest.getPath();
    FileSystemUtils.writeContent(inputManifest, UTF_8, inputManifestContent());
    var tree =
        new FakeRunfilesTree(
            PathFragment.create("foo.runfiles"),
            new Runfiles.Builder().addRootSymlink(PathFragment.create("data"), target).build(),
            /* repoMappingManifest= */ null,
            mode,
            /* buildRunfileLinks= */ false);

    new RunfilesTreeUpdater(execRoot, new XattrProvider() {})
        .updateRunfiles(ActionsTestUtil.createArtifact(outputRoot, "foo.runfiles"), tree, manifest);

    Path root = execRoot.getChild("foo.runfiles");
    assertThat(root.isDirectory(Symlinks.NOFOLLOW)).isTrue();
    assertThat(FileSystemUtils.readContent(root.getChild("MANIFEST"), UTF_8))
        .isEqualTo(inputManifestContent());
    assertThat(root.getChild("data").exists(Symlinks.NOFOLLOW))
        .isEqualTo(mode == RunfileSymlinksMode.CREATE);
  }

  @Test
  public void writeManifest_keepsRunfileAtTemporaryPath() throws Exception {
    Path treeRoot = execRoot.getRelative("foo.runfiles");
    Path inputManifestPath = execRoot.getRelative("foo.runfiles_manifest");
    Path outputManifestPath = execRoot.getRelative("foo.runfiles/MANIFEST");
    SymlinkTreeHelper helper =
        new SymlinkTreeHelper(inputManifestPath, outputManifestPath, treeRoot);
    treeRoot.createDirectory();
    Path runfile = treeRoot.getRelative("MANIFEST.tmp");
    Path target = execRoot.getRelative("target");
    runfile.createSymbolicLink(target);

    helper.writeManifest(out -> out.write("foo bar\n".getBytes(UTF_8)));

    assertThat(runfile.readSymbolicLink()).isEqualTo(target.asFragment());
    assertThat(target.exists()).isFalse();
    assertThat(FileSystemUtils.readContent(outputManifestPath, UTF_8)).isEqualTo("foo bar\n");
  }

  @Test
  public void createSymlinks_existingFileSymlink(@TestParameter boolean supportsSymlinks)
      throws Exception {
    SymlinkCountingFileSystem fs = new SymlinkCountingFileSystem(supportsSymlinks);
    Path execRoot = fs.getPath("/execroot");
    ArtifactRoot outputRoot = ArtifactRoot.asDerivedRoot(execRoot, RootType.OUTPUT, "out");
    outputRoot.getRoot().asPath().createDirectoryAndParents();
    Path treeRoot = execRoot.getRelative("foo.runfiles");
    Path inputManifestPath = execRoot.getRelative("foo.runfiles_manifest");
    Path outputManifestPath = execRoot.getRelative("foo.runfiles/MANIFEST");
    SymlinkTreeHelper helper =
        new SymlinkTreeHelper(inputManifestPath, outputManifestPath, treeRoot);
    assertThat(helper.requiresExistingFileTargets()).isEqualTo(!supportsSymlinks);

    Artifact file = ActionsTestUtil.createArtifact(outputRoot, "file");
    FileSystemUtils.writeContent(file.getPath(), UTF_8, "content");
    Path treeFile = treeRoot.getRelative(MAIN_REPO_DIR_NAME + "/file");
    // Simulate a link that was created by a previous build (e.g. a junction to the file created
    // while it didn't exist yet).
    FileSystemUtils.ensureSymbolicLink(treeFile, file.getPath().asFragment());
    fs.symlinksCreated.set(0);

    HashMap<PathFragment, Artifact> symlinkMap = new HashMap<>();
    symlinkMap.put(PathFragment.create(MAIN_REPO_DIR_NAME + "/file"), file);
    helper.createRunfilesSymlinks(symlinkMap);

    assertThat(treeFile.readSymbolicLink()).isEqualTo(file.getPath().asFragment());
    // With native symlink support, the existing link is kept as-is. Without it, it must be
    // recreated so that the file system can replace it with a copy of the now existing file.
    assertThat(fs.symlinksCreated.get()).isEqualTo(supportsSymlinks ? 0 : 1);
  }

  @Test
  public void filesetChildReplacesConflictingParentLink(
      @TestParameter boolean existing,
      @TestParameter boolean parentFirst,
      @TestParameter boolean directoryTarget)
      throws Exception {
    Path root = execRoot.getRelative("prefix.runfiles");
    Path target = execRoot.getChild("target");
    Path preserved = directoryTarget ? target.getChild("preserved") : target;
    if (directoryTarget) {
      target.createDirectory();
    }
    FileSystemUtils.writeContent(preserved, UTF_8, "preserved");
    if (existing) {
      root.createDirectoryAndParents();
      root.getChild("parent").createSymbolicLink(target.asFragment());
    }
    var helper =
        new SymlinkTreeHelper(execRoot.getChild("manifest"), root.getChild("MANIFEST"), root);
    Map<PathFragment, PathFragment> links = new LinkedHashMap<>();
    if (parentFirst) {
      links.put(PathFragment.create("parent"), target.asFragment());
    }
    links.put(PathFragment.create("parent/child"), preserved.asFragment());
    if (!parentFirst) {
      links.put(PathFragment.create("parent"), target.asFragment());
    }
    fs.symlinksCreated.set(0);
    helper.createFilesetSymlinks(links);

    assertThat(root.getChild("parent").isDirectory(Symlinks.NOFOLLOW)).isTrue();
    assertThat(root.getRelative("parent/child").readSymbolicLink())
        .isEqualTo(preserved.asFragment());
    assertThat(FileSystemUtils.readContent(preserved, UTF_8)).isEqualTo("preserved");
    assertThat(fs.symlinksCreated.get()).isEqualTo(1);

    fs.symlinksCreated.set(0);
    helper.createFilesetSymlinks(links);
    assertThat(fs.symlinksCreated.get()).isEqualTo(0);
    assertThat(FileSystemUtils.readContent(preserved, UTF_8)).isEqualTo("preserved");
  }

  @Test
  public void replacesRunfilesRootSymlinkWithoutModifyingTarget() throws Exception {
    Path root = execRoot.getRelative("prefix.runfiles");
    Path target = execRoot.getChild("target");
    target.createDirectory();
    Path preserved = target.getChild("preserved");
    FileSystemUtils.writeContent(preserved, UTF_8, "preserved");
    root.createSymbolicLink(target.asFragment());
    var helper =
        new SymlinkTreeHelper(execRoot.getChild("manifest"), root.getChild("MANIFEST"), root);
    helper.createFilesetSymlinks(Map.of(PathFragment.create("link"), preserved.asFragment()));

    assertThat(root.isDirectory(Symlinks.NOFOLLOW)).isTrue();
    assertThat(root.getChild("link").readSymbolicLink()).isEqualTo(preserved.asFragment());
    assertThat(FileSystemUtils.readContent(preserved, UTF_8)).isEqualTo("preserved");
    assertThat(target.getChild("link").exists(Symlinks.NOFOLLOW)).isFalse();
  }

  @Test
  public void reconcilesDirectoryCreatedAfterParentListing() throws Exception {
    PathFragment raced = PathFragment.create("/tree/raced");
    FileSystem racingFs =
        new InMemoryFileSystem(DigestHashFunction.SHA256) {
          private boolean injected;

          @Override
          public boolean createDirectory(PathFragment path) throws IOException {
            if (path.equals(raced) && !injected) {
              injected = true;
              super.createDirectory(path);
              FileSystemUtils.createEmptyFile(getPath(path).getChild("obsolete"));
              getPath(path).chmod(0000);
              return false;
            }
            return super.createDirectory(path);
          }
        };
    Path root = racingFs.getPath("/tree");
    Artifact target = ActionsTestUtil.createArtifact(outputRoot, "target");
    var helper =
        new SymlinkTreeHelper(racingFs.getPath("/manifest"), root.getChild("MANIFEST"), root);
    helper.createRunfilesSymlinks(Map.of(PathFragment.create("raced/nested/link"), target));

    assertThat(root.getRelative("raced/obsolete").exists()).isFalse();
    assertThat(root.getRelative("raced/nested/link").readSymbolicLink())
        .isEqualTo(target.getPath().asFragment());
  }

  @Test
  public void reconcilesSymlinkCreatedAfterParentListing(@TestParameter boolean correctTarget)
      throws Exception {
    PathFragment raced = PathFragment.create("/tree/link");
    FileSystem racingFs =
        new InMemoryFileSystem(DigestHashFunction.SHA256) {
          private boolean injected;

          @Override
          public void createSymbolicLink(
              PathFragment path, PathFragment target, SymlinkTargetType type) throws IOException {
            if (path.equals(raced) && !injected) {
              injected = true;
              super.createSymbolicLink(
                  path, correctTarget ? target : PathFragment.create("/old-target"), type);
            }
            super.createSymbolicLink(path, target, type);
          }
        };
    Path root = racingFs.getPath("/tree");
    Artifact target = ActionsTestUtil.createArtifact(outputRoot, "target");
    var helper =
        new SymlinkTreeHelper(racingFs.getPath("/manifest"), root.getChild("MANIFEST"), root);
    helper.createRunfilesSymlinks(Map.of(PathFragment.create("link"), target));

    assertThat(root.getChild("link").readSymbolicLink()).isEqualTo(target.getPath().asFragment());
  }
}
