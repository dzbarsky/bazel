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
import com.google.devtools.build.lib.analysis.ConfiguredTargetValue;
import com.google.devtools.build.lib.analysis.InconsistentNullConfigException;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.packages.NoSuchThingException;
import com.google.devtools.build.lib.skyframe.serialization.VisibleForSerialization;
import com.google.devtools.build.lib.skyframe.serialization.autocodec.AutoCodec;
import com.google.devtools.build.skyframe.AbstractSkyKey;
import com.google.devtools.build.skyframe.SkyFunction;
import com.google.devtools.build.skyframe.SkyFunctionName;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import javax.annotation.Nullable;

/** Same-package source prerequisites in attribute order, shared across exact configurations. */
public record SourceFileGroup(ImmutableList<ConfiguredTargetValue> files) implements SkyValue {
  // Keep original lookups for error attribution.
  public static final SourceFileGroup USE_INDIVIDUAL_LOOKUPS =
      new SourceFileGroup(ImmutableList.of());

  /** Every physical edge from this group is a source dependency of each caller. */
  @AutoCodec
  public static final class Key extends AbstractSkyKey.WithCachedHashCode<ImmutableList<Label>>
      implements ConfiguredTargetDependencyGroup {
    private static final SkyKeyInterner<Key> interner = SkyKey.newInterner();

    private Key(ImmutableList<Label> members) {
      super(members);
    }

    @VisibleForSerialization
    @AutoCodec.Instantiator
    public static Key create(ImmutableList<Label> argument) {
      return interner.intern(new Key(argument));
    }

    @Override
    public ImmutableList<ConfiguredTargetKey> roots() {
      var members = ImmutableList.<ConfiguredTargetKey>builderWithExpectedSize(argument().size());
      for (var label : argument()) {
        members.add(ConfiguredTargetKey.builder().setLabel(label).build());
      }
      return members.build();
    }

    @Override
    public SkyKeyInterner<Key> getSkyKeyInterner() {
      return interner;
    }

    @Override
    public SkyFunctionName functionName() {
      return SkyFunctions.SOURCE_FILE_GROUP;
    }

    @Override
    public boolean valueIsShareable() {
      // A cached group could expose a different instance from a local lookup of the same file.
      return false;
    }

    @Override
    public String toString() {
      return "SourceFileGroup("
          + argument().getFirst()
          + ", "
          + argument().size()
          + " files, "
          + Integer.toHexString(hashCode())
          + ")";
    }
  }

  static final class Function implements SkyFunction {
    @Override
    @Nullable
    public SourceFileGroup compute(SkyKey skyKey, Environment env) throws InterruptedException {
      var members = ((Key) skyKey).roots();
      var lookup = env.getValuesAndExceptions(members);
      var result = ImmutableList.<ConfiguredTargetValue>builderWithExpectedSize(members.size());
      for (var member : members) {
        try {
          var file =
              (ConfiguredTargetValue)
                  lookup.getOrThrow(
                      member,
                      ConfiguredValueCreationException.class,
                      NoSuchThingException.class,
                      InconsistentNullConfigException.class);
          if (file == null) {
            return null;
          }
          result.add(file);
        } catch (ConfiguredValueCreationException
            | NoSuchThingException
            | InconsistentNullConfigException e) {
          return env.valuesMissing() ? null : USE_INDIVIDUAL_LOOKUPS;
        }
      }
      return new SourceFileGroup(result.build());
    }
  }
}
