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

import static com.google.common.truth.Truth.assertThat;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterables;
import com.google.common.util.concurrent.Uninterruptibles;
import com.google.devtools.build.lib.actions.ArtifactRoot.RootType;
import com.google.devtools.build.lib.actions.util.ActionsTestUtil;
import com.google.devtools.build.lib.skyframe.serialization.AutoRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class RunfilesArtifactValueTest {
  private static final int FILE_COUNT = 1025;

  private static RunfilesTree tree() {
    var tree = mock(RunfilesTree.class, CALLS_REAL_METHODS);
    when(tree.getMapping()).thenReturn(Collections.emptySortedMap());
    return tree;
  }

  private static ArtifactRoot root() {
    var fs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    return ArtifactRoot.asDerivedRoot(fs.getPath("/execroot"), RootType.OUTPUT, "out");
  }

  @Test
  public void equalMetadataKeepsItsOriginalIdentity() {
    var file = ActionsTestUtil.createArtifact(root(), "file");
    var first = FileArtifactValue.createForNormalFile(new byte[] {1}, null, 1);
    var second = FileArtifactValue.createForNormalFile(new byte[] {1}, null, 1);
    var a = new RunfilesFileMetadata.Builder(FILE_COUNT);
    var b = new RunfilesFileMetadata.Builder(FILE_COUNT);
    for (int i = 0; i < FILE_COUNT; i++) {
      a.add(file, first);
      b.add(file, i == 500 ? second : first);
    }

    var allFirst = a.build();
    var mixed = b.build();

    assertThat(mixed.sameContents(allFirst)).isTrue();
    assertThat(Iterables.get(mixed.values(), 500)).isSameInstanceAs(second);
    assertThat(Iterables.get(allFirst.values(), 500)).isSameInstanceAs(first);
  }

  @Test
  public void serializationDuringVisitPreservesOrderDigestAndListAliases() throws Exception {
    var root = root();
    var registry = AutoRegistry.get().getBuilder();
    var artifacts = ImmutableList.<Artifact>builder();
    var values = ImmutableList.<FileArtifactValue>builder();
    var blocked = new RunfilesFileMetadata.Builder(FILE_COUNT);
    for (int i = 0; i < FILE_COUNT; i++) {
      var artifact = ActionsTestUtil.createArtifact(root, "file" + i);
      var metadata = FileArtifactValue.createForNormalFile(new byte[] {(byte) i}, null, i);
      artifacts.add(artifact);
      values.add(metadata);
      blocked.add(artifact, metadata);
      registry.addReferenceConstant(artifact).addReferenceConstant(metadata);
    }
    var tree = tree();
    var override = tree();
    var codecs =
        new ObjectCodecs(
            registry.addReferenceConstant(tree).addReferenceConstant(override).build());
    var files = artifacts.build();
    var fileValues = values.build();
    var flat =
        new RunfilesArtifactValue(
            tree,
            files,
            fileValues,
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of());
    var shared =
        new RunfilesArtifactValue(
            tree,
            blocked.build(),
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of());
    var pair = ImmutableList.of(shared, shared.withOverriddenRunfilesTree(override));
    var expected =
        codecs.serializeMemoized(ImmutableList.of(flat, flat.withOverriddenRunfilesTree(override)));
    assertThat(shared).isEqualTo(flat);
    assertThat(shared.hashCode()).isEqualTo(flat.hashCode());

    var reading = new CountDownLatch(1);
    var serialized = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var reader =
          pool.submit(
              () -> {
                int[] index = {0};
                shared.forEachFile(
                    (file, value) -> {
                      if (index[0] == 0) {
                        reading.countDown();
                        Uninterruptibles.awaitUninterruptibly(serialized);
                      }
                      assertThat(file).isSameInstanceAs(files.get(index[0]));
                      assertThat(value).isSameInstanceAs(fileValues.get(index[0]++));
                    });
                return index[0];
              });
      try {
        assertThat(reading.await(30, TimeUnit.SECONDS)).isTrue();
        var writer = pool.submit(() -> codecs.serializeMemoized(pair));
        assertThat(codecs.serializeMemoized(pair)).isEqualTo(expected);
        assertThat(writer.get()).isEqualTo(expected);
      } finally {
        serialized.countDown();
      }
      assertThat(reader.get()).isEqualTo(FILE_COUNT);
    }
    assertThat(codecs.deserializeMemoized(expected)).isEqualTo(pair);
  }
}
