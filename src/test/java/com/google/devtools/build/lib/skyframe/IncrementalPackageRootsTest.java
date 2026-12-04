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

import com.google.common.eventbus.EventBus;
import com.google.devtools.build.lib.buildtool.SymlinkForest;
import com.google.devtools.build.lib.cmdline.IgnoredSubdirectories;
import com.google.devtools.build.lib.cmdline.LabelConstants;
import com.google.devtools.build.lib.cmdline.PackageIdentifier;
import com.google.devtools.build.lib.cmdline.RepositoryMapping;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.packages.Package;
import com.google.devtools.build.lib.skyframe.TopLevelStatusEvents.TopLevelTargetReadyForSymlinkPlanting;
import com.google.devtools.build.lib.util.AbruptExitException;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.RootedPath;
import com.google.devtools.build.lib.vfs.SymlinkTargetType;
import com.google.devtools.build.lib.vfs.Symlinks;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Unit tests for {@link IncrementalPackageRoots}. */
@RunWith(JUnit4.class)
public final class IncrementalPackageRootsTest {

  private static final String PREFIX = "bazel-";

  private static Package.Metadata createPackageMetadata(
      PackageIdentifier pkgId, Root sourceRoot) {
    return Package.Metadata.builder()
        .packageIdentifier(pkgId)
        .buildFilename(
            RootedPath.toRootedPath(
                sourceRoot, pkgId.getPackageFragment().getRelative("BUILD")))
        .repositoryMapping(RepositoryMapping.EMPTY)
        .succinctTargetNotFoundErrors(false)
        .build();
  }

  private static PackageIdentifier externalPkg(String repoName, String pkgName) {
    return PackageIdentifier.create(
        RepositoryName.createUnvalidated(repoName), PathFragment.create(pkgName));
  }

  @Test
  public void concurrentLazilyPlantSymlinks_awaitsPlantingAndDeduplicatesPerRepo()
      throws Exception {
    CountDownLatch plantingEntered = new CountDownLatch(1);
    CountDownLatch allowPlantingFinish = new CountDownLatch(1);
    AtomicInteger externalSymlinkCreations = new AtomicInteger();

    FileSystem fs =
        new InMemoryFileSystem(DigestHashFunction.SHA256) {
          @Override
          public void createSymbolicLink(
              PathFragment path, PathFragment targetFragment, SymlinkTargetType type)
              throws IOException {
            if (path.getPathString().endsWith("/external/repo_a")) {
              externalSymlinkCreations.incrementAndGet();
              plantingEntered.countDown();
              try {
                if (!allowPlantingFinish.await(10, TimeUnit.SECONDS)) {
                  throw new IOException("Timed out waiting to finish planting");
                }
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
              }
            }
            super.createSymbolicLink(path, targetFragment, type);
          }
        };

    Path execroot = fs.getPath("/execroot");
    Path sourceRootPath = fs.getPath("/src");
    Path extRepoRootPath = fs.getPath("/output_base/external/repo_a");
    execroot.createDirectoryAndParents();
    sourceRootPath.createDirectoryAndParents();
    extRepoRootPath.createDirectoryAndParents();

    Root sourceRoot = Root.fromPath(sourceRootPath);
    Root extRepoRoot = Root.fromPath(extRepoRootPath);

    PackageIdentifier pkg1 = externalPkg("repo_a", "pkg1");
    PackageIdentifier pkg2 = externalPkg("repo_a", "pkg2");
    PackageIdentifier pkg3 = externalPkg("repo_a", "pkg3");

    NestedSet<Package.Metadata> sharedSet =
        NestedSetBuilder.<Package.Metadata>stableOrder()
            .add(createPackageMetadata(pkg1, extRepoRoot))
            .build();
    NestedSet<Package.Metadata> set2 =
        NestedSetBuilder.<Package.Metadata>stableOrder()
            .addTransitive(sharedSet)
            .add(createPackageMetadata(pkg2, extRepoRoot))
            .build();
    NestedSet<Package.Metadata> set3 =
        NestedSetBuilder.<Package.Metadata>stableOrder()
            .add(createPackageMetadata(pkg3, extRepoRoot))
            .build();

    EventBus eventBus = new EventBus();
    IncrementalPackageRoots packageRoots =
        IncrementalPackageRoots.createAndRegisterToEventBus(
            execroot,
            sourceRoot,
            eventBus,
            PREFIX,
            IgnoredSubdirectories.EMPTY,
            /* allowExternalRepositories= */ true);
    packageRoots.eagerlyPlantSymlinksToSingleSourceRoot();

    ExecutorService callers = Executors.newFixedThreadPool(4);
    CountDownLatch anyCallerReturnedEarly = new CountDownLatch(1);
    try {
      List<Future<?>> futures = new ArrayList<>();
      // Thread 1 starts planting sharedSet.
      futures.add(
          callers.submit(
              () -> {
                packageRoots.lazilyPlantSymlinks(
                    TopLevelTargetReadyForSymlinkPlanting.create(sharedSet));
                anyCallerReturnedEarly.countDown();
                return null;
              }));

      assertThat(plantingEntered.await(10, TimeUnit.SECONDS)).isTrue();

      // Concurrent callers arrive while planting of external/repo_a is still in flight:
      // - one with the exact same NestedSet node (hits donePackages)
      // - one with a parent NestedSet containing sharedSet + another package in repo_a
      // - one with a completely different NestedSet referencing another package in repo_a
      for (NestedSet<Package.Metadata> set : List.of(sharedSet, set2, set3)) {
        futures.add(
            callers.submit(
                () -> {
                  packageRoots.lazilyPlantSymlinks(
                      TopLevelTargetReadyForSymlinkPlanting.create(set));
                  anyCallerReturnedEarly.countDown();
                  return null;
                }));
      }

      // None of the callers may return while the symlink has not yet been created on disk.
      assertThat(anyCallerReturnedEarly.await(150, TimeUnit.MILLISECONDS)).isFalse();
      assertThat(execroot.getRelative("external/repo_a").exists(Symlinks.NOFOLLOW)).isFalse();

      // Release planting and verify all callers observe the planted symlink.
      allowPlantingFinish.countDown();
      for (Future<?> f : futures) {
        f.get(10, TimeUnit.SECONDS);
      }

      Path plantedLink = execroot.getRelative("external/repo_a");
      assertThat(SymlinkForest.symlinkPointsTo(plantedLink, extRepoRootPath)).isTrue();
      assertThat(externalSymlinkCreations.get()).isEqualTo(1);
      assertThat(packageRoots.getPackageRootLookup().getRootForPackage(pkg1))
          .isEqualTo(extRepoRoot);
      assertThat(packageRoots.getPackageRootLookup().getRootForPackage(pkg2))
          .isEqualTo(extRepoRoot);
      assertThat(packageRoots.getPackageRootLookup().getRootForPackage(pkg3))
          .isEqualTo(extRepoRoot);
    } finally {
      allowPlantingFinish.countDown();
      packageRoots.shutdown();
      callers.shutdownNow();
    }
  }

  @Test
  public void lazilyPlantSymlinks_propagatesErrorAndAllowsRetry() throws Exception {
    CountDownLatch plantingEntered = new CountDownLatch(1);
    CountDownLatch releaseFailure = new CountDownLatch(1);
    AtomicBoolean failFirstAttempt = new AtomicBoolean(true);

    FileSystem fs =
        new InMemoryFileSystem(DigestHashFunction.SHA256) {
          @Override
          public void createSymbolicLink(
              PathFragment path, PathFragment targetFragment, SymlinkTargetType type)
              throws IOException {
            if (path.getPathString().endsWith("/external/repo_err")
                && failFirstAttempt.compareAndSet(true, false)) {
              plantingEntered.countDown();
              try {
                releaseFailure.await(10, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              throw new IOException("simulated symlink creation failure");
            }
            super.createSymbolicLink(path, targetFragment, type);
          }
        };

    Path execroot = fs.getPath("/execroot");
    Path sourceRootPath = fs.getPath("/src");
    Path extRepoRootPath = fs.getPath("/output_base/external/repo_err");
    execroot.createDirectoryAndParents();
    sourceRootPath.createDirectoryAndParents();
    extRepoRootPath.createDirectoryAndParents();

    Root sourceRoot = Root.fromPath(sourceRootPath);
    Root extRepoRoot = Root.fromPath(extRepoRootPath);
    PackageIdentifier pkg = externalPkg("repo_err", "pkg");
    NestedSet<Package.Metadata> packages =
        NestedSetBuilder.create(Order.STABLE_ORDER, createPackageMetadata(pkg, extRepoRoot));

    IncrementalPackageRoots packageRoots =
        IncrementalPackageRoots.createAndRegisterToEventBus(
            execroot,
            sourceRoot,
            new EventBus(),
            PREFIX,
            IgnoredSubdirectories.EMPTY,
            /* allowExternalRepositories= */ true);
    packageRoots.eagerlyPlantSymlinksToSingleSourceRoot();

    ExecutorService callers = Executors.newFixedThreadPool(2);
    try {
      Future<?> first =
          callers.submit(
              () -> {
                packageRoots.lazilyPlantSymlinks(
                    TopLevelTargetReadyForSymlinkPlanting.create(packages));
                return null;
              });
      assertThat(plantingEntered.await(10, TimeUnit.SECONDS)).isTrue();
      Future<?> second =
          callers.submit(
              () -> {
                packageRoots.lazilyPlantSymlinks(
                    TopLevelTargetReadyForSymlinkPlanting.create(packages));
                return null;
              });
      // Give the second caller a moment to attach to the in-flight future.
      Thread.sleep(50);
      releaseFailure.countDown();

      ExecutionException e1 =
          assertThrows(ExecutionException.class, () -> first.get(10, TimeUnit.SECONDS));
      ExecutionException e2 =
          assertThrows(ExecutionException.class, () -> second.get(10, TimeUnit.SECONDS));
      assertThat(e1.getCause()).isInstanceOf(AbruptExitException.class);
      assertThat(e2.getCause()).isInstanceOf(AbruptExitException.class);
      assertThat(execroot.getRelative("external/repo_err").exists(Symlinks.NOFOLLOW)).isFalse();

      // Subsequent retry must succeed now that failed entries were removed.
      packageRoots.lazilyPlantSymlinks(TopLevelTargetReadyForSymlinkPlanting.create(packages));
      assertThat(
              SymlinkForest.symlinkPointsTo(
                  execroot.getRelative("external/repo_err"), extRepoRootPath))
          .isTrue();
    } finally {
      releaseFailure.countDown();
      packageRoots.shutdown();
      callers.shutdownNow();
    }
  }

  @Test
  public void shutdownDuringConcurrentLazilyPlantSymlinks_doesNotHang() throws Exception {
    CountDownLatch plantingEntered = new CountDownLatch(1);
    FileSystem fs =
        new InMemoryFileSystem(DigestHashFunction.SHA256) {
          @Override
          public void createSymbolicLink(
              PathFragment path, PathFragment targetFragment, SymlinkTargetType type)
              throws IOException {
            if (path.getPathString().contains("/external/")) {
              plantingEntered.countDown();
              try {
                Thread.sleep(200);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
              }
            }
            super.createSymbolicLink(path, targetFragment, type);
          }
        };

    Path execroot = fs.getPath("/execroot");
    Path sourceRootPath = fs.getPath("/src");
    execroot.createDirectoryAndParents();
    sourceRootPath.createDirectoryAndParents();
    Root sourceRoot = Root.fromPath(sourceRootPath);

    IncrementalPackageRoots.PersistedState persistedState =
        new IncrementalPackageRoots.PersistedState(
            execroot, sourceRoot, PREFIX, /* allowExternalRepositories= */ true);
    IncrementalPackageRoots packageRoots =
        IncrementalPackageRoots.createAndRegisterToEventBus(
            execroot,
            sourceRoot,
            new EventBus(),
            PREFIX,
            IgnoredSubdirectories.EMPTY,
            /* allowExternalRepositories= */ true,
            /* fallbackPackageRootLookup= */ null,
            persistedState);
    packageRoots.eagerlyPlantSymlinksToSingleSourceRoot();

    List<NestedSet<Package.Metadata>> sets = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      Path repoPath = fs.getPath("/output_base/external/repo_" + i);
      repoPath.createDirectoryAndParents();
      sets.add(
          NestedSetBuilder.create(
              Order.STABLE_ORDER,
              createPackageMetadata(externalPkg("repo_" + i, "pkg"), Root.fromPath(repoPath))));
    }

    ExecutorService callers = Executors.newFixedThreadPool(8);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (NestedSet<Package.Metadata> set : sets) {
        futures.add(
            callers.submit(
                () -> {
                  try {
                    packageRoots.lazilyPlantSymlinks(
                        TopLevelTargetReadyForSymlinkPlanting.create(set));
                  } catch (AbruptExitException ignored) {
                    // Acceptable if interrupted during shutdown.
                  }
                }));
      }

      assertThat(plantingEntered.await(10, TimeUnit.SECONDS)).isTrue();
      packageRoots.shutdown();

      for (Future<?> f : futures) {
        f.get(10, TimeUnit.SECONDS);
      }
    } finally {
      packageRoots.shutdown();
      callers.shutdownNow();
    }
  }

  @Test
  public void persistedState_reusesCompletedRootSetsAndSkipsPoolCreationOnWarmBuild()
      throws Exception {
    AtomicInteger symlinksCreated = new AtomicInteger();
    AtomicInteger deletions = new AtomicInteger();
    FileSystem fs =
        new InMemoryFileSystem(DigestHashFunction.SHA256) {
          @Override
          public void createSymbolicLink(
              PathFragment path, PathFragment targetFragment, SymlinkTargetType type)
              throws IOException {
            symlinksCreated.incrementAndGet();
            super.createSymbolicLink(path, targetFragment, type);
          }

          @Override
          public boolean delete(PathFragment path) throws IOException {
            deletions.incrementAndGet();
            return super.delete(path);
          }
        };

    Path execroot = fs.getPath("/execroot");
    Path sourceRootPath = fs.getPath("/src");
    Path extRepoRootPath = fs.getPath("/output_base/external/repo_a");
    execroot.createDirectoryAndParents();
    sourceRootPath.createDirectoryAndParents();
    sourceRootPath.getRelative("main_pkg").createDirectoryAndParents();
    extRepoRootPath.createDirectoryAndParents();

    Root sourceRoot = Root.fromPath(sourceRootPath);
    Root extRepoRoot = Root.fromPath(extRepoRootPath);
    PackageIdentifier extPkg = externalPkg("repo_a", "pkg");
    NestedSet<Package.Metadata> packages =
        NestedSetBuilder.create(Order.STABLE_ORDER, createPackageMetadata(extPkg, extRepoRoot));

    IncrementalPackageRoots.PersistedState persistedState =
        new IncrementalPackageRoots.PersistedState(
            execroot, sourceRoot, PREFIX, /* allowExternalRepositories= */ true);

    // Build 1: cold build plants main_pkg and external/repo_a.
    IncrementalPackageRoots build1 =
        IncrementalPackageRoots.createAndRegisterToEventBus(
            execroot,
            sourceRoot,
            new EventBus(),
            PREFIX,
            IgnoredSubdirectories.EMPTY,
            /* allowExternalRepositories= */ true,
            /* fallbackPackageRootLookup= */ null,
            persistedState);
    build1.eagerlyPlantSymlinksToSingleSourceRoot();
    build1.lazilyPlantSymlinks(TopLevelTargetReadyForSymlinkPlanting.create(packages));
    assertThat(build1.isPoolCreatedForTesting()).isTrue();
    assertThat(persistedState.getCompletedRootSetsForTesting()).containsKey(packages);
    assertThat(SymlinkForest.symlinkPointsTo(execroot.getRelative("external/repo_a"), extRepoRootPath))
        .isTrue();
    build1.shutdown();

    symlinksCreated.set(0);
    deletions.set(0);

    // Build 2: warm incremental build reuses persisted state without mutating disk or creating a
    // symlink planting thread pool.
    IncrementalPackageRoots build2 =
        IncrementalPackageRoots.createAndRegisterToEventBus(
            execroot,
            sourceRoot,
            new EventBus(),
            PREFIX,
            IgnoredSubdirectories.EMPTY,
            /* allowExternalRepositories= */ true,
            /* fallbackPackageRootLookup= */ null,
            persistedState);
    build2.eagerlyPlantSymlinksToSingleSourceRoot();
    build2.lazilyPlantSymlinks(TopLevelTargetReadyForSymlinkPlanting.create(packages));

    assertThat(symlinksCreated.get()).isEqualTo(0);
    assertThat(deletions.get()).isEqualTo(0);
    assertThat(build2.isPoolCreatedForTesting()).isFalse();
    assertThat(SymlinkForest.symlinkPointsTo(execroot.getRelative("external/repo_a"), extRepoRootPath))
        .isTrue();
    assertThat(build2.getPackageRootLookup().getRootForPackage(extPkg)).isEqualTo(extRepoRoot);
    build2.shutdown();
  }

  @Test
  public void persistedState_selfRepairsDeletedOrTamperedExternalSymlinksAndCleansForeignEntries()
      throws Exception {
    FileSystem fs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    Path execroot = fs.getPath("/execroot");
    Path sourceRootPath = fs.getPath("/src");
    Path repoAPath = fs.getPath("/output_base/external/repo_a");
    Path repoBPath = fs.getPath("/output_base/external/repo_b");
    execroot.createDirectoryAndParents();
    sourceRootPath.createDirectoryAndParents();
    repoAPath.createDirectoryAndParents();
    repoBPath.createDirectoryAndParents();

    Root sourceRoot = Root.fromPath(sourceRootPath);
    Root repoARoot = Root.fromPath(repoAPath);
    Root repoBRoot = Root.fromPath(repoBPath);

    NestedSet<Package.Metadata> packages =
        NestedSetBuilder.<Package.Metadata>stableOrder()
            .add(createPackageMetadata(externalPkg("repo_a", "pkg"), repoARoot))
            .add(createPackageMetadata(externalPkg("repo_b", "pkg"), repoBRoot))
            .build();

    IncrementalPackageRoots.PersistedState persistedState =
        new IncrementalPackageRoots.PersistedState(
            execroot, sourceRoot, PREFIX, /* allowExternalRepositories= */ true);

    IncrementalPackageRoots build1 =
        IncrementalPackageRoots.createAndRegisterToEventBus(
            execroot,
            sourceRoot,
            new EventBus(),
            PREFIX,
            IgnoredSubdirectories.EMPTY,
            /* allowExternalRepositories= */ true,
            /* fallbackPackageRootLookup= */ null,
            persistedState);
    build1.eagerlyPlantSymlinksToSingleSourceRoot();
    build1.lazilyPlantSymlinks(TopLevelTargetReadyForSymlinkPlanting.create(packages));
    build1.shutdown();

    // Tamper with execroot/external between builds.
    Path externalDir = execroot.getRelative(LabelConstants.EXTERNAL_PATH_PREFIX);
    externalDir.getRelative("repo_a").delete();
    externalDir.getRelative("repo_b").delete();
    externalDir.getRelative("repo_b").createSymbolicLink(fs.getPath("/wrong/target"));
    FileSystemUtils.createEmptyFile(externalDir.getRelative("foreign_file"));

    // Build 2 detects the discrepancies, clears completedRootSets, removes foreign_file, and
    // repairs both repo_a and repo_b.
    IncrementalPackageRoots build2 =
        IncrementalPackageRoots.createAndRegisterToEventBus(
            execroot,
            sourceRoot,
            new EventBus(),
            PREFIX,
            IgnoredSubdirectories.EMPTY,
            /* allowExternalRepositories= */ true,
            /* fallbackPackageRootLookup= */ null,
            persistedState);
    build2.eagerlyPlantSymlinksToSingleSourceRoot();
    assertThat(externalDir.getRelative("foreign_file").exists(Symlinks.NOFOLLOW)).isFalse();
    assertThat(externalDir.getRelative("repo_b").exists(Symlinks.NOFOLLOW)).isFalse();
    assertThat(persistedState.getCompletedRootSetsForTesting()).isEmpty();

    build2.lazilyPlantSymlinks(TopLevelTargetReadyForSymlinkPlanting.create(packages));
    assertThat(SymlinkForest.symlinkPointsTo(externalDir.getRelative("repo_a"), repoAPath))
        .isTrue();
    assertThat(SymlinkForest.symlinkPointsTo(externalDir.getRelative("repo_b"), repoBPath))
        .isTrue();
    build2.shutdown();
  }

  @Test
  public void persistedState_updatesChangedExternalRepoRoot() throws Exception {
    FileSystem fs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    Path execroot = fs.getPath("/execroot");
    Path sourceRootPath = fs.getPath("/src");
    Path repoV1Path = fs.getPath("/output_base/external/repo_a_v1");
    Path repoV2Path = fs.getPath("/output_base/external/repo_a_v2");
    execroot.createDirectoryAndParents();
    sourceRootPath.createDirectoryAndParents();
    repoV1Path.createDirectoryAndParents();
    repoV2Path.createDirectoryAndParents();

    Root sourceRoot = Root.fromPath(sourceRootPath);
    Root repoV1Root = Root.fromPath(repoV1Path);
    Root repoV2Root = Root.fromPath(repoV2Path);
    PackageIdentifier pkg = externalPkg("repo_a", "pkg");

    NestedSet<Package.Metadata> packagesV1 =
        NestedSetBuilder.create(Order.STABLE_ORDER, createPackageMetadata(pkg, repoV1Root));
    NestedSet<Package.Metadata> packagesV2 =
        NestedSetBuilder.create(Order.STABLE_ORDER, createPackageMetadata(pkg, repoV2Root));

    IncrementalPackageRoots.PersistedState persistedState =
        new IncrementalPackageRoots.PersistedState(
            execroot, sourceRoot, PREFIX, /* allowExternalRepositories= */ true);

    IncrementalPackageRoots build1 =
        IncrementalPackageRoots.createAndRegisterToEventBus(
            execroot,
            sourceRoot,
            new EventBus(),
            PREFIX,
            IgnoredSubdirectories.EMPTY,
            /* allowExternalRepositories= */ true,
            /* fallbackPackageRootLookup= */ null,
            persistedState);
    build1.eagerlyPlantSymlinksToSingleSourceRoot();
    build1.lazilyPlantSymlinks(TopLevelTargetReadyForSymlinkPlanting.create(packagesV1));
    assertThat(SymlinkForest.symlinkPointsTo(execroot.getRelative("external/repo_a"), repoV1Path))
        .isTrue();
    build1.shutdown();

    // Build 2 receives a new NestedSet where repo_a moved to repoV2Path.
    IncrementalPackageRoots build2 =
        IncrementalPackageRoots.createAndRegisterToEventBus(
            execroot,
            sourceRoot,
            new EventBus(),
            PREFIX,
            IgnoredSubdirectories.EMPTY,
            /* allowExternalRepositories= */ true,
            /* fallbackPackageRootLookup= */ null,
            persistedState);
    build2.eagerlyPlantSymlinksToSingleSourceRoot();
    build2.lazilyPlantSymlinks(TopLevelTargetReadyForSymlinkPlanting.create(packagesV2));

    assertThat(SymlinkForest.symlinkPointsTo(execroot.getRelative("external/repo_a"), repoV2Path))
        .isTrue();
    assertThat(build2.getPackageRootLookup().getRootForPackage(pkg)).isEqualTo(repoV2Root);
    assertThat(persistedState.getPlantedExternalSymlinksForTesting())
        .containsEntry(execroot.getRelative("external/repo_a"), repoV2Path);
    build2.shutdown();
  }

  @Test
  public void persistedState_clearedWhenCaseInsensitiveConflictAppears() throws Exception {
    FileSystem fs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    Path execroot = fs.getPath("/execroot");
    Path sourceRootPath = fs.getPath("/src");
    Path repoAPath = fs.getPath("/output_base/external/repo_a");
    execroot.createDirectoryAndParents();
    sourceRootPath.createDirectoryAndParents();
    sourceRootPath.getRelative("foo").createDirectoryAndParents();
    repoAPath.createDirectoryAndParents();

    Root sourceRoot = Root.fromPath(sourceRootPath);
    Root repoARoot = Root.fromPath(repoAPath);
    NestedSet<Package.Metadata> extPackages =
        NestedSetBuilder.create(
            Order.STABLE_ORDER, createPackageMetadata(externalPkg("repo_a", "pkg"), repoARoot));

    IncrementalPackageRoots.PersistedState persistedState =
        new IncrementalPackageRoots.PersistedState(
            execroot, sourceRoot, PREFIX, /* allowExternalRepositories= */ true);

    IncrementalPackageRoots build1 =
        IncrementalPackageRoots.createAndRegisterToEventBus(
            execroot,
            sourceRoot,
            new EventBus(),
            PREFIX,
            IgnoredSubdirectories.EMPTY,
            /* allowExternalRepositories= */ true,
            /* fallbackPackageRootLookup= */ null,
            persistedState);
    build1.eagerlyPlantSymlinksToSingleSourceRoot();
    build1.lazilyPlantSymlinks(TopLevelTargetReadyForSymlinkPlanting.create(extPackages));
    assertThat(persistedState.getCompletedRootSetsForTesting()).containsKey(extPackages);
    build1.shutdown();

    // Introduce a case-insensitive conflict in sourceRoot.
    sourceRootPath.getRelative("Foo").createDirectoryAndParents();

    IncrementalPackageRoots build2 =
        IncrementalPackageRoots.createAndRegisterToEventBus(
            execroot,
            sourceRoot,
            new EventBus(),
            PREFIX,
            IgnoredSubdirectories.EMPTY,
            /* allowExternalRepositories= */ true,
            /* fallbackPackageRootLookup= */ null,
            persistedState);
    build2.eagerlyPlantSymlinksToSingleSourceRoot();

    // Persisted state is cleared and external/ was removed before lazy planting.
    assertThat(persistedState.getCompletedRootSetsForTesting()).isEmpty();
    assertThat(persistedState.getPlantedExternalSymlinksForTesting()).isEmpty();
    assertThat(execroot.getRelative("external").exists(Symlinks.NOFOLLOW)).isFalse();
    assertThat(execroot.getRelative("foo").exists(Symlinks.NOFOLLOW)).isFalse();

    // Lazy planting still plants both conflicting main-repo package and external repo cleanly.
    NestedSet<Package.Metadata> mixedPackages =
        NestedSetBuilder.<Package.Metadata>stableOrder()
            .add(createPackageMetadata(PackageIdentifier.createInMainRepo("foo"), sourceRoot))
            .addTransitive(extPackages)
            .build();
    build2.lazilyPlantSymlinks(TopLevelTargetReadyForSymlinkPlanting.create(mixedPackages));

    assertThat(
            SymlinkForest.symlinkPointsTo(
                execroot.getRelative("foo"), sourceRootPath.getRelative("foo")))
        .isTrue();
    assertThat(SymlinkForest.symlinkPointsTo(execroot.getRelative("external/repo_a"), repoAPath))
        .isTrue();
    build2.shutdown();
  }
}
