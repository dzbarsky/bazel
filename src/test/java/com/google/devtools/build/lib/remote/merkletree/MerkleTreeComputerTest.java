// Copyright 2025 The Bazel Authors. All rights reserved.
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
package com.google.devtools.build.lib.remote.merkletree;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.MoreCollectors.onlyElement;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.util.concurrent.Futures.immediateVoidFuture;
import static com.google.devtools.build.lib.util.StringEncoding.unicodeToInternal;

import build.bazel.remote.execution.v2.Digest;
import build.bazel.remote.execution.v2.Directory;
import build.bazel.remote.execution.v2.DirectoryNode;
import build.bazel.remote.execution.v2.FileNode;
import build.bazel.remote.execution.v2.RequestMetadata;
import com.google.common.collect.ImmutableClassToInstanceMap;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.devtools.build.lib.actions.ActionInput;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.DelegatingPairInputMetadataProvider;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.FilesetOutputTree;
import com.google.devtools.build.lib.actions.InputMetadataProvider;
import com.google.devtools.build.lib.actions.PathMapper;
import com.google.devtools.build.lib.actions.ResourceSet;
import com.google.devtools.build.lib.actions.RunfilesArtifactValue;
import com.google.devtools.build.lib.actions.RunfilesTree;
import com.google.devtools.build.lib.actions.SimpleSpawn;
import com.google.devtools.build.lib.actions.Spawn;
import com.google.devtools.build.lib.actions.SpawnInputs;
import com.google.devtools.build.lib.actions.util.ActionsTestUtil;
import com.google.devtools.build.lib.analysis.Runfiles;
import com.google.devtools.build.lib.analysis.util.AnalysisTestUtil;
import com.google.devtools.build.lib.clock.JavaClock;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.exec.util.FakeActionInputFileCache;
import com.google.devtools.build.lib.exec.util.FakeOwner;
import com.google.devtools.build.lib.exec.util.SpawnBuilder;
import com.google.devtools.build.lib.remote.ChunkLocationMap;
import com.google.devtools.build.lib.remote.RemoteExecutionCache;
import com.google.devtools.build.lib.remote.Scrubber;
import com.google.devtools.build.lib.remote.common.RemoteActionExecutionContext;
import com.google.devtools.build.lib.remote.util.DigestUtil;
import com.google.devtools.build.lib.remote.util.FakeSpawnExecutionContext;
import com.google.devtools.build.lib.remote.util.InMemoryCacheClient;
import com.google.devtools.build.lib.skyframe.TreeArtifactValue;
import com.google.devtools.build.lib.util.DeterministicWriter;
import com.google.devtools.build.lib.util.io.FileOutErr;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.SyscallCache;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import com.google.testing.junit.testparameterinjector.TestParameterValuesProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import javax.annotation.Nullable;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(TestParameterInjector.class)
public class MerkleTreeComputerTest {
  private Path execRoot;
  private ArtifactRoot artifactRoot;

  @Before
  public void setUp() throws IOException {
    var fs = new InMemoryFileSystem(new JavaClock(), DigestHashFunction.SHA256);
    execRoot = fs.getPath("/execroot/_main");
    execRoot.createDirectoryAndParents();
    artifactRoot = ArtifactRoot.asDerivedRoot(execRoot, ArtifactRoot.RootType.OUTPUT, "outputs");
    checkNotNull(artifactRoot.getRoot().asPath()).createDirectoryAndParents();
  }

  @Test
  public void testSubtreeComputationCancelled_subsequentReusingCallNotAffected() throws Exception {
    var fakeFileCache = new FakeActionInputFileCache();
    var treeArtifactInput =
        ActionsTestUtil.createTreeArtifactWithGeneratingAction(
            artifactRoot, "dir/subdir/tree_artifact");
    treeArtifactInput.getPath().createDirectoryAndParents();
    var treeArtifactBuilder = TreeArtifactValue.newBuilder(treeArtifactInput);
    var treeFileArtifact = Artifact.TreeFileArtifact.createTreeOutput(treeArtifactInput, "file");
    FileSystemUtils.writeContentAsLatin1(treeFileArtifact.getPath(), "file content");
    treeArtifactBuilder.putChild(
        treeFileArtifact, FileArtifactValue.createForTesting(treeFileArtifact));
    fakeFileCache.putTreeArtifact(treeArtifactInput, treeArtifactBuilder.build());
    var spawn = new SpawnBuilder().withInputs(treeArtifactInput).build();
    var merkleTreeComputer = createMerkleTreeComputer(/* uploader= */ null);

    var treeFileMetadataAccessed = new CountDownLatch(1);
    var delayedMetadataProvider =
        new DelegatingPairInputMetadataProvider(
            new InputMetadataProvider() {
              @Nullable
              @Override
              public FileArtifactValue getInputMetadataChecked(ActionInput input)
                  throws InterruptedException {
                if (input != treeFileArtifact || treeFileMetadataAccessed.getCount() == 0) {
                  return null;
                }
                treeFileMetadataAccessed.countDown();
                Thread.sleep(Long.MAX_VALUE);
                throw new IllegalStateException("not reached");
              }

              @Nullable
              @Override
              public TreeArtifactValue getTreeMetadata(ActionInput input) {
                return null;
              }

              @Nullable
              @Override
              public TreeArtifactValue getEnclosingTreeMetadata(PathFragment execPath) {
                return null;
              }

              @Nullable
              @Override
              public FilesetOutputTree getFileset(ActionInput input) {
                return null;
              }

              @Override
              public ImmutableMap<Artifact, FilesetOutputTree> getFilesets() {
                return ImmutableMap.of();
              }

              @Nullable
              @Override
              public RunfilesArtifactValue getRunfilesMetadata(ActionInput input) {
                return null;
              }

              @Nullable
              @Override
              public ImmutableList<RunfilesTree> getRunfilesTrees() {
                return null;
              }

              @Nullable
              @Override
              public ActionInput getInput(PathFragment execPath) {
                return null;
              }
            },
            fakeFileCache);
    var capturedThrowable = new AtomicReference<Throwable>();
    var buildThread =
        new Thread(
            () -> {
              try {
                var unused =
                    merkleTreeComputer.buildForSpawn(
                        spawn,
                        ImmutableSet.of(),
                        /* scrubber= */ null,
                        createSpawnExecutionContext(spawn, delayedMetadataProvider),
                        MerkleTreeComputer.BlobPolicy.KEEP);
              } catch (Throwable t) {
                if (t instanceof InterruptedException) {
                  Thread.currentThread().interrupt();
                }
                capturedThrowable.set(t);
              }
            });
    buildThread.start();
    // Wait until the Merkle subtree for the tree artifact started to build, then interrupt it.
    treeFileMetadataAccessed.await();
    buildThread.interrupt();
    buildThread.join();
    assertThat(capturedThrowable.get()).isInstanceOf(InterruptedException.class);

    // Expected to succeed despite the subtree computation having been canceled.
    var unused =
        merkleTreeComputer.buildForSpawn(
            spawn,
            ImmutableSet.of(),
            /* scrubber= */ null,
            createSpawnExecutionContext(spawn, fakeFileCache),
            MerkleTreeComputer.BlobPolicy.KEEP);
  }

  @Test
  public void testSubtreeComputationCancelled_concurrentReusingCallNotAffected() throws Throwable {
    var fakeFileCache = new FakeActionInputFileCache();
    var treeArtifactInput =
        ActionsTestUtil.createTreeArtifactWithGeneratingAction(
            artifactRoot, "dir/subdir/tree_artifact");
    treeArtifactInput.getPath().createDirectoryAndParents();
    var treeArtifactBuilder = TreeArtifactValue.newBuilder(treeArtifactInput);
    var treeFileArtifact = Artifact.TreeFileArtifact.createTreeOutput(treeArtifactInput, "file");
    FileSystemUtils.writeContentAsLatin1(treeFileArtifact.getPath(), "file content");
    treeArtifactBuilder.putChild(
        treeFileArtifact, FileArtifactValue.createForTesting(treeFileArtifact));
    fakeFileCache.putTreeArtifact(treeArtifactInput, treeArtifactBuilder.build());
    var spawn = new SpawnBuilder().withInputs(treeArtifactInput).build();
    var uploader = new CountingMerkleTreeUploader();
    var merkleTreeComputer = createMerkleTreeComputer(uploader);

    var treeFileMetadataAccessed = new CountDownLatch(1);
    var treeFileMetadataContinue = new CountDownLatch(1);
    var delayedMetadataProvider =
        new DelegatingPairInputMetadataProvider(
            new InputMetadataProvider() {
              @Nullable
              @Override
              public FileArtifactValue getInputMetadataChecked(ActionInput input)
                  throws InterruptedException {
                if (input == treeFileArtifact && treeFileMetadataAccessed.getCount() >= 0) {
                  treeFileMetadataAccessed.countDown();
                  treeFileMetadataContinue.await();
                }
                return null;
              }

              @Nullable
              @Override
              public TreeArtifactValue getTreeMetadata(ActionInput input) {
                return null;
              }

              @Nullable
              @Override
              public TreeArtifactValue getEnclosingTreeMetadata(PathFragment execPath) {
                return null;
              }

              @Nullable
              @Override
              public FilesetOutputTree getFileset(ActionInput input) {
                return null;
              }

              @Override
              public ImmutableMap<Artifact, FilesetOutputTree> getFilesets() {
                return ImmutableMap.of();
              }

              @Nullable
              @Override
              public RunfilesArtifactValue getRunfilesMetadata(ActionInput input) {
                return null;
              }

              @Nullable
              @Override
              public ImmutableList<RunfilesTree> getRunfilesTrees() {
                return null;
              }

              @Nullable
              @Override
              public ActionInput getInput(PathFragment execPath) {
                return null;
              }
            },
            fakeFileCache);
    var interruptedThreadThrowable = new AtomicReference<Throwable>();
    var interruptedThread =
        new Thread(
            () -> {
              try {
                var unused =
                    merkleTreeComputer.buildForSpawn(
                        spawn,
                        ImmutableSet.of(),
                        /* scrubber= */ null,
                        createSpawnExecutionContext(spawn, delayedMetadataProvider),
                        MerkleTreeComputer.BlobPolicy.KEEP);
              } catch (Throwable t) {
                if (t instanceof InterruptedException) {
                  Thread.currentThread().interrupt();
                }
                interruptedThreadThrowable.set(t);
              }
            });
    interruptedThread.start();
    // Wait until the Merkle subtree for the tree artifact started to build.
    treeFileMetadataAccessed.await();

    var unrelatedThreads = new ArrayList<Thread>();
    var unrelatedThreadThrowables = new ArrayList<AtomicReference<Throwable>>();
    for (int i = 0; i < 10; i++) {
      var capturedThrowable = new AtomicReference<Throwable>();
      unrelatedThreadThrowables.add(capturedThrowable);
      var thread =
          new Thread(
              () -> {
                try {
                  var unused =
                      merkleTreeComputer.buildForSpawn(
                          spawn,
                          ImmutableSet.of(),
                          /* scrubber= */ null,
                          createSpawnExecutionContext(spawn, fakeFileCache),
                          MerkleTreeComputer.BlobPolicy.KEEP);
                } catch (Throwable t) {
                  if (t instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                  }
                  capturedThrowable.set(t);
                }
              });
      thread.start();
      unrelatedThreads.add(thread);
      // Wait for the new subtree build to block on the first one.
      while (thread.getState() == Thread.State.RUNNABLE || thread.getState() == Thread.State.NEW) {
        Thread.sleep(Duration.ofMillis(10));
      }
    }

    // Interrupting the first build does not result in its subtree build future being canceled since
    // other threads are also waiting for it.
    interruptedThread.interrupt();
    treeFileMetadataContinue.countDown();
    interruptedThread.join();
    for (var thread : unrelatedThreads) {
      thread.join();
    }

    assertThat(interruptedThreadThrowable.get()).isInstanceOf(InterruptedException.class);
    for (var capturedThrowable : unrelatedThreadThrowables) {
      if (capturedThrowable.get() != null) {
        throw capturedThrowable.get();
      }
    }

    // All threads share a single upload of the subtree.
    assertThat(uploader.ensureInputsPresentCount.get()).isEqualTo(1);
  }

  @Test
  public void treeArtifactSubtree_reusedByLaterBuild() throws Exception {
    var fakeFileCache = new FakeActionInputFileCache();
    var treeArtifactInput =
        ActionsTestUtil.createTreeArtifactWithGeneratingAction(
            artifactRoot, "dir/subdir/reused_tree_artifact");
    treeArtifactInput.getPath().createDirectoryAndParents();
    var treeArtifactBuilder = TreeArtifactValue.newBuilder(treeArtifactInput);
    var treeFileArtifact = Artifact.TreeFileArtifact.createTreeOutput(treeArtifactInput, "file");
    FileSystemUtils.writeContentAsLatin1(treeFileArtifact.getPath(), "reused file content");
    treeArtifactBuilder.putChild(
        treeFileArtifact, FileArtifactValue.createForTesting(treeFileArtifact));
    fakeFileCache.putTreeArtifact(treeArtifactInput, treeArtifactBuilder.build());
    var spawn = new SpawnBuilder().withInputs(treeArtifactInput).build();
    var uploader = new CountingMerkleTreeUploader();

    for (int i = 0; i < 2; i++) {
      var unused =
          createMerkleTreeComputer(uploader)
              .buildForSpawn(
                  spawn,
                  ImmutableSet.of(),
                  /* scrubber= */ null,
                  createSpawnExecutionContext(spawn, fakeFileCache),
                  MerkleTreeComputer.BlobPolicy.KEEP);
    }

    assertThat(uploader.ensureInputsPresentCount.get()).isEqualTo(1);
  }

  @Test
  public void runfilesTreeSubtree_reusedByLaterBuild() throws Exception {
    var fakeFileCache = new FakeActionInputFileCache();
    var runfile = ActionsTestUtil.createArtifact(artifactRoot, "pkg/tool");
    runfile.getPath().getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(runfile.getPath(), "tool content");
    fakeFileCache.put(runfile, FileArtifactValue.createForTesting(runfile));
    var runfilesTreeArtifact =
        ActionsTestUtil.createRunfilesArtifact(
            artifactRoot,
            artifactRoot.getExecPath().getRelative("pkg/tool.runfiles").getPathString());
    fakeFileCache.putRunfilesTree(
        runfilesTreeArtifact,
        AnalysisTestUtil.createRunfilesTree(
            runfilesTreeArtifact.getExecPath(),
            new Runfiles.Builder().addArtifact(runfile).build()));
    var spawn = new SpawnBuilder().withInputs(runfilesTreeArtifact).build();
    var uploader = new CountingMerkleTreeUploader();

    for (int i = 0; i < 2; i++) {
      var unused =
          createMerkleTreeComputer(uploader)
              .buildForSpawn(
                  spawn,
                  ImmutableSet.of(),
                  /* scrubber= */ null,
                  createSpawnExecutionContext(spawn, fakeFileCache),
                  MerkleTreeComputer.BlobPolicy.KEEP);
    }

    assertThat(uploader.ensureInputsPresentCount.get()).isEqualTo(1);
  }

  @Test
  public void sourceDirectorySubtree_reusedByLaterBuild() throws Exception {
    var sourceRoot = ArtifactRoot.asSourceRoot(Root.fromPath(execRoot));
    var sourceDirectory =
        ActionsTestUtil.createArtifactWithExecPath(sourceRoot, PathFragment.create("src_dir"));
    var sourceDirectoryPath = sourceDirectory.getPath();
    sourceDirectoryPath.createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(
        sourceDirectoryPath.getChild("file"), "source directory file content");
    var fakeFileCache = new FakeActionInputFileCache();
    fakeFileCache.put(sourceDirectory, FileArtifactValue.createForTesting(sourceDirectoryPath));
    var spawn = new SpawnBuilder().withInputs(sourceDirectory).build();
    var uploader = new CountingMerkleTreeUploader();

    for (int i = 0; i < 2; i++) {
      var unused =
          createMerkleTreeComputer(uploader)
              .buildForSpawn(
                  spawn,
                  ImmutableSet.of(),
                  /* scrubber= */ null,
                  createSpawnExecutionContext(spawn, fakeFileCache),
                  MerkleTreeComputer.BlobPolicy.KEEP);
    }

    assertThat(uploader.ensureInputsPresentCount.get()).isEqualTo(1);
  }

  @Test
  public void sourceDirectoryOutsideExecRoot_uploadsMissingChild() throws Exception {
    var sourceRoot =
        ArtifactRoot.asSourceRoot(Root.fromPath(execRoot.getFileSystem().getPath("/repo-cache")));
    var sourceDirectory =
        ActionsTestUtil.createArtifactWithExecPath(sourceRoot, PathFragment.create("sysroot"));
    var child = sourceDirectory.getPath().getRelative("include/header.h");
    child.getParentDirectory().createDirectoryAndParents();
    byte[] contents = {1, 2, 3};
    FileSystemUtils.writeContent(child, contents);
    assertThat(execRoot.getRelative(sourceDirectory.getExecPath()).exists()).isFalse();

    var metadata = new FakeActionInputFileCache();
    metadata.put(sourceDirectory, FileArtifactValue.createForTesting(sourceDirectory));
    var spawn = new SpawnBuilder().withInputs(sourceDirectory).build();
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var digest = digestUtil.compute(contents);
    var cacheClient = new InMemoryCacheClient();
    var cache =
        new RemoteExecutionCache(
            cacheClient,
            /* diskCacheClient= */ null,
            /* symlinkTemplate= */ null,
            digestUtil,
            /* chunkingFunction= */ null,
            new ChunkLocationMap());
    try {
      var tree =
          createMerkleTreeComputer(cache)
              .buildForSpawn(
                  spawn,
                  ImmutableSet.of(),
                  /* scrubber= */ null,
                  createSpawnExecutionContext(spawn, metadata),
                  MerkleTreeComputer.BlobPolicy.KEEP);

      assertThat(tree.inputFiles()).isEqualTo(1);
      assertThat(cacheClient.getNumFindMissingDigests()).containsEntry(digest, 1);
      var context = RemoteActionExecutionContext.create(RequestMetadata.getDefaultInstance());
      assertThat(cache.downloadBlob(context, digest).get()).isEqualTo(contents);
    } finally {
      cache.release();
    }
  }

  @Test
  public void duplicateMappedPath_sameDigest_succeeds() throws Exception {
    // Two artifacts from different configurations that map to the same path with identical content.
    var fastbuildRoot =
        ArtifactRoot.asDerivedRoot(
            execRoot, ArtifactRoot.RootType.OUTPUT, "outputs", "k8-fastbuild", "bin");
    checkNotNull(fastbuildRoot.getRoot().asPath()).createDirectoryAndParents();
    var stRoot =
        ArtifactRoot.asDerivedRoot(
            execRoot, ArtifactRoot.RootType.OUTPUT, "outputs", "k8-fastbuild-ST-1234", "bin");
    checkNotNull(stRoot.getRoot().asPath()).createDirectoryAndParents();

    Artifact artifact1 = ActionsTestUtil.createArtifact(fastbuildRoot, "pkg/foo.h");
    Artifact artifact2 = ActionsTestUtil.createArtifact(stRoot, "pkg/foo.h");
    artifact1.getPath().getParentDirectory().createDirectoryAndParents();
    artifact2.getPath().getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(artifact1.getPath(), "same content");
    FileSystemUtils.writeContentAsLatin1(artifact2.getPath(), "same content");

    FakeActionInputFileCache cache = new FakeActionInputFileCache();
    FileArtifactValue metadata1 = FileArtifactValue.createForTesting(artifact1);
    FileArtifactValue metadata2 = FileArtifactValue.createForTesting(artifact2);
    cache.put(artifact1, metadata1);
    cache.put(artifact2, metadata2);

    // PathMapper that strips the config segment
    PathMapper strippingMapper =
        new PathMapper() {
          @Override
          public PathFragment map(PathFragment execPath) {
            if (execPath.startsWith(PathFragment.create("outputs"))
                && execPath.segmentCount() >= 3) {
              return execPath
                  .subFragment(0, 1)
                  .getRelative("cfg")
                  .getRelative(execPath.subFragment(2));
            }
            return execPath;
          }
        };

    Spawn spawn =
        new SpawnBuilder().withInputs(artifact1, artifact2).setPathMapper(strippingMapper).build();
    var merkleTreeComputer = createMerkleTreeComputer(/* uploader= */ null);

    // Should succeed without error — same digest allows the collision
    var unused =
        merkleTreeComputer.buildForSpawn(
            spawn,
            ImmutableSet.of(),
            /* scrubber= */ null,
            createSpawnExecutionContext(spawn, cache),
            MerkleTreeComputer.BlobPolicy.KEEP);
  }

  /** Relative paths covering the empty path, nesting, siblings and segments sharing a prefix. */
  private static final class DirectoryProvider extends TestParameterValuesProvider {
    @Override
    public ImmutableList<?> provideValues(Context context) {
      return ImmutableList.of(
          "", "a", "ab", "a/b", "a/bc", "ab/c", "a/b/c", "a/b/d", "z", "a/é", "a/ê");
    }
  }

  @Test
  public void buildForSpawn_directoryTransitions(
      @TestParameter(valuesProvider = DirectoryProvider.class) String firstDirectory,
      @TestParameter(valuesProvider = DirectoryProvider.class) String secondDirectory)
      throws Exception {
    var sourceRoot = ArtifactRoot.asSourceRoot(Root.fromPath(execRoot));
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var fakeFileCache = new FakeActionInputFileCache();
    var spawnBuilder = new SpawnBuilder();
    var directories = ImmutableList.of(firstDirectory, secondDirectory);
    for (int i = 0; i < directories.size(); i++) {
      var execPath =
          PathFragment.create(unicodeToInternal(directories.get(i))).getRelative("file" + i);
      var artifact = ActionsTestUtil.createArtifactWithExecPath(sourceRoot, execPath);
      artifact.getPath().getParentDirectory().createDirectoryAndParents();
      FileSystemUtils.writeContentAsLatin1(artifact.getPath(), "content" + i);
      fakeFileCache.put(artifact, FileArtifactValue.createForTesting(artifact));
      spawnBuilder.withInputs(artifact);
    }
    var spawn = spawnBuilder.build();

    var merkleTree =
        (MerkleTree.Uploadable)
            createMerkleTreeComputer(/* uploader= */ null)
                .buildForSpawn(
                    spawn,
                    ImmutableSet.of(),
                    /* scrubber= */ null,
                    createSpawnExecutionContext(spawn, fakeFileCache),
                    MerkleTreeComputer.BlobPolicy.KEEP);

    assertThat(merkleTree.inputFiles()).isEqualTo(2);
    for (int i = 0; i < directories.size(); i++) {
      String directory = directories.get(i);
      Directory dir =
          findDirectory(merkleTree, directory.isEmpty() ? new String[0] : directory.split("/"));
      assertThat(dir.getFilesList())
          .contains(
              FileNode.newBuilder()
                  .setName("file" + i)
                  .setDigest(digestUtil.computeAsUtf8("content" + i))
                  .setIsExecutable(true)
                  .build());
      assertThat(dir.getFilesCount()).isEqualTo(firstDirectory.equals(secondDirectory) ? 2 : 1);
    }

    assertThat(
            createMerkleTreeComputer(/* uploader= */ null)
                .buildForSpawn(
                    spawn,
                    ImmutableSet.of(),
                    /* scrubber= */ null,
                    createSpawnExecutionContext(spawn, fakeFileCache),
                    MerkleTreeComputer.BlobPolicy.DISCARD)
                .digest())
        .isEqualTo(merkleTree.digest());
  }

  @Test
  public void duplicateTreeArtifactInput_stagedOnce() throws Exception {
    var fakeFileCache = new FakeActionInputFileCache();
    var treeArtifact =
        ActionsTestUtil.createTreeArtifactWithGeneratingAction(artifactRoot, "pkg/gen_src");
    treeArtifact.getPath().createDirectoryAndParents();
    var treeArtifactBuilder = TreeArtifactValue.newBuilder(treeArtifact);
    var treeFileArtifact = Artifact.TreeFileArtifact.createTreeOutput(treeArtifact, "gen.cc");
    FileSystemUtils.writeContentAsLatin1(treeFileArtifact.getPath(), "int main() {}");
    treeArtifactBuilder.putChild(
        treeFileArtifact, FileArtifactValue.createForTesting(treeFileArtifact));
    fakeFileCache.putTreeArtifact(treeArtifact, treeArtifactBuilder.build());

    // The same input can appear in both the mandatory and the discovered input set of an
    // input-discovering action, which are not deduplicated against each other.
    var spawn =
        new SimpleSpawn(
            new FakeOwner("Mnemonic", "progress message", "//dummy:label"),
            ImmutableList.of("cmd"),
            ImmutableMap.of(),
            ImmutableMap.of(),
            SpawnInputs.of(
                NestedSetBuilder.<ActionInput>create(Order.STABLE_ORDER, treeArtifact),
                NestedSetBuilder.<ActionInput>create(Order.STABLE_ORDER, treeArtifact),
                ImmutableList.of()),
            NestedSetBuilder.emptySet(Order.STABLE_ORDER),
            ImmutableSet.of(),
            /* mandatoryOutputs= */ null,
            ResourceSet.ZERO);
    var merkleTree =
        (MerkleTree.Uploadable)
            createMerkleTreeComputer(/* uploader= */ null)
                .buildForSpawn(
                    spawn,
                    ImmutableSet.of(),
                    /* scrubber= */ null,
                    createSpawnExecutionContext(spawn, fakeFileCache),
                    MerkleTreeComputer.BlobPolicy.KEEP);

    Directory pkgDir = findDirectory(merkleTree, "outputs", "pkg");
    assertThat(pkgDir.getDirectoriesList().stream().map(DirectoryNode::getName))
        .containsExactly("gen_src");
    assertThat(pkgDir.getFilesList()).isEmpty();
  }

  @Test
  public void allInputsScrubbed_producesEmptyTree() throws Exception {
    var fakeFileCache = new FakeActionInputFileCache();
    var artifact = ActionsTestUtil.createArtifact(artifactRoot, "dir/file");
    artifact.getPath().getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(artifact.getPath(), "content");
    fakeFileCache.put(artifact, FileArtifactValue.createForTesting(artifact));
    var spawn = new SpawnBuilder().withInputs(artifact).build();
    var scrubConfig = Files.createTempFile("scrub", ".cfg");
    Files.writeString(scrubConfig, "rules { transform { omitted_inputs: \".*\" } }");
    var scrubber = Scrubber.parse(scrubConfig.toString());
    Files.deleteIfExists(scrubConfig);
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);

    var merkleTree =
        (MerkleTree.Uploadable)
            createMerkleTreeComputer(/* uploader= */ null)
                .buildForSpawn(
                    spawn,
                    ImmutableSet.of(),
                    scrubber,
                    createSpawnExecutionContext(spawn, fakeFileCache),
                    MerkleTreeComputer.BlobPolicy.KEEP);

    assertThat(merkleTree.digest()).isEqualTo(digestUtil.compute(new byte[0]));
    assertThat(merkleTree.inputFiles()).isEqualTo(0);
    assertThat(merkleTree.inputBytes()).isEqualTo(0);
    assertThat(merkleTree.blobs()).isEmpty();

    var discarded =
        createMerkleTreeComputer(/* uploader= */ null)
            .buildForSpawn(
                spawn,
                ImmutableSet.of(),
                scrubber,
                createSpawnExecutionContext(spawn, fakeFileCache),
                MerkleTreeComputer.BlobPolicy.DISCARD);
    assertThat(discarded).isInstanceOf(MerkleTree.RootOnly.BlobsDiscarded.class);
    assertThat(discarded.digest()).isEqualTo(merkleTree.digest());
    assertThat(discarded.inputFiles()).isEqualTo(0);
    assertThat(discarded.inputBytes()).isEqualTo(0);
  }

  @Test
  public void discardMatchesKeep_complexTreeAndHashFunctions() throws Exception {
    var sourceRoot = ArtifactRoot.asSourceRoot(Root.fromPath(execRoot));
    var fakeFileCache = new FakeActionInputFileCache();
    var spawnBuilder = new SpawnBuilder();
    Set<PathFragment> toolFiles = new HashSet<>();

    // 1. Empty, small, and large (>16KB) files, both tool and non-tool.
    byte[] largeBytes = new byte[20_000];
    for (int i = 0; i < largeBytes.length; i++) {
      largeBytes[i] = (byte) (i * 13 + 7);
    }
    var emptyFile = ActionsTestUtil.createArtifact(artifactRoot, "files/empty");
    emptyFile.getPath().getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContent(emptyFile.getPath(), new byte[0]);
    fakeFileCache.put(emptyFile, FileArtifactValue.createForTesting(emptyFile));
    spawnBuilder.withInput(emptyFile);

    var largeToolFile = ActionsTestUtil.createArtifact(artifactRoot, "files/large_tool.bin");
    FileSystemUtils.writeContent(largeToolFile.getPath(), largeBytes);
    fakeFileCache.put(largeToolFile, FileArtifactValue.createForTesting(largeToolFile));
    spawnBuilder.withInput(largeToolFile);
    toolFiles.add(largeToolFile.getExecPath());

    // 2. Partial prefix siblings (a/b/x, a/bc/y, a/b-c/z, ab/c/w).
    for (String rel : ImmutableList.of("a/b/x", "a/bc/y", "a/b-c/z", "ab/c/w")) {
      var art = ActionsTestUtil.createArtifactWithExecPath(sourceRoot, PathFragment.create(rel));
      art.getPath().getParentDirectory().createDirectoryAndParents();
      FileSystemUtils.writeContentAsLatin1(art.getPath(), "content-" + rel);
      fakeFileCache.put(art, FileArtifactValue.createForTesting(art));
      spawnBuilder.withInput(art);
    }

    // 3. Deep nesting (>18 levels) to exercise DiscardDirectoryEncoder depth trimming (>16).
    StringBuilder deepPath = new StringBuilder();
    for (int i = 0; i < 20; i++) {
      deepPath.append("d").append(i).append('/');
    }
    var deepFile =
        ActionsTestUtil.createArtifactWithExecPath(
            sourceRoot, PathFragment.create(deepPath + "leaf.txt"));
    deepFile.getPath().getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(deepFile.getPath(), "deep-leaf");
    fakeFileCache.put(deepFile, FileArtifactValue.createForTesting(deepFile));
    spawnBuilder.withInput(deepFile);

    // 4. Long filename (>128 bytes for multi-byte protobuf length varint).
    String longName = "long_" + "x".repeat(160) + ".dat";
    var longFile =
        ActionsTestUtil.createArtifactWithExecPath(
            sourceRoot, PathFragment.create("longdir/" + longName));
    longFile.getPath().getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(longFile.getPath(), "long-name-content");
    fakeFileCache.put(longFile, FileArtifactValue.createForTesting(longFile));
    spawnBuilder.withInput(longFile);

    // 5. Non-ASCII UTF-8 names (accented, CJK, emoji) and raw non-UTF-8 Latin-1 internal bytes.
    for (String unicodeRel :
        ImmutableList.of("u/café/file.txt", "u/日本語/ファイル", "u/dir_🚀/item")) {
      var art =
          ActionsTestUtil.createArtifactWithExecPath(
              sourceRoot, PathFragment.create(unicodeToInternal(unicodeRel)));
      art.getPath().getParentDirectory().createDirectoryAndParents();
      FileSystemUtils.writeContentAsLatin1(art.getPath(), "unicode-" + unicodeRel);
      fakeFileCache.put(art, FileArtifactValue.createForTesting(art));
      spawnBuilder.withInput(art);
    }
    var invalidUtf8Internal =
        ActionsTestUtil.createArtifactWithExecPath(
            sourceRoot, PathFragment.create("u/raw_\u00ff\u00fe/bin_\u0080"));
    invalidUtf8Internal.getPath().getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(invalidUtf8Internal.getPath(), "raw-bytes");
    fakeFileCache.put(
        invalidUtf8Internal, FileArtifactValue.createForTesting(invalidUtf8Internal));
    spawnBuilder.withInput(invalidUtf8Internal);

    // 6. UnresolvedSymlinkArtifacts (relative, absolute, non-ASCII target, tool symlink).
    var relSymlink =
        ActionsTestUtil.createUnresolvedSymlinkArtifact(artifactRoot, "links/rel_link");
    relSymlink.getPath().getParentDirectory().createDirectoryAndParents();
    relSymlink.getPath().createSymbolicLink(PathFragment.create("../files/empty"));
    fakeFileCache.put(relSymlink, FileArtifactValue.createForUnresolvedSymlink(relSymlink));
    spawnBuilder.withInput(relSymlink);

    var absToolSymlink =
        ActionsTestUtil.createUnresolvedSymlinkArtifact(artifactRoot, "links/abs_tool_link");
    absToolSymlink
        .getPath()
        .createSymbolicLink(PathFragment.create(unicodeToInternal("/opt/ツール/bin")));
    fakeFileCache.put(
        absToolSymlink, FileArtifactValue.createForUnresolvedSymlink(absToolSymlink));
    spawnBuilder.withInput(absToolSymlink);
    toolFiles.add(absToolSymlink.getExecPath());

    // 7. VirtualActionInputs (tool and non-tool).
    var virtualInput =
        ActionsTestUtil.createVirtualActionInput("virtual/params.txt", "virtual payload");
    var virtualTool =
        ActionsTestUtil.createVirtualActionInput("virtual/tool_params.txt", "virtual tool payload");
    spawnBuilder.withInputs(virtualInput, virtualTool);
    toolFiles.add(virtualTool.getExecPath());

    // 8. TreeArtifact input (regular + tool) and EmptyInputDirectory (tree artifact output).
    var treeArtifact =
        ActionsTestUtil.createTreeArtifactWithGeneratingAction(artifactRoot, "trees/non_tool_tree");
    treeArtifact.getPath().createDirectoryAndParents();
    var treeBuilder = TreeArtifactValue.newBuilder(treeArtifact);
    var treeChild1 = Artifact.TreeFileArtifact.createTreeOutput(treeArtifact, "sub/c1.txt");
    var treeChild2 = Artifact.TreeFileArtifact.createTreeOutput(treeArtifact, "c2.txt");
    treeChild1.getPath().getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(treeChild1.getPath(), "tree-c1");
    FileSystemUtils.writeContentAsLatin1(treeChild2.getPath(), "tree-c2");
    treeBuilder.putChild(treeChild1, FileArtifactValue.createForTesting(treeChild1));
    treeBuilder.putChild(treeChild2, FileArtifactValue.createForTesting(treeChild2));
    fakeFileCache.putTreeArtifact(treeArtifact, treeBuilder.build());
    spawnBuilder.withInput(treeArtifact);

    var toolTree =
        ActionsTestUtil.createTreeArtifactWithGeneratingAction(artifactRoot, "trees/tool_tree");
    toolTree.getPath().createDirectoryAndParents();
    var toolTreeBuilder = TreeArtifactValue.newBuilder(toolTree);
    var toolTreeChild = Artifact.TreeFileArtifact.createTreeOutput(toolTree, "bin/helper");
    toolTreeChild.getPath().getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(toolTreeChild.getPath(), "helper-bin");
    toolTreeBuilder.putChild(toolTreeChild, FileArtifactValue.createForTesting(toolTreeChild));
    fakeFileCache.putTreeArtifact(toolTree, toolTreeBuilder.build());
    spawnBuilder.withInput(toolTree);
    toolFiles.add(toolTree.getExecPath());

    var outputTreeDir =
        ActionsTestUtil.createTreeArtifactWithGeneratingAction(artifactRoot, "empty_out/dir");
    spawnBuilder.withOutput(outputTreeDir);

    // 9. RunfilesArtifact.
    var runfile = ActionsTestUtil.createArtifact(artifactRoot, "rf/data.txt");
    runfile.getPath().getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(runfile.getPath(), "runfile-data");
    fakeFileCache.put(runfile, FileArtifactValue.createForTesting(runfile));
    var runfilesArtifact =
        ActionsTestUtil.createRunfilesArtifact(
            artifactRoot, artifactRoot.getExecPath().getRelative("rf/app.runfiles").getPathString());
    fakeFileCache.putRunfilesTree(
        runfilesArtifact,
        AnalysisTestUtil.createRunfilesTree(
            runfilesArtifact.getExecPath(), new Runfiles.Builder().addArtifact(runfile).build()));
    spawnBuilder.withInput(runfilesArtifact);

    // 10. Source directory with a shadowed child file.
    var srcDir =
        ActionsTestUtil.createArtifactWithExecPath(sourceRoot, PathFragment.create("srcdir"));
    srcDir.getPath().createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(srcDir.getPath().getChild("a.txt"), "from-srcdir");
    FileSystemUtils.writeContentAsLatin1(srcDir.getPath().getChild("b.txt"), "b-from-srcdir");
    fakeFileCache.put(srcDir, FileArtifactValue.createForTesting(srcDir.getPath()));
    spawnBuilder.withInput(srcDir);

    var shadowedChild =
        ActionsTestUtil.createArtifactWithExecPath(
            sourceRoot, PathFragment.create("srcdir/a.txt"));
    fakeFileCache.put(shadowedChild, FileArtifactValue.createForTesting(shadowedChild));
    spawnBuilder.withInput(shadowedChild);

    // 11. Directory whose only file gets scrubbed out (leaving a scrubbed-to-empty subdir).
    var scrubbedFile =
        ActionsTestUtil.createArtifactWithExecPath(
            sourceRoot, PathFragment.create("scrub_me/gone.txt"));
    scrubbedFile.getPath().getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(scrubbedFile.getPath(), "will-be-scrubbed");
    fakeFileCache.put(scrubbedFile, FileArtifactValue.createForTesting(scrubbedFile));
    spawnBuilder.withInput(scrubbedFile);

    var scrubConfig = Files.createTempFile("scrub_complex", ".cfg");
    Files.writeString(scrubConfig, "rules { transform { omitted_inputs: \"^scrub_me/.*\" } }");
    var scrubber = Scrubber.parse(scrubConfig.toString());
    Files.deleteIfExists(scrubConfig);

    // 12. Duplicate input (same digest).
    spawnBuilder.withInput(emptyFile);

    var spawn = spawnBuilder.build();
    var toolFileSet = ImmutableSet.copyOf(toolFiles);

    for (DigestHashFunction hashFn : DigestHashFunction.getPossibleHashFunctions()) {
      var computer = createMerkleTreeComputer(/* uploader= */ null, hashFn);
      // Run twice on the same thread to verify thread-local encoder state reset & trimming.
      for (int iter = 0; iter < 2; iter++) {
        var keep =
            computer.buildForSpawn(
                spawn,
                toolFileSet,
                scrubber,
                createSpawnExecutionContext(spawn, fakeFileCache),
                MerkleTreeComputer.BlobPolicy.KEEP);
        var discard =
            computer.buildForSpawn(
                spawn,
                toolFileSet,
                scrubber,
                createSpawnExecutionContext(spawn, fakeFileCache),
                MerkleTreeComputer.BlobPolicy.DISCARD);

        assertThat(discard).isInstanceOf(MerkleTree.RootOnly.BlobsDiscarded.class);
        assertThat(discard.digest()).isEqualTo(keep.digest());
        assertThat(discard.inputFiles()).isEqualTo(keep.inputFiles());
        assertThat(discard.inputBytes()).isEqualTo(keep.inputBytes());
      }
    }
  }

  @Test
  public void discardMatchesKeep_randomizedTrees() throws Exception {
    var sourceRoot = ArtifactRoot.asSourceRoot(Root.fromPath(execRoot));
    var computer = createMerkleTreeComputer(/* uploader= */ null, DigestHashFunction.SHA256);
    var rng = new Random(0xB13_CAFE_1234L);
    String[] dirSegs = {"a", "ab", "a-b", "b", "c", "dir", "é", "日"};

    for (int trial = 0; trial < 50; trial++) {
      var fakeFileCache = new FakeActionInputFileCache();
      var spawnBuilder = new SpawnBuilder();
      Set<PathFragment> toolFiles = new HashSet<>();
      Set<String> usedPaths = new HashSet<>();

      int itemCount = 1 + rng.nextInt(30);
      for (int i = 0; i < itemCount; i++) {
        int depth = rng.nextInt(7);
        StringBuilder relBuilder = new StringBuilder();
        relBuilder.append("t").append(trial);
        for (int d = 0; d < depth; d++) {
          relBuilder.append('/').append(dirSegs[rng.nextInt(dirSegs.length)]);
        }
        String name = "item_" + i + (rng.nextInt(8) == 0 ? "_é" : "");
        String relUnicode = relBuilder + "/" + name;
        String relInternal = unicodeToInternal(relUnicode);
        if (!usedPaths.add(relInternal)) {
          continue;
        }
        int kind = rng.nextInt(10);
        boolean isTool = rng.nextInt(4) == 0;
        if (kind < 6) {
          // Regular file
          var art =
              ActionsTestUtil.createArtifactWithExecPath(
                  sourceRoot, PathFragment.create(relInternal));
          art.getPath().getParentDirectory().createDirectoryAndParents();
          int size = rng.nextInt(5) == 0 ? 0 : (1 + rng.nextInt(256));
          byte[] data = new byte[size];
          rng.nextBytes(data);
          FileSystemUtils.writeContent(art.getPath(), data);
          fakeFileCache.put(art, FileArtifactValue.createForTesting(art));
          spawnBuilder.withInput(art);
          if (isTool) {
            toolFiles.add(art.getExecPath());
          }
        } else if (kind < 8) {
          // Unresolved symlink
          var sym =
              ActionsTestUtil.createUnresolvedSymlinkArtifact(
                  artifactRoot, relInternal);
          sym.getPath().getParentDirectory().createDirectoryAndParents();
          String target = rng.nextBoolean() ? "../target_" + i : unicodeToInternal("/abs/目標_" + i);
          sym.getPath().createSymbolicLink(PathFragment.create(target));
          fakeFileCache.put(sym, FileArtifactValue.createForUnresolvedSymlink(sym));
          spawnBuilder.withInput(sym);
          if (isTool) {
            toolFiles.add(sym.getExecPath());
          }
        } else if (kind == 8) {
          // VirtualActionInput
          var virt = ActionsTestUtil.createVirtualActionInput(relInternal, "virt-" + trial + "-" + i);
          spawnBuilder.withInput(virt);
          if (isTool) {
            toolFiles.add(virt.getExecPath());
          }
        } else {
          // EmptyInputDirectory output
          var outTree =
              ActionsTestUtil.createTreeArtifactWithGeneratingAction(artifactRoot, relInternal);
          spawnBuilder.withOutput(outTree);
        }
      }

      var spawn = spawnBuilder.build();
      var toolFileSet = ImmutableSet.copyOf(toolFiles);
      var keep =
          computer.buildForSpawn(
              spawn,
              toolFileSet,
              /* scrubber= */ null,
              createSpawnExecutionContext(spawn, fakeFileCache),
              MerkleTreeComputer.BlobPolicy.KEEP);
      var discard =
          computer.buildForSpawn(
              spawn,
              toolFileSet,
              /* scrubber= */ null,
              createSpawnExecutionContext(spawn, fakeFileCache),
              MerkleTreeComputer.BlobPolicy.DISCARD);

      assertThat(discard.digest()).isEqualTo(keep.digest());
      assertThat(discard.inputFiles()).isEqualTo(keep.inputFiles());
      assertThat(discard.inputBytes()).isEqualTo(keep.inputBytes());
    }
  }

  private static Directory findDirectory(MerkleTree.Uploadable merkleTree, String... pathSegments)
      throws Exception {
    var blobs = merkleTree.blobs();
    Directory current = Directory.parseFrom((byte[]) blobs.get(merkleTree.digest()));
    for (String segment : pathSegments) {
      Digest childDigest =
          current.getDirectoriesList().stream()
              .filter(d -> d.getName().equals(segment))
              .collect(onlyElement())
              .getDigest();
      current = Directory.parseFrom((byte[]) blobs.get(childDigest));
    }
    return current;
  }

  /** A {@link MerkleTreeUploader} that only counts calls to {@link #ensureInputsPresent}. */
  private static final class CountingMerkleTreeUploader implements MerkleTreeUploader {
    final AtomicInteger ensureInputsPresentCount = new AtomicInteger();

    @Override
    public ListenableFuture<Void> uploadBlob(
        RemoteActionExecutionContext context, Digest digest, byte[] data, boolean force) {
      return immediateVoidFuture();
    }

    @Override
    public ListenableFuture<Void> uploadFile(
        RemoteActionExecutionContext context,
        Digest digest,
        Path path,
        PathFragment execPath,
        boolean force) {
      return immediateVoidFuture();
    }

    @Override
    public ListenableFuture<Void> uploadDeterministicWriter(
        RemoteActionExecutionContext context,
        Digest digest,
        DeterministicWriter deterministicWriter,
        boolean force) {
      return immediateVoidFuture();
    }

    @Override
    public void ensureInputsPresent(
        RemoteActionExecutionContext context, MerkleTree.Uploadable merkleTree, boolean force) {
      ensureInputsPresentCount.incrementAndGet();
    }
  }

  private MerkleTreeComputer createMerkleTreeComputer(MerkleTreeUploader uploader) {
    return createMerkleTreeComputer(uploader, DigestHashFunction.SHA256);
  }

  private MerkleTreeComputer createMerkleTreeComputer(
      MerkleTreeUploader uploader, DigestHashFunction hashFunction) {
    return new MerkleTreeComputer(
        new DigestUtil(SyscallCache.NO_CACHE, hashFunction),
        uploader,
        "buildRequestId",
        "commandId");
  }

  private FakeSpawnExecutionContext createSpawnExecutionContext(
      Spawn spawn, InputMetadataProvider inputMetadataProvider) {
    return new FakeSpawnExecutionContext(
        spawn,
        inputMetadataProvider,
        execRoot,
        new FileOutErr(),
        ImmutableClassToInstanceMap.of(),
        /* actionFileSystem= */ null);
  }
}
