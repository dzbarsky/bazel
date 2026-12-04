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
package com.google.devtools.build.lib.skyframe;

import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static java.util.concurrent.TimeUnit.MINUTES;
import static java.util.stream.Collectors.groupingByConcurrent;

import com.google.common.base.Preconditions;
import com.google.common.base.Predicate;
import com.google.common.base.Supplier;
import com.google.common.base.Suppliers;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedSet;
import com.google.common.collect.Iterables;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;
import com.google.common.flogger.GoogleLogger;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.TreeFileArtifact;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.FileStateType;
import com.google.devtools.build.lib.actions.OutputChecker;
import com.google.devtools.build.lib.concurrent.ExecutorUtil;
import com.google.devtools.build.lib.concurrent.ThreadSafety.ThreadSafe;
import com.google.devtools.build.lib.profiler.AutoProfiler;
import com.google.devtools.build.lib.profiler.AutoProfiler.ElapsedTimeReceiver;
import com.google.devtools.build.lib.profiler.Profiler;
import com.google.devtools.build.lib.profiler.SilentCloseable;
import com.google.devtools.build.lib.skyframe.SkyValueDirtinessChecker.DirtyResult;
import com.google.devtools.build.lib.skyframe.TreeArtifactValue.ArchivedRepresentation;
import com.google.devtools.build.lib.util.io.TimestampGranularityMonitor;
import com.google.devtools.build.lib.vfs.BatchStat;
import com.google.devtools.build.lib.vfs.Dirent;
import com.google.devtools.build.lib.vfs.FileStatus;
import com.google.devtools.build.lib.vfs.FileStatusWithDigest;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.ModifiedFileSet;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Symlinks;
import com.google.devtools.build.lib.vfs.SyscallCache;
import com.google.devtools.build.lib.vfs.XattrProvider;
import com.google.devtools.build.skyframe.Differencer;
import com.google.devtools.build.skyframe.Differencer.DiffWithDelta.Delta;
import com.google.devtools.build.skyframe.FunctionHermeticity;
import com.google.devtools.build.skyframe.InMemoryGraph;
import com.google.devtools.build.skyframe.QueryableGraph.Reason;
import com.google.devtools.build.skyframe.SkyFunctionName;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.Version;
import com.google.devtools.build.skyframe.WalkableGraph;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nullable;

/**
 * A helper class to find dirty values by accessing the filesystem directly (contrast with {@link
 * DiffAwareness}).
 */
public class FilesystemValueChecker {

  /**
   * Allows to override the {@link XattrProvider} when getting xattr (or digest) for output files.
   */
  public interface XattrProviderOverrider {
    XattrProvider getXattrProvider(SyscallCache syscallCache);

    XattrProviderOverrider NO_OVERRIDE = syscallCache -> syscallCache;
  }

  private static final GoogleLogger logger = GoogleLogger.forEnclosingClass();

  private static final Predicate<SkyKey> ACTION_FILTER =
      SkyFunctionName.functionIs(SkyFunctions.ACTION_EXECUTION);

  /**
   * Sentinel cached in {@code directoryEntriesCache} when a parent directory cannot be trusted for
   * negative-existence lookups (e.g. non-empty directory on a case- or normalization-insensitive
   * filesystem, or an I/O error such as {@code ENOTDIR} or {@code EACCES}).
   */
  private static final ImmutableSet<String> FALLBACK_TO_STAT = ImmutableSet.of("\0");

  /**
   * Sentinel pushed onto the segment deque in {@link #resolvesToMissingCanonicalTarget} to preserve
   * a trailing slash from a raw symlink target.
   */
  private static final String TRAILING_SLASH = "/";

  private record ParentDirectoryKey(ArtifactRoot root, PathFragment rootRelativeParent) {}

  private record TreeScanResult(
      boolean treeDirty,
      @Nullable Set<PathFragment> presentLocalChildren,
      Set<PathFragment> trustedDanglingChildren,
      boolean allChildrenTrustedAbsent) {}

  private static final TreeScanResult DIRTY_TREE_SCAN =
      new TreeScanResult(
          /* treeDirty= */ true,
          /* presentLocalChildren= */ null,
          /* trustedDanglingChildren= */ ImmutableSet.of(),
          /* allChildrenTrustedAbsent= */ false);

  private static final TreeScanResult TRUSTED_DANGLING_TREE_SCAN =
      new TreeScanResult(
          /* treeDirty= */ false,
          /* presentLocalChildren= */ ImmutableSet.of(),
          /* trustedDanglingChildren= */ ImmutableSet.of(),
          /* allChildrenTrustedAbsent= */ true);

  private record TreeDirEntry(
      PathFragment relPath, Path dirPath, @Nullable ImmutableSet<Path> ancestorCanonicalDirs) {}

  @Nullable private final TimestampGranularityMonitor tsgm;
  private final SyscallCache syscallCache;
  private final XattrProviderOverrider xattrProviderOverrider;
  private final int numThreads;

  public FilesystemValueChecker(
      @Nullable TimestampGranularityMonitor tsgm,
      SyscallCache syscallCache,
      XattrProviderOverrider xattrProviderOverrider,
      int numThreads) {
    this.tsgm = tsgm;
    this.syscallCache = syscallCache;
    this.xattrProviderOverrider = xattrProviderOverrider;
    this.numThreads = numThreads;
  }

  /**
   * Returns a {@link Differencer.DiffWithDelta} containing keys from the give map that are dirty
   * according to the passed-in {@code dirtinessChecker}.
   */
  // TODO(bazel-team): Refactor these methods so that FilesystemValueChecker only operates on a
  // WalkableGraph.
  public ImmutableBatchDirtyResult getDirtyKeys(
      Map<SkyKey, SkyValue> valuesMap, SkyValueDirtinessChecker dirtinessChecker)
      throws InterruptedException {
    return getDirtyValues(
        new MapBackedValueFetcher(valuesMap),
        valuesMap.keySet(),
        dirtinessChecker,
        /* checkMissingValues= */ false,
        /* inMemoryGraph= */ null);
  }

  public ImmutableBatchDirtyResult getDirtyKeys(
      InMemoryGraph inMemoryGraph, SkyValueDirtinessChecker dirtinessChecker)
      throws InterruptedException {
    Map<SkyKey, SkyValue> valuesMap = inMemoryGraph.getValues();
    return getDirtyValues(
        new MapBackedValueFetcher(valuesMap),
        valuesMap.keySet(),
        dirtinessChecker,
        /* checkMissingValues= */ false,
        inMemoryGraph);
  }

  /**
   * Returns a {@link Differencer.DiffWithDelta} containing keys that are dirty according to the
   * passed-in {@code dirtinessChecker}.
   */
  public Differencer.DiffWithDelta getNewAndOldValues(
      WalkableGraph walkableGraph,
      Collection<SkyKey> keys,
      SkyValueDirtinessChecker dirtinessChecker)
      throws InterruptedException {
    return getDirtyValues(
        new WalkableGraphBackedValueFetcher(walkableGraph),
        keys,
        dirtinessChecker,
        /* checkMissingValues= */ true,
        /* inMemoryGraph= */ null);
  }

  private interface ValueFetcher {
    @Nullable
    SkyValue get(SkyKey key) throws InterruptedException;
  }

  private static class WalkableGraphBackedValueFetcher implements ValueFetcher {
    private final WalkableGraph walkableGraph;

    private WalkableGraphBackedValueFetcher(WalkableGraph walkableGraph) {
      this.walkableGraph = walkableGraph;
    }

    @Override
    @Nullable
    public SkyValue get(SkyKey key) throws InterruptedException {
      return walkableGraph.getValue(key);
    }
  }

  private static class MapBackedValueFetcher implements ValueFetcher {
    private final Map<SkyKey, SkyValue> valuesMap;

    private MapBackedValueFetcher(Map<SkyKey, SkyValue> valuesMap) {
      this.valuesMap = valuesMap;
    }

    @Override
    @Nullable
    public SkyValue get(SkyKey key) {
      return valuesMap.get(key);
    }
  }

  /** Callback for modified output files for logging/metrics. */
  @FunctionalInterface
  @ThreadSafe
  interface ModifiedOutputsReceiver {

    /**
     * Called on every modified artifact detected by {@link #getDirtyActionValues}.
     *
     * @param maybeModifiedTime Best effort modified time in nanoseconds since the UNIX epoch, or -1
     *     when not available/missing.
     * @param artifact Modified output artifact.
     */
    void reportModifiedOutputFile(long maybeModifiedTime, Artifact artifact);
  }

  /**
   * Return a collection of action values which have output files that are not in-sync with the
   * on-disk file value (were modified externally).
   */
  Collection<SkyKey> getDirtyActionValues(
      Map<SkyKey, SkyValue> valuesMap,
      @Nullable final BatchStat batchStatter,
      ModifiedFileSet modifiedOutputFiles,
      OutputChecker outputChecker,
      ModifiedOutputsReceiver modifiedOutputsReceiver)
      throws InterruptedException {
    if (modifiedOutputFiles == ModifiedFileSet.NOTHING_MODIFIED) {
      logger.atInfo().log("Not checking for dirty actions since nothing was modified");
      return ImmutableList.of();
    }

    logger.atInfo().log("Accumulating dirty actions and batching them into shards");
    int numShards = Runtime.getRuntime().availableProcessors() * 4;
    Collection<List<Map.Entry<SkyKey, ActionExecutionValue>>> actionKeyShards;
    try (SilentCloseable c =
        Profiler.instance().profile("getDirtyActionValues/filterAndBatchActions")) {
      actionKeyShards = batchActionKeysIntoShards(numShards, valuesMap);
    }

    ExecutorService executor =
        Executors.newFixedThreadPool(
            numShards,
            new ThreadFactoryBuilder()
                .setNameFormat("FileSystem Output File Invalidator %d")
                .build());

    Collection<SkyKey> dirtyKeys = Sets.newConcurrentHashSet();

    final ImmutableSet<PathFragment> knownModifiedOutputFiles =
        modifiedOutputFiles.treatEverythingAsModified()
            ? null
            : modifiedOutputFiles.modifiedSourceFiles();

    // Initialized lazily through a supplier because it is only used to check modified
    // TreeArtifacts, which are not frequently used in builds.
    Supplier<NavigableSet<PathFragment>> sortedKnownModifiedOutputFiles =
        Suppliers.memoize(
            new Supplier<NavigableSet<PathFragment>>() {
              @Nullable
              @Override
              public NavigableSet<PathFragment> get() {
                if (knownModifiedOutputFiles == null) {
                  return null;
                } else {
                  return ImmutableSortedSet.copyOf(knownModifiedOutputFiles);
                }
              }
            });

    ConcurrentHashMap<ParentDirectoryKey, ImmutableSet<String>> directoryEntriesCache =
        new ConcurrentHashMap<>();

    boolean interrupted;
    try (SilentCloseable c = Profiler.instance().profile("getDirtyActionValues/statFiles")) {
      for (List<Map.Entry<SkyKey, ActionExecutionValue>> shard : actionKeyShards) {
        Runnable job =
            (batchStatter == null)
                ? outputStatJob(
                    dirtyKeys,
                    shard,
                    knownModifiedOutputFiles,
                    sortedKnownModifiedOutputFiles,
                    outputChecker,
                    modifiedOutputsReceiver,
                    directoryEntriesCache)
                : batchStatJob(
                    dirtyKeys,
                    shard,
                    batchStatter,
                    knownModifiedOutputFiles,
                    sortedKnownModifiedOutputFiles,
                    outputChecker,
                    modifiedOutputsReceiver,
                    directoryEntriesCache);
        executor.execute(job);
      }

      interrupted = ExecutorUtil.interruptibleShutdown(executor);
    }
    if (dirtyKeys.isEmpty()) {
      logger.atInfo().log("Completed output file stat checks, no modified outputs found");
    } else {
      logger.atInfo().log(
          "Completed output file stat checks, %d actions' outputs changed, first few: %s",
          dirtyKeys.size(), Iterables.limit(dirtyKeys, 10));
    }
    if (interrupted) {
      throw new InterruptedException();
    }
    return dirtyKeys;
  }

  @SuppressWarnings("unchecked")
  private Collection<List<Map.Entry<SkyKey, ActionExecutionValue>>> batchActionKeysIntoShards(
      int numShards, Map<SkyKey, SkyValue> valuesMap) {
    return (Collection)
        valuesMap.entrySet().stream()
            .parallel()
            .filter(e -> ACTION_FILTER.apply(e.getKey()))
            .map(e -> (Map.Entry<?, ?>) e)
            .collect(groupingByConcurrent(k -> ThreadLocalRandom.current().nextInt(numShards)))
            .values();
  }

  private Runnable batchStatJob(
      Collection<SkyKey> dirtyKeys,
      List<Map.Entry<SkyKey, ActionExecutionValue>> shard,
      BatchStat batchStatter,
      ImmutableSet<PathFragment> knownModifiedOutputFiles,
      Supplier<NavigableSet<PathFragment>> sortedKnownModifiedOutputFiles,
      OutputChecker outputChecker,
      ModifiedOutputsReceiver modifiedOutputsReceiver,
      ConcurrentHashMap<ParentDirectoryKey, ImmutableSet<String>> directoryEntriesCache) {
    return () -> {
      Map<Artifact, Map.Entry<SkyKey, ActionExecutionValue>> fileToKeyAndValue = new HashMap<>();
      Map<Artifact, Map.Entry<SkyKey, ActionExecutionValue>> treeArtifactsToKeyAndValue =
          new HashMap<>();
      for (Map.Entry<SkyKey, ActionExecutionValue> keyAndValue : shard) {
        ActionExecutionValue actionValue = keyAndValue.getValue();
        if (actionValue == null) {
          dirtyKeys.add(keyAndValue.getKey());
        } else {
          for (Artifact artifact : actionValue.getAllFileValues().keySet()) {
            if (!artifact.isRunfilesTree() && shouldCheckFile(knownModifiedOutputFiles, artifact)) {
              fileToKeyAndValue.put(artifact, keyAndValue);
            }
          }

          for (Map.Entry<Artifact, TreeArtifactValue> entry :
              actionValue.getAllTreeArtifactValues().entrySet()) {
            Artifact treeArtifact = entry.getKey();
            TreeArtifactValue tree = entry.getValue();
            for (TreeFileArtifact child : tree.getChildren()) {
              if (shouldCheckFile(knownModifiedOutputFiles, child)) {
                fileToKeyAndValue.put(child, keyAndValue);
              }
            }
            tree.getArchivedRepresentation()
                .map(ArchivedRepresentation::archivedTreeFileArtifact)
                .filter(
                    archivedTreeArtifact ->
                        shouldCheckFile(knownModifiedOutputFiles, archivedTreeArtifact))
                .ifPresent(
                    archivedTreeArtifact ->
                        fileToKeyAndValue.put(archivedTreeArtifact, keyAndValue));
            if (shouldCheckTreeArtifact(sortedKnownModifiedOutputFiles.get(), treeArtifact)) {
              treeArtifactsToKeyAndValue.put(treeArtifact, keyAndValue);
            }
          }
        }
      }

      List<Artifact> artifacts = ImmutableList.copyOf(fileToKeyAndValue.keySet());
      List<FileStatusWithDigest> stats;
      try {
        stats = batchStatter.batchStat(Artifact.asPathFragments(artifacts));
      } catch (IOException e) {
        logger.atWarning().withCause(e).log(
            "Unable to process batch stat, falling back to individual stats");
        outputStatJob(
                dirtyKeys,
                shard,
                knownModifiedOutputFiles,
                sortedKnownModifiedOutputFiles,
                outputChecker,
                modifiedOutputsReceiver,
                directoryEntriesCache)
            .run();
        return;
      } catch (InterruptedException e) {
        logger.atInfo().log("Interrupted doing batch stat");
        Thread.currentThread().interrupt();
        // We handle interrupt in the main thread.
        return;
      }

      Preconditions.checkState(
          artifacts.size() == stats.size(),
          "artifacts.size() == %s stats.size() == %s",
          artifacts.size(),
          stats.size());
      for (int i = 0; i < artifacts.size(); i++) {
        Artifact artifact = artifacts.get(i);
        FileStatusWithDigest stat = stats.get(i);
        Map.Entry<SkyKey, ActionExecutionValue> keyAndValue = fileToKeyAndValue.get(artifact);
        ActionExecutionValue actionValue = keyAndValue.getValue();
        SkyKey key = keyAndValue.getKey();
        FileArtifactValue lastKnownData = actionValue.getExistingFileArtifactValue(artifact);
        try {
          FileArtifactValue newData =
              ActionOutputMetadataStore.fileArtifactValueFromArtifact(
                  artifact, stat, xattrProviderOverrider.getXattrProvider(syscallCache), tsgm);
          if (newData.couldBeModifiedSince(lastKnownData)) {
            long maybeModifiedTime = -1;
            if (stat != null) {
              try {
                maybeModifiedTime = stat.getLastChangeTimeNanos();
              } catch (UnsupportedOperationException ignored) {
                // Not all filesystems support change time; falling back to -1.
              }
            }
            modifiedOutputsReceiver.reportModifiedOutputFile(maybeModifiedTime, artifact);
            dirtyKeys.add(key);
          }
        } catch (IOException e) {
          logger.atWarning().withCause(e).log(
              "Error for %s (%s %s %s)", artifact, stat, keyAndValue, lastKnownData);
          // This is an unexpected failure getting a digest or symlink target.
          modifiedOutputsReceiver.reportModifiedOutputFile(-1, artifact);
          dirtyKeys.add(key);
        }
      }

      // Unfortunately, there exists no facility to batch list directories.
      // We must use direct filesystem calls.
      for (Map.Entry<Artifact, Map.Entry<SkyKey, ActionExecutionValue>> entry :
          treeArtifactsToKeyAndValue.entrySet()) {
        Artifact artifact = entry.getKey();
        try {
          if (treeArtifactIsDirty(
              entry.getKey(),
              entry.getValue().getValue().getTreeArtifactValue(artifact),
              outputChecker)) {
            // Count the changed directory as one "file".
            // TODO(bazel-team): There are no tests for this codepath.
            modifiedOutputsReceiver.reportModifiedOutputFile(
                getBestEffortModifiedTime(artifact.getPath()), artifact);
            dirtyKeys.add(entry.getValue().getKey());
          }
        } catch (InterruptedException e) {
          logger.atInfo().log("Interrupted doing batch stat");
          Thread.currentThread().interrupt();
          // We handle interrupt in the main thread.
          return;
        }
      }
    };
  }

  private Runnable outputStatJob(
      Collection<SkyKey> dirtyKeys,
      List<Map.Entry<SkyKey, ActionExecutionValue>> shard,
      ImmutableSet<PathFragment> knownModifiedOutputFiles,
      Supplier<NavigableSet<PathFragment>> sortedKnownModifiedOutputFiles,
      OutputChecker outputChecker,
      ModifiedOutputsReceiver modifiedOutputsReceiver,
      ConcurrentHashMap<ParentDirectoryKey, ImmutableSet<String>> directoryEntriesCache) {
    return new Runnable() {
      @Override
      public void run() {
        try {
          for (Map.Entry<SkyKey, ActionExecutionValue> keyAndValue : shard) {
            ActionExecutionValue value = keyAndValue.getValue();
            if (value == null
                || actionValueIsDirtyWithDirectSystemCalls(
                    value,
                    knownModifiedOutputFiles,
                    sortedKnownModifiedOutputFiles,
                    outputChecker,
                    modifiedOutputsReceiver,
                    directoryEntriesCache)) {
              dirtyKeys.add(keyAndValue.getKey());
            }
          }
        } catch (InterruptedException e) {
          // This code is called from getDirtyActionValues() and is running under an Executor. This
          // means that getDirtyActionValues() will take care of house-keeping in case of an
          // interrupt; all that matters is that we exit as quickly as possible.
          logger.atInfo().log("Interrupted doing non-batch stat");
          Thread.currentThread().interrupt();
        }
      }
    };
  }

  private boolean treeArtifactIsDirty(
      Artifact artifact, TreeArtifactValue value, OutputChecker outputChecker)
      throws InterruptedException {
    return scanTreeArtifact(artifact, value, outputChecker).treeDirty();
  }

  private TreeScanResult scanTreeArtifact(
      Artifact artifact, TreeArtifactValue value, OutputChecker outputChecker)
      throws InterruptedException {
    Path path = artifact.getPath();
    Set<PathFragment> currentLocalChildren = new HashSet<>();
    Set<PathFragment> trustedDanglingChildren = null;
    try {
      FileStatus rootStat = path.statIfFound(Symlinks.NOFOLLOW);
      if (rootStat == null) {
        return DIRTY_TREE_SCAN;
      }
      if (rootStat.isSymbolicLink()) {
        if (value.getResolvedPath().isEmpty()) {
          return DIRTY_TREE_SCAN;
        }
        PathFragment expectedTarget = value.getResolvedPath().get();
        FileStatus targetStat = path.statIfFound(Symlinks.FOLLOW);
        if (targetStat != null) {
          if (!targetStat.isDirectory()
              || !path.resolveSymbolicLinks().asFragment().equals(expectedTarget)) {
            return DIRTY_TREE_SCAN;
          }
        } else if (canTrustDanglingSymlinkTree(
            artifact, path, expectedTarget, value, outputChecker)) {
          return TRUSTED_DANGLING_TREE_SCAN;
        } else {
          return DIRTY_TREE_SCAN;
        }
      } else if (value.getResolvedPath().isPresent() || !rootStat.isDirectory()) {
        return DIRTY_TREE_SCAN;
      }

      // Scan iteratively on the current FileSystem Output File Invalidator thread rather than
      // dispatching sub-tasks to TreeArtifactValue's shared VISITOR_POOL.
      ArrayDeque<TreeDirEntry> stack = new ArrayDeque<>();
      stack.push(
          new TreeDirEntry(
              PathFragment.EMPTY_FRAGMENT, path, /* ancestorCanonicalDirs= */ null));
      while (!stack.isEmpty()) {
        if (Thread.interrupted()) {
          throw new InterruptedException();
        }
        TreeDirEntry current = stack.pop();
        Path dirPath = current.dirPath();
        PathFragment dirRelPath = current.relPath();
        for (Dirent dirent : dirPath.readdir(Symlinks.NOFOLLOW)) {
          PathFragment childRelPath = dirRelPath.getChild(dirent.getName());
          switch (dirent.getType()) {
            case FILE -> currentLocalChildren.add(childRelPath);
            case DIRECTORY ->
                stack.push(
                    new TreeDirEntry(
                        childRelPath,
                        dirPath.getChild(dirent.getName()),
                        current.ancestorCanonicalDirs()));
            case SYMLINK -> {
              Path childPath = dirPath.getChild(dirent.getName());
              FileStatus statFollow = childPath.statIfFound(Symlinks.FOLLOW);
              if (statFollow == null) {
                Map.Entry<TreeFileArtifact, FileArtifactValue> childEntry =
                    value.findChildEntryByExecPath(artifact.getExecPath().getRelative(childRelPath));
                if (childEntry != null
                    && canTrustDanglingSymlink(
                        childEntry.getKey(), childEntry.getValue(), outputChecker)) {
                  if (trustedDanglingChildren == null) {
                    trustedDanglingChildren = new HashSet<>();
                  }
                  trustedDanglingChildren.add(childRelPath);
                } else {
                  return DIRTY_TREE_SCAN;
                }
              } else if (statFollow.isFile() && !statFollow.isSpecialFile()) {
                currentLocalChildren.add(childRelPath);
              } else if (statFollow.isDirectory()) {
                Path dirCanonical = dirPath.resolveSymbolicLinks();
                Path childCanonical = childPath.resolveSymbolicLinks();
                if (dirCanonical.startsWith(childCanonical)) {
                  return DIRTY_TREE_SCAN;
                }
                ImmutableSet<Path> ancestors = current.ancestorCanonicalDirs();
                if (ancestors != null) {
                  for (Path ancestor : ancestors) {
                    if (ancestor.startsWith(childCanonical)) {
                      return DIRTY_TREE_SCAN;
                    }
                  }
                }
                ImmutableSet.Builder<Path> nextAncestors = ImmutableSet.builder();
                if (ancestors != null) {
                  nextAncestors.addAll(ancestors);
                }
                nextAncestors.add(dirCanonical);
                nextAncestors.add(childCanonical);
                stack.push(new TreeDirEntry(childRelPath, childPath, nextAncestors.build()));
              } else {
                return DIRTY_TREE_SCAN;
              }
            }
            case UNKNOWN -> {
              return DIRTY_TREE_SCAN;
            }
          }
        }
      }
    } catch (IOException e) {
      return DIRTY_TREE_SCAN;
    }

    Set<PathFragment> trustedDangling =
        trustedDanglingChildren != null ? trustedDanglingChildren : ImmutableSet.of();

    if (currentLocalChildren.isEmpty() && value.isEntirelyRemote()) {
      return new TreeScanResult(
          /* treeDirty= */ false,
          currentLocalChildren,
          trustedDangling,
          /* allChildrenTrustedAbsent= */ false);
    }

    var lastKnownLocalChildren =
        value.getChildValues().entrySet().stream()
            .filter(
                entry -> {
                  var metadata = entry.getValue();
                  // For remote metadata, a non-null contents proxy indicates that the file has
                  // been materialized in the local filesystem.
                  return !metadata.isRemote() || metadata.getContentsProxy() != null;
                })
            .map(entry -> entry.getKey().getParentRelativePath())
            .collect(toImmutableSet());

    return new TreeScanResult(
        !currentLocalChildren.equals(lastKnownLocalChildren),
        currentLocalChildren,
        trustedDangling,
        /* allChildrenTrustedAbsent= */ false);
  }

  private static boolean canTrustDanglingSymlinkTree(
      Artifact artifact,
      Path path,
      PathFragment expectedTarget,
      TreeArtifactValue value,
      OutputChecker outputChecker)
      throws IOException {
    // TreeArtifactValue.Builder sets entirelyRemote=true for empty trees with a resolvedPath even
    // when the tree is local, so require at least one remote child or archived representation.
    if (!value.isEntirelyRemote()
        || (value.getChildValues().isEmpty() && value.getArchivedRepresentation().isEmpty())
        || !outputChecker.shouldTrustMetadata(artifact, value.getMetadata())) {
      return false;
    }
    for (Map.Entry<TreeFileArtifact, FileArtifactValue> childEntry :
        value.getChildValues().entrySet()) {
      FileArtifactValue childMetadata = childEntry.getValue();
      if (childMetadata.wasMaterializedAsToplevelOutput()
          || !outputChecker.shouldTrustMetadata(childEntry.getKey(), childMetadata)) {
        return false;
      }
    }
    return resolvesToMissingCanonicalTarget(path, expectedTarget, /* expectDirectory= */ true);
  }

  private static boolean isKnownAbsentFromParentDirectory(
      Artifact file, ConcurrentHashMap<ParentDirectoryKey, ImmutableSet<String>> cache) {
    PathFragment rootRelative = file.getRootRelativePath();
    PathFragment parentRel = rootRelative.getParentDirectory();
    String baseName = rootRelative.getBaseName();
    if (parentRel == null
        || baseName.isEmpty()
        || baseName.equals(".")
        || baseName.equals("..")) {
      return false;
    }
    ParentDirectoryKey key = new ParentDirectoryKey(file.getRoot(), parentRel);
    ImmutableSet<String> entries =
        cache.computeIfAbsent(
            key,
            k -> {
              Path parentDir = k.root().getRoot().getRelative(k.rootRelativeParent());
              try {
                Collection<String> rawEntries =
                    parentDir.getFileSystem().getDirectoryEntries(parentDir.asFragment());
                if (rawEntries.isEmpty()) {
                  return ImmutableSet.of();
                }
                if (parentDir.getFileSystem().mayBeCaseOrNormalizationInsensitive()) {
                  return FALLBACK_TO_STAT;
                }
                return ImmutableSet.copyOf(rawEntries);
              } catch (FileNotFoundException e) {
                // Missing parent directory (or dangling directory symlink) means no child can
                // exist.
                return ImmutableSet.of();
              } catch (IOException e) {
                return FALLBACK_TO_STAT;
              }
            });
    return entries != FALLBACK_TO_STAT && !entries.contains(baseName);
  }

  private boolean artifactIsDirtyWithDirectSystemCalls(
      ImmutableSet<PathFragment> knownModifiedOutputFiles,
      OutputChecker outputChecker,
      Map.Entry<? extends Artifact, FileArtifactValue> entry,
      ModifiedOutputsReceiver modifiedOutputsReceiver,
      ConcurrentHashMap<ParentDirectoryKey, ImmutableSet<String>> directoryEntriesCache) {
    Artifact file = entry.getKey();
    FileArtifactValue lastKnownData = entry.getValue();
    if (file.isRunfilesTree() || !shouldCheckFile(knownModifiedOutputFiles, file)) {
      return false;
    }
    if (!file.isSymlink()
        && lastKnownData.isRemote()
        && lastKnownData.getContentsProxy() == null
        && !lastKnownData.wasMaterializedAsToplevelOutput()
        && lastKnownData.getResolvedPath() == null
        && outputChecker.shouldTrustMetadata(file, lastKnownData)
        && isKnownAbsentFromParentDirectory(file, directoryEntriesCache)) {
      return false;
    }
    try {
      FileArtifactValue fileMetadata =
          ActionOutputMetadataStore.fileArtifactValueFromArtifact(
              file, null, xattrProviderOverrider.getXattrProvider(syscallCache), tsgm);
      // Remote metadata may record that the file has been materialized in the local filesystem as
      // a requested top-level output without its generating action having been reexecuted (e.g. by
      // the completion function after an action cache hit). If the file is missing now, the action
      // has to be invalidated so that its reevaluation can restore the file in case the current
      // invocation wants it locally.
      boolean deletedAfterMaterialization =
          fileMetadata.getType() == FileStateType.NONEXISTENT
              && lastKnownData.isRemote()
              && lastKnownData.wasMaterializedAsToplevelOutput();
      boolean isTrustedRemoteValue =
          !deletedAfterMaterialization
              && fileMetadata.getType() == FileStateType.NONEXISTENT
              && lastKnownData.isRemote()
              && outputChecker.shouldTrustMetadata(file, lastKnownData);
      if (!isTrustedRemoteValue && fileMetadata.couldBeModifiedSince(lastKnownData)) {
        if (deletedAfterMaterialization) {
          // Clear the record so that a reevaluation that chooses not to rematerialize the file
          // doesn't invalidate the action again on every subsequent invocation.
          lastKnownData.setMaterializedAsToplevelOutput(false);
        }
        modifiedOutputsReceiver.reportModifiedOutputFile(
            fileMetadata.getType() != FileStateType.NONEXISTENT
                ? file.getPath().getLastModifiedTimeNanos(Symlinks.FOLLOW)
                : -1,
            file);
        return true;
      }
      return false;
    } catch (IOException e) {
      if (e instanceof FileNotFoundException
          && canTrustDanglingSymlink(file, lastKnownData, outputChecker)) {
        return false;
      }
      // This is an unexpected failure getting a digest or symlink target.
      modifiedOutputsReceiver.reportModifiedOutputFile(/* maybeModifiedTime= */ -1, file);
      return true;
    }
  }

  private static boolean canTrustDanglingSymlink(
      Artifact file, FileArtifactValue metadata, OutputChecker outputChecker) {
    PathFragment resolvedPath = metadata.getResolvedPath();
    if (!metadata.isRemote()
        || resolvedPath == null
        || metadata.wasMaterializedAsToplevelOutput()
        || !outputChecker.shouldTrustMetadata(file, metadata)) {
      return false;
    }
    try {
      return resolvesToMissingCanonicalTarget(
          file.getPath(), resolvedPath, /* expectDirectory= */ false);
    } catch (IOException e) {
      return false;
    }
  }

  private static boolean resolvesToMissingCanonicalTarget(
      Path symlinkPath, PathFragment expectedTarget, boolean expectDirectory) throws IOException {
    if (!expectedTarget.isAbsolute()) {
      return false;
    }
    FileSystem fs = symlinkPath.getFileSystem();
    if (fs.hasExactSymlinkTarget(symlinkPath.asFragment(), expectedTarget)) {
      return isMissingUnderCanonicalAncestors(fs, expectedTarget);
    }
    String rawTarget = fs.readSymbolicLinkRaw(symlinkPath.asFragment());
    if (rawTarget == null || rawTarget.isEmpty()) {
      return false;
    }
    PathFragment current;
    if (rawTarget.startsWith("/")) {
      current = PathFragment.create("/");
    } else {
      PathFragment parent = symlinkPath.asFragment().getParentDirectory();
      if (parent == null) {
        return false;
      }
      current = fs.resolveSymbolicLinks(parent).asFragment();
    }
    ArrayDeque<String> remaining = new ArrayDeque<>();
    prependRawTargetSegments(remaining, rawTarget);
    int remainingSymlinks = FileSystem.MAX_SYMLINKS - 1;
    boolean inMissingSuffix = false;
    while (!remaining.isEmpty()) {
      String segment = remaining.removeFirst();
      if (segment == TRAILING_SLASH) {
        if (inMissingSuffix && remaining.isEmpty() && !expectDirectory) {
          return false;
        }
        continue;
      }
      if (segment.equals(".")) {
        if (inMissingSuffix) {
          return false;
        }
        continue;
      }
      if (segment.equals("..")) {
        if (inMissingSuffix) {
          return false;
        }
        PathFragment parentDir = current.getParentDirectory();
        if (parentDir != null) {
          current = parentDir;
        }
        continue;
      }
      PathFragment next = current.getChild(segment);
      if (inMissingSuffix) {
        current = next;
        continue;
      }
      FileStatus status = fs.statIfFound(next, /* followSymlinks= */ false);
      if (status == null) {
        current = next;
        inMissingSuffix = true;
      } else if (status.isSymbolicLink()) {
        if (remainingSymlinks-- <= 0) {
          return false;
        }
        String linkRaw = fs.readSymbolicLinkRaw(next);
        if (linkRaw == null || linkRaw.isEmpty()) {
          return false;
        }
        if (linkRaw.startsWith("/")) {
          current = PathFragment.create("/");
        }
        prependRawTargetSegments(remaining, linkRaw);
      } else if (status.isDirectory()) {
        current = next;
      } else {
        return false;
      }
    }
    return inMissingSuffix && current.equals(expectedTarget);
  }

  private static boolean isMissingUnderCanonicalAncestors(
      FileSystem fs, PathFragment expectedTarget) throws IOException {
    if (fs.statIfFound(expectedTarget, /* followSymlinks= */ false) != null) {
      return false;
    }
    // The terminal remote target may be absent, but changing an existing ancestor
    // into a symlink must not redirect the recorded canonical destination.
    PathFragment parent = expectedTarget.getParentDirectory();
    FileStatus parentStat = null;
    while (parent != null
        && (parentStat = fs.statIfFound(parent, /* followSymlinks= */ false)) == null) {
      parent = parent.getParentDirectory();
    }
    return parent != null
        && parentStat != null
        && parentStat.isDirectory()
        && fs.resolveSymbolicLinks(parent).asFragment().equals(parent);
  }

  private static void prependRawTargetSegments(ArrayDeque<String> remaining, String rawTarget) {
    if (rawTarget.endsWith("/")) {
      remaining.addFirst(TRAILING_SLASH);
    }
    int end = rawTarget.length();
    while (end > 0) {
      while (end > 0 && rawTarget.charAt(end - 1) == '/') {
        end--;
      }
      if (end == 0) {
        break;
      }
      int start = end;
      while (start > 0 && rawTarget.charAt(start - 1) != '/') {
        start--;
      }
      remaining.addFirst(rawTarget.substring(start, end));
      end = start;
    }
  }

  private boolean actionValueIsDirtyWithDirectSystemCalls(
      ActionExecutionValue actionValue,
      ImmutableSet<PathFragment> knownModifiedOutputFiles,
      Supplier<NavigableSet<PathFragment>> sortedKnownModifiedOutputFiles,
      OutputChecker outputChecker,
      ModifiedOutputsReceiver modifiedOutputsReceiver,
      ConcurrentHashMap<ParentDirectoryKey, ImmutableSet<String>> directoryEntriesCache)
      throws InterruptedException {
    boolean isDirty = false;
    for (Map.Entry<Artifact, FileArtifactValue> entry : actionValue.getAllFileValues().entrySet()) {
      if (artifactIsDirtyWithDirectSystemCalls(
          knownModifiedOutputFiles,
          outputChecker,
          entry,
          modifiedOutputsReceiver,
          directoryEntriesCache)) {
        isDirty = true;
      }
    }

    for (Map.Entry<Artifact, TreeArtifactValue> entry :
        actionValue.getAllTreeArtifactValues().entrySet()) {
      Artifact treeArtifact = entry.getKey();
      TreeArtifactValue tree = entry.getValue();

      if (shouldCheckTreeArtifact(sortedKnownModifiedOutputFiles.get(), treeArtifact)) {
        TreeScanResult scanResult = scanTreeArtifact(treeArtifact, tree, outputChecker);
        if (!scanResult.allChildrenTrustedAbsent()) {
          boolean canSkipAbsentChildStat =
              scanResult.presentLocalChildren() != null
                  && (scanResult.presentLocalChildren().isEmpty()
                      || !treeArtifact
                          .getPath()
                          .getFileSystem()
                          .mayBeCaseOrNormalizationInsensitive());
          for (Map.Entry<TreeFileArtifact, FileArtifactValue> childEntry :
              tree.getChildValues().entrySet()) {
            TreeFileArtifact child = childEntry.getKey();
            if (!shouldCheckFile(knownModifiedOutputFiles, child)) {
              continue;
            }
            PathFragment relPath = child.getParentRelativePath();
            if (scanResult.trustedDanglingChildren().contains(relPath)) {
              continue;
            }
            if (canSkipAbsentChildStat && !scanResult.presentLocalChildren().contains(relPath)) {
              FileArtifactValue childMetadata = childEntry.getValue();
              boolean deletedAfterMaterialization =
                  childMetadata.isRemote() && childMetadata.wasMaterializedAsToplevelOutput();
              boolean isTrustedRemote =
                  !deletedAfterMaterialization
                      && childMetadata.isRemote()
                      && outputChecker.shouldTrustMetadata(child, childMetadata);
              if (!isTrustedRemote
                  && FileArtifactValue.MISSING_FILE_MARKER.couldBeModifiedSince(childMetadata)) {
                if (deletedAfterMaterialization) {
                  childMetadata.setMaterializedAsToplevelOutput(false);
                }
                modifiedOutputsReceiver.reportModifiedOutputFile(/* maybeModifiedTime= */ -1, child);
                isDirty = true;
              }
              continue;
            }
            if (artifactIsDirtyWithDirectSystemCalls(
                knownModifiedOutputFiles,
                outputChecker,
                childEntry,
                modifiedOutputsReceiver,
                directoryEntriesCache)) {
              isDirty = true;
            }
          }
        }
        isDirty =
            isDirty
                || tree.getArchivedRepresentation()
                    .map(
                        archivedRepresentation ->
                            artifactIsDirtyWithDirectSystemCalls(
                                knownModifiedOutputFiles,
                                outputChecker,
                                Maps.immutableEntry(
                                    archivedRepresentation.archivedTreeFileArtifact(),
                                    archivedRepresentation.archivedFileValue()),
                                modifiedOutputsReceiver,
                                directoryEntriesCache))
                    .orElse(false);
        if (scanResult.treeDirty()) {
          // Count the changed directory as one "file".
          modifiedOutputsReceiver.reportModifiedOutputFile(
              getBestEffortModifiedTime(treeArtifact.getPath()), treeArtifact);
          isDirty = true;
        }
      } else {
        for (Map.Entry<TreeFileArtifact, FileArtifactValue> childEntry :
            tree.getChildValues().entrySet()) {
          if (artifactIsDirtyWithDirectSystemCalls(
              knownModifiedOutputFiles,
              outputChecker,
              childEntry,
              modifiedOutputsReceiver,
              directoryEntriesCache)) {
            isDirty = true;
          }
        }
        isDirty =
            isDirty
                || tree.getArchivedRepresentation()
                    .map(
                        archivedRepresentation ->
                            artifactIsDirtyWithDirectSystemCalls(
                                knownModifiedOutputFiles,
                                outputChecker,
                                Maps.immutableEntry(
                                    archivedRepresentation.archivedTreeFileArtifact(),
                                    archivedRepresentation.archivedFileValue()),
                                modifiedOutputsReceiver,
                                directoryEntriesCache))
                    .orElse(false);
      }
    }

    return isDirty;
  }

  private static long getBestEffortModifiedTime(Path path) {
    try {
      FileStatus stat = path.statIfFound();
      return stat != null ? stat.getLastModifiedTimeNanos() : -1;
    } catch (IOException e) {
      logger.atWarning().atMostEvery(1, MINUTES).withCause(e).log(
          "Failed to get modified time for output at: %s", path);
      return -1;
    }
  }

  private static boolean shouldCheckFile(
      ImmutableSet<PathFragment> knownModifiedOutputFiles, Artifact artifact) {
    return knownModifiedOutputFiles == null
        || knownModifiedOutputFiles.contains(artifact.getExecPath());
  }

  private static boolean shouldCheckTreeArtifact(
      @Nullable NavigableSet<PathFragment> knownModifiedOutputFiles, Artifact treeArtifact) {
    // If null, everything needs to be checked.
    if (knownModifiedOutputFiles == null) {
      return true;
    }

    // Here we do the following to see whether a TreeArtifact is modified:
    // 1. Sort the set of modified file paths in lexicographical order using TreeSet.
    // 2. Get the first modified output file path that is greater than or equal to the exec path of
    //    the TreeArtifact to check.
    // 3. Check whether the returned file path contains the exec path of the TreeArtifact as a
    //    prefix path.
    PathFragment artifactExecPath = treeArtifact.getExecPath();
    PathFragment headPath = knownModifiedOutputFiles.ceiling(artifactExecPath);

    return headPath != null && headPath.startsWith(artifactExecPath);
  }

  private ImmutableBatchDirtyResult getDirtyValues(
      ValueFetcher fetcher,
      Collection<SkyKey> keys,
      SkyValueDirtinessChecker checker,
      boolean checkMissingValues,
      @Nullable InMemoryGraph inMemoryGraph)
      throws InterruptedException {
    ExecutorService executor =
        Executors.newFixedThreadPool(
            numThreads,
            new ThreadFactoryBuilder().setNameFormat("FileSystem Value Invalidator %d").build());

    final AtomicInteger numKeysChecked = new AtomicInteger(0);
    MutableBatchDirtyResult batchResult = new MutableBatchDirtyResult(numKeysChecked);
    ElapsedTimeReceiver elapsedTimeReceiver =
        elapsedTimeNanos -> {
          if (elapsedTimeNanos > 0) {
            logger.atInfo().log(
                "Spent %d nanoseconds checking %d filesystem nodes (%d scanned)",
                elapsedTimeNanos, numKeysChecked.get(), keys.size());
          }
        };
    try (AutoProfiler prof = AutoProfiler.create(elapsedTimeReceiver)) {
      Iterable<SkyKey> applicableKeys =
          Iterables.filter(
              keys,
              key -> {
                if (!checker.applies(key)) {
                  return false;
                }
                Preconditions.checkState(
                    key.functionName().getHermeticity() == FunctionHermeticity.NONHERMETIC,
                    "Only non-hermetic keys can be dirty roots: %s",
                    key);
                return true;
              });
      // Keep interruptible graph fetches separate so cancellation cannot start another fetch.
      int batchSize = fetcher instanceof MapBackedValueFetcher ? 64 : 1;
      for (List<SkyKey> batch : Iterables.partition(applicableKeys, batchSize)) {
        executor.execute(
            () -> {
              for (SkyKey key : batch) {
                SkyValue value;
                try {
                  value = fetcher.get(key);
                } catch (InterruptedException e) {
                  // Interrupt is handled below on the main thread.
                  return;
                }
                if (!checkMissingValues && value == null) {
                  continue;
                }
                @Nullable
                Version oldMtsv =
                    inMemoryGraph != null
                        ? inMemoryGraph
                            .get(/* requestor= */ null, Reason.OTHER, key)
                            .getMaxTransitiveSourceVersion()
                        : null;
                numKeysChecked.incrementAndGet();
                DirtyResult result;
                try {
                  result = checker.check(key, value, oldMtsv, syscallCache, tsgm);
                } catch (IOException e) {
                  // Treat IOException as dirty with an unknown value. If this key is requested
                  // during evaluation, we'll attempt to evaluate it - the error may turn out to be
                  // permanent or transient.
                  result = DirtyResult.dirty();
                }
                if (result.isDirty()) {
                  batchResult.add(
                      key, value, result.getNewValue(), result.getNewMaxTransitiveSourceVersion());
                }
              }
            });
      }

      // If a Runnable above crashes, this shutdown can still succeed but the whole server will come
      // down shortly.
      if (ExecutorUtil.interruptibleShutdown(executor)) {
        throw new InterruptedException();
      }
    }
    return batchResult.toImmutable();
  }

  /** An immutable {@link com.google.devtools.build.skyframe.Differencer.DiffWithDelta}. */
  public static class ImmutableBatchDirtyResult implements Differencer.DiffWithDelta {
    private final Collection<SkyKey> dirtyKeysWithoutNewValues;
    private final Map<SkyKey, Delta> dirtyKeysWithNewAndOldValues;
    private final int numKeysChecked;

    private ImmutableBatchDirtyResult(
        Collection<SkyKey> dirtyKeysWithoutNewValues,
        Map<SkyKey, Delta> dirtyKeysWithNewAndOldValues,
        int numKeysChecked) {
      this.dirtyKeysWithoutNewValues = dirtyKeysWithoutNewValues;
      this.dirtyKeysWithNewAndOldValues = dirtyKeysWithNewAndOldValues;
      this.numKeysChecked = numKeysChecked;
    }

    @Override
    public Collection<SkyKey> changedKeysWithoutNewValues() {
      return dirtyKeysWithoutNewValues;
    }

    @Override
    public Map<SkyKey, Delta> changedKeysWithNewValues() {
      return dirtyKeysWithNewAndOldValues;
    }

    public int getNumKeysChecked() {
      return numKeysChecked;
    }
  }

  /**
   * Result of a batch call to {@link SkyValueDirtinessChecker#check}. Partitions the dirty values
   * based on whether we have a new value available for them or not.
   */
  private static class MutableBatchDirtyResult {
    private final Set<SkyKey> concurrentDirtyKeysWithoutNewValues =
        Collections.newSetFromMap(new ConcurrentHashMap<SkyKey, Boolean>());
    private final ConcurrentHashMap<SkyKey, Delta> concurrentDirtyKeysWithNewAndOldValues =
        new ConcurrentHashMap<>();
    private final AtomicInteger numChecked;

    private MutableBatchDirtyResult(AtomicInteger numChecked) {
      this.numChecked = numChecked;
    }

    private void add(
        SkyKey key,
        @Nullable SkyValue oldValue,
        @Nullable SkyValue newValue,
        @Nullable Version newMaxTransitiveSourceVersion) {
      if (newValue == null) {
        concurrentDirtyKeysWithoutNewValues.add(key);
      } else {
        // TODO(b/139545639) - handle old mtsv's and null mtsv's
        if (oldValue == null) {
          concurrentDirtyKeysWithNewAndOldValues.put(
              key, Delta.justNew(newValue, newMaxTransitiveSourceVersion));
        } else {
          concurrentDirtyKeysWithNewAndOldValues.put(
              key, Delta.changed(oldValue, newValue, newMaxTransitiveSourceVersion));
        }
      }
    }

    private ImmutableBatchDirtyResult toImmutable() {
      return new ImmutableBatchDirtyResult(
          concurrentDirtyKeysWithoutNewValues,
          concurrentDirtyKeysWithNewAndOldValues,
          numChecked.get());
    }
  }
}
