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
package com.google.devtools.build.lib.actions;

import static com.google.common.base.Preconditions.checkArgument;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterables;
import com.google.devtools.build.lib.actions.RunfilesArtifactValue.RunfilesConsumer;
import com.google.devtools.build.lib.vfs.PathFragment;
import java.lang.ref.WeakReference;
import java.util.function.Function;
import java.util.function.ToIntFunction;
import javax.annotation.Nullable;

/** The regular files of a runfiles tree, in order. Each block is independently collectible. */
final class RunfilesFiles {
  static final int BLOCK_SIZE = 64;

  interface SortedInputs {
    ImmutableList<Artifact> files();
  }

  record Block(ImmutableList<Artifact> files, ImmutableList<FileArtifactValue> metadata)
      implements SortedInputs {
    Block {
      checkArgument(files.size() == metadata.size());
    }

    Artifact first() {
      return files.getFirst();
    }

    Artifact last() {
      return files.getLast();
    }
  }

  // Readers take a snapshot so serialization can replace this list with a single flat block.
  private volatile ImmutableList<Block> blocks;

  /** Read-only view of regular files indexed by exec path. */
  interface FileIndex {
    @Nullable
    ActionInput getInput(PathFragment path);

    @Nullable
    FileArtifactValue getMetadata(PathFragment path);

    int sizeForDebugging();

    /**
     * If all files have distinct paths, returns a lookup from exec path to position in the original
     * file list. A lookup returns -1 when a path is absent.
     */
    @Nullable
    ToIntFunction<Artifact> positionsIfUnique(int fileCount);
  }

  /**
   * Returns the lookup shared by current consumers. The factory must publish an immutable view. A
   * weak reference lets its storage be collected when the last action finishes, even while Skyframe
   * retains this value.
   */
  synchronized FileIndex fileIndex(Function<RunfilesFiles, FileIndex> create) {
    FileIndex index = fileIndex == null ? null : fileIndex.get();
    if (index == null) {
      index = create.apply(this);
      fileIndex = new WeakReference<>(index);
    }
    return index;
  }

  @Nullable private WeakReference<FileIndex> fileIndex;
  private boolean serialized;
  final int size;

  RunfilesFiles(ImmutableList<Block> blocks) {
    this.blocks = blocks;
    int count = 0;
    for (Block block : blocks) {
      count += block.files.size();
    }
    size = count;
  }

  RunfilesFiles(ImmutableList<Artifact> files, ImmutableList<FileArtifactValue> metadata) {
    this(ImmutableList.of(new Block(files, metadata)));
  }

  void forEach(RunfilesConsumer<FileArtifactValue> consumer) {
    for (Block block : blocks) {
      for (int i = 0; i < block.files.size(); i++) {
        consumer.accept(block.files.get(i), block.metadata.get(i));
      }
    }
  }

  Iterable<Artifact> files() {
    var snapshot = blocks;
    return snapshot.size() == 1
        ? snapshot.getFirst().files
        : Iterables.concat(Iterables.transform(snapshot, Block::files));
  }

  Iterable<FileArtifactValue> metadata() {
    var snapshot = blocks;
    return snapshot.size() == 1
        ? snapshot.getFirst().metadata
        : Iterables.concat(Iterables.transform(snapshot, Block::metadata));
  }

  boolean sameContents(RunfilesFiles other) {
    return size == other.size
        && Iterables.elementsEqual(files(), other.files())
        && Iterables.elementsEqual(metadata(), other.metadata());
  }

  @Nullable
  ImmutableList<Artifact> flatFiles() {
    var snapshot = blocks;
    return snapshot.size() == 1 ? snapshot.getFirst().files : null;
  }

  /**
   * Called the first time another producer wants to share these files. Splitting owns each pair of
   * arrays so retaining one range can't pin artifacts or leases from its neighbors.
   */
  @Nullable
  synchronized ImmutableList<Block> split() {
    if (serialized) {
      // Preserve list identity across memoizing serializations.
      return null;
    }
    if (blocks.size() == 1) {
      Block flat = blocks.getFirst();
      var result = ImmutableList.<Block>builderWithExpectedSize((size - 1) / BLOCK_SIZE + 1);
      for (int i = 0; i < size; ) {
        int end = i + Math.min(BLOCK_SIZE, size - i);
        result.add(
            new Block(
                ImmutableList.copyOf(flat.files.subList(i, end)),
                ImmutableList.copyOf(flat.metadata.subList(i, end))));
        i = end;
      }
      blocks = result.build();
    }
    return blocks;
  }

  synchronized Block forSerialization() {
    serialized = true;
    var snapshot = blocks;
    if (snapshot.size() != 1) {
      var files = ImmutableList.<Artifact>builderWithExpectedSize(size);
      var metadata = ImmutableList.<FileArtifactValue>builderWithExpectedSize(size);
      for (Block block : snapshot) {
        files.addAll(block.files);
        metadata.addAll(block.metadata);
      }
      snapshot = ImmutableList.of(new Block(files.build(), metadata.build()));
      blocks = snapshot;
    }
    return snapshot.getFirst();
  }
}
