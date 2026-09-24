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
package com.google.devtools.build.lib.skyframe.toolchains;

import static java.util.Objects.requireNonNull;

import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.platform.DeclaredToolchainInfo;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.SkyFunctions;
import com.google.devtools.build.lib.skyframe.serialization.autocodec.AutoCodec;
import com.google.devtools.build.skyframe.SkyFunctionName;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import javax.annotation.Nullable;

/**
 * The registered toolchain declarations, in order of precedence, analyzed as far as possible
 * without a target configuration.
 *
 * <p>This value depends on registration inputs, requested toolchain type, target platform,
 * resolution debug mode, and no-config analysis flags, rather than the full target configuration.
 * Configured declarations are shared across target configurations with the same analysis flags.
 */
@AutoCodec
public record ToolchainDeclarationAnalysisValue(ImmutableList<Declaration> declarations)
    implements SkyValue {
  public ToolchainDeclarationAnalysisValue {
    requireNonNull(declarations, "declarations");
  }

  /**
   * A single registered toolchain declaration.
   *
   * @param label the label of the registered target
   * @param configIndependentInfo the declared toolchain if it could be analyzed without a target
   *     configuration, or {@code null} if the target has to be analyzed in each target
   *     configuration (e.g. because it uses {@code select()})
   */
  @AutoCodec
  public record Declaration(Label label, @Nullable DeclaredToolchainInfo configIndependentInfo) {
    public Declaration {
      requireNonNull(label, "label");
    }
  }

  /** A key for the declarations that can be analyzed without a target configuration. */
  @AutoCodec
  public record Key(
      ToolchainDeclarationsValue.Key registrations,
      Label toolchainType,
      ConfiguredTargetKey targetPlatformKey,
      boolean debug,
      BuildOptions noConfigOptions)
      implements SkyKey {
    private static final SkyKeyInterner<Key> interner = SkyKey.newInterner();

    /** @deprecated Use {@link #create} to intern the key. */
    @Deprecated
    public Key {
      requireNonNull(registrations, "registrations");
      requireNonNull(toolchainType, "toolchainType");
      requireNonNull(targetPlatformKey, "targetPlatformKey");
      requireNonNull(noConfigOptions, "noConfigOptions");
    }

    @AutoCodec.Instantiator
    static Key create(
        ToolchainDeclarationsValue.Key registrations,
        Label toolchainType,
        ConfiguredTargetKey targetPlatformKey,
        boolean debug,
        BuildOptions noConfigOptions) {
      return interner.intern(
          new Key(registrations, toolchainType, targetPlatformKey, debug, noConfigOptions));
    }

    @Override
    public SkyFunctionName functionName() {
      return SkyFunctions.TOOLCHAIN_DECLARATION_ANALYSIS;
    }

    @Override
    public SkyKeyInterner<Key> getSkyKeyInterner() {
      return interner;
    }
  }
}
