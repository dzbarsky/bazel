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

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.hash.Hashing;
import com.google.devtools.build.lib.bazel.bzlmod.BazelLockFileFunction.BazelLockfileFunctionException;
import com.google.devtools.build.lib.bazel.repository.RepositoryOptions.LockfileMode;
import com.google.devtools.build.lib.cmdline.LabelConstants;
import com.google.devtools.build.lib.profiler.Profiler;
import com.google.devtools.build.lib.profiler.ProfilerTask;
import com.google.devtools.build.lib.profiler.SilentCloseable;
import com.google.devtools.build.lib.vfs.FileStatus;
import com.google.devtools.build.lib.vfs.Path;
import com.google.gson.JsonIOException;
import com.google.gson.JsonParseException;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Stat-validated in-memory cache for per-extension hidden lockfiles stored under {@code
 * <outputBase>/module_extension_cache}.
 *
 * <p>Like the persistent action cache, this machine-local cache is cleared by {@code bazel clean
 * --expunge}. Partitioning the cache by extension prevents updates from colliding across unrelated
 * extensions. Keeping these Bazel-managed files outside Skyframe ensures that writing a cache file
 * at the end of a build never invalidates {@link SingleExtensionEvalFunction} on the next build,
 * while still detecting external modifications or deletions via {@link FileStatus}.
 *
 * <p>Hidden lockfiles:
 *
 * <ul>
 *   <li>should only contain information known to be correct indefinitely and never needs to be
 *       invalidated for a correct build;
 *   <li>are not subject to the same space and mergeability constraints as the regular lockfile and
 *       can thus contain more extensive information;
 *   <li>may differ between users and checkouts of the same project as long as they don't affect the
 *       outcome of the build, with one exception: the build may fail with an error due to
 *       additional information in the hidden lockfile, e.g. if a module in a registry is changed
 *       retroactively and thus causes a mismatch with the hash in the persistent lockfile.
 * </ul>
 */
public final class ModuleExtensionCache {

  private record FileKey(long size, long mtimeNanos, long ctimeNanos, long nodeId) {
    static FileKey from(FileStatus status) throws IOException {
      return new FileKey(
          status.getSize(),
          status.getLastModifiedTimeNanos(),
          status.getLastChangeTimeNanos(),
          status.getNodeId());
    }
  }

  private record CacheEntry(FileKey fileKey, BazelLockFileValue value) {}

  private final ConcurrentHashMap<Path, CacheEntry> entries = new ConcurrentHashMap<>();

  public static Path hiddenLockfilePath(Path outputBase, ModuleExtensionId extensionId) {
    String name = Hashing.sha256().hashString(extensionId.toString(), UTF_8).toString();
    return outputBase
        .getRelative(LabelConstants.MODULE_EXTENSION_CACHE_DIRECTORY)
        .getRelative(name + ".json");
  }

  /**
   * Returns the cached hidden lockfile for {@code extensionId}, re-reading from disk only if the
   * file's metadata changed since the last read or write. Missing or corrupt files return {@link
   * BazelLockFileValue#EMPTY_LOCKFILE}.
   */
  public BazelLockFileValue read(Path outputBase, ModuleExtensionId extensionId) {
    return read(hiddenLockfilePath(outputBase, extensionId));
  }

  @VisibleForTesting
  BazelLockFileValue read(Path path) {
    FileKey fileKey;
    try {
      FileStatus status = path.statIfFound();
      if (status == null || !status.isFile()) {
        entries.remove(path);
        return BazelLockFileValue.EMPTY_LOCKFILE;
      }
      fileKey = FileKey.from(status);
    } catch (IOException e) {
      entries.remove(path);
      return BazelLockFileValue.EMPTY_LOCKFILE;
    }

    CacheEntry cached = entries.get(path);
    if (cached != null && cached.fileKey().equals(fileKey)) {
      return cached.value();
    }

    BazelLockFileValue value;
    try (SilentCloseable c =
        Profiler.instance().profile(ProfilerTask.BZLMOD, "parse hidden lockfile")) {
      value = BazelLockFileFunction.getLockfileValue(path, LockfileMode.UPDATE);
    } catch (IOException
        | JsonParseException
        | NullPointerException
        | IllegalArgumentException
        | BazelLockfileFunctionException e) {
      entries.remove(path);
      return BazelLockFileValue.EMPTY_LOCKFILE;
    }

    entries.put(path, new CacheEntry(fileKey, value));
    return value;
  }

  /** Writes the hidden lockfile for {@code extensionId} and updates the in-memory cache entry. */
  public void write(
      Path outputBase, ModuleExtensionId extensionId, BazelLockFileValue updatedLockfile)
      throws IOException {
    write(hiddenLockfilePath(outputBase, extensionId), updatedLockfile);
  }

  @VisibleForTesting
  void write(Path path, BazelLockFileValue updatedLockfile) throws IOException {
    boolean updated = false;
    try {
      writeLockfile(path, updatedLockfile);
      FileStatus status = path.statIfFound();
      if (status != null && status.isFile()) {
        entries.put(path, new CacheEntry(FileKey.from(status), updatedLockfile));
        updated = true;
      }
    } finally {
      if (!updated) {
        entries.remove(path);
      }
    }
  }

  /** Deletes a hidden lockfile from disk and evicts it from the in-memory cache. */
  public void delete(Path path) throws IOException {
    entries.remove(path);
    path.delete();
  }

  static void writeLockfile(Path lockfilePath, BazelLockFileValue updatedLockfile)
      throws IOException {
    try (var outputStream = lockfilePath.getOutputStream();
        var outputStreamWriter = new OutputStreamWriter(outputStream, UTF_8);
        var writer = new BufferedWriter(outputStreamWriter)) {
      try {
        GsonTypeAdapterUtil.LOCKFILE_GSON.toJson(updatedLockfile, writer);
      } catch (JsonIOException e) {
        // Gson.toJson(Object, Appendable) documents JsonIOException for writer failures.
        if (e.getCause() instanceof IOException ioException) {
          throw ioException;
        }
        throw new IOException(e);
      }
      writer.append('\n');
    }
  }
}
