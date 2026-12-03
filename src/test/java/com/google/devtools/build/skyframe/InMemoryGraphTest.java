// Copyright 2015 The Bazel Authors. All rights reserved.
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

import static com.google.common.truth.Truth.assertThat;

import com.google.common.base.Preconditions;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.devtools.build.lib.cmdline.PackageIdentifier;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.skyframe.GraphTester.StringValue;
import com.google.devtools.build.skyframe.InMemoryGraphImpl.EdgelessInMemoryGraphImpl;
import com.google.devtools.build.skyframe.QueryableGraph.Reason;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.Test;

/** Tests for {@link InMemoryGraphImpl}. */
public class InMemoryGraphTest extends GraphTest {

  @Override
  protected Version getStartingVersion() {
    return IntVersion.of(0);
  }

  @Override
  protected Version getNextVersion(Version v) {
    Preconditions.checkState(v instanceof IntVersion);
    return ((IntVersion) v).next();
  }

  @Override
  protected void makeGraph() {
    graph = new InMemoryGraphImpl();
  }

  @Override
  protected ProcessableGraph getGraph(Version version) {
    return graph;
  }

  /** Tests for {@link EdgelessInMemoryGraphImpl}. */
  public static final class EdgelessInMemoryGraphTest extends InMemoryGraphTest {

    @Override
    protected void makeGraph() {}

    @Override
    protected ProcessableGraph getGraph(Version version) {
      return new EdgelessInMemoryGraphImpl(/* usePooledInterning= */ true);
    }

    @Override
    protected Version getStartingVersion() {
      return Version.constant();
    }

    @Override
    protected Version getNextVersion(Version version) {
      throw new UnsupportedOperationException();
    }

    @Override
    protected boolean shouldTestIncrementality() {
      return false;
    }
  }

  public static final class SkyKeyWithSkyKeyInterner extends AbstractSkyKey<String> {
    private static final SkyKeyInterner<SkyKeyWithSkyKeyInterner> interner = SkyKey.newInterner();

    static SkyKeyWithSkyKeyInterner create(String arg) {
      return interner.intern(new SkyKeyWithSkyKeyInterner(arg));
    }

    private SkyKeyWithSkyKeyInterner(String arg) {
      super(arg);
    }

    @Override
    public SkyFunctionName functionName() {
      return SkyFunctionName.FOR_TESTING;
    }

    @Override
    public SkyKeyInterner<SkyKeyWithSkyKeyInterner> getSkyKeyInterner() {
      return interner;
    }
  }

  @Test
  public void collectDoneValues_onlyCallsDoneFilterForMatchingKeysWithUsableValues()
      throws InterruptedException {
    SkyKey keep = key("keep");
    SkyKey omit = key("omit");
    SkyKey filtered = key("filtered");
    SkyKey error = key("error");
    SkyKey dirty = key("dirty");
    var value = new StringValue("value");
    var errorValue =
        ValueWithMetadata.error(
            ErrorInfo.fromCycle(CycleInfo.cycleInfoNoDetails()),
            NestedSetBuilder.emptySet(Order.STABLE_ORDER));
    var keys = ImmutableList.of(keep, omit, filtered, error, dirty);
    var batch = graph.createIfAbsentBatch(null, Reason.OTHER, keys);
    for (SkyKey key : keys) {
      var entry = batch.get(key);
      startEvaluation(entry);
      entry.markRebuilding();
      entry.setValue(key.equals(error) ? errorValue : value, getStartingVersion(), null);
    }
    batch.get(dirty).markDirty(NodeEntry.DirtyType.REWIND);

    Set<SkyKey> visited = ConcurrentHashMap.newKeySet();
    var result =
        ((InMemoryGraph) graph)
            .collectDoneValues(
                key -> !key.equals(filtered),
                key -> {
                  visited.add(key);
                  return key.equals(keep);
                });

    assertThat(visited).containsExactly(keep, omit);
    assertThat(result).containsExactly(keep, value);
  }

  @Test
  public void createIfAbsentBatch_skyKeyWithSkyKeyInterner() throws InterruptedException {
    SkyKey cat = SkyKeyWithSkyKeyInterner.create("cat");

    // Insert cat SkyKey into graph.
    // (1) result of getting cat node from graph should not be null;
    // (2) when re-creating cat SkyKeyWithSkyKeyInterner object, it should retrieve the instance
    // from global pool (graph), which is also the same instance as the original one.
    graph.createIfAbsentBatch(null, Reason.OTHER, ImmutableList.of(cat));
    assertThat(graph.get(null, Reason.OTHER, cat)).isNotNull();
    assertThat(SkyKeyWithSkyKeyInterner.create("cat")).isSameInstanceAs(cat);

    // Remove cat SkyKey from graph.
    // (1) result of getting cat node from graph should be null, indicating the cat key has been
    // removed from the global pool (graph);
    // (2) since when removing key from global pool (graph), the removed key will be re-interned
    // back to weak interner. So re-creating an equal "cat" object from SkyKeyWithSkyKeyInterner
    // will result in the same instance to be returned (no new instance will be created).
    graph.remove(cat);
    assertThat(graph.get(null, Reason.OTHER, cat)).isNull();
    assertThat(SkyKeyWithSkyKeyInterner.create("cat")).isSameInstanceAs(cat);
  }

  @Test
  public void cleanupPool_weakInternerReintern() throws InterruptedException {
    SkyKey cat = SkyKeyWithSkyKeyInterner.create("cat");

    graph.createIfAbsentBatch(null, Reason.OTHER, ImmutableList.of(cat));
    assertThat(graph.get(null, Reason.OTHER, cat)).isNotNull();

    assertThat(graph).isInstanceOf(InMemoryGraphImpl.class);
    ((InMemoryGraphImpl) graph).cleanupInterningPools();

    // When re-creating a cat SkyKeyWithSkyKeyInterner, we expect to get the original instance. Pool
    // cleaning up re-interns the cat instance back to the weak interner, and thus, no new instance
    // is created.
    assertThat(SkyKeyWithSkyKeyInterner.create("cat")).isSameInstanceAs(cat);
  }

  @Test
  public void removePackageNode_notPresentInGraph() throws Exception {
    PackageIdentifier packageIdentifier = PackageIdentifier.createUnchecked("repo", "hello");

    graph.remove(packageIdentifier);
    assertThat(graph.get(null, Reason.OTHER, packageIdentifier)).isNull();
  }

  @Test
  public void removePackageNode_noValueWeakInternLabelsNoCrash() throws Exception {
    PackageIdentifier packageIdentifier = PackageIdentifier.createUnchecked("repo", "hello");

    graph.createIfAbsentBatch(null, Reason.OTHER, ImmutableList.of(packageIdentifier));
    NodeEntry entry = graph.get(null, Reason.OTHER, packageIdentifier);
    assertThat(entry.toValue()).isNull();

    graph.remove(packageIdentifier);
    assertThat(graph.get(null, Reason.OTHER, packageIdentifier)).isNull();
  }

  private static final SkyFunctionName INDEXED_FN_A = SkyFunctionName.createHermetic("INDEXED_A");
  private static final SkyFunctionName INDEXED_FN_B = SkyFunctionName.createHermetic("INDEXED_B");
  private static final SkyFunctionName UNINDEXED_FN = SkyFunctionName.createHermetic("UNINDEXED");

  private static final class TypedKey extends AbstractSkyKey<String> {
    private final SkyFunctionName functionName;

    private TypedKey(SkyFunctionName functionName, String arg) {
      super(arg);
      this.functionName = functionName;
    }

    @Override
    public SkyFunctionName functionName() {
      return functionName;
    }
  }

  private static void markDone(InMemoryGraph targetGraph, SkyKey key, SkyValue value)
      throws InterruptedException {
    NodeEntry entry = targetGraph.get(null, Reason.OTHER, key);
    entry.addReverseDepAndCheckIfDone(null);
    entry.markRebuilding();
    entry.setValue(value, IntVersion.of(0), null);
  }

  @Test
  public void secondaryIndex_parallelForEachSingleAndMultipleFunctionNames() {
    InMemoryGraph indexedGraph =
        InMemoryGraph.create(
            /* usePooledInterning= */ false, ImmutableSet.of(INDEXED_FN_A, INDEXED_FN_B));
    SkyKey a1 = new TypedKey(INDEXED_FN_A, "a1");
    SkyKey a2 = new TypedKey(INDEXED_FN_A, "a2");
    SkyKey b1 = new TypedKey(INDEXED_FN_B, "b1");
    SkyKey u1 = new TypedKey(UNINDEXED_FN, "u1");
    indexedGraph.createIfAbsentBatch(null, Reason.OTHER, ImmutableList.of(a1, a2, b1, u1));

    Set<SkyKey> seenA = ConcurrentHashMap.newKeySet();
    indexedGraph.parallelForEach(INDEXED_FN_A, e -> seenA.add(e.getKey()));
    assertThat(seenA).containsExactly(a1, a2);

    Set<SkyKey> seenUnindexed = ConcurrentHashMap.newKeySet();
    indexedGraph.parallelForEach(UNINDEXED_FN, e -> seenUnindexed.add(e.getKey()));
    assertThat(seenUnindexed).containsExactly(u1);

    Set<SkyKey> seenBothIndexed = ConcurrentHashMap.newKeySet();
    indexedGraph.parallelForEach(
        ImmutableSet.of(INDEXED_FN_A, INDEXED_FN_B), e -> seenBothIndexed.add(e.getKey()));
    assertThat(seenBothIndexed).containsExactly(a1, a2, b1);

    Set<SkyKey> seenMixed = ConcurrentHashMap.newKeySet();
    indexedGraph.parallelForEach(
        ImmutableSet.of(INDEXED_FN_A, UNINDEXED_FN), e -> seenMixed.add(e.getKey()));
    assertThat(seenMixed).containsExactly(a1, a2, u1);

    Set<SkyKey> seenEmpty = ConcurrentHashMap.newKeySet();
    indexedGraph.parallelForEach(ImmutableSet.of(), e -> seenEmpty.add(e.getKey()));
    assertThat(seenEmpty).isEmpty();
  }

  @Test
  public void secondaryIndex_collectDoneValuesRespectsDonenessErrorsAndFilter()
      throws InterruptedException {
    InMemoryGraph indexedGraph =
        InMemoryGraph.create(
            /* usePooledInterning= */ false, ImmutableSet.of(INDEXED_FN_A, INDEXED_FN_B));
    SkyKey keepA = new TypedKey(INDEXED_FN_A, "keepA");
    SkyKey omitA = new TypedKey(INDEXED_FN_A, "omitA");
    SkyKey dirtyA = new TypedKey(INDEXED_FN_A, "dirtyA");
    SkyKey errorA = new TypedKey(INDEXED_FN_A, "errorA");
    SkyKey incompleteA = new TypedKey(INDEXED_FN_A, "incompleteA");
    SkyKey keepB = new TypedKey(INDEXED_FN_B, "keepB");
    SkyKey unindexed = new TypedKey(UNINDEXED_FN, "u");
    var val = new StringValue("v");
    var errorVal =
        ValueWithMetadata.error(
            ErrorInfo.fromCycle(CycleInfo.cycleInfoNoDetails()),
            NestedSetBuilder.emptySet(Order.STABLE_ORDER));

    indexedGraph.createIfAbsentBatch(
        null,
        Reason.OTHER,
        ImmutableList.of(keepA, omitA, dirtyA, errorA, incompleteA, keepB, unindexed));
    markDone(indexedGraph, keepA, val);
    markDone(indexedGraph, omitA, val);
    markDone(indexedGraph, dirtyA, val);
    markDone(indexedGraph, errorA, errorVal);
    markDone(indexedGraph, keepB, val);
    markDone(indexedGraph, unindexed, val);
    indexedGraph.get(null, Reason.OTHER, dirtyA).markDirty(NodeEntry.DirtyType.REWIND);

    assertThat(indexedGraph.collectDoneValues(INDEXED_FN_A))
        .containsExactly(keepA, val, omitA, val);
    assertThat(indexedGraph.collectDoneValues(ImmutableSet.of(INDEXED_FN_A, INDEXED_FN_B)))
        .containsExactly(keepA, val, omitA, val, keepB, val);

    Set<SkyKey> filterVisited = ConcurrentHashMap.newKeySet();
    var filtered =
        indexedGraph.collectDoneValues(
            ImmutableSet.of(INDEXED_FN_A, INDEXED_FN_B),
            k -> {
              filterVisited.add(k);
              return k.equals(keepA) || k.equals(keepB);
            });
    assertThat(filterVisited).containsExactly(keepA, omitA, keepB);
    assertThat(filtered).containsExactly(keepA, val, keepB, val);
  }

  @Test
  public void secondaryIndex_removeAndRemoveIfDoneKeepIndexInSync() throws InterruptedException {
    InMemoryGraph indexedGraph =
        InMemoryGraph.create(/* usePooledInterning= */ false, ImmutableSet.of(INDEXED_FN_A));
    SkyKey k1 = new TypedKey(INDEXED_FN_A, "k1");
    SkyKey k2 = new TypedKey(INDEXED_FN_A, "k2");
    SkyKey k3 = new TypedKey(INDEXED_FN_A, "k3");
    indexedGraph.createIfAbsentBatch(null, Reason.OTHER, ImmutableList.of(k1, k2, k3));
    markDone(indexedGraph, k2, new StringValue("done"));

    // remove() drops k1 from both primary map and secondary index.
    indexedGraph.remove(k1);
    // removeIfDone() drops done k2, but leaves incomplete k3 intact.
    indexedGraph.removeIfDone(k2);
    indexedGraph.removeIfDone(k3);

    Set<SkyKey> remaining = ConcurrentHashMap.newKeySet();
    indexedGraph.parallelForEach(INDEXED_FN_A, e -> remaining.add(e.getKey()));
    assertThat(remaining).containsExactly(k3);

    // Re-creating a removed key inserts the new entry into the secondary index.
    indexedGraph.createIfAbsentBatch(null, Reason.OTHER, ImmutableList.of(k1));
    InMemoryNodeEntry recreated = indexedGraph.getIfPresent(k1);
    Set<InMemoryNodeEntry> entries = ConcurrentHashMap.newKeySet();
    indexedGraph.parallelForEach(INDEXED_FN_A, entries::add);
    assertThat(entries).containsExactly(recreated, indexedGraph.getIfPresent(k3));
  }

  @Test
  public void secondaryIndex_cleanupInterningPoolsClearsIndices() {
    InMemoryGraph indexedGraph =
        InMemoryGraph.create(/* usePooledInterning= */ true, ImmutableSet.of(INDEXED_FN_A));
    SkyKey k1 = new TypedKey(INDEXED_FN_A, "k1");
    indexedGraph.createIfAbsentBatch(null, Reason.OTHER, ImmutableList.of(k1));

    indexedGraph.cleanupInterningPools();

    Set<SkyKey> remaining = ConcurrentHashMap.newKeySet();
    indexedGraph.parallelForEach(INDEXED_FN_A, e -> remaining.add(e.getKey()));
    assertThat(remaining).isEmpty();
  }

  @Test
  public void secondaryIndex_concurrentCreateAndRemoveRemainsConsistent() throws Exception {
    InMemoryGraph indexedGraph =
        InMemoryGraph.create(/* usePooledInterning= */ false, ImmutableSet.of(INDEXED_FN_A));
    int numKeys = 64;
    List<SkyKey> keys = new ArrayList<>(numKeys);
    for (int i = 0; i < numKeys; i++) {
      keys.add(new TypedKey(INDEXED_FN_A, "k" + i));
    }

    int numThreads = 8;
    int iterations = 400;
    CyclicBarrier barrier = new CyclicBarrier(numThreads);
    ExecutorService executor = Executors.newFixedThreadPool(numThreads);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int t = 0; t < numThreads; t++) {
        int threadId = t;
        futures.add(
            executor.submit(
                () -> {
                  try {
                    barrier.await();
                  } catch (Exception e) {
                    throw new RuntimeException(e);
                  }
                  for (int iter = 0; iter < iterations; iter++) {
                    SkyKey key = keys.get((iter * 7 + threadId) % numKeys);
                    if ((iter + threadId) % 2 == 0) {
                      indexedGraph.createIfAbsentBatch(null, Reason.OTHER, ImmutableList.of(key));
                    } else {
                      indexedGraph.remove(key);
                    }
                  }
                }));
      }
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      executor.shutdownNow();
    }

    Set<InMemoryNodeEntry> fromPrimary = ConcurrentHashMap.newKeySet();
    indexedGraph.parallelForEach(
        e -> {
          if (e.getKey().functionName().equals(INDEXED_FN_A)) {
            fromPrimary.add(e);
          }
        });
    Set<InMemoryNodeEntry> fromSecondary = ConcurrentHashMap.newKeySet();
    indexedGraph.parallelForEach(INDEXED_FN_A, fromSecondary::add);
    assertThat(fromSecondary).containsExactlyElementsIn(fromPrimary);
  }
}
