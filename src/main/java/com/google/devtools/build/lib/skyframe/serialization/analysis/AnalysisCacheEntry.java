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

package com.google.devtools.build.lib.skyframe.serialization.analysis;

import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.analysis.AspectValue;
import com.google.devtools.build.lib.analysis.ConfiguredObjectValue;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.NestedSetOwnerScope;
import com.google.devtools.build.lib.packages.Package;
import com.google.devtools.build.lib.skyframe.AspectKeyCreator.AspectKey;
import com.google.devtools.build.lib.skyframe.serialization.autocodec.AutoCodec;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import javax.annotation.Nullable;

/** A cached analysis value with its logical query edges and ordered packages, when tracked. */
@AutoCodec
public record AnalysisCacheEntry(
    SkyValue value,
    ImmutableList<SkyKey> queryDependencies,
    @Nullable NestedSet<Package.Metadata> packages,
    @Nullable AspectKey aspectPackageKey)
    implements SkyValue {
  static AnalysisCacheEntry create(
      ConfiguredObjectValue value, ImmutableList<SkyKey> dependencies) {
    var packages = value.getTransitivePackages();
    if (packages == null) {
      return new AnalysisCacheEntry(value, dependencies, null, null);
    }
    // These ordered sets are interned without an owner. As for repo mapping manifests,
    // serialize the shared DAG through an owned wrapper.
    try (var unused = NestedSetOwnerScope.enterWithoutIdentity()) {
      return new AnalysisCacheEntry(
          value,
          dependencies,
          NestedSetBuilder.owned(packages),
          // A delegating entry may have a different key from the value's own tracking key.
          value instanceof AspectValue aspect ? aspect.getKeyForTransitivePackageTracking() : null);
    }
  }
}
