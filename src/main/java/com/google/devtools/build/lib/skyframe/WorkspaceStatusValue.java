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
package com.google.devtools.build.lib.skyframe;

import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.actions.ActionAnalysisMetadata;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.ActionLookupKey;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.BasicActionLookupValue;
import com.google.devtools.build.lib.analysis.WorkspaceStatusAction;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.skyframe.config.BuildConfigurationKey;
import com.google.devtools.build.lib.skyframe.serialization.autocodec.SerializationConstant;
import com.google.devtools.build.skyframe.ExecutionPhaseSkyKey;
import com.google.devtools.build.skyframe.SkyFunctionName;
import javax.annotation.Nullable;

/**
 * Value that stores the workspace status artifacts and their generating action. There should be
 * only one of these values in the graph at any time.
 */
// TODO(bazel-team): This seems to be superfluous now, but it cannot be removed without making
// PrecomputedValue public instead of package-private
public class WorkspaceStatusValue extends BasicActionLookupValue {
  /** Action index for {@code stable-status.txt} (and any non-volatile status outputs). */
  public static final int STABLE_ACTION_INDEX = 0;

  /** Action index for {@code volatile-status.txt}. */
  public static final int VOLATILE_ACTION_INDEX = 1;

  private final Artifact stableArtifact;
  private final Artifact volatileArtifact;

  // There should only ever be one BuildInfo value in the graph.
  @SerializationConstant public static final BuildInfoKey BUILD_INFO_KEY = new BuildInfoKey();

  /**
   * Singleton {@link ExecutionPhaseSkyKey} that executes the single {@link WorkspaceStatusAction}
   * once per build. {@link #STABLE_ACTION_LOOKUP_DATA} and {@link #VOLATILE_ACTION_LOOKUP_DATA}
   * project their respective outputs from this node so volatile-only changes can be change-pruned
   * for stable-only consumers.
   */
  @SerializationConstant public static final ExecutionKey EXECUTION_KEY = new ExecutionKey();

  public static final ActionLookupData STABLE_ACTION_LOOKUP_DATA =
      ActionLookupData.createUnshareable(BUILD_INFO_KEY, STABLE_ACTION_INDEX);

  public static final ActionLookupData VOLATILE_ACTION_LOOKUP_DATA =
      ActionLookupData.createUnshareable(BUILD_INFO_KEY, VOLATILE_ACTION_INDEX);

  WorkspaceStatusValue(WorkspaceStatusAction workspaceStatusAction) {
    super(ImmutableList.of(workspaceStatusAction));
    this.stableArtifact = workspaceStatusAction.getStableStatus();
    this.volatileArtifact = workspaceStatusAction.getVolatileStatus();
  }

  public Artifact getStableArtifact() {
    return stableArtifact;
  }

  public Artifact getVolatileArtifact() {
    return volatileArtifact;
  }

  @Override
  public ActionAnalysisMetadata getActionMetadata(int index) {
    if (index != STABLE_ACTION_INDEX && index != VOLATILE_ACTION_INDEX) {
      throw new IndexOutOfBoundsException(
          String.format("Invalid workspace status action index: %d", index));
    }
    return actions.get(0);
  }

  /**
   * {@link com.google.devtools.build.skyframe.SkyKey} for executing the workspace status action.
   */
  public static final class ExecutionKey implements ExecutionPhaseSkyKey {
    private ExecutionKey() {}

    @Override
    public SkyFunctionName functionName() {
      return SkyFunctions.WORKSPACE_STATUS_EXECUTION;
    }

    @Override
    public boolean valueIsShareable() {
      return false;
    }
  }

  /** {@link com.google.devtools.build.skyframe.SkyKey} for {@link WorkspaceStatusValue}. */
  public static final class BuildInfoKey implements ActionLookupKey {
    private BuildInfoKey() {}

    @Override
    public SkyFunctionName functionName() {
      return SkyFunctions.BUILD_INFO;
    }

    @Nullable
    @Override
    public Label getLabel() {
      return null;
    }

    @Nullable
    @Override
    public BuildConfigurationKey getConfigurationKey() {
      return null;
    }
  }
}
