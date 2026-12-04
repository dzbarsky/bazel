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
package com.google.devtools.build.lib.bazel;

import static com.google.common.truth.Truth.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.actions.ActionExecutionContext;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.ArtifactPathResolver;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.ArtifactRoot.RootType;
import com.google.devtools.build.lib.actions.util.ActionsTestUtil;
import com.google.devtools.build.lib.analysis.WorkspaceStatusAction;
import com.google.devtools.build.lib.bazel.BazelWorkspaceStatusModule.BazelWorkspaceStatusAction;
import com.google.devtools.build.lib.events.NullEventHandler;
import com.google.devtools.build.lib.shell.Command;
import com.google.devtools.build.lib.testutil.ManualClock;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileStatus;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.common.options.Options;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Unit tests for {@link BazelWorkspaceStatusModule}. */
@RunWith(JUnit4.class)
public class BazelWorkspaceStatusModuleTest {

  private static Map<String, String> parse(String input) {
    return BazelWorkspaceStatusAction.parseWorkspaceStatus(input);
  }

  @Test
  public void parseWorkspaceStatus_normalKeyValue() {
    assertThat(parse("KEY value\n")).containsExactly("KEY", "value");
  }

  @Test
  public void parseWorkspaceStatus_keyOnly_noSpace() {
    assertThat(parse("KEY_ONLY\n")).containsExactly("KEY_ONLY", "");
  }

  @Test
  public void parseWorkspaceStatus_keyWithTrailingSpace() {
    assertThat(parse("KEY_WITH_SPACE \n")).containsExactly("KEY_WITH_SPACE", "");
  }

  @Test
  public void parseWorkspaceStatus_keyValueAtEof_noTrailingNewline() {
    assertThat(parse("KEY value")).containsExactly("KEY", "value");
  }

  @Test
  public void parseWorkspaceStatus_keyOnlyAtEof_noTrailingNewline() {
    assertThat(parse("KEY_ONLY")).containsExactly("KEY_ONLY", "");
  }

  @Test
  public void parseWorkspaceStatus_keyWithSpaceAtEof_noTrailingNewline() {
    assertThat(parse("KEY ")).containsExactly("KEY", "");
  }

  @Test
  public void parseWorkspaceStatus_multipleKeys() {
    assertThat(parse("STABLE_KEY stable_val\nVOLATILE_KEY volatile_val\n"))
        .containsExactly("STABLE_KEY", "stable_val", "VOLATILE_KEY", "volatile_val");
  }

  @Test
  public void parseWorkspaceStatus_mixedKeyOnlyAndKeyValue() {
    assertThat(parse("KEY_ONLY\nKEY value\n")).containsExactly("KEY_ONLY", "", "KEY", "value");
  }

  @Test
  public void parseWorkspaceStatus_mixedKeyValueAndKeyOnly() {
    assertThat(parse("\n\nKEY value\nKEY_ONLY\n")).containsExactly("KEY", "value", "KEY_ONLY", "");
  }

  @Test
  public void parseWorkspaceStatus_emptyLinesSkipped() {
    assertThat(parse("KEY value\n\nOTHER other\n"))
        .containsExactly("KEY", "value", "OTHER", "other");
  }

  @Test
  public void parseWorkspaceStatus_emptyInput() {
    assertThat(parse("")).isEmpty();
  }

  @Test
  public void parseWorkspaceStatus_valueWithSpaces() {
    assertThat(parse("KEY value with spaces\n")).containsExactly("KEY", "value with spaces");
  }

  @Test
  public void parseWorkspaceStatus_valueTrimsTrailingWhitespace() {
    assertThat(parse("KEY value \n")).containsExactly("KEY", "value");
  }

  @Test
  public void parseWorkspaceStatus_crlf_keyValue() {
    assertThat(parse("KEY value\r\n")).containsExactly("KEY", "value");
  }

  @Test
  public void parseWorkspaceStatus_crlf_keyOnly() {
    assertThat(parse("KEY_ONLY\r\n")).containsExactly("KEY_ONLY", "");
  }

  @Test
  public void parseWorkspaceStatus_crlf_emptyLinesSkipped() {
    assertThat(parse("KEY value\r\n\r\nOTHER other\r\n"))
        .containsExactly("KEY", "value", "OTHER", "other");
  }

  @Test
  public void parseWorkspaceStatus_crlf_mixed() {
    assertThat(parse("KEY_ONLY\r\nKEY value\r\n")).containsExactly("KEY_ONLY", "", "KEY", "value");
  }

  @Test
  public void prepareAndExecute_preservesVolatileStatusInodeAndMtimeWhenUnchanged()
      throws Exception {
    ManualClock clock = new ManualClock();
    clock.advanceMillis(1_000_000L);
    FileSystem fs = new InMemoryFileSystem(clock, DigestHashFunction.SHA256);
    Path execRoot = fs.getPath("/execroot");
    ArtifactRoot outRoot = ArtifactRoot.asDerivedRoot(execRoot, RootType.OUTPUT, "bazel-out");
    outRoot.getRoot().asPath().createDirectoryAndParents();

    Artifact stableStatus =
        ActionsTestUtil.createArtifactWithRootRelativePath(
            outRoot, PathFragment.create("stable-status.txt"));
    Artifact volatileStatus =
        ActionsTestUtil.createArtifactWithRootRelativePath(
            outRoot, PathFragment.create("volatile-status.txt"));
    BazelWorkspaceStatusAction action =
        new BazelWorkspaceStatusAction(stableStatus, volatileStatus, "testuser", "testhost");

    // Build 1 with pinned SOURCE_DATE_EPOCH=1000.
    action.prepare(
        execRoot,
        ArtifactPathResolver.IDENTITY,
        /* bulkDeleter= */ null,
        /* cleanupArchivedArtifacts= */ false);
    action.execute(createExecutionContext(stableStatus, volatileStatus, "1000"));

    FileStatus stableStat1 = stableStatus.getPath().stat();
    long stableNodeId1 = stableStat1.getNodeId();
    long stableMtime1 = stableStat1.getLastModifiedTimeNanos();
    FileStatus volatileStat1 = volatileStatus.getPath().stat();
    long volatileNodeId1 = volatileStat1.getNodeId();
    long volatileMtime1 = volatileStat1.getLastModifiedTimeNanos();
    assertThat(FileSystemUtils.readContent(volatileStatus.getPath(), StandardCharsets.UTF_8))
        .contains("BUILD_TIMESTAMP 1000");

    // Build 2 with identical SOURCE_DATE_EPOCH=1000 after advancing the filesystem clock.
    clock.advanceMillis(5_000L);
    action.prepare(
        execRoot,
        ArtifactPathResolver.IDENTITY,
        /* bulkDeleter= */ null,
        /* cleanupArchivedArtifacts= */ false);
    assertThat(volatileStatus.getPath().exists()).isTrue();
    assertThat(stableStatus.getPath().exists()).isTrue();

    action.execute(createExecutionContext(stableStatus, volatileStatus, "1000"));

    FileStatus stableStat2 = stableStatus.getPath().stat();
    FileStatus volatileStat2 = volatileStatus.getPath().stat();
    assertThat(stableStat2.getNodeId()).isEqualTo(stableNodeId1);
    assertThat(stableStat2.getLastModifiedTimeNanos()).isEqualTo(stableMtime1);
    assertThat(volatileStat2.getNodeId()).isEqualTo(volatileNodeId1);
    assertThat(volatileStat2.getLastModifiedTimeNanos()).isEqualTo(volatileMtime1);

    // Build 3 with changed SOURCE_DATE_EPOCH=2000 updates volatile-status.txt while preserving
    // stable-status.txt.
    clock.advanceMillis(5_000L);
    action.prepare(
        execRoot,
        ArtifactPathResolver.IDENTITY,
        /* bulkDeleter= */ null,
        /* cleanupArchivedArtifacts= */ false);
    action.execute(createExecutionContext(stableStatus, volatileStatus, "2000"));

    FileStatus stableStat3 = stableStatus.getPath().stat();
    FileStatus volatileStat3 = volatileStatus.getPath().stat();
    assertThat(stableStat3.getNodeId()).isEqualTo(stableNodeId1);
    assertThat(stableStat3.getLastModifiedTimeNanos()).isEqualTo(stableMtime1);
    assertThat(volatileStat3.getLastModifiedTimeNanos()).isGreaterThan(volatileMtime1);
    assertThat(FileSystemUtils.readContent(volatileStatus.getPath(), StandardCharsets.UTF_8))
        .contains("BUILD_TIMESTAMP 2000");
  }

  private static ActionExecutionContext createExecutionContext(
      Artifact stableStatus, Artifact volatileStatus, String sourceDateEpoch) {
    WorkspaceStatusAction.Options options =
        Options.getDefaults(WorkspaceStatusAction.Options.class);
    WorkspaceStatusAction.Context wsContext =
        new WorkspaceStatusAction.Context() {
          @Override
          public WorkspaceStatusAction.Options getOptions() {
            return options;
          }

          @Override
          public ImmutableMap<String, String> getClientEnv() {
            return ImmutableMap.of("SOURCE_DATE_EPOCH", sourceDateEpoch);
          }

          @Override
          public Command getCommand() {
            return null;
          }
        };
    ActionExecutionContext ctx = mock(ActionExecutionContext.class);
    when(ctx.getContext(WorkspaceStatusAction.Context.class)).thenReturn(wsContext);
    when(ctx.getEventHandler()).thenReturn(NullEventHandler.INSTANCE);
    when(ctx.getInputPath(stableStatus)).thenReturn(stableStatus.getPath());
    when(ctx.getInputPath(volatileStatus)).thenReturn(volatileStatus.getPath());
    return ctx;
  }
}
