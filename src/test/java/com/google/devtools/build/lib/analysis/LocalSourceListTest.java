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
package com.google.devtools.build.lib.analysis;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterables;
import com.google.common.eventbus.EventBus;
import com.google.devtools.build.lib.analysis.util.BuildViewTestCase;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.SourceFileGroup;
import com.google.devtools.build.skyframe.SkyKey;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for sharing identical source lists across consumers. */
@RunWith(JUnit4.class)
public final class LocalSourceListTest extends BuildViewTestCase {
  private Iterable<SkyKey> directDeps(SkyKey key) throws InterruptedException {
    return getSkyframeExecutor()
        .getEvaluator()
        .getExistingEntryAtCurrentlyEvaluatingVersion(key)
        .getDirectDeps();
  }

  @Test
  public void mixedListPreservesTargetIdentityAndDependencyOrder() throws Exception {
    scratch.file(
        "p/check.bzl",
        """
        def _impl(ctx):
            actual = [dep.label.name for dep in ctx.attr.srcs]
            sources = ["%d.src" % i for i in range(100)]
            if actual != sources[:50] + ["generated"] + sources[50:]:
                fail("unexpected order", actual)
            if ctx.attr.srcs[49] != ctx.attr.one:
                fail("batched and individual lookups returned different Targets")
        check = rule(implementation = _impl, attrs = {
            "srcs": attr.label_list(allow_files = True),
            "one": attr.label(allow_single_file = True),
        })
        """);
    scratch.file(
        "p/BUILD",
        """
        load(":check.bzl", "check")
        sources = ["%d.src" % i for i in range(100)]
        genrule(name = "gen", outs = ["generated"], cmd = "echo gen > $@")
        inputs = sources[:50] + ["generated"] + sources[50:]
        check(name = "a", srcs = inputs, one = "49.src")
        check(name = "b", srcs = inputs, one = "49.src")
        """);
    var expected = ImmutableList.<ConfiguredTargetKey>builder();
    for (int i = 0; i < 100; i++) {
      scratch.file("p/" + i + ".src");
      expected.add(
          ConfiguredTargetKey.builder()
              .setLabel(Label.parseCanonical("//p:" + i + ".src"))
              .build());
    }
    useConfiguration("--trim_configured_targets");
    var a = getConfiguredTarget("//p:a").getLookupKey();
    var b = getConfiguredTarget("//p:b").getLookupKey();
    var generated = getConfiguredTarget("//p:generated").getLookupKey();
    var files = expected.build();
    var groups = ImmutableList.copyOf(Iterables.filter(directDeps(a), SourceFileGroup.Key.class));
    assertThat(groups).hasSize(2);
    for (var parent : ImmutableList.of(a, b)) {
      assertThat(directDeps(parent))
          .containsAtLeast(groups.get(0), generated, groups.get(1))
          .inOrder();
      assertThat(directDeps(parent)).contains(files.get(49));
      assertThat(directDeps(parent)).doesNotContain(files.get(1));
    }
    assertThat(directDeps(groups.get(0))).containsExactlyElementsIn(files.subList(0, 50)).inOrder();
    assertThat(directDeps(groups.get(1)))
        .containsExactlyElementsIn(files.subList(50, 100))
        .inOrder();

    useConfiguration("--trim_configured_targets", "--trim_configured_targets_exempt_rules=check");
    var exempt = directDeps(getConfiguredTarget("//p:a").getLookupKey());
    assertThat(exempt).containsAtLeastElementsIn(files);
    assertThat(Iterables.filter(exempt, SourceFileGroup.Key.class)).isEmpty();
  }

  @Test
  public void invalidSourceVisibilityReportsTheOffendingLabel() throws Exception {
    checkVisibilityFailure(/* keepGoing= */ false);
  }

  @Test
  public void invalidSourceVisibilityReportsTheOffendingLabelWithKeepGoing() throws Exception {
    checkVisibilityFailure(/* keepGoing= */ true);
  }

  private void checkVisibilityFailure(boolean keepGoing) throws Exception {
    scratch.file("permissions/BUILD", "filegroup(name = 'invalid')");
    for (int i = 0; i < 100; i++) {
      scratch.file("p/" + i + ".src");
    }
    scratch.file(
        "p/BUILD",
        "exports_files(['5.src'], visibility = ['//permissions:invalid'])",
        "filegroup(name = 'consumer', srcs = glob(['*.src']))");
    useConfiguration("--trim_configured_targets");
    reporter.removeHandler(failFastHandler);
    var labels = ImmutableList.of("//p:consumer");
    var bus = new EventBus();
    if (keepGoing) {
      assertThat(update(labels, true, 1, true, bus).hasError()).isTrue();
    } else {
      var failure =
          assertThrows(
              ViewCreationFailedException.class, () -> update(labels, false, 1, true, bus));
      assertThat(failure).hasMessageThat().endsWith("build aborted: Analysis failed");
    }
    assertContainsEvent(
        "p/BUILD:1:14: Label '//permissions:invalid' does not refer to a package group.");
  }
}
