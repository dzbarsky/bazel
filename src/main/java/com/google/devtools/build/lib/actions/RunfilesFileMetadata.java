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
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReferenceArray;

/** The regular files in one runfiles tree, in fingerprint order. */
final class RunfilesFileMetadata {
  record Block(ImmutableList<Artifact> files, ImmutableList<FileArtifactValue> values) {
    Block {
      checkArgument(files.size() == values.size());
    }
  }

  private volatile ImmutableList<Block> blocks;
  final int size;

  RunfilesFileMetadata(ImmutableList<Artifact> files, ImmutableList<FileArtifactValue> values) {
    this(ImmutableList.of(new Block(files, values)), files.size());
  }

  private RunfilesFileMetadata(ImmutableList<Block> blocks, int size) {
    this.blocks = blocks;
    this.size = size;
  }

  void visit(RunfilesArtifactValue.RunfilesConsumer<FileArtifactValue> consumer) {
    for (var block : blocks) {
      for (int i = 0; i < block.files.size(); i++) {
        consumer.accept(block.files.get(i), block.values.get(i));
      }
    }
  }

  boolean sameContents(RunfilesFileMetadata that) {
    return this == that
        || (size == that.size
            && Iterables.elementsEqual(files(), that.files())
            && Iterables.elementsEqual(values(), that.values()));
  }

  Iterable<Artifact> files() {
    return Iterables.concat(Iterables.transform(blocks, Block::files));
  }

  Iterable<FileArtifactValue> values() {
    return Iterables.concat(Iterables.transform(blocks, Block::values));
  }

  // AutoCodec needs two flat lists. Keep that form once requested to preserve their aliases,
  // including in values that override the runfiles root.
  synchronized Block forSerialization() {
    if (blocks.size() > 1) {
      var files = ImmutableList.<Artifact>builderWithExpectedSize(size);
      var values = ImmutableList.<FileArtifactValue>builderWithExpectedSize(size);
      for (var block : blocks) {
        files.addAll(block.files);
        values.addAll(block.values);
      }
      blocks = ImmutableList.of(new Block(files.build(), values.build()));
    }
    return blocks.getFirst();
  }

  // Initialized only when large trees start sharing blocks.
  private static final class Cache {
    // A miss or concurrent replacement just creates another copy. Weak references let
    // completed trees be reclaimed. Compare every reference before reusing a block, since
    // even equal metadata can carry per-execution state such as an expiry time.
    static final AtomicReferenceArray<WeakReference<Block>> RECENT =
        new AtomicReferenceArray<>(1 << 16);
  }

  static final class Builder {
    // Cutting at the same file lets trees still share a run when one has additional inputs.
    private static final int BOUNDARY_MASK = 255;
    private static final int MAX_LENGTH = 512;

    private final ArrayList<Block> blocks = new ArrayList<>();
    private final Artifact[] files;
    private final FileArtifactValue[] values;
    private int buffered;
    private int size;

    Builder(int upperBound) {
      files = new Artifact[Math.min(upperBound, MAX_LENGTH)];
      values = new FileArtifactValue[files.length];
    }

    void add(Artifact file, FileArtifactValue value) {
      if (files.length == MAX_LENGTH
          && buffered != 0
          && (buffered == MAX_LENGTH
              || (System.identityHashCode(files[buffered - 1]) & BOUNDARY_MASK) == 0)) {
        blocks.add(share());
        buffered = 0;
      }
      files[buffered] = file;
      values[buffered++] = value;
      size++;
    }

    private Block share() {
      var recent = Cache.RECENT;
      int slot =
          (31
                      * (31 * System.identityHashCode(files[buffered / 2])
                          + System.identityHashCode(values[buffered - 1]))
                  + System.identityHashCode(files[0]))
              & (recent.length() - 1);
      var ref = recent.get(slot);
      var block = ref == null ? null : ref.get();
      if (block == null || !matches(block)) {
        block = copyBuffer();
        recent.lazySet(slot, new WeakReference<>(block));
      }
      return block;
    }

    private boolean matches(Block block) {
      if (block.files.size() != buffered) {
        return false;
      }
      for (int i = 0; i < buffered; i++) {
        if (block.files.get(i) != files[i] || block.values.get(i) != values[i]) {
          return false;
        }
      }
      return true;
    }

    private Block copyBuffer() {
      return new Block(
          ImmutableList.copyOf(Arrays.asList(files).subList(0, buffered)),
          ImmutableList.copyOf(Arrays.asList(values).subList(0, buffered)));
    }

    RunfilesFileMetadata build() {
      var result = ImmutableList.<Block>builderWithExpectedSize(blocks.size() + 1);
      result.addAll(blocks).add(blocks.isEmpty() ? copyBuffer() : share());
      return new RunfilesFileMetadata(result.build(), size);
    }
  }
}
