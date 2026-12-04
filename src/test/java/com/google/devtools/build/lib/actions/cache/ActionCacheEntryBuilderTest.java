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
package com.google.devtools.build.lib.actions.cache;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.util.ActionsTestUtil;
import com.google.devtools.build.lib.testutil.Scratch;
import com.google.devtools.build.lib.vfs.OutputPermissions;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Unit tests for {@link ActionCache.Entry.Builder}. */
@RunWith(JUnit4.class)
public final class ActionCacheEntryBuilderTest {

  private ArtifactRoot artifactRoot;

  @Before
  public void setUp() throws Exception {
    Scratch scratch = new Scratch();
    artifactRoot =
        ArtifactRoot.asDerivedRoot(
            scratch.resolve("/output"), ArtifactRoot.RootType.OUTPUT, "out");
  }

  @Test
  public void presizedBuilderAndReserveInputFiles_matchDefaultBuilder() {
    ImmutableMap<String, String> clientEnv =
        ImmutableMap.of("PATH", "/usr/bin", "LANG", "C.UTF-8", "CC", "clang");
    Artifact out1 = ActionsTestUtil.createArtifact(artifactRoot, "out/a.o");
    Artifact out2 = ActionsTestUtil.createArtifact(artifactRoot, "out/b.o");
    Artifact in1 = ActionsTestUtil.createArtifact(artifactRoot, "in/f1.cc");
    Artifact in2 = ActionsTestUtil.createArtifact(artifactRoot, "in/f2.h");
    Artifact in3 = ActionsTestUtil.createArtifact(artifactRoot, "in/f3.h");
    FileArtifactValue metaOut1 =
        FileArtifactValue.createForNormalFile(new byte[] {1, 2, 3, 4}, null, 100);
    FileArtifactValue metaOut2 =
        FileArtifactValue.createForNormalFile(new byte[] {5, 6, 7, 8}, null, 200);
    FileArtifactValue metaIn1 =
        FileArtifactValue.createForNormalFile(new byte[] {9, 10, 11, 12}, null, 300);
    FileArtifactValue metaIn2 =
        FileArtifactValue.createForNormalFile(new byte[] {13, 14, 15, 16}, null, 400);
    FileArtifactValue metaIn3 =
        FileArtifactValue.createForNormalFile(new byte[] {17, 18, 19, 20}, null, 500);

    ActionCache.Entry defaultEntry =
        new ActionCache.Entry.Builder(
                "action-key",
                /* discoversInputs= */ false,
                clientEnv,
                "salt",
                OutputPermissions.READONLY,
                /* useArchivedTreeArtifacts= */ false)
            .addOutputFile(out1, metaOut1, /* saveFileMetadata= */ true)
            .addOutputFile(out2, metaOut2, /* saveFileMetadata= */ true)
            .addInputFile(in1, metaIn1)
            .addInputFile(in2, metaIn2)
            .addInputFile(in3, metaIn3)
            .build();

    ActionCache.Entry presizedEntry =
        new ActionCache.Entry.Builder(
                "action-key",
                /* discoversInputs= */ false,
                clientEnv,
                "salt",
                OutputPermissions.READONLY,
                /* useArchivedTreeArtifacts= */ false,
                /* expectedOutputCount= */ 2)
            .addOutputFile(out1, metaOut1, /* saveFileMetadata= */ true)
            .addOutputFile(out2, metaOut2, /* saveFileMetadata= */ true)
            .reserveInputFiles(3)
            .addInputFile(in1, metaIn1)
            .addInputFile(in2, metaIn2)
            .addInputFile(in3, metaIn3)
            .build();

    assertThat(presizedEntry.getDigest()).isEqualTo(defaultEntry.getDigest());
    assertThat(presizedEntry.getOutputFile(out1)).isEqualTo(defaultEntry.getOutputFile(out1));
    assertThat(presizedEntry.getOutputFile(out2)).isEqualTo(defaultEntry.getOutputFile(out2));

    ActionCache.Entry.Builder alreadyDigested =
        new ActionCache.Entry.Builder(
                "k",
                /* discoversInputs= */ false,
                ImmutableMap.of(),
                "",
                OutputPermissions.READONLY,
                /* useArchivedTreeArtifacts= */ false)
            .setInputDigest(new byte[] {1, 2, 3, 4});
    assertThrows(IllegalStateException.class, () -> alreadyDigested.reserveInputFiles(4));
  }
}
