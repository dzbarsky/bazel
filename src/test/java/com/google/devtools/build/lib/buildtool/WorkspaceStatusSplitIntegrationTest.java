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
package com.google.devtools.build.lib.buildtool;

import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedMap;
import com.google.common.collect.Iterables;
import com.google.common.eventbus.Subscribe;
import com.google.devtools.build.lib.actions.ActionExecutedEvent;
import com.google.devtools.build.lib.actions.ActionExecutionContext;
import com.google.devtools.build.lib.actions.ActionExecutionException;
import com.google.devtools.build.lib.actions.ActionOwner;
import com.google.devtools.build.lib.actions.ActionResult;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.ArtifactPathResolver;
import com.google.devtools.build.lib.actions.BuildFailedException;
import com.google.devtools.build.lib.actions.CachedActionEvent;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.analysis.BlazeDirectories;
import com.google.devtools.build.lib.analysis.WorkspaceStatusAction;
import com.google.devtools.build.lib.analysis.util.AnalysisTestUtil.DummyWorkspaceStatusActionContext;
import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.exec.ModuleActionContextRegistry;
import com.google.devtools.build.lib.runtime.BlazeModule;
import com.google.devtools.build.lib.runtime.BlazeRuntime;
import com.google.devtools.build.lib.runtime.CommandEnvironment;
import com.google.devtools.build.lib.runtime.WorkspaceBuilder;
import com.google.devtools.build.lib.server.FailureDetails.FailureDetail;
import com.google.devtools.build.lib.server.FailureDetails.WorkspaceStatus;
import com.google.devtools.build.lib.server.FailureDetails.WorkspaceStatus.Code;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skyframe.WorkspaceInfoFromDiff;
import com.google.devtools.build.lib.skyframe.WorkspaceStatusValue;
import com.google.devtools.build.lib.util.DetailedExitCode;
import com.google.devtools.build.lib.vfs.BulkDeleter;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.skyframe.InMemoryGraph;
import com.google.devtools.build.skyframe.InMemoryNodeEntry;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.Version;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nullable;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * End-to-end integration tests verifying that {@code stable-status.txt} and {@code
 * volatile-status.txt} are split onto independent Skyframe action projection keys backed by a
 * single {@link WorkspaceStatusValue#EXECUTION_KEY} execution per build.
 */
@RunWith(TestParameterInjector.class)
public final class WorkspaceStatusSplitIntegrationTest extends BuildIntegrationTestCase {

  private final AtomicInteger workspaceStatusExecutions = new AtomicInteger();
  private volatile String nextStableContent = "STABLE_REV rev1\n";
  private volatile String nextVolatileContent = "BUILD_TIMESTAMP 100\n";
  private volatile boolean shouldFailWorkspaceStatus = false;

  private final ActionRecorder recorder = new ActionRecorder();

  private static final class ActionRecorder {
    final List<String> executedMnemonics = new ArrayList<>();
    final List<String> cachedMnemonics = new ArrayList<>();

    void clear() {
      executedMnemonics.clear();
      cachedMnemonics.clear();
    }

    @Subscribe
    public void onActionExecuted(ActionExecutedEvent event) {
      executedMnemonics.add(event.getAction().getMnemonic());
    }

    @Subscribe
    public void onActionCached(CachedActionEvent event) {
      cachedMnemonics.add(event.getAction().getMnemonic());
    }
  }

  private final class ControllableWorkspaceStatusAction extends WorkspaceStatusAction {
    private final Artifact stableStatus;
    private final Artifact volatileStatus;

    ControllableWorkspaceStatusAction(Artifact stableStatus, Artifact volatileStatus) {
      super(
          ActionOwner.SYSTEM_ACTION_OWNER,
          NestedSetBuilder.emptySet(Order.STABLE_ORDER),
          ImmutableSet.of(stableStatus, volatileStatus),
          "Controllable workspace status");
      this.stableStatus = stableStatus;
      this.volatileStatus = volatileStatus;
    }

    @Override
    public void prepare(
        Path execRoot,
        ArtifactPathResolver pathResolver,
        @Nullable BulkDeleter bulkDeleter,
        boolean cleanupArchivedArtifacts) {
      // Preserve existing status files so FileSystemUtils.maybeUpdateContent can reuse them.
    }

    @Override
    public ActionResult execute(ActionExecutionContext actionExecutionContext)
        throws ActionExecutionException {
      workspaceStatusExecutions.incrementAndGet();
      if (shouldFailWorkspaceStatus) {
        throw new ActionExecutionException(
            "injected workspace status failure",
            this,
            /* catastrophe= */ false,
            DetailedExitCode.of(
                FailureDetail.newBuilder()
                    .setMessage("injected workspace status failure")
                    .setWorkspaceStatus(
                        WorkspaceStatus.newBuilder().setCode(Code.NON_ZERO_EXIT))
                    .build()));
      }
      try {
        FileSystemUtils.maybeUpdateContent(
            actionExecutionContext.getInputPath(stableStatus), nextStableContent.getBytes(UTF_8));
        FileSystemUtils.maybeUpdateContent(
            actionExecutionContext.getInputPath(volatileStatus),
            nextVolatileContent.getBytes(UTF_8));
      } catch (IOException e) {
        throw new ActionExecutionException(
            e,
            this,
            /* catastrophe= */ true,
            DetailedExitCode.of(
                FailureDetail.newBuilder()
                    .setMessage(e.getMessage())
                    .setWorkspaceStatus(
                        WorkspaceStatus.newBuilder().setCode(Code.CONTENT_UPDATE_IO_EXCEPTION))
                    .build()));
      }
      return ActionResult.EMPTY;
    }

    @Override
    public String getMnemonic() {
      return "TestWorkspaceStatus";
    }

    @Override
    public Artifact getStableStatus() {
      return stableStatus;
    }

    @Override
    public Artifact getVolatileStatus() {
      return volatileStatus;
    }
  }

  @Override
  protected BlazeModule getBuildInfoModule() {
    return new BlazeModule() {
      @Override
      public void workspaceInit(
          BlazeRuntime runtime, BlazeDirectories directories, WorkspaceBuilder builder) {
        builder.setWorkspaceStatusActionFactory(
            new WorkspaceStatusAction.Factory() {
              @Override
              public WorkspaceStatusAction createWorkspaceStatusAction(
                  WorkspaceStatusAction.Environment env) {
                return new ControllableWorkspaceStatusAction(
                    env.createStableArtifact("stable-status.txt"),
                    env.createVolatileArtifact("volatile-status.txt"));
              }

              @Override
              public ImmutableSortedMap<String, String> createDummyWorkspaceStatus(
                  @Nullable WorkspaceInfoFromDiff workspaceInfoFromDiff) {
                return ImmutableSortedMap.of();
              }
            });
      }

      @Override
      public void registerActionContexts(
          ModuleActionContextRegistry.Builder registryBuilder,
          CommandEnvironment env,
          BuildRequest buildRequest) {
        registryBuilder.register(
            WorkspaceStatusAction.Context.class, new DummyWorkspaceStatusActionContext());
      }
    };
  }

  @Before
  public void setUpRules() throws Exception {
    runtimeWrapper.registerSubscriber(recorder);
    write(
        "pkg/defs.bzl",
        """
        def _status_consumer_impl(ctx):
            out = ctx.actions.declare_file(ctx.label.name + ".out")
            inputs = []
            parts = []
            if ctx.attr.use_stable:
                inputs.append(ctx.info_file)
                parts.append("cat " + ctx.info_file.path)
            if ctx.attr.use_volatile:
                inputs.append(ctx.version_file)
                parts.append("cat " + ctx.version_file.path)
            if ctx.file.extra_src != None:
                inputs.append(ctx.file.extra_src)
                parts.append("cat " + ctx.file.extra_src.path)
            ctx.actions.run_shell(
                inputs = inputs,
                outputs = [out],
                command = "(" + "; ".join(parts) + ") > " + out.path,
                mnemonic = ctx.attr.mnemonic_name,
            )
            return DefaultInfo(files = depset([out]))

        status_consumer = rule(
            implementation = _status_consumer_impl,
            attrs = {
                "use_stable": attr.bool(),
                "use_volatile": attr.bool(),
                "extra_src": attr.label(allow_single_file = True),
                "mnemonic_name": attr.string(mandatory = True),
            },
        )
        """);
    write("pkg/extra.txt", "EXTRA v1");
    write(
        "pkg/BUILD",
        """
        load(":defs.bzl", "status_consumer")

        status_consumer(
            name = "stable",
            use_stable = True,
            mnemonic_name = "StableConsumer",
        )

        status_consumer(
            name = "volatile",
            use_volatile = True,
            extra_src = "extra.txt",
            mnemonic_name = "VolatileConsumer",
        )

        status_consumer(
            name = "both",
            use_stable = True,
            use_volatile = True,
            mnemonic_name = "BothConsumer",
        )
        """);
  }

  private Artifact getOnlyOutput(String target) throws Exception {
    return Iterables.getOnlyElement(getArtifacts(target));
  }

  private Version getNodeVersion(SkyKey key) throws InterruptedException {
    InMemoryGraph graph = getSkyframeExecutor().getEvaluator().getInMemoryGraph();
    InMemoryNodeEntry entry = graph.getIfPresent(key);
    assertThat(entry).isNotNull();
    return entry.getVersion();
  }

  private ActionExecutionValue getActionExecutionValue(SkyKey key) throws InterruptedException {
    InMemoryGraph graph = getSkyframeExecutor().getEvaluator().getInMemoryGraph();
    InMemoryNodeEntry entry = graph.getIfPresent(key);
    assertThat(entry).isNotNull();
    return (ActionExecutionValue) entry.getValue();
  }

  @Test
  public void volatileOnlyChangePrunesStableConsumersAndUpdatesVolatileMetadata(
      @TestParameter boolean mergedAnalysisExecution) throws Exception {
    addOptions(
        "--experimental_merged_skyframe_analysis_execution=" + mergedAnalysisExecution, "--stamp");

    // Build 1: initial build requesting stable, volatile, and both consumers.
    buildTarget("//pkg:stable", "//pkg:volatile", "//pkg:both");
    assertThat(workspaceStatusExecutions.get()).isEqualTo(1);
    assertThat(recorder.executedMnemonics)
        .containsExactly(
            "TestWorkspaceStatus", "StableConsumer", "VolatileConsumer", "BothConsumer");
    assertThat(recorder.cachedMnemonics).isEmpty();
    assertThat(readContentAsLatin1String(getOnlyOutput("//pkg:stable")))
        .isEqualTo("STABLE_REV rev1\n");
    assertThat(readContentAsLatin1String(getOnlyOutput("//pkg:volatile")))
        .isEqualTo("BUILD_TIMESTAMP 100\nEXTRA v1\n");
    assertThat(readContentAsLatin1String(getOnlyOutput("//pkg:both")))
        .isEqualTo("STABLE_REV rev1\nBUILD_TIMESTAMP 100\n");

    Version execVersion1 = getNodeVersion(WorkspaceStatusValue.EXECUTION_KEY);
    Version stableVersion1 = getNodeVersion(WorkspaceStatusValue.STABLE_ACTION_LOOKUP_DATA);
    Version volatileVersion1 = getNodeVersion(WorkspaceStatusValue.VOLATILE_ACTION_LOOKUP_DATA);
    ActionExecutionValue stableProj1 =
        getActionExecutionValue(WorkspaceStatusValue.STABLE_ACTION_LOOKUP_DATA);
    ActionExecutionValue volatileProj1 =
        getActionExecutionValue(WorkspaceStatusValue.VOLATILE_ACTION_LOOKUP_DATA);
    assertThat(stableProj1.getAllFileValues()).hasSize(1);
    assertThat(volatileProj1.getAllFileValues()).hasSize(1);
    FileArtifactValue volatileFav1 = volatileProj1.getAllFileValues().values().iterator().next();

    // Build 2: unchanged stable + volatile change-prunes EXECUTION_KEY and every consumer.
    recorder.clear();
    buildTarget("//pkg:stable", "//pkg:volatile", "//pkg:both");
    assertThat(workspaceStatusExecutions.get()).isEqualTo(2);
    assertThat(recorder.executedMnemonics).containsExactly("TestWorkspaceStatus");
    assertThat(recorder.cachedMnemonics).isEmpty();
    assertThat(getNodeVersion(WorkspaceStatusValue.EXECUTION_KEY)).isEqualTo(execVersion1);
    assertThat(getNodeVersion(WorkspaceStatusValue.STABLE_ACTION_LOOKUP_DATA))
        .isEqualTo(stableVersion1);
    assertThat(getNodeVersion(WorkspaceStatusValue.VOLATILE_ACTION_LOOKUP_DATA))
        .isEqualTo(volatileVersion1);

    // Build 3: volatile-only change executes WorkspaceStatusAction once, change-prunes
    // STABLE_ACTION_LOOKUP_DATA so StableConsumer is NOT dirtied or re-evaluated at all, while
    // VOLATILE_ACTION_LOOKUP_DATA updates its FileArtifactValue digest and size.
    nextVolatileContent = "BUILD_TIMESTAMP 200000\n";
    recorder.clear();
    buildTarget("//pkg:stable", "//pkg:volatile", "//pkg:both");
    assertThat(workspaceStatusExecutions.get()).isEqualTo(3);
    assertThat(recorder.executedMnemonics).containsExactly("TestWorkspaceStatus");
    assertThat(recorder.cachedMnemonics).doesNotContain("StableConsumer");
    assertThat(recorder.cachedMnemonics).containsAtLeast("VolatileConsumer", "BothConsumer");

    Version execVersion3 = getNodeVersion(WorkspaceStatusValue.EXECUTION_KEY);
    Version stableVersion3 = getNodeVersion(WorkspaceStatusValue.STABLE_ACTION_LOOKUP_DATA);
    Version volatileVersion3 = getNodeVersion(WorkspaceStatusValue.VOLATILE_ACTION_LOOKUP_DATA);
    assertThat(execVersion3).isNotEqualTo(execVersion1);
    assertThat(stableVersion3).isEqualTo(stableVersion1);
    assertThat(volatileVersion3).isNotEqualTo(volatileVersion1);

    FileArtifactValue volatileFav3 =
        getActionExecutionValue(WorkspaceStatusValue.VOLATILE_ACTION_LOOKUP_DATA)
            .getAllFileValues()
            .values()
            .iterator()
            .next();
    assertThat(volatileFav3.getSize()).isEqualTo(nextVolatileContent.length());
    assertThat(volatileFav3.getDigest()).isNotEqualTo(volatileFav1.getDigest());

    // Build 4: when a volatile consumer re-executes (due to a non-status input change), it sees
    // the updated volatile-status.txt content from Build 3.
    write("pkg/extra.txt", "EXTRA v2");
    recorder.clear();
    buildTarget("//pkg:volatile");
    assertThat(workspaceStatusExecutions.get()).isEqualTo(4);
    assertThat(recorder.executedMnemonics)
        .containsExactly("TestWorkspaceStatus", "VolatileConsumer");
    assertThat(readContentAsLatin1String(getOnlyOutput("//pkg:volatile")))
        .isEqualTo("BUILD_TIMESTAMP 200000\nEXTRA v2\n");

    // Build 5: stable-only change updates STABLE_ACTION_LOOKUP_DATA, re-executes stable and both
    // consumers, and change-prunes VOLATILE_ACTION_LOOKUP_DATA so VolatileConsumer is untouched.
    nextStableContent = "STABLE_REV rev2-longer\n";
    recorder.clear();
    buildTarget("//pkg:stable", "//pkg:volatile", "//pkg:both");
    assertThat(workspaceStatusExecutions.get()).isEqualTo(5);
    assertThat(recorder.executedMnemonics)
        .containsExactly("TestWorkspaceStatus", "StableConsumer", "BothConsumer");
    assertThat(recorder.cachedMnemonics).doesNotContain("VolatileConsumer");
    assertThat(getNodeVersion(WorkspaceStatusValue.STABLE_ACTION_LOOKUP_DATA))
        .isNotEqualTo(stableVersion3);
    assertThat(getNodeVersion(WorkspaceStatusValue.VOLATILE_ACTION_LOOKUP_DATA))
        .isEqualTo(volatileVersion3);
    assertThat(readContentAsLatin1String(getOnlyOutput("//pkg:stable")))
        .isEqualTo("STABLE_REV rev2-longer\n");
    assertThat(readContentAsLatin1String(getOnlyOutput("//pkg:both")))
        .isEqualTo("STABLE_REV rev2-longer\nBUILD_TIMESTAMP 200000\n");
  }

  @Test
  public void workspaceStatusFailurePropagatesCleanlyAndExecutesOnce(
      @TestParameter boolean keepGoing) throws Exception {
    addOptions("--keep_going=" + keepGoing, "--stamp");
    shouldFailWorkspaceStatus = true;

    assertThrows(
        BuildFailedException.class,
        () -> buildTarget("//pkg:stable", "//pkg:volatile", "//pkg:both"));
    assertThat(workspaceStatusExecutions.get()).isEqualTo(1);
    events.assertContainsError("injected workspace status failure");

    // Recovery on the next build succeeds and executes WorkspaceStatusAction once.
    shouldFailWorkspaceStatus = false;
    recorder.clear();
    buildTarget("//pkg:stable", "//pkg:volatile", "//pkg:both");
    assertThat(workspaceStatusExecutions.get()).isEqualTo(2);
    assertThat(recorder.executedMnemonics)
        .containsExactly(
            "TestWorkspaceStatus", "StableConsumer", "VolatileConsumer", "BothConsumer");
  }
}
