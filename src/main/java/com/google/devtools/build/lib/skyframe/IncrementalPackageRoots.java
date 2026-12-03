// Copyright 2022 The Bazel Authors. All rights reserved.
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

import static com.google.common.util.concurrent.Uninterruptibles.awaitTerminationUninterruptibly;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Ascii;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.MapMaker;
import com.google.common.eventbus.AllowConcurrentEvents;
import com.google.common.eventbus.EventBus;
import com.google.common.eventbus.Subscribe;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.devtools.build.lib.actions.PackageRoots;
import com.google.devtools.build.lib.analysis.AnalysisPhaseCompleteEvent;
import com.google.devtools.build.lib.buildtool.SymlinkForest;
import com.google.devtools.build.lib.buildtool.SymlinkForest.SymlinkPlantingException;
import com.google.devtools.build.lib.cmdline.IgnoredSubdirectories;
import com.google.devtools.build.lib.cmdline.LabelConstants;
import com.google.devtools.build.lib.cmdline.PackageIdentifier;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.packages.Package;
import com.google.devtools.build.lib.server.FailureDetails;
import com.google.devtools.build.lib.server.FailureDetails.FailureDetail;
import com.google.devtools.build.lib.skyframe.TopLevelStatusEvents.TopLevelTargetReadyForSymlinkPlanting;
import com.google.devtools.build.lib.util.AbruptExitException;
import com.google.devtools.build.lib.util.DetailedExitCode;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.Symlinks;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nullable;
import javax.annotation.concurrent.GuardedBy;

/**
 * An implementation of PackageRoots that allows incremental updating of the packageRootsMap.
 *
 * <p>This class is also in charge of planting the necessary symlinks.
 */
public class IncrementalPackageRoots implements PackageRoots {
  // This work is I/O bound: set the parallelism to something similar to the default number of
  // loading threads.
  private static final int SYMLINK_PLANTING_PARALLELISM = 200;

  private static final CompletableFuture<Void> COMPLETED_FUTURE =
      CompletableFuture.completedFuture(null);

  /**
   * Cross-build state retained by {@link SkyframeExecutor} when incremental state tracking is
   * enabled so subsequent Skymeld builds can skip re-walking unchanged transitive package sets and
   * re-planting unchanged external repository symlinks.
   */
  public static final class PersistedState {
    private final Path execroot;
    private final Root singleSourceRoot;
    private final String prefix;
    private final boolean allowExternalRepositories;

    // Weak identity-keyed map of NestedSet roots whose transitive packages have already been
    // planted and recorded. Weak keys prevent pinning evicted ConfiguredTarget/Aspect NestedSets.
    private final ConcurrentMap<NestedSet<Package.Metadata>, Boolean> completedRootSets =
        new MapMaker().weakKeys().makeMap();
    private final ConcurrentHashMap<Path, Path> plantedExternalSymlinks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<PackageIdentifier, Root> externalRepoPackageRoots =
        new ConcurrentHashMap<>();

    public PersistedState(
        Path execroot,
        Root singleSourceRoot,
        String prefix,
        boolean allowExternalRepositories) {
      this.execroot = execroot;
      this.singleSourceRoot = singleSourceRoot;
      this.prefix = prefix;
      this.allowExternalRepositories = allowExternalRepositories;
    }

    public boolean matches(
        Path execroot,
        Root singleSourceRoot,
        String prefix,
        boolean allowExternalRepositories) {
      return this.execroot.equals(execroot)
          && this.singleSourceRoot.equals(singleSourceRoot)
          && this.prefix.equals(prefix)
          && this.allowExternalRepositories == allowExternalRepositories;
    }

    void clear() {
      completedRootSets.clear();
      plantedExternalSymlinks.clear();
      externalRepoPackageRoots.clear();
    }

    @VisibleForTesting
    ConcurrentMap<NestedSet<Package.Metadata>, Boolean> getCompletedRootSetsForTesting() {
      return completedRootSets;
    }

    @VisibleForTesting
    ConcurrentHashMap<Path, Path> getPlantedExternalSymlinksForTesting() {
      return plantedExternalSymlinks;
    }
  }

  private record SymlinkEntry(Path target, CompletableFuture<Void> future) {}

  private record ActiveState(
      ConcurrentHashMap<NestedSet.Node, CompletableFuture<Void>> donePackages,
      ConcurrentHashMap<Path, SymlinkEntry> lazilyPlantedSymlinks,
      @Nullable ConcurrentMap<NestedSet<Package.Metadata>, Boolean> completedRootSets,
      ImmutableSet<String> maybeConflictingBaseNamesLowercase) {}

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws AbruptExitException;
  }

  private static final class SymlinkPlantingTask implements Runnable {
    private final Path link;
    private final SymlinkEntry entry;
    private final ConcurrentHashMap<Path, SymlinkEntry> lazilyPlantedSymlinksRef;
    private final ThrowingRunnable action;

    SymlinkPlantingTask(
        Path link,
        SymlinkEntry entry,
        ConcurrentHashMap<Path, SymlinkEntry> lazilyPlantedSymlinksRef,
        ThrowingRunnable action) {
      this.link = link;
      this.entry = entry;
      this.lazilyPlantedSymlinksRef = lazilyPlantedSymlinksRef;
      this.action = action;
    }

    @Override
    public void run() {
      try {
        action.run();
        lazilyPlantedSymlinksRef.replace(
            link, entry, new SymlinkEntry(entry.target(), COMPLETED_FUTURE));
        entry.future().complete(null);
      } catch (Throwable t) {
        lazilyPlantedSymlinksRef.remove(link, entry);
        entry.future().completeExceptionally(t);
      }
    }

    void cancelOnShutdown() {
      lazilyPlantedSymlinksRef.remove(link, entry);
      entry.future().complete(null);
    }
  }

  // We only keep track of PackageIdentifier from external repos here as a memory optimization:
  // packages belong to the main repository all share the same root, which is singleSourceRoot.
  private final Map<PackageIdentifier, Root> threadSafeExternalRepoPackageRootsMap;

  @Nullable private volatile ActiveState activeState;

  private final Object poolLock = new Object();

  @GuardedBy("poolLock")
  @Nullable
  private ExecutorService symlinkPlantingPool;

  @GuardedBy("poolLock")
  private boolean poolShutdown = false;

  private volatile boolean externalDirCreated = false;
  private final Object externalDirLock = new Object();

  private final Path execroot;
  private final Root singleSourceRoot;
  private final String prefix;
  private final IgnoredSubdirectories ignoredPaths;
  private final boolean allowExternalRepositories;
  private final AtomicReference<EventBus> eventBusRef;
  @Nullable private final PackageRootLookup fallbackPackageRootLookup;
  @Nullable private final PersistedState persistedState;

  private IncrementalPackageRoots(
      Path execroot,
      Root singleSourceRoot,
      EventBus eventBus,
      String prefix,
      IgnoredSubdirectories ignoredPaths,
      boolean allowExternalRepositories,
      @Nullable PackageRootLookup fallbackPackageRootLookup,
      @Nullable PersistedState persistedState) {
    this.execroot = execroot;
    this.singleSourceRoot = singleSourceRoot;
    this.prefix = prefix;
    this.ignoredPaths = ignoredPaths;
    this.eventBusRef = new AtomicReference<>(eventBus);
    this.allowExternalRepositories = allowExternalRepositories;
    this.fallbackPackageRootLookup = fallbackPackageRootLookup;
    if (persistedState != null
        && persistedState.matches(execroot, singleSourceRoot, prefix, allowExternalRepositories)) {
      this.persistedState = persistedState;
      this.threadSafeExternalRepoPackageRootsMap = persistedState.externalRepoPackageRoots;
    } else {
      this.persistedState = null;
      this.threadSafeExternalRepoPackageRootsMap = new ConcurrentHashMap<>();
    }
    this.activeState =
        new ActiveState(
            new ConcurrentHashMap<>(),
            new ConcurrentHashMap<>(),
            /* completedRootSets= */ null,
            ImmutableSet.of());
  }

  public static IncrementalPackageRoots createAndRegisterToEventBus(
      Path execroot,
      Root singleSourceRoot,
      EventBus eventBus,
      String prefix,
      IgnoredSubdirectories ignoredSubdirectories,
      boolean allowExternalRepositories) {
    return createAndRegisterToEventBus(
        execroot,
        singleSourceRoot,
        eventBus,
        prefix,
        ignoredSubdirectories,
        allowExternalRepositories,
        /* fallbackPackageRootLookup= */ null,
        /* persistedState= */ null);
  }

  public static IncrementalPackageRoots createAndRegisterToEventBus(
      Path execroot,
      Root singleSourceRoot,
      EventBus eventBus,
      String prefix,
      IgnoredSubdirectories ignoredSubdirectories,
      boolean allowExternalRepositories,
      @Nullable PackageRootLookup fallbackPackageRootLookup) {
    return createAndRegisterToEventBus(
        execroot,
        singleSourceRoot,
        eventBus,
        prefix,
        ignoredSubdirectories,
        allowExternalRepositories,
        fallbackPackageRootLookup,
        /* persistedState= */ null);
  }

  public static IncrementalPackageRoots createAndRegisterToEventBus(
      Path execroot,
      Root singleSourceRoot,
      EventBus eventBus,
      String prefix,
      IgnoredSubdirectories ignoredSubdirectories,
      boolean allowExternalRepositories,
      @Nullable PackageRootLookup fallbackPackageRootLookup,
      @Nullable PersistedState persistedState) {
    IncrementalPackageRoots incrementalPackageRoots =
        new IncrementalPackageRoots(
            execroot,
            singleSourceRoot,
            eventBus,
            prefix,
            ignoredSubdirectories,
            allowExternalRepositories,
            fallbackPackageRootLookup,
            persistedState);
    eventBus.register(incrementalPackageRoots);
    return incrementalPackageRoots;
  }

  /**
   * Eagerly plant the symlinks to the directories under the single source root. It's possible that
   * there's a conflict when we plant symlinks eagerly. In that case, we skip planting the
   * conflicting symlinks eagerly and wait until later in the build to see which of the conflicting
   * dir we actually need.
   *
   * <p>Eagerly planting the symlinks is much cheaper, hence we'd like to do it as much as possible
   * and only resort to the other route when really necessary.
   *
   * <p>Example: when we plant symlinks in a case-insensitive FS, "foo" and "Foo" would conflict:
   *
   * <pre>
   * /sourceroot
   *    ├── noclash
   *    ├── foo
   *    └── Foo
   *
   * /execroot
   *    ├── noclash -> /sourceroot/noclash
   *    ├── foo -> /sourceroot/foo
   *    └── Foo (clashing with foo in a case-insensitive FS)
   * </pre>
   *
   * We'd plant the symlink to "noclash" first, then wait to see whether we need "foo" or "Foo". If
   * we end up needing both, throw an error. See {@link #recursiveRegisterAndPlantMissingSymlinks}.
   */
  public void eagerlyPlantSymlinksToSingleSourceRoot() throws AbruptExitException {
    try {
      boolean preserveExternalDir = persistedState != null && allowExternalRepositories;
      ImmutableSet<String> maybeConflicting =
          SymlinkForest.eagerlyPlantSymlinkForestSinglePackagePath(
              execroot, singleSourceRoot.asPath(), prefix, ignoredPaths, preserveExternalDir);

      if (persistedState != null) {
        if (!maybeConflicting.isEmpty() || !allowExternalRepositories) {
          persistedState.clear();
          Path externalDir = execroot.getRelative(LabelConstants.EXTERNAL_PATH_PREFIX);
          if (externalDir.exists(Symlinks.NOFOLLOW)) {
            externalDir.deleteTree();
          }
          externalDirCreated = false;
          activeState =
              new ActiveState(
                  new ConcurrentHashMap<>(),
                  new ConcurrentHashMap<>(),
                  /* completedRootSets= */ null,
                  maybeConflicting);
        } else {
          Path externalDir = execroot.getRelative(LabelConstants.EXTERNAL_PATH_PREFIX);
          ConcurrentHashMap<Path, SymlinkEntry> seededSymlinks = new ConcurrentHashMap<>();
          if (externalDir.isDirectory(Symlinks.NOFOLLOW)) {
            externalDirCreated = true;
            boolean anyStale = false;
            int verifiedCount = 0;
            for (Path entry : externalDir.getDirectoryEntries()) {
              Path expectedTarget = persistedState.plantedExternalSymlinks.get(entry);
              if (expectedTarget == null) {
                entry.deleteTree();
              } else if (SymlinkForest.symlinkPointsTo(entry, expectedTarget)) {
                seededSymlinks.put(entry, new SymlinkEntry(expectedTarget, COMPLETED_FUTURE));
                verifiedCount++;
              } else {
                entry.deleteTree();
                persistedState.plantedExternalSymlinks.remove(entry, expectedTarget);
                anyStale = true;
              }
            }
            if (verifiedCount < persistedState.plantedExternalSymlinks.size()) {
              persistedState
                  .plantedExternalSymlinks
                  .keySet()
                  .removeIf(link -> !seededSymlinks.containsKey(link));
              anyStale = true;
            }
            if (anyStale) {
              persistedState.completedRootSets.clear();
            }
          } else {
            externalDirCreated = false;
            if (!persistedState.plantedExternalSymlinks.isEmpty()
                || !persistedState.completedRootSets.isEmpty()) {
              persistedState.plantedExternalSymlinks.clear();
              persistedState.completedRootSets.clear();
            }
          }
          activeState =
              new ActiveState(
                  new ConcurrentHashMap<>(),
                  seededSymlinks,
                  persistedState.completedRootSets,
                  maybeConflicting);
        }
      } else {
        externalDirCreated = false;
        activeState =
            new ActiveState(
                new ConcurrentHashMap<>(),
                new ConcurrentHashMap<>(),
                /* completedRootSets= */ null,
                maybeConflicting);
      }
    } catch (IOException e) {
      throwAbruptExitException(e);
    }
  }

  /** There is currently no use case for this method, and it should not be called. */
  @Override
  public ImmutableMap<PackageIdentifier, Root> getPackageRootsMap() {
    throw new UnsupportedOperationException(
        "IncrementalPackageRoots does not provide the package roots map directly.");
  }

  /**
   * Returns a lookup function for package roots.
   *
   * <p>For packages in the main repository, the lookup unconditionally returns {@link
   * #singleSourceRoot}.
   *
   * <p>For external repositories, the lookup consults {@link
   * #threadSafeExternalRepoPackageRootsMap} and falls back to {@code fallbackPackageRootLookup} if
   * present. Both are required:
   *
   * <ol>
   *   <li>Why {@code fallbackPackageRootLookup} is necessary: External packages evaluated in
   *       earlier builds or retained across an analysis cache discard (such as toolchains whose
   *       transitive package metadata was cleared to save heap memory) may not be included in the
   *       current build's {@link TopLevelTargetReadyForSymlinkPlanting} events. The fallback
   *       queries Skyframe's graph directly to recover roots for any completed {@code PackageValue}
   *       nodes.
   *   <li>Why {@link #threadSafeExternalRepoPackageRootsMap} cannot be replaced:
   *       <ul>
   *         <li>In memory-saving modes (e.g. {@code --notrack_incremental_state} or node dropping),
   *             Skyframe may discard {@code PackageValue} nodes before or during execution. Storing
   *             roots during analysis symlink planting preserves them throughout execution.
   *         <li>It acts as a fast thread-safe cache for concurrent action execution (e.g. parallel
   *             C++ header discovery), avoiding repeated lookups against Skyframe's node graph.
   *             Successful fallback lookups are memoized into this map via {@code putIfAbsent}.
   *       </ul>
   * </ol>
   */
  @Override
  public PackageRootLookup getPackageRootLookup() {
    return packageId -> {
      if (packageId.getRepository().isMain()) {
        return singleSourceRoot;
      }
      Root root = threadSafeExternalRepoPackageRootsMap.get(packageId);
      if (root != null) {
        return root;
      }
      if (fallbackPackageRootLookup != null) {
        root = fallbackPackageRootLookup.getRootForPackage(packageId);
        if (root != null) {
          threadSafeExternalRepoPackageRootsMap.putIfAbsent(packageId, root);
          return root;
        }
      }
      return null;
    };
  }

  /**
   * Concurrent subscriber: per-node and per-symlink {@link CompletableFuture} memoization ensures
   * that any thread observing a previously claimed {@link NestedSet.Node} or symlink awaits its
   * planting completion before returning, preventing races with subsequent action execution without
   * serializing all callers through Guava's {@code SynchronizedSubscriber}.
   */
  @Subscribe
  @AllowConcurrentEvents
  public void lazilyPlantSymlinks(TopLevelTargetReadyForSymlinkPlanting event)
      throws AbruptExitException {
    ActiveState state = this.activeState;
    if (state == null
        || (!allowExternalRepositories && state.maybeConflictingBaseNamesLowercase().isEmpty())) {
      return;
    }

    NestedSet<Package.Metadata> packages = event.transitivePackagesForSymlinkPlanting();
    if (state.completedRootSets() != null && state.completedRootSets().containsKey(packages)) {
      return;
    }

    CompletableFuture<Void> future = recursiveRegisterAndPlantMissingSymlinks(packages, state);
    if (future != null) {
      try {
        future.get();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      } catch (ExecutionException e) {
        Throwable cause = e.getCause();
        while (cause instanceof CompletionException && cause.getCause() != null) {
          cause = cause.getCause();
        }
        if (cause instanceof AbruptExitException abruptExitException) {
          throw abruptExitException;
        }
        throw new IllegalStateException("Unexpected exception", e);
      }
    }

    if (state.completedRootSets() != null && this.activeState == state && !isPoolShutdown()) {
      state.completedRootSets().put(packages, Boolean.TRUE);
    }
  }

  @Subscribe
  public void analysisFinished(AnalysisPhaseCompleteEvent unused) {
    shutdown(/* now= */ false);
  }

  /**
   * Lazily plant the required symlinks that couldn't be planted in the initial eager planting wave.
   *
   * <p>Returns {@code null} if all symlinks reachable from {@code packages} are already planted, or
   * a {@link CompletableFuture} that completes once all such symlinks are planted.
   */
  @Nullable
  private CompletableFuture<Void> recursiveRegisterAndPlantMissingSymlinks(
      NestedSet<Package.Metadata> packages, ActiveState state) {
    NestedSet.Node node = packages.toNode();
    CompletableFuture<Void> existing = state.donePackages().get(node);
    if (existing != null) {
      return existing == COMPLETED_FUTURE ? null : existing;
    }

    CompletableFuture<Void> nodeFuture = new CompletableFuture<>();
    existing = state.donePackages().putIfAbsent(node, nodeFuture);
    if (existing != null) {
      return existing == COMPLETED_FUTURE ? null : existing;
    }

    List<CompletableFuture<Void>> pending = null;
    try {
      for (Package.Metadata pkg : packages.getLeaves()) {
        if (pkg.packageIdentifier().getRepository().isMain()
            && state.maybeConflictingBaseNamesLowercase().isEmpty()) {
          continue;
        }
        CompletableFuture<Void> leafFuture = registerAndPlantSingleSymlink(pkg, state);
        if (leafFuture != null) {
          if (pending == null) {
            pending = new ArrayList<>();
          }
          pending.add(leafFuture);
        }
      }
      for (NestedSet<Package.Metadata> transitive : packages.getNonLeaves()) {
        CompletableFuture<Void> childFuture =
            recursiveRegisterAndPlantMissingSymlinks(transitive, state);
        if (childFuture != null) {
          if (pending == null) {
            pending = new ArrayList<>();
          }
          pending.add(childFuture);
        }
      }
    } catch (Throwable t) {
      state.donePackages().remove(node, nodeFuture);
      nodeFuture.completeExceptionally(t);
      throw t;
    }

    if (pending == null) {
      state.donePackages().replace(node, nodeFuture, COMPLETED_FUTURE);
      nodeFuture.complete(null);
      return null;
    }

    CompletableFuture<Void> combined =
        pending.size() == 1
            ? pending.get(0)
            : CompletableFuture.allOf(pending.toArray(new CompletableFuture[0]));
    var unusedCombined =
        combined.whenComplete(
        (unused, error) -> {
          if (error != null) {
            state.donePackages().remove(node, nodeFuture);
            Throwable cause =
                error instanceof CompletionException && error.getCause() != null
                    ? error.getCause()
                    : error;
            nodeFuture.completeExceptionally(cause);
          } else {
            state.donePackages().replace(node, nodeFuture, COMPLETED_FUTURE);
            nodeFuture.complete(null);
          }
        });
    return nodeFuture;
  }

  @Nullable
  private CompletableFuture<Void> registerAndPlantSingleSymlink(
      Package.Metadata pkg, ActiveState state) {
    PackageIdentifier pkgId = pkg.packageIdentifier();
    if (isExternalRepository(pkgId)) {
      if (!allowExternalRepositories) {
        return null;
      }
      threadSafeExternalRepoPackageRootsMap.put(pkgId, pkg.sourceRoot());
      Path link = execroot.getRelative(pkgId.getRepository().getExecPath());
      Path target = pkg.sourceRoot().asPath();
      ConcurrentHashMap<Path, SymlinkEntry> symlinksMap = state.lazilyPlantedSymlinks();
      while (true) {
        SymlinkEntry existing = symlinksMap.get(link);
        if (existing != null) {
          if (existing.target().equals(target)) {
            return existing.future() == COMPLETED_FUTURE ? null : existing.future();
          }
          CompletableFuture<Void> nextFuture = new CompletableFuture<>();
          SymlinkEntry nextEntry = new SymlinkEntry(target, nextFuture);
          if (symlinksMap.replace(link, existing, nextEntry)) {
            SymlinkPlantingTask task =
                new SymlinkPlantingTask(
                    link, nextEntry, symlinksMap, () -> plantExternalRepoSymlink(link, target));
            if (existing.future().isDone()) {
              submitTask(task);
            } else {
              var unusedChained =
                  existing.future().whenComplete((unused, ignored) -> submitTask(task));
            }
            return nextFuture;
          }
          continue;
        }
        CompletableFuture<Void> linkFuture = new CompletableFuture<>();
        SymlinkEntry newEntry = new SymlinkEntry(target, linkFuture);
        if (symlinksMap.putIfAbsent(link, newEntry) == null) {
          submitTask(
              new SymlinkPlantingTask(
                  link, newEntry, symlinksMap, () -> plantExternalRepoSymlink(link, target)));
          return linkFuture;
        }
      }
    } else if (!state.maybeConflictingBaseNamesLowercase().isEmpty()) {
      String originalBaseName = pkgId.getTopLevelDir();
      String baseNameLowercase = Ascii.toLowerCase(originalBaseName);

      // As Skymeld only supports single package path at the moment, we only seek to symlink to
      // the top-level dir i.e. what's directly under the source root.
      Path link = execroot.getRelative(originalBaseName);
      Path target = singleSourceRoot.getRelative(originalBaseName);

      if (originalBaseName.isEmpty()
          || !state.maybeConflictingBaseNamesLowercase().contains(baseNameLowercase)
          || !SymlinkForest.symlinkShouldBePlanted(
              prefix, ignoredPaths, originalBaseName, target)) {
        // We should have already eagerly planted a symlink for this, or there's nothing to do.
        return null;
      }

      ConcurrentHashMap<Path, SymlinkEntry> symlinksMap = state.lazilyPlantedSymlinks();
      SymlinkEntry existing = symlinksMap.get(link);
      if (existing != null) {
        return existing.future() == COMPLETED_FUTURE ? null : existing.future();
      }
      CompletableFuture<Void> linkFuture = new CompletableFuture<>();
      SymlinkEntry newEntry = new SymlinkEntry(target, linkFuture);
      existing = symlinksMap.putIfAbsent(link, newEntry);
      if (existing != null) {
        return existing.future() == COMPLETED_FUTURE ? null : existing.future();
      }
      submitTask(
          new SymlinkPlantingTask(
              link, newEntry, symlinksMap, () -> plantMainRepoConflictingSymlink(link, target)));
      return linkFuture;
    }
    return null;
  }

  private void ensureExternalDirCreated() throws IOException {
    if (!externalDirCreated) {
      synchronized (externalDirLock) {
        if (!externalDirCreated) {
          execroot.getRelative(LabelConstants.EXTERNAL_PATH_PREFIX).createDirectoryAndParents();
          externalDirCreated = true;
        }
      }
    }
  }

  private void plantExternalRepoSymlink(Path link, Path target) throws AbruptExitException {
    try {
      ensureExternalDirCreated();
      if (!SymlinkForest.symlinkPointsTo(link, target)) {
        if (link.exists(Symlinks.NOFOLLOW)) {
          link.deleteTree();
        }
        link.createSymbolicLink(target);
      }
      if (persistedState != null) {
        persistedState.plantedExternalSymlinks.put(link, target);
      }
    } catch (IOException e) {
      throwAbruptExitException(e);
    }
  }

  private void plantMainRepoConflictingSymlink(Path link, Path target) throws AbruptExitException {
    try {
      try {
        link.createSymbolicLink(target);
      } catch (IOException e) {
        StringBuilder errorMessage =
            new StringBuilder(
                String.format("Failed to plant a symlink: %s -> %s", link, target));
        if (link.exists() && link.isSymbolicLink()) {
          // If the link already exists, it must mean that we're planting from a
          // case-insensitive file system and this is a legitimate conflict.
          // TODO(b/295300378) We technically can go deeper here and try to create the subdirs
          // to try to resolve the conflict, but the complexity isn't worth it at the moment
          // and the non-skymeld code path isn't doing any better. Revisit if necessary.
          Path existingTarget = link.resolveSymbolicLinks();
          if (!existingTarget.equals(target)) {
            errorMessage.append(
                String.format(
                    ". Found an existing conflicting symlink: %s -> %s", link, existingTarget));
          }
        }

        throw new SymlinkPlantingException(errorMessage.toString(), e);
      }
    } catch (IOException | SymlinkPlantingException e) {
      throwAbruptExitException(e);
    }
  }

  private void submitTask(SymlinkPlantingTask task) {
    synchronized (poolLock) {
      if (poolShutdown) {
        task.cancelOnShutdown();
        return;
      }
      if (symlinkPlantingPool == null) {
        symlinkPlantingPool =
            Executors.newFixedThreadPool(
                SYMLINK_PLANTING_PARALLELISM,
                new ThreadFactoryBuilder().setNameFormat("Non-eager Symlink planter %d").build());
      }
      try {
        symlinkPlantingPool.execute(task);
      } catch (RejectedExecutionException e) {
        task.cancelOnShutdown();
      }
    }
  }

  private boolean isPoolShutdown() {
    synchronized (poolLock) {
      return poolShutdown;
    }
  }

  @VisibleForTesting
  boolean isPoolCreatedForTesting() {
    synchronized (poolLock) {
      return symlinkPlantingPool != null;
    }
  }

  private static void throwAbruptExitException(Exception e) throws AbruptExitException {
    throw new AbruptExitException(
        DetailedExitCode.of(
            FailureDetail.newBuilder()
                .setMessage("Failed to prepare the symlink forest: " + e)
                .setSymlinkForest(
                    FailureDetails.SymlinkForest.newBuilder()
                        .setCode(FailureDetails.SymlinkForest.Code.CREATION_FAILED))
                .build()),
        e);
  }

  private static boolean isExternalRepository(PackageIdentifier pkgId) {
    return !pkgId.getRepository().isMain();
  }

  public void shutdown() {
    shutdown(/* now= */ true);
  }

  /**
   * Drops the intermediate states and stop receiving new events.
   *
   * <p>This essentially makes this instance read-only. Should be called when and only when all
   * analysis work is done in the build to free up some memory.
   */
  private void shutdown(boolean now) {
    // This instance is retained after a build via ArtifactFactory, so it's important that we remove
    // the reference to the eventBus here for it to be GC'ed.
    EventBus bus = eventBusRef.getAndSet(null);
    if (bus != null) {
      bus.unregister(this);
    }
    this.activeState = null;

    ExecutorService poolToAwait;
    List<Runnable> unstartedTasks = ImmutableList.of();
    synchronized (poolLock) {
      poolShutdown = true;
      poolToAwait = symlinkPlantingPool;
      if (poolToAwait != null && !poolToAwait.isShutdown()) {
        if (now) {
          unstartedTasks = poolToAwait.shutdownNow();
        } else {
          poolToAwait.shutdown();
        }
      }
    }
    for (Runnable runnable : unstartedTasks) {
      if (runnable instanceof SymlinkPlantingTask task) {
        task.cancelOnShutdown();
      }
    }
    if (poolToAwait != null) {
      awaitTerminationUninterruptibly(poolToAwait);
    }
  }
}
