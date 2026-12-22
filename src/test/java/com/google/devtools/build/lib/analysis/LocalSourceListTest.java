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
import com.google.devtools.build.lib.analysis.util.AnalysisTestCase;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.packages.Package;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.SourceFileGroup;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Tests for sharing identical source lists across consumers. */
@RunWith(TestParameterInjector.class)
public final class LocalSourceListTest extends AnalysisTestCase {
  @Override
  protected boolean allowExternalRepositories() {
    return true;
  }

  private Iterable<SkyKey> directDeps(SkyKey key) throws InterruptedException {
    return skyframeExecutor
        .getEvaluator()
        .getExistingEntryAtCurrentlyEvaluatingVersion(key)
        .getDirectDeps();
  }

  @Test
  public void mixedListPreservesTargetIdentityAndDependencyOrder(
      @TestParameter({"--trim_configured_targets", "--experimental_share_source_lists"})
          String option)
      throws Exception {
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
    useConfiguration(option);
    update("//p:a", "//p:b");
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

    useConfiguration(option, "--trim_configured_targets_exempt_rules=check");
    update("//p:a");
    var exempt = directDeps(getConfiguredTarget("//p:a").getLookupKey());
    assertThat(exempt).containsAtLeastElementsIn(files);
    assertThat(Iterables.filter(exempt, SourceFileGroup.Key.class)).isEmpty();
  }

  @Test
  public void commandOptionOnlyChangesEdgesOnReanalysis() throws Exception {
    // Both configurations of :lib contribute to the manifest's transitive packages.
    // Ordering them by configuration checksum can change the manifest action's fingerprint.
    scratch.file(
        "app/defs.bzl",
        """
        _mode = "//command_line_option:compilation_mode"
        _split = transition(
            implementation = lambda settings, attr: [{_mode: "opt"}, {_mode: "dbg"}],
            inputs = [], outputs = [_mode],
        )
        def _impl(ctx):
            ctx.actions.write(ctx.outputs.executable, "ok", is_executable = True)
            return [DefaultInfo(executable = ctx.outputs.executable)]
        app = rule(implementation = _impl, executable = True, attrs = {
            "lib": attr.label(cfg = _split),
            "srcs": attr.label_list(allow_files = True),
        })
        """);
    scratch.file(
        "app/BUILD",
        """
        load(":defs.bzl", "app")
        config_setting(name = "opt", values = {"compilation_mode": "opt"})
        filegroup(name = "lib", srcs = select({
            ":opt": ["//one"],
            "//conditions:default": ["//two", "//three"],
        }))
        app(name = "app", lib = ":lib", srcs = glob(["*.txt"]))
        """);
    for (String leaf : ImmutableList.of("one", "two", "three")) {
      scratch.file(leaf + "/BUILD", "filegroup(name = '" + leaf + "')");
    }
    for (int i = 0; i < 16; i++) {
      scratch.file("app/" + i + ".txt");
    }

    useConfiguration("--noexperimental_share_source_lists");
    var direct = analyzeApp();
    assertThat(sourceGroups(direct)).isEmpty();
    var packages = packagesOf(direct);
    var manifestKey = manifestKey(direct);

    useConfiguration("--experimental_share_source_lists");
    assertThat(analyzeApp()).isSameInstanceAs(direct);

    scratch.appendFile("app/BUILD", "filegroup(name = 'another')");
    var grouped = analyzeApp();
    assertThat(sourceGroups(grouped)).hasSize(1);
    assertThat(grouped.getLookupKey()).isEqualTo(direct.getLookupKey());
    assertThat(packagesOf(grouped)).containsExactlyElementsIn(packages).inOrder();
    assertThat(manifestKey(grouped)).isEqualTo(manifestKey);

    useConfiguration("--noexperimental_share_source_lists");
    assertThat(analyzeApp()).isSameInstanceAs(grouped);
    scratch.appendFile("app/BUILD", "filegroup(name = 'last')");
    assertThat(sourceGroups(analyzeApp())).isEmpty();
  }

  private ConfiguredTarget analyzeApp() throws Exception {
    return Iterables.getOnlyElement(update("//app").getTargetsToBuild());
  }

  private Iterable<SourceFileGroup.Key> sourceGroups(ConfiguredTarget target)
      throws InterruptedException {
    return Iterables.filter(directDeps(target.getLookupKey()), SourceFileGroup.Key.class);
  }

  private ImmutableList<Package.Metadata> packagesOf(ConfiguredTarget target)
      throws InterruptedException {
    var value =
        (ConfiguredObjectValue)
            skyframeExecutor.getEvaluator().getExistingValue(target.getLookupKey());
    return value.getTransitivePackages().toList();
  }

  private String manifestKey(ConfiguredTarget target) throws Exception {
    var runfiles = target.getProvider(FilesToRunProvider.class).getRunfilesSupport();
    return getGeneratingAction(runfiles.getRepoMappingManifest())
        .getKey(actionKeyContext, /* inputMetadataProvider= */ null);
  }

  @Test
  public void invalidSourceVisibilityReportsTheOffendingLabel(@TestParameter boolean keepGoing)
      throws Exception {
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
    if (keepGoing) {
      assertThat(update(defaultFlags().with(Flag.KEEP_GOING), "//p:consumer").hasError()).isTrue();
    } else {
      var failure = assertThrows(ViewCreationFailedException.class, () -> update("//p:consumer"));
      assertThat(failure).hasMessageThat().endsWith("build aborted: Analysis failed");
    }
    assertContainsEvent(
        "p/BUILD:1:14: Label '//permissions:invalid' does not refer to a package group.");
  }
}
