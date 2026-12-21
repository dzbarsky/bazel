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
package com.google.devtools.build.skyframe;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;

import com.google.common.collect.ImmutableList;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Exercises storage shared by high-fanout nodes. */
@RunWith(JUnit4.class)
public final class SharedDepPagesTest {
  private record Key(int id) implements SkyKey {
    @Override
    public SkyFunctionName functionName() {
      return SkyFunctionName.FOR_TESTING;
    }
  }

  private static final ImmutableList<SkyKey> KEYS =
      IntStream.range(0, 1027).mapToObj(i -> (SkyKey) new Key(i)).collect(toImmutableList());

  private static GroupedDeps group(List<SkyKey> keys) {
    var deps = new GroupedDeps();
    deps.appendSingleton(keys.getFirst());
    deps.appendGroup(keys.subList(1, 62));
    deps.appendSingleton(keys.get(62));
    deps.appendGroup(keys.subList(63, keys.size()));
    return deps;
  }

  @Test
  public void pagesWithMatchingSampleKeys_stillCompareEveryReference() {
    var a = new SharedDepPages<>(KEYS);
    var copy = new ArrayList<>(KEYS);
    var equalKey = new Key(1);
    copy.set(1, equalKey);
    var b = new SharedDepPages<>(copy);

    assertThat(a).containsExactlyElementsIn(b).inOrder();
    assertThat(a.get(1)).isSameInstanceAs(KEYS.get(1));
    assertThat(b.get(1)).isSameInstanceAs(equalKey);
  }

  @Test
  public void overlappingGroups_preserveBoundariesOrderAndKeyIdentity() {
    var expected = group(KEYS);
    var saved = expected.compressForNode();
    var equal = new ArrayList<>(KEYS);
    var replacement = new Key(2);
    equal.set(2, replacement);
    var other = group(equal).compressForNode();

    assertThat(GroupedDeps.numElements(other)).isEqualTo(KEYS.size());
    assertThat(GroupedDeps.decompress(other)).containsExactlyElementsIn(expected).inOrder();
    var actual = ImmutableList.copyOf(GroupedDeps.compressedToIterable(other));
    assertThat(actual).containsExactlyElementsIn(KEYS).inOrder();
    assertThat(actual.get(2)).isSameInstanceAs(replacement);
    assertThat(GroupedDeps.decompress(saved).getDepGroup(1).get(1)).isSameInstanceAs(KEYS.get(2));
  }

  @Test
  public void editsAndConsolidation_preserveTheOtherNodesEdges() {
    var first = new IncrementalInMemoryNodeEntry(new Key(-1));
    var second = new IncrementalInMemoryNodeEntry(new Key(-2));
    for (var key : KEYS) {
      ReverseDepsUtility.addReverseDep(first, key);
      ReverseDepsUtility.addReverseDep(second, key);
    }
    var prefix = KEYS.subList(0, 129);
    var rest = KEYS.subList(prefix.size(), KEYS.size());
    for (var key : rest) {
      ReverseDepsUtility.removeReverseDep(first, key);
    }
    assertThat(edges(first)).containsExactlyElementsIn(prefix);
    for (var key : rest) {
      ReverseDepsUtility.addReverseDep(first, key);
    }
    assertThat(edges(first)).containsExactlyElementsIn(KEYS);
    assertThat(edges(second)).containsExactlyElementsIn(KEYS).inOrder();
  }

  private static Iterable<SkyKey> edges(IncrementalInMemoryNodeEntry entry) {
    return ReverseDepsUtility.consolidateAndGetReverseDeps(entry, /* checkConsistency= */ true);
  }
}
