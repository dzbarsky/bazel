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
package com.google.devtools.build.lib.query2.aquery;

import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.analysis.ConfiguredObjectValue;
import com.google.devtools.build.lib.collect.compacthashset.CompactHashSet;
import com.google.devtools.build.lib.rules.genquery.GenAnalysisQueryKey;
import com.google.devtools.build.lib.skyframe.AspectKeyCreator.AspectKey;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.WalkableGraph;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;

/** Distinguishes aspect applications in this analysis from those cached by earlier commands. */
final class AspectScope {
  private final WalkableGraph graph;
  private final Set<SkyKey> inScope = CompactHashSet.create();
  private final Set<SkyKey> outside = CompactHashSet.create();

  AspectScope(WalkableGraph graph, Iterable<? extends SkyKey> roots) {
    this.graph = graph;
    roots.forEach(inScope::add);
  }

  /**
   * Determines whether a path of analysis dependencies leads from a requested root to the aspect.
   * Classifies each ancestor once, even for aspects that have many requesters in common.
   */
  synchronized boolean contains(AspectKey aspect) throws InterruptedException {
    if (!inScope.contains(aspect) && !outside.contains(aspect)) {
      classifyAncestors(aspect);
    }
    return inScope.contains(aspect);
  }

  private void classifyAncestors(AspectKey aspect) throws InterruptedException {
    var pending = new ArrayDeque<SkyKey>();
    var reachable = new ArrayDeque<SkyKey>();
    var dependencies = new HashMap<SkyKey, List<SkyKey>>();
    pending.add(aspect);
    dependencies.put(aspect, new ArrayList<>());
    // Walk up to already classified keys. Save only the edges we need to walk back down.
    while (!pending.isEmpty()) {
      SkyKey child = pending.removeLast();
      var parents =
          graph.getReverseDeps(ImmutableList.of(child)).getOrDefault(child, ImmutableList.of());
      if (hasKnownRequester(parents, child)) {
        reachable.add(child);
        continue;
      }
      for (SkyKey parent : parents) {
        if (!outside.contains(parent) && isQueryEdge(parent, child)) {
          dependencies
              .computeIfAbsent(
                  parent,
                  p -> {
                    pending.add(p);
                    return new ArrayList<>(1);
                  })
              .add(child);
        }
      }
    }
    // Defer negative answers until we've followed every path down from known requesters.
    // A cycle in a failed analysis can still have reachable members.
    while (!reachable.isEmpty()) {
      SkyKey key = reachable.removeLast();
      var children = dependencies.remove(key);
      if (children != null) {
        inScope.add(key);
        reachable.addAll(children);
      }
    }
    outside.addAll(dependencies.keySet());
  }

  private boolean hasKnownRequester(Iterable<SkyKey> parents, SkyKey child)
      throws InterruptedException {
    for (SkyKey parent : parents) {
      if (inScope.contains(parent) && isQueryEdge(parent, child)) {
        return true;
      }
    }
    return false;
  }

  // aquery invalidates deserialized analysis nodes before evaluation, so the live graph has
  // all requested edges. Exclude edges that track invalidation without a query dependency.
  private boolean isQueryEdge(SkyKey parent, SkyKey child) throws InterruptedException {
    if (parent instanceof GenAnalysisQueryKey report) {
      return report.containsRoot(child);
    }
    if (!GenAnalysisQueryKey.isAnalysisQueryNode(parent) && !inScope.contains(parent)) {
      return false;
    }
    var value = graph.getValue(parent);
    if (value instanceof ConfiguredObjectValue configured) {
      return !configured.getQueryDependencyExclusions(parent).contains(child);
    }
    return value != null || graph.getException(parent) != null || graph.isCycle(parent);
  }
}
