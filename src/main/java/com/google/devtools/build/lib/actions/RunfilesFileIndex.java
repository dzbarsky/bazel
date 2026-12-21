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
import static com.google.common.collect.ImmutableList.toImmutableList;

import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.actions.RunfilesFiles.Block;
import com.google.devtools.build.lib.vfs.PathFragment;
import javax.annotation.Nullable;

/**
 * Looks up an exec path's first occurrence in an immutable snapshot of runfiles blocks.
 *
 * <p>Many concurrent actions can have overlapping runfiles. Indexing positions in the blocks
 * lets those actions share the files and metadata even when they need different lookup tables.
 */
final class RunfilesFileIndex {
  private static final int PAGE_SHIFT = 5;

  private final ImmutableList<Block> blocks;
  private final int[] ends;
  // The block containing every 32nd file. Finding any intervening file takes at most
  // 31 steps, even for single-file blocks.
  private final int[] firstBlock;

  // Each nonzero slot stores a 1-based ordinal. Use the remaining bits to reject
  // collisions without loading a block.
  private final int[] table;
  private final int ordinalMask;
  private final int uniquePaths;

  RunfilesFileIndex(ImmutableList<Block> snapshot, int count) {
    blocks =
        snapshot.stream().anyMatch(b -> b.files().isEmpty())
            ? snapshot.stream().filter(b -> !b.files().isEmpty()).collect(toImmutableList())
            : snapshot;
    firstBlock = new int[(count + (1 << PAGE_SHIFT) - 1) >>> PAGE_SHIFT];
    ends = new int[blocks.size()];
    table = new int[Math.addExact(count, 1 + (count >>> 1))];
    ordinalMask = -1 >>> Integer.numberOfLeadingZeros(count | 1);
    int inserted = 0;
    int ordinal = 0;
    for (int b = 0; b < blocks.size(); b++) {
      var files = blocks.get(b).files();
      ends[b] = ordinal + files.size();
      for (Artifact file : files) {
        checkArgument(
            !(file instanceof Artifact.TreeArtifact || file instanceof Artifact.RunfilesArtifact),
            "Expected a regular file, got %s",
            file);
        if ((ordinal & ((1 << PAGE_SHIFT) - 1)) == 0) {
          firstBlock[ordinal >>> PAGE_SHIFT] = b;
        }
        int hash = file.getExecPathHashCode();
        int slot = find(hash, file, null);
        ordinal++;
        if (table[slot] == 0) {
          table[slot] = (hash & ~ordinalMask) | ordinal;
          inserted++;
        }
      }
    }
    uniquePaths = inserted;
  }

  private int blockFor(int ordinal) {
    int b = firstBlock[ordinal >>> PAGE_SHIFT];
    while (ordinal >= ends[b]) {
      b++;
    }
    return b;
  }

  private int offset(int ordinal, int block) {
    return block == 0 ? ordinal : ordinal - ends[block - 1];
  }

  private Artifact fileAt(int ordinal) {
    int b = blockFor(ordinal);
    return blocks.get(b).files().get(offset(ordinal, b));
  }

  private int ordinal(int entry) {
    return (entry & ordinalMask) - 1;
  }

  // When inserting or ranking an artifact we already have its exec-path hash.
  // At least one of file or path must be present. If only file is supplied, materialize
  // its PathFragment only if the probe encounters a possible alias.
  private int find(int hash, @Nullable ActionInput file, @Nullable PathFragment path) {
    // Fibonacci hashing scaled to table length. Keep a load factor under 2/3 without
    // rounding the capacity up to a power of two.
    int slot = (int) ((Integer.toUnsignedLong(hash * 0x9e3779b9) * table.length) >>> 32);
    while (true) {
      int entry = table[slot];
      if (entry == 0) {
        return slot;
      }
      if (((hash ^ entry) & ~ordinalMask) == 0) {
        Artifact other = fileAt(ordinal(entry));
        if (other == file || other.getExecPath().equals(path != null ? path : file.getExecPath())) {
          return slot;
        }
      }
      if (++slot == table.length) {
        slot = 0;
      }
    }
  }

  @Nullable
  Artifact getInput(PathFragment path) {
    int ordinal = ordinal(table[find(path.hashCode(), null, path)]);
    return ordinal < 0 ? null : fileAt(ordinal);
  }

  @Nullable
  FileArtifactValue getMetadata(@Nullable ActionInput file, PathFragment path) {
    int ordinal = ordinal(table[find(path.hashCode(), file, path)]);
    if (ordinal < 0) {
      return null;
    }
    int b = blockFor(ordinal);
    return blocks.get(b).metadata().get(offset(ordinal, b));
  }

  int size() {
    return uniquePaths;
  }

  /** Position of the first file with this exec path, or -1 if absent. */
  int position(Artifact file) {
    return ordinal(table[find(file.getExecPathHashCode(), file, null)]);
  }
}
