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
package com.google.devtools.build.lib.skyframe;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.devtools.build.skyframe.SkyKey;

/** A Skyframe node whose callers depend logically on each of its roots. */
public interface ConfiguredTargetDependencyGroup extends SkyKey {
  ImmutableList<ConfiguredTargetKey> roots();

  /** Whether a known physical direct dependency should appear in a query of this node's callers. */
  default boolean exposesDirectDependency(SkyKey dependency) {
    return true;
  }

  /** Collects logical query edges for both local scope snapshots and cached analysis values. */
  static ImmutableList<SkyKey> queryDependencies(Iterable<SkyKey> dependencies) {
    ImmutableSet.Builder<SkyKey> result = ImmutableSet.builder();
    for (SkyKey dependency : dependencies) {
      if (dependency instanceof ConfiguredTargetDependencyGroup group) {
        result.addAll(group.roots());
      } else if (dependency.functionName().equals(SkyFunctions.CONFIGURED_TARGET)
          || dependency.functionName().equals(SkyFunctions.ASPECT)
          || dependency.functionName().equals(SkyFunctions.TOOLCHAIN_RESOLUTION)) {
        result.add(dependency);
      }
    }
    // Retain the adjacency list without the temporary set's lookup table.
    return ImmutableList.copyOf(result.build().iterator());
  }
}
