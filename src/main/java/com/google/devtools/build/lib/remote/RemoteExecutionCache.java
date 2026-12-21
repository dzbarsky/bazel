// Copyright 2019 The Bazel Authors. All rights reserved.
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
package com.google.devtools.build.lib.remote;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.util.concurrent.Futures.immediateFailedFuture;
import static com.google.common.util.concurrent.Futures.immediateFuture;
import static com.google.common.util.concurrent.Futures.immediateVoidFuture;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static com.google.devtools.build.lib.remote.util.RxFutures.toCompletable;
import static com.google.devtools.build.lib.remote.util.RxFutures.toSingle;
import static com.google.devtools.build.lib.remote.util.RxUtils.mergeBulkTransfer;
import static com.google.devtools.build.lib.remote.util.RxUtils.toTransferResult;
import static java.lang.String.format;

import build.bazel.remote.execution.v2.Digest;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Throwables;
import com.google.common.collect.ImmutableMap;
import com.google.common.flogger.GoogleLogger;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.devtools.build.lib.profiler.Profiler;
import com.google.devtools.build.lib.profiler.ProfilerTask;
import com.google.devtools.build.lib.profiler.SilentCloseable;
import com.google.devtools.build.lib.remote.common.CacheNotFoundException;
import com.google.devtools.build.lib.remote.common.RemoteActionExecutionContext;
import com.google.devtools.build.lib.remote.common.RemoteCacheClient;
import com.google.devtools.build.lib.remote.common.RemoteCacheClient.Blob;
import com.google.devtools.build.lib.remote.disk.DiskCacheClient;
import com.google.devtools.build.lib.remote.merkletree.MerkleTree;
import com.google.devtools.build.lib.remote.merkletree.MerkleTreeUploader;
import com.google.devtools.build.lib.remote.options.RemoteOptions.ChunkingFunctionValue;
import com.google.devtools.build.lib.remote.util.DigestUtil;
import com.google.devtools.build.lib.remote.util.RxUtils.TransferResult;
import com.google.devtools.build.lib.util.DeterministicWriter;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.protobuf.Message;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.subjects.SingleSubject;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ObjLongConsumer;
import javax.annotation.Nullable;

/** A {@link CombinedCache} with additional functionality needed for remote execution. */
public class RemoteExecutionCache extends CombinedCache implements MerkleTreeUploader {

  private static final GoogleLogger logger = GoogleLogger.forEnclosingClass();

  /**
   * Checks whether a file can be uploaded, materializing remote action inputs from the disk cache
   * when possible. Repository overlays remain responsible for reading their files.
   */
  public interface RemotePathChecker {
    ListenableFuture<Boolean> isAvailableLocally(RemoteActionExecutionContext context, Path path);
  }

  /**
   * Deduplicates concurrent {@code findMissingDigests} queries for the same digest across
   * overlapping {@link #ensureInputsPresent} invocations. Results reported as "present" stay cached
   * until explicitly invalidated, but a "missing" result is invalidated as soon as the triggered
   * upload attempt terminates.
   */
  private final ConcurrentHashMap<BlobKey, Presence> findMissingCache = new ConcurrentHashMap<>();

  private RemotePathChecker remotePathChecker =
      new RemotePathChecker() {
        @Override
        public ListenableFuture<Boolean> isAvailableLocally(
            RemoteActionExecutionContext context, Path path) {
          var fs = path.getFileSystem();
          if (!(fs instanceof RemoteActionFileSystem remoteActionFileSystem)) {
            return immediateFuture(true);
          }
          // If the file is available in the disk cache, we can attempt to download it from there.
          // This deliberately ignores context.getReadCachePolicy(). That policy says whether the
          // result of the action being executed may come from a cache. But the file here is one of
          // its inputs, and those may always come from the disk cache.
          ListenableFuture<Void> downloadFromDiskCache = immediateVoidFuture();
          if (hasDiskCache()) {
            downloadFromDiskCache =
                Futures.catchingAsync(
                    remoteActionFileSystem.downloadIfRemote(path.asFragment()),
                    IOException.class,
                    e -> {
                      logger.atWarning().withCause(e).log(
                          "Failed to download %s", path.getPathString());
                      return immediateVoidFuture();
                    },
                    directExecutor());
          }
          return Futures.transformAsync(
              downloadFromDiskCache,
              _ -> {
                try {
                  return immediateFuture(
                      remoteActionFileSystem.getLocalFileSystem().exists(path.asFragment()));
                } catch (IOException e) {
                  return immediateFailedFuture(e);
                }
              },
              directExecutor());
        }
      };

  public RemoteExecutionCache(
      RemoteCacheClient remoteCacheClient,
      @Nullable DiskCacheClient diskCacheClient,
      @Nullable String symlinkTemplate,
      DigestUtil digestUtil,
      @Nullable ChunkingFunctionValue chunkingFunction,
      ChunkLocationMap chunkLocationMap) {
    super(
        checkNotNull(remoteCacheClient),
        diskCacheClient,
        symlinkTemplate,
        digestUtil,
        chunkingFunction,
        chunkLocationMap);
  }

  RemoteExecutionCache(
      RemoteCacheClient remoteCacheClient,
      @Nullable DiskCacheClient diskCacheClient,
      @Nullable String symlinkTemplate,
      DigestUtil digestUtil,
      ListenableFuture<Chunking> chunking) {
    super(checkNotNull(remoteCacheClient), diskCacheClient, symlinkTemplate, digestUtil, chunking);
  }

  @VisibleForTesting
  void setRemotePathChecker(RemotePathChecker remotePathChecker) {
    this.remotePathChecker = remotePathChecker;
  }

  /**
   * Ensures that the tree structure of the inputs, the input files themselves, and the command are
   * available in the remote cache, such that the tree can be reassembled and executed on another
   * machine given the root digest.
   *
   * <p>The cache may check whether files or parts of the tree structure are already present, and do
   * not need to be uploaded again.
   *
   * <p>Note that this method is only required for remote execution, not for caching itself.
   * However, remote execution uses a cache to store input files, and that may be a separate
   * end-point from the executor itself, so the functionality lives here.
   */
  public void ensureInputsPresent(
      RemoteActionExecutionContext context,
      MerkleTree.Uploadable merkleTree,
      Map<Digest, Message> additionalInputs,
      boolean force)
      throws IOException, InterruptedException {
    ensureTreePresent(context, merkleTree, additionalInputs, force).finish();
  }

  /**
   * Finishes any uploads that need the tree before returning. If all its blobs are known to be
   * present, only the action and command may remain. Otherwise, include them in the tree's
   * FindMissingBlobs request to avoid a second round trip.
   */
  InputUpload ensureTreePresent(
      RemoteActionExecutionContext context,
      MerkleTree.Uploadable merkleTree,
      Map<Digest, Message> additionalInputs,
      boolean force)
      throws IOException, InterruptedException {
    var keys = new ArrayList<BlobKey>();
    MerkleTree.Uploadable treeToUpload;
    try (SilentCloseable c = Profiler.instance().profile("collect digests")) {
      // Avoid creating (and retaining) upload tasks for blobs known to be present.
      ObjLongConsumer<byte[]> addUnlessKnownPresent =
          (hash, size) -> {
            var key = new BlobKey(hash, size);
            if (force || findMissingCache.get(key) != Known.PRESENT) {
              keys.add(key);
            }
          };
      merkleTree.forEachBlob(addUnlessKnownPresent);
      treeToUpload = keys.isEmpty() ? null : merkleTree;
      for (Digest digest : additionalInputs.keySet()) {
        addUnlessKnownPresent.accept(DigestUtil.toBinaryDigest(digest), digest.getSizeBytes());
      }
    }

    Flowable<TransferResult> uploads =
        Flowable.defer(
            () -> new InputRequest(context, treeToUpload, additionalInputs, force).start(keys));
    var upload = new InputUpload(mergeBulkTransfer(uploads));
    if (treeToUpload == null) {
      return upload;
    }
    upload.finish();
    return InputUpload.DONE;
  }

  /** An upload that can be finished after releasing the input-tree permit. */
  record InputUpload(Completable work) {
    static final InputUpload DONE = new InputUpload(Completable.complete());

    void finish() throws IOException, InterruptedException {
      try {
        work.blockingAwait();
      } catch (RuntimeException e) {
        Throwable cause = e.getCause();
        if (cause != null) {
          Throwables.throwIfInstanceOf(cause, InterruptedException.class);
          Throwables.throwIfInstanceOf(cause, IOException.class);
        }
        throw e;
      }
    }
  }

  @Override
  public void ensureInputsPresent(
      RemoteActionExecutionContext context, MerkleTree.Uploadable merkleTree, boolean force)
      throws IOException, InterruptedException {
    ensureInputsPresent(context, merkleTree, ImmutableMap.of(), force);
  }

  @Override
  public ListenableFuture<Void> uploadFile(
      RemoteActionExecutionContext context,
      Digest digest,
      Path path,
      PathFragment execPath,
      boolean force) {
    return Futures.transformAsync(
        remotePathChecker.isAvailableLocally(context, path),
        isAvailableLocally -> {
          if (!isAvailableLocally) {
            // If we get here, the remote input was determined to exist in the remote or disk
            // cache at some point before action execution, but reported to be missing when
            // querying the remote for missing action inputs; possibly because it was evicted in
            // the interim.
            throw new CacheNotFoundException(digest, execPath);
          }
          return uploadOrChunkFile(context, digest, path, force);
        },
        directExecutor());
  }

  @Override
  public ListenableFuture<Void> uploadDeterministicWriter(
      RemoteActionExecutionContext context,
      Digest digest,
      DeterministicWriter deterministicWriter,
      boolean force) {
    return remoteCacheClient.uploadBlob(
        context, digest, new DeterministicWriterBlob(deterministicWriter), force);
  }

  private record DeterministicWriterBlob(DeterministicWriter deterministicWriter) implements Blob {
    @Override
    public InputStream get() {
      return deterministicWriter.getInputStream(Chunker.getDefaultChunkSize());
    }
  }

  @Override
  public ListenableFuture<Void> uploadBlob(
      RemoteActionExecutionContext context, Digest digest, byte[] data, boolean force) {
    return remoteCacheClient.uploadBlob(
        context, digest, () -> new ByteArrayInputStream(data), force);
  }

  private ListenableFuture<Void> uploadBlob(
      RemoteActionExecutionContext context,
      Digest digest,
      @Nullable MerkleTree.Uploadable merkleTree,
      Map<Digest, Message> additionalInputs,
      boolean force) {
    if (merkleTree != null) {
      var upload = merkleTree.upload(this, context, digest, force);
      if (upload.isPresent()) {
        return upload.get();
      }
    }
    Message message = additionalInputs.get(digest);
    if (message != null) {
      return remoteCacheClient.uploadBlob(context, digest, message.toByteString(), force);
    }

    return immediateFailedFuture(
        new IOException(
            format(
                "findMissingDigests returned a missing digest that has not been requested: %s",
                digest)));
  }

  /**
   * The key of {@link #findMissingCache}, which is cheaper to retain than a {@link Digest} with its
   * hex string. The hash array may be shared with a {@link
   * com.google.devtools.build.lib.actions.FileArtifactValue} and must not be modified.
   */
  private record BlobKey(@SuppressWarnings("ArrayRecordComponent") byte[] hash, long size) {
    Digest toDigest() {
      return DigestUtil.buildDigest(hash, size);
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof BlobKey other && size == other.size && Arrays.equals(hash, other.hash);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(hash);
    }
  }

  private sealed interface Presence {}

  private enum Known implements Presence {
    PRESENT
  }

  private static final class BlobCheck implements Presence {
    final BlobKey key;
    // True if any blob in this RPC was missing. The signal retains no sibling blobs.
    final SingleSubject<Boolean> reply;
    // Read only after reply completes.
    @Nullable Digest missing;
    // Modified only inside findMissingCache.compute on key.
    int consumers;

    BlobCheck(BlobKey key, SingleSubject<Boolean> reply) {
      this.key = key;
      this.reply = reply;
    }
  }

  /** One ensureTreePresent subscriber. Its file sources are used only for its own uploads. */
  private final class InputRequest {
    private final RemoteActionExecutionContext context;
    @Nullable private final MerkleTree.Uploadable tree;
    private final Map<Digest, Message> additionalInputs;
    private final boolean force;
    private final SingleSubject<Boolean> reply = SingleSubject.create();
    private final Map<SingleSubject<Boolean>, List<BlobCheck>> groups = new HashMap<>();
    private volatile boolean finished;

    InputRequest(
        RemoteActionExecutionContext context,
        @Nullable MerkleTree.Uploadable tree,
        Map<Digest, Message> additionalInputs,
        boolean force) {
      this.context = context;
      this.tree = tree;
      this.additionalInputs = additionalInputs;
      this.force = force;
    }

    private Presence register(BlobKey key, @Nullable Presence presence) {
      if (presence == Known.PRESENT && !force) {
        return presence;
      }
      BlobCheck check;
      // Forced uploads join concurrent checks but bypass cached answers.
      if (presence instanceof BlobCheck existing && (!force || !existing.reply.hasValue())) {
        if (existing.reply == reply) {
          return existing; // This request already claimed the key.
        }
        check = existing;
      } else {
        check = new BlobCheck(key, reply);
      }
      groups.computeIfAbsent(check.reply, unused -> new ArrayList<>()).add(check);
      check.consumers++;
      return check;
    }

    Flowable<TransferResult> start(List<BlobKey> keys) {
      for (var key : keys) {
        findMissingCache.compute(key, this::register);
      }
      var claimed = groups.get(reply);
      if (claimed != null) {
        startQuery(context, reply, claimed);
      }

      // Subscribe once per RPC, even when we share thousands of blobs with that RPC.
      return Flowable.fromIterable(groups.entrySet())
          .flatMap(this::uploads, /* maxConcurrency= */ Integer.MAX_VALUE)
          .doOnComplete(() -> finished = true)
          .doFinally(this::release);
    }

    private Flowable<TransferResult> uploads(
        Map.Entry<SingleSubject<Boolean>, List<BlobCheck>> group) {
      var transfers =
          group
              .getKey()
              .flatMapPublisher(
                  anyMissing -> anyMissing ? uploadMissing(group.getValue()) : Flowable.empty());
      // Collect joined failures with the upload results so that they don't cancel independent
      // transfers. Report a failure from this request's own FindMissingBlobs directly.
      return group.getKey() == reply
          ? transfers
          : transfers.onErrorResumeNext(
              error -> toTransferResult(Completable.error(error)).toFlowable());
    }

    private Flowable<TransferResult> uploadMissing(List<BlobCheck> checks) {
      return Flowable.using(
          () -> profileTransfer("upload"),
          unused ->
              Flowable.fromIterable(checks)
                  .filter(check -> check.missing != null)
                  .flatMapSingle(this::upload),
          SilentCloseable::close);
    }

    private Single<TransferResult> upload(BlobCheck check) {
      // Use this caller's own file and exec path so a lost-input error rewinds the right action.
      // An old upload must not overwrite the result of a newer forced presence check.
      return toTransferResult(
          toCompletable(
                  () ->
                      uploadBlob(
                          context, checkNotNull(check.missing), tree, additionalInputs, force),
                  directExecutor())
              .doOnComplete(() -> findMissingCache.replace(check.key, check, Known.PRESENT))
              .doOnError(error -> findMissingCache.remove(check.key, check)));
    }

    private void release() {
      if (finished) {
        return; // Every check has been replaced or removed.
      }
      for (var checks : groups.values()) {
        for (var check : checks) {
          findMissingCache.computeIfPresent(
              check.key,
              (key, current) -> {
                if (current != check) {
                  return current;
                }
                return --check.consumers == 0 ? null : current;
              });
        }
      }
    }
  }

  private void startQuery(
      RemoteActionExecutionContext context, SingleSubject<Boolean> reply, List<BlobCheck> checks) {
    // Keep the RPC running if its original caller cancels. As soon as register() claims
    // a key, other callers can join and wait for this reply.
    Single.using(
            () -> profileTransfer("findMissingDigests"),
            unused -> {
              var digests = checks.stream().map(c -> c.key.toDigest()).collect(toImmutableList());
              return toSingle(
                      () -> remoteCacheClient.findMissingDigests(context, digests),
                      directExecutor())
                  .map(missing -> {
                    for (int i = 0; i < checks.size(); ++i) {
                      var check = checks.get(i);
                      if (missing.contains(digests.get(i))) {
                        check.missing = digests.get(i);
                      } else {
                        findMissingCache.replace(check.key, check, Known.PRESENT);
                      }
                    }
                    return !missing.isEmpty();
                  });
            },
            SilentCloseable::close)
        .doOnError(error -> checks.forEach(check -> findMissingCache.remove(check.key, check)))
        .subscribe(reply);
  }

  private static SilentCloseable profileTransfer(String phase) {
    return Profiler.instance().profileAsync("remote inputs", ProfilerTask.INFO, phase);
  }
}
