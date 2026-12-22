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

import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.ActionLookupKey;
import com.google.devtools.build.lib.actions.ActionLookupSummaryKey;
import com.google.devtools.build.lib.actions.Artifact.DerivedArtifact;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.skyframe.SkyKey;

/** Identifies the analysis node whose dependencies validate a Skycache entry. */
public final class SkycacheKey {
  private SkycacheKey() {}

  /** Returns the key that owns the analysis or execution entry. */
  public static ActionLookupKey owner(SkyKey key) {
    return switch (key) {
      case ActionLookupKey alk -> alk;
      case ActionLookupData ald -> ald.getActionLookupKey();
      case DerivedArtifact artifact -> artifact.getArtifactOwner();
      case ActionLookupSummaryKey alsk -> alsk.argument();
      default -> throw new IllegalStateException("unexpected key: " + key.getCanonicalName());
    };
  }

  /** Whether file invalidation can establish a consistent owner for this key across invocations. */
  public static boolean hasStableOwner(ActionLookupKey owner) {
    // A cached parent can embed a prerequisite's artifact even when that prerequisite owned
    // its actions at upload time. Another evaluation of the same inputs can share it with a
    // different owner. File invalidation alone cannot establish that the two graphs agree.
    var config = owner.getConfigurationKey();
    if (config == null) {
      return true;
    }
    var options = config.getOptions();
    var core = options.get(CoreOptions.class);
    return core == null || !core.getTrimConfiguredTargets();
  }
}
