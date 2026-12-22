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

import com.google.devtools.build.lib.analysis.ConfiguredTarget;
import com.google.devtools.build.lib.analysis.ConfiguredTargetValue;
import com.google.devtools.build.lib.packages.TargetData;

/**
 * A dependency that shares its owner's configured target. Keeping this key lets split transitions
 * and aspects observe the configuration after the dependency's rule transition, including changes
 * from platform flags. Clearing this value leaves the owner independently usable.
 */
sealed class TrimmedConfiguredTargetValue extends AbstractConfiguredTargetValue<ConfiguredTarget> {
  private final ConfiguredTargetKey key;

  static TrimmedConfiguredTargetValue create(ConfiguredTargetKey key, ConfiguredTargetValue owner) {
    var data = owner.getTargetData();
    return data == null
        ? new TrimmedConfiguredTargetValue(key, owner)
        : new WithTargetData(key, owner, data);
  }

  private TrimmedConfiguredTargetValue(ConfiguredTargetKey key, ConfiguredTargetValue owner) {
    super(owner.getConfiguredTarget(), owner.getTransitivePackages());
    this.key = key;
  }

  @Override
  public ConfiguredTargetKey getKeyBeforeTrimming() {
    return key;
  }

  /** Only delegates backed by a remote target need to retain its package projection. */
  private static final class WithTargetData extends TrimmedConfiguredTargetValue {
    private final TargetData targetData;

    WithTargetData(ConfiguredTargetKey key, ConfiguredTargetValue owner, TargetData targetData) {
      super(key, owner);
      this.targetData = targetData;
    }

    @Override
    public TargetData getTargetData() {
      return targetData;
    }
  }
}
