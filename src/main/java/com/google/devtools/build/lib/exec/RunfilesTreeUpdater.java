// Copyright 2019 The Bazel Authors. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
package com.google.devtools.build.lib.exec;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.nio.charset.StandardCharsets.ISO_8859_1;

import com.google.common.base.Throwables;
import com.google.common.hash.HashFunction;
import com.google.common.hash.HashingOutputStream;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.ExecException;
import com.google.devtools.build.lib.actions.RunfilesLayout;
import com.google.devtools.build.lib.actions.RunfilesTree;
import com.google.devtools.build.lib.analysis.Runfiles;
import com.google.devtools.build.lib.analysis.RunfilesSupport;
import com.google.devtools.build.lib.analysis.SourceManifestAction;
import com.google.devtools.build.lib.analysis.config.BuildConfigurationValue.RunfileSymlinksMode;
import com.google.devtools.build.lib.cmdline.LabelConstants;
import com.google.devtools.build.lib.exec.SpawnRunner.SpawnExecutionContext;
import com.google.devtools.build.lib.util.DeterministicWriter;
import com.google.devtools.build.lib.vfs.DigestUtils;
import com.google.devtools.build.lib.vfs.FileStatus;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Symlinks;
import com.google.devtools.build.lib.vfs.XattrProvider;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Nullable;
import javax.annotation.concurrent.ThreadSafe;

/**
 * Utility used in local execution to create a runfiles tree if {@code --nobuild_runfile_links} has
 * been specified.
 *
 * <p>It is safe to call {@link #updateRunfiles} concurrently.
 */
@ThreadSafe
public class RunfilesTreeUpdater {
  private final Path execRoot;
  private final XattrProvider xattrProvider;

  /**
   * Deduplicates multiple attempts to update the same runfiles tree.
   *
   * <p>Attempts may occur concurrently, e.g. if multiple local actions have the same input.
   *
   * <p>The presence of an entry in the map signifies that an earlier attempt to update the
   * corresponding runfiles tree was started, and will (have) set the future upon completion.
   */
  private final ConcurrentHashMap<PathFragment, CompletableFuture<Void>> updatedTrees =
      new ConcurrentHashMap<>();

  public RunfilesTreeUpdater(Path execRoot, XattrProvider xattrProvider) {
    this.execRoot = execRoot;
    this.xattrProvider = xattrProvider;
  }

  /** Stages the trees in the execroot for an unsandboxed spawn. */
  public void updateRunfilesForSpawn(List<Artifact> trees, SpawnExecutionContext context)
      throws ExecException, IOException, InterruptedException {
    // Expanding a tree for spawn input prefetch yields its files but omits its manifest.
    var provider = context.getInputMetadataProvider();
    List<Artifact> remoteManifests = null;
    for (Artifact artifact : trees) {
      RunfilesTree tree = provider.getRunfilesMetadata(artifact).getRunfilesTree();
      Artifact manifest = tree.getRunfilesManifest();
      if (manifest == null
          || tree.isBuildRunfileLinks()
          || updatedTrees.containsKey(tree.getExecPath())) {
        continue;
      }
      var metadata = provider.getInputMetadata(manifest);
      if (checkNotNull(metadata, "Missing metadata for runfiles manifest %s", manifest)
          .isRemote()) {
        if (remoteManifests == null) {
          remoteManifests = new ArrayList<>();
        }
        remoteManifests.add(manifest);
      }
    }
    if (remoteManifests != null) {
      context.prefetchInputsAndWait(remoteManifests);
    }

    for (Artifact artifact : trees) {
      RunfilesTree tree = provider.getRunfilesMetadata(artifact).getRunfilesTree();
      updateRunfiles(artifact, tree, tree.getRunfilesManifest());
    }
  }

  /** Stages a top-level binary after the run command has built its input manifest. */
  public void updateRunfilesForRun(RunfilesSupport support)
      throws ExecException, IOException, InterruptedException {
    updateRunfiles(
        support.getRunfilesTreeArtifact(),
        support.getRunfilesTree(),
        support.getRunfilesManifestForRun());
  }

  /** Stages a tree whose input manifest, if any, is already on disk. */
  void updateRunfiles(Artifact artifact, RunfilesTree tree, @Nullable Artifact manifest)
      throws ExecException, IOException, InterruptedException {
    PathFragment runfilesDir = tree.getExecPath();
    if (tree.isBuildRunfileLinks()) {
      return;
    }

    var freshFuture = new CompletableFuture<Void>();
    CompletableFuture<Void> priorFuture = updatedTrees.putIfAbsent(runfilesDir, freshFuture);

    if (priorFuture == null) {
      // We are the first attempt; update the runfiles tree and mark the future complete.
      try {
        updateRunfilesTree(artifact, tree, manifest);
        freshFuture.complete(null);
      } catch (Exception e) {
        freshFuture.completeExceptionally(e);
        throw e;
      }
    } else {
      // There was a previous attempt; wait for it to complete.
      try {
        priorFuture.join();
      } catch (CompletionException e) {
        Throwable cause = e.getCause();
        if (cause != null) {
          Throwables.throwIfInstanceOf(cause, ExecException.class);
          Throwables.throwIfInstanceOf(cause, IOException.class);
          Throwables.throwIfInstanceOf(cause, InterruptedException.class);
          Throwables.throwIfUnchecked(cause);
        }
        throw new AssertionError("Unexpected exception", e);
      }
    }
  }

  /**
   * Ensures that {@code bazel run} can chdir into the tree, including when links were built
   * eagerly.
   */
  public void ensureWorkspaceDirectory(Artifact tree) throws IOException {
    Path root = tree.getPath();
    ensureDirectories(tree, root);
    root.getRelative(LabelConstants.MAIN_REPO_DIR_NAME).createDirectoryAndParents();
  }

  private static void ensureDirectories(Artifact tree, Path directory) throws IOException {
    Path root = tree.getRoot().getRoot().asPath();
    if (!directory.startsWith(root)) {
      // An overridden runfiles path may share only part of the trusted artifact root.
      root = FileSystemUtils.commonAncestor(root, directory);
      if (root == null) {
        throw new IOException("No common ancestor for " + tree.getPath() + " and " + directory);
      }
    }
    Path path = root;
    for (String name : directory.relativeTo(root).segments()) {
      path = path.getChild(name);
      var stat = path.statIfFound(Symlinks.NOFOLLOW);
      if (stat == null) {
        path.getParentDirectory().createDirectoryAndParents();
        path.createDirectory(); // Unlike createDirectoryAndParents, does not follow symlinks.
      } else if (!stat.isDirectory()) {
        throw new IOException("Cannot stage " + tree.getExecPath() + ": not a directory: " + path);
      }
    }
  }

  private void updateRunfilesTree(Artifact artifact, RunfilesTree tree, @Nullable Artifact manifest)
      throws IOException, ExecException {
    Path runfilesDir = execRoot.getRelative(tree.getExecPath());
    PathFragment inputManifestExecPath = manifest == null ? null : manifest.getExecPath();
    Path inputManifest = manifest == null ? null : execRoot.getRelative(inputManifestExecPath);
    FileStatus inputManifestStat = inputManifest == null ? null : inputManifest.stat();
    ensureDirectories(artifact, runfilesDir.getParentDirectory());
    DeterministicWriter snapshot;
    if (tree.getRunfilesManifest() != null) {
      snapshot = null;
    } else if (inputManifest != null) {
      // 'run' built the input manifest. Save its bytes, since a symlink to it could
      // change when an action updates that manifest without refreshing our tree.
      snapshot =
          out -> {
            try (var in = inputManifest.getInputStream()) {
              in.transferTo(out);
            }
          };
    } else {
      // A local action can use this tree before 'run' has built the input manifest.
      RunfilesLayout layout = tree.getLayout();
      snapshot = out -> SourceManifestAction.writeSourceSymlinksManifest(out, layout);
    }
    PathFragment outputManifestExecPath =
        RunfilesSupport.outputManifestExecPath(tree.getExecPath());
    Path outputManifest = execRoot.getRelative(outputManifestExecPath);
    SymlinkTreeHelper helper = new SymlinkTreeHelper(inputManifest, outputManifest, runfilesDir);
    try {
      // Avoid rebuilding the runfiles directory if the manifest in it matches the input manifest,
      // implying the symlinks exist and are already up to date. If the output manifest is a
      // symbolic link, it is likely a symbolic link to the input manifest, so we cannot trust it as
      // an up-to-date check.
      // A previous run in SKIP mode can leave a regular file with the same content behind: a
      // generated manifest is always written as one, and on Windows symlinks may be silently
      // replaced by copies. We must not treat that as up to date, but we also don't want to
      // unnecessarily rebuild the runfiles directory all the time. Instead, check for the presence
      // of a runfile. If it is present, we can be certain that the previous mode wasn't
      // SKIP.
      if (tree.getSymlinksMode() == RunfileSymlinksMode.CREATE
          // The manifest contains paths, so it can't validate the contents of file copies.
          && !helper.requiresExistingFileTargets()
          && runfilesDir.isDirectory(Symlinks.NOFOLLOW)) {
        // Not following symlinks means that the stat describes the output manifest itself, which is
        // only the file we digest below if it isn't a symbolic link - which is checked first.
        var outputManifestStat = outputManifest.statIfFound(Symlinks.NOFOLLOW);
        if (outputManifestStat != null
            && outputManifestStat.isFile()
            && !outputManifestStat.isSpecialFile()
            && Arrays.equals(
                DigestUtils.getDigestWithManualFallback(
                    outputManifestExecPath, outputManifest, xattrProvider, outputManifestStat),
                inputManifestStat == null
                    ? digest(
                        snapshot,
                        outputManifest.getFileSystem().getDigestFunction().getHashFunction())
                    // The input manifest is an action output, so looking it up by its exec path
                    // hits the entry made when it was produced.
                    : DigestUtils.getDigestWithManualFallback(
                        inputManifestExecPath, inputManifest, xattrProvider, inputManifestStat))
            && isRunfilesDirectoryPopulated(runfilesDir, outputManifest, tree)) {
          return;
        }
      }
    } catch (IOException e) {
      // Ignore it - we will just try to create runfiles directory.
    }

    switch (tree.getSymlinksMode()) {
      case CREATE -> {
        helper.createRunfilesSymlinks(tree.getMapping());
        if (snapshot != null) {
          helper.writeManifest(snapshot);
        } else {
          helper.linkManifest();
        }
      }
      case SKIP -> {
        if (snapshot != null) {
          helper.createMinimalRunfilesDirectory(snapshot);
        } else {
          helper.createMinimalRunfilesDirectory();
        }
      }
    }
  }

  private static byte[] digest(DeterministicWriter manifest, HashFunction hashFunction)
      throws IOException {
    try (HashingOutputStream out =
        new HashingOutputStream(hashFunction, OutputStream.nullOutputStream())) {
      manifest.writeTo(out);
      return out.hash().asBytes();
    }
  }

  private static boolean isRunfilesDirectoryPopulated(
      Path runfilesDir, Path outputManifest, RunfilesTree tree) {
    try (BufferedReader reader =
        new BufferedReader(new InputStreamReader(outputManifest.getInputStream(), ISO_8859_1))) {
      String line = reader.readLine();
      if (line == null) {
        return true; // Both modes create the same empty tree.
      }
      do {
        int end = line.indexOf(' ');
        if (end == 0) {
          // For an escaped entry, use the mapping since it has the unescaped paths.
          PathFragment probe = Runfiles.findPopulationProbe(tree.getMapping().keySet());
          return probe != null && runfilesDir.getRelative(probe).exists(Symlinks.NOFOLLOW);
        }
        PathFragment key = PathFragment.create(end < 0 ? line : line.substring(0, end));
        if (Runfiles.isPopulationProbe(key)) {
          return runfilesDir.getRelative(key).exists(Symlinks.NOFOLLOW);
        }
      } while ((line = reader.readLine()) != null);
      return false;
    } catch (IOException e) {
      // Instead of failing outright, just assume the runfiles directory is not populated.
      return false;
    }
  }
}
