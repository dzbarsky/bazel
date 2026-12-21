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

import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static java.util.Comparator.comparingLong;

import build.bazel.remote.execution.v2.Digest;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Collections2;
import com.google.common.collect.ImmutableSortedMap;
import com.google.common.primitives.UnsignedBytes;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.devtools.build.lib.actions.ActionInput;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.remote.common.RemoteActionExecutionContext;
import com.google.devtools.build.lib.remote.util.DigestUtil;
import com.google.devtools.build.lib.util.DeterministicWriter;
import java.util.Collection;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.function.ObjLongConsumer;

/**
 * A representation of the inputs to a remotely executed action represented as a Merkle tree.
 *
 * <p>Every tree has a digest, which is the digest of the tree's root directory. The subtrees and
 * the blobs they contain may have been discarded or never computed in the first place, for example,
 * because they have already been uploaded to the remote cache or because the tree is being built
 * only to check for a remote cache hit.
 */
public sealed interface MerkleTree {
  /** The digest of the tree's root directory. */
  Digest digest();

  /** The total number of regular files and symlinks in this tree, including all subtrees. */
  long inputFiles();

  /**
   * The total number of content bytes in this tree, including all subtrees. This includes both file
   * contents and the protos describing directories.
   */
  long inputBytes();

  /** Returns the root of this tree, which may be the current instance. */
  RootOnly root();

  /**
   * A {@link MerkleTree} that doesn't retain any blobs, either because they have already been
   * uploaded or because only the root digest is needed (e.g., for a remote cache check).
   */
  sealed interface RootOnly extends MerkleTree {
    @Override
    default RootOnly root() {
      return this;
    }

    /**
     * A {@link MerkleTree} that retains no blobs since all of them have recently been uploaded to
     * the remote cache.
     */
    record BlobsUploaded(Digest digest, long inputFiles, long inputBytes) implements RootOnly {}

    /**
     * A {@link MerkleTree} that retains no blobs since they were discarded during the computation
     * (e.g., because they aren't needed for a remote cache check).
     */
    record BlobsDiscarded(Digest digest, long inputFiles, long inputBytes) implements RootOnly {}
  }

  /**
   * A {@link MerkleTree} that retains all blobs that still need to be uploaded.
   *
   * <p>The empty blob doesn't have to be uploaded and is thus never included in the blobs map.
   *
   * <p>See {@link
   * com.google.devtools.build.lib.remote.RemoteExecutionServiceTest#buildRemoteAction_goldenTest}
   * for a test that verifies the memory footprint of this class. Since there can be thousands of
   * inflight remote executions that may have to retain their blobs until all inputs have been
   * uploaded, it's crucial to keep the memory footprint of this class as low as possible.
   */
  final class Uploadable implements MerkleTree {
    // Files reuse their existing metadata. Keying directory blobs the same way lets the map
    // compare binary hashes without allocating a hex Digest for each mixed comparison.
    // Check size first to skip most hash comparisons, visiting larger blobs first on upload.
    static final Comparator<FileArtifactValue> BLOB_ORDER =
        comparingLong(FileArtifactValue::getSize)
            .reversed()
            .thenComparing(FileArtifactValue::getDigest, UnsignedBytes.lexicographicalComparator());
    private final RootOnly.BlobsUploaded root;
    private final ImmutableSortedMap<FileArtifactValue, /* byte[] | ActionInput */ Object> blobs;

    Uploadable(RootOnly.BlobsUploaded root, SortedMap<FileArtifactValue, Object> blobs) {
      this.root = root;
      // A sorted map requires less memory than a regular hash map as it only stores two flat sorted
      // arrays. Access performance is not critical since it's only used to find missing blobs,
      // which always require network access.
      this.blobs = ImmutableSortedMap.copyOfSorted(blobs);
    }

    @Override
    public Digest digest() {
      return root().digest();
    }

    @Override
    public long inputFiles() {
      return root().inputFiles();
    }

    @Override
    public long inputBytes() {
      return root().inputBytes();
    }

    public Collection<Digest> allDigests() {
      return Collections2.transform(blobs.keySet(), MerkleTree.Uploadable::toDigest);
    }

    /** Passes each blob's binary hash array and size to the consumer. Do not modify the array. */
    public void forEachBlob(ObjLongConsumer<byte[]> consumer) {
      for (var file : blobs.keySet()) {
        consumer.accept(file.getDigest(), file.getSize());
      }
    }

    @VisibleForTesting
    public Map<Digest, Object> blobs() {
      return blobs.entrySet().stream()
          .collect(toImmutableMap(e -> toDigest(e.getKey()), Map.Entry::getValue));
    }

    @Override
    public RootOnly root() {
      return root;
    }

    /**
     * Returns a future that tracks the upload of the blob with the given digest, or {@link
     * Optional#empty()} if there is no blob with the given digest.
     */
    public Optional<ListenableFuture<Void>> upload(
        MerkleTreeUploader uploader,
        RemoteActionExecutionContext context,
        Digest digest,
        boolean force) {
      var blob = blobs.get(blobKey(digest));
      return switch (blob) {
        case byte[] data -> Optional.of(uploader.uploadBlob(context, digest, data, force));
        case DeterministicWriter deterministicWriter ->
            Optional.of(
                uploader.uploadDeterministicWriter(context, digest, deterministicWriter, force));
        case ActionInput actionInput ->
            Optional.of(
                uploader.uploadFile(
                    context,
                    digest,
                    MerkleTreeComputer.resolveInputPath(actionInput, context),
                    actionInput.getExecPath(),
                    force));
        case null -> Optional.empty();
        default -> throw new IllegalStateException("Unexpected blob type: " + blob);
      };
    }

    private static Digest toDigest(FileArtifactValue file) {
      return DigestUtil.buildDigest(file.getDigest(), file.getSize());
    }

    static FileArtifactValue blobKey(Digest digest) {
      return FileArtifactValue.createForVirtualActionInput(
          DigestUtil.toBinaryDigest(digest), digest.getSizeBytes());
    }
  }
}
