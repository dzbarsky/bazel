// Copyright 2024 The Bazel Authors. All rights reserved.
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

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.util.concurrent.Futures.getUnchecked;
import static com.google.common.util.concurrent.Futures.immediateFuture;
import static com.google.devtools.build.lib.cmdline.Label.parseCanonicalUnchecked;
import static java.util.concurrent.ForkJoinPool.commonPool;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterables;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.ActionLookupKey;
import com.google.devtools.build.lib.actions.Artifact.TreeArtifact;
import com.google.devtools.build.lib.actions.FileStateValue;
import com.google.devtools.build.lib.analysis.AnalysisProtosV2.ActionGraphContainer;
import com.google.devtools.build.lib.analysis.BlazeDirectories;
import com.google.devtools.build.lib.analysis.ConfiguredObjectValue;
import com.google.devtools.build.lib.analysis.ConfiguredTarget;
import com.google.devtools.build.lib.analysis.FilesToRunProvider;
import com.google.devtools.build.lib.analysis.RunfilesProvider;
import com.google.devtools.build.lib.concurrent.safeexecutor.SafeExecutor;
import com.google.devtools.build.lib.concurrent.safeexecutor.SafeExecutorOwner;
import com.google.devtools.build.lib.packages.Package;
import com.google.devtools.build.lib.runtime.BlazeRuntime;
import com.google.devtools.build.lib.runtime.CommandEnvironment;
import com.google.devtools.build.lib.runtime.MemoryPressureEvent;
import com.google.devtools.build.lib.runtime.MemoryPressureOptions;
import com.google.devtools.build.lib.runtime.WorkspaceBuilder;
import com.google.devtools.build.lib.skyframe.AspectKeyCreator.AspectKey;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.HighWaterMarkLimiter;
import com.google.devtools.build.lib.skyframe.WorkspaceStatusValue;
import com.google.devtools.build.lib.skyframe.serialization.DeserializedSkyValue;
import com.google.devtools.build.lib.skyframe.serialization.FingerprintValueService;
import com.google.devtools.build.lib.skyframe.serialization.FingerprintValueStore;
import com.google.devtools.build.lib.skyframe.serialization.InMemoryFingerprintValueStore;
import com.google.devtools.build.lib.skyframe.serialization.KeyBytesProvider;
import com.google.devtools.build.lib.skyframe.serialization.PackedFingerprint;
import com.google.devtools.build.lib.skyframe.serialization.SerializationModule;
import com.google.devtools.build.lib.skyframe.serialization.StringKey;
import com.google.devtools.build.lib.skyframe.serialization.WriteStatus;
import com.google.devtools.build.lib.skyframe.serialization.WriteStatuses;
import com.google.devtools.build.lib.skyframe.serialization.analysis.FileDependencyDeserializer.FutureNestedDependencies;
import com.google.devtools.build.lib.skyframe.serialization.analysis.NestedMatchResultTypes.FutureNestedMatchResult;
import com.google.devtools.build.lib.skyframe.serialization.analysis.NestedMatchResultTypes.NestedMatchResult;
import com.google.devtools.build.lib.skyframe.serialization.analysis.proto.MissReason;
import com.google.devtools.build.lib.skyframe.serialization.proto.DataType;
import com.google.devtools.build.lib.util.AbruptExitException;
import com.google.devtools.build.lib.versioning.LongVersionGetter;
import com.google.devtools.build.lib.vfs.SyscallCache;
import com.google.devtools.build.skyframe.NotifyingHelper;
import com.google.devtools.common.options.Options;
import com.google.protobuf.ByteString;
import com.google.protobuf.CodedInputStream;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import com.google.testing.junit.testparameterinjector.TestParameters;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(TestParameterInjector.class)
public final class BazelSkycacheIntegrationTest extends SkycacheIntegrationTestBase {
  private boolean allowExternalRepositories = true;
  private final LongVersionGetter versionGetter = mock(LongVersionGetter.class);
  private final FailingFingerprintValueStore failingStore = new FailingFingerprintValueStore();

  private static class FailingFingerprintValueStore implements FingerprintValueStore {
    private final FingerprintValueStore delegate = new InMemoryFingerprintValueStore();
    private final Map<ByteString, byte[]> entries = new ConcurrentHashMap<>();
    private ImmutableList<String> changedFiles = ImmutableList.of();
    private final AtomicBoolean shouldFail = new AtomicBoolean();
    private final AtomicInteger failCounter = new AtomicInteger();
    private final AtomicReference<KeyBytesProvider> lastFailedKey = new AtomicReference<>();

    private FailingFingerprintValueStore() {
      // The serializer omits filesystem roots because they are constant.
      assertThat(getUnchecked(delegate.put(new StringKey(":"), new byte[0]))).isTrue();
    }

    private void failNextPut() {
      shouldFail.set(true);
    }

    private int getFailCounter() {
      return failCounter.get();
    }

    private KeyBytesProvider getFailedKey() {
      return lastFailedKey.get();
    }

    @Override
    public WriteStatus put(KeyBytesProvider fingerprint, byte[] serializedBytes) {
      if (shouldFail.getAndSet(false)) {
        failCounter.getAndIncrement();
        lastFailedKey.set(fingerprint);
        return WriteStatuses.immediateFailedWriteStatus(
            new IOException("Simulated write failure for " + fingerprint));
      }
      entries.put(ByteString.copyFrom(fingerprint.toBytes()), serializedBytes);
      return delegate.put(fingerprint, serializedBytes);
    }

    @Override
    public ListenableFuture<byte[]> get(KeyBytesProvider fingerprint) throws IOException {
      return delegate.get(fingerprint);
    }
  }

  private class ModuleWithOverrides extends SerializationModule {
    @Override
    public void workspaceInit(
        BlazeRuntime runtime, BlazeDirectories directories, WorkspaceBuilder builder) {
      super.workspaceInit(runtime, directories, builder);
      builder.allowExternalRepositories(allowExternalRepositories);
    }

    @Override
    public void commandStart(CommandEnvironment env) {
      env.setVersionGetter(versionGetter);
    }

    @Override
    protected RemoteAnalysisCachingServicesSupplier getAnalysisCachingServicesSupplier(
        BlazeRuntime runtime) {
      return new TestServicesSupplier(failingStore);
    }
  }

  private static class TestServicesSupplier implements RemoteAnalysisCachingServicesSupplier {
    private final ListenableFuture<FingerprintValueStore> fingerprintValueStore;
    private final RemoteAnalysisCacheClient client = mock(RemoteAnalysisCacheClient.class);

    /** This is safe and does not leak because the underlying commonPool is never shut down. */
    private final SafeExecutorOwner commandExecutor = new SafeExecutorOwner(commonPool());

    private TestServicesSupplier(FailingFingerprintValueStore failingStore) {
      this.fingerprintValueStore = immediateFuture(failingStore);
      when(client.getStats()).thenReturn(RemoteAnalysisCacheClient.EMPTY_STATS);
      when(client.lookup(any()))
          .thenAnswer(
              invocation -> {
                ByteString key = invocation.getArgument(0);
                byte[] entry = failingStore.entries.get(key);
                if (entry == null) {
                  return immediateFuture(
                      LookupResult.forMiss(MissReason.MISS_REASON_SKYVALUE_MISS));
                }
                CodedInputStream input = CodedInputStream.newInstance(entry);
                DataType dataType = DataType.forNumber(input.readEnum());
                PackedFingerprint invalidationFingerprint =
                    switch (dataType) {
                      case DATA_TYPE_EMPTY -> null;
                      case DATA_TYPE_FILE, DATA_TYPE_LISTING -> {
                        input.readString();
                        yield null;
                      }
                      case DATA_TYPE_ANALYSIS_NODE, DATA_TYPE_EXECUTION_NODE ->
                          PackedFingerprint.readFrom(input);
                      default -> throw new IOException("Unexpected cache entry header");
                    };
                if (dataType == DataType.DATA_TYPE_ANALYSIS_NODE
                    && !failingStore.changedFiles.isEmpty()) {
                  var deserializer =
                      new FileDependencyDeserializer(
                          commandExecutor, FingerprintValueService.NONPROD_FINGERPRINTER);
                  var dependencies =
                      switch (deserializer.getNestedDependencies(
                          invalidationFingerprint, failingStore)) {
                        case NestedDependencies value -> value;
                        case FutureNestedDependencies future -> future.get();
                      };
                  assertThat(dependencies.isMissingData()).isFalse();
                  var validator =
                      new VersionedChangesValidator(
                          commandExecutor, new VersionedChanges(failingStore.changedFiles));
                  var match =
                      switch (validator.matches(dependencies, 0)) {
                        case NestedMatchResult value -> value;
                        case FutureNestedMatchResult future -> future.get();
                      };
                  if (match instanceof MatchIndicator indicator && indicator.isMatch()) {
                    return immediateFuture(
                        LookupResult.forMiss(MissReason.MISS_REASON_INVALIDATED));
                  }
                }
                int offset = input.getTotalBytesRead();
                return immediateFuture(
                    LookupResult.forHit(
                        ByteString.copyFrom(entry, offset, entry.length - offset),
                        invalidationFingerprint == null
                            ? null
                            : ByteString.copyFrom(invalidationFingerprint.toBytes())));
              });
    }

    @Override
    public ListenableFuture<FingerprintValueStore> getFingerprintValueStore() {
      return fingerprintValueStore;
    }

    @Override
    public ListenableFuture<RemoteAnalysisCacheClient> getAnalysisCacheClient() {
      return immediateFuture(client);
    }

    @Override
    public SafeExecutor getCommandExecutor() {
      return commandExecutor;
    }

    @Override
    public void resetCommandState() {}
  }

  @Override
  protected BlazeRuntime.Builder getRuntimeBuilder() throws Exception {
    return super.getRuntimeBuilder().addBlazeModule(new ModuleWithOverrides());
  }

  @Test
  public void configuredQueryAfterCacheHitPreservesUnrelatedDirtyPackage(
      @TestParameter boolean aquery) throws Exception {
    allowExternalRepositories = false;
    reinitializeAndPreserveOptions();
    write(
        "scope/BUILD",
        "genrule(name = 'subject', outs = ['out'], cmd = 'touch $@')",
        "filegroup(name = 'both', srcs = [':subject', '//other:local'])");
    write("other/BUILD", "exports_files(['local'])");
    write("other/local", "contents");
    addOptions(
        "--experimental_active_directories=other",
        "--nobuild",
        "--version_window_for_dirty_node_gc=-1");
    assertUploadSuccess("//scope:subject");
    getSkyframeExecutor().resetEvaluator();
    addOptions(OFF_MODE_OPTION);
    buildTarget("//other:local");
    var packageKey = parseCanonicalUnchecked("//other:local").getPackageIdentifier();
    var graph = getSkyframeExecutor().getEvaluator().getInMemoryGraph();
    var packageEntry = graph.getIfPresent(packageKey);

    write("other/BUILD", "exports_files(['local'])", "filegroup(name = 'new')");
    failingStore.changedFiles = ImmutableList.of("other/BUILD");
    assertDownloadSuccess("//scope:subject");
    assertThat(graph.getIfPresent(packageKey)).isSameInstanceAs(packageEntry);
    assertThat(packageEntry.isDirty()).isTrue();
    var label = parseCanonicalUnchecked("//scope:subject");
    var cachedKey =
        getSkycacheListener().getCacheHits().stream()
            .filter(key -> key instanceof ConfiguredTargetKey ct && ct.getLabel().equals(label))
            .findFirst()
            .orElseThrow();
    assertThat(graph.getIfPresent(cachedKey).toValue()).isInstanceOf(DeserializedSkyValue.class);

    // Request both packages: queries intentionally discard still-dirty nodes outside their scope.
    if (aquery) {
      runtimeWrapper.runAqueryExprCommand("deps(//scope:both)", "//scope:all");
    } else {
      runtimeWrapper.runCqueryExprCommand("deps(//scope:both)", "//scope:all");
    }

    var localValue = graph.getIfPresent(cachedKey).getValue();
    assertThat(localValue).isNotNull();
    assertThat(localValue).isNotInstanceOf(DeserializedSkyValue.class);
    assertThat(graph.getIfPresent(packageKey)).isSameInstanceAs(packageEntry);
  }

  @Test
  public void genaqueryUsesCachedActionsAndTracksTemplateContents(
      @TestParameter boolean cacheReport) throws Exception {
    allowExternalRepositories = false;
    reinitializeAndPreserveOptions();
    write("scope/template", "first");
    write(
        "scope/defs.bzl",
        """
        def _impl(ctx):
            out = ctx.actions.declare_file(ctx.label.name + ".out")
            ctx.actions.expand_template(template = ctx.file.template, output = out, substitutions = {})
            return [DefaultInfo(files = depset([out]))]
        root = rule(implementation = _impl, attrs = {"template": attr.label(allow_single_file = True)})
        """);
    write("scope/BUILD", "load(':defs.bzl', 'root')", "root(name = 'root', template = 'template')");
    write(
        "queries/BUILD",
        """
        genaquery(name = "report", expression = "//scope:root", scope = ["//scope:root"], output = "proto")
        """);
    String cached = cacheReport ? "//queries:report" : "//scope:root";
    addOptions("--experimental_active_directories=", "--nobuild");
    assertUploadSuccess(cached);
    getSkyframeExecutor().resetEvaluator();
    addOptions("--build", "--nouse_action_cache");
    failingStore.changedFiles = ImmutableList.of("unrelated/file");
    assertDownloadSuccess("//queries:report");
    assertThat(
            getSkycacheListener().getCacheHits().stream()
                .filter(key -> key instanceof ActionLookupKey)
                .map(key -> ((ActionLookupKey) key).getLabel()))
        .contains(parseCanonicalUnchecked(cached));
    var bytes = readContentAsByteArray(getArtifacts("//queries:report").iterator().next());
    assertThat(ActionGraphContainer.parseFrom(bytes).getActions(0).getTemplateContent())
        .isEqualTo("first\n");
    write("scope/template", "second");
    failingStore.changedFiles = ImmutableList.of("scope/template");
    getSkyframeExecutor().resetEvaluator();
    buildTarget("//queries:report");
    bytes = readContentAsByteArray(getArtifacts("//queries:report").iterator().next());
    assertThat(ActionGraphContainer.parseFrom(bytes).getActions(0).getTemplateContent())
        .isEqualTo("second\n");
    assertThat(
            getSkycacheListener().getCacheHits().stream()
                .filter(key -> key instanceof ActionLookupKey)
                .map(key -> ((ActionLookupKey) key).getLabel()))
        .doesNotContain(parseCanonicalUnchecked("//queries:report"));
  }

  @Test
  public void genaqueryRecomputesReportsWhenOutputRootsChange(
      @TestParameter boolean consumer, @TestParameter boolean cacheExecution) throws Exception {
    allowExternalRepositories = false;
    reinitializeAndPreserveOptions();
    String rules =
        """
        def _impl(ctx):
            exe = ctx.actions.declare_file(ctx.label.name)
            ctx.actions.write(exe, "exit 0", is_executable = True)
            return [DefaultInfo(executable = exe)]
        root = rule(implementation = _impl, executable = True)
        """;
    String query =
        """
        genaquery(name = "report", expression = "mnemonic('SourceSymlinkManifest', //scope:root)",
                 scope = ["//scope:root"], output = "proto", opts = ["--include_file_write_contents"])
        genrule(name = "consumer", srcs = [":report"], outs = ["copied"],
                cmd = "cat $(location :report) > $@")
        """;
    write("scope/defs.bzl", rules);
    write("scope/BUILD", "load(':defs.bzl', 'root')", "root(name = 'root')");
    write("queries/BUILD", query);
    String target = consumer ? "//queries:consumer" : "//queries:report";
    // Exercise ArtifactRoot serialization even when the host's default output root is a constant.
    addOptions(
        "--platform_suffix=_custom",
        "--experimental_active_directories=",
        cacheExecution ? "--build" : "--nobuild");
    assertUploadSuccess(target);
    getSkyframeExecutor().resetEvaluator();
    addOptions("--build");
    assertDownloadSuccess(target);
    var original =
        ActionGraphContainer.parseFrom(
            readContentAsByteArray(getArtifacts(target).iterator().next()));
    assertThat(
            getSkycacheListener().getCacheHits().stream()
                .filter(key -> key instanceof ActionLookupKey)
                .map(key -> ((ActionLookupKey) key).getLabel()))
        .contains(parseCanonicalUnchecked(target));
    String oldRoot = directories.getOutputBase().getPathString();
    outputBaseName = "relocatedOutputBase";
    reinitializeAndPreserveOptions();
    write("scope/defs.bzl", rules);
    write("scope/BUILD", "load(':defs.bzl', 'root')", "root(name = 'root')");
    write("queries/BUILD", query);
    assertDownloadSuccess(target);
    var relocated =
        ActionGraphContainer.parseFrom(
            readContentAsByteArray(getArtifacts(target).iterator().next()));
    assertThat(relocated.getActions(0).getFileContents())
        .contains(directories.getOutputBase().getPathString());
    assertThat(relocated.getActions(0).getFileContents()).doesNotContain(oldRoot);
    assertThat(relocated.getActions(0).getActionKey())
        .isNotEqualTo(original.getActions(0).getActionKey());
    var hits =
        getSkycacheListener().getCacheHits().stream()
            .filter(key -> key instanceof ActionLookupKey)
            .map(key -> ((ActionLookupKey) key).getLabel())
            .toList();
    assertThat(hits).contains(parseCanonicalUnchecked("//scope:root"));
    assertThat(hits).doesNotContain(parseCanonicalUnchecked(target));
  }

  @Test
  public void genaqueryProtocolIsIndependentOfNestedSetSharing() throws Exception {
    allowExternalRepositories = false;
    reinitializeAndPreserveOptions();
    write("scope/a", "a");
    write("scope/b", "b");
    write(
        "scope/defs.bzl",
        """
        def _impl(ctx):
            for name in ["first", "second"]:
                out = ctx.actions.declare_file(name)
                ctx.actions.run_shell(inputs = depset(ctx.files.srcs), outputs = [out], command = "exit 1")
            return []
        root = rule(implementation = _impl, attrs = {"srcs": attr.label_list(allow_files = True)})
        """);
    write("scope/BUILD", "load(':defs.bzl', 'root')", "root(name = 'root', srcs = ['a', 'b'])");
    write(
        "queries/BUILD",
        "genaquery(name = 'report', expression = '//scope:root', scope = ['//scope:root'], output ="
            + " 'proto')");
    addOptions("--experimental_active_directories=", "--nobuild");
    assertUploadSuccess("//scope:root");
    addOptions(OFF_MODE_OPTION, "--build");
    buildTarget("//queries:report");
    var original = readContentAsByteArray(getArtifacts("//queries:report").iterator().next());
    getSkyframeExecutor().resetEvaluator();
    assertDownloadSuccess("//queries:report");
    assertThat(readContentAsByteArray(getArtifacts("//queries:report").iterator().next()))
        .isEqualTo(original);
  }

  @Test
  public void gencqueryAspectDepthIsIndependentOfCacheHits(@TestParameter boolean ownsLeaf)
      throws Exception {
    // Remote target values do not carry transitive packages. Exercise mixed aspect analysis in
    // the supported mode that does not collect them (as opposed to Bazel's external-repo mode).
    allowExternalRepositories = false;
    reinitializeAndPreserveOptions();
    write(
        "scope/defs.bzl",
        """
        def _aspect_impl(target, ctx):
            return []
        inspect = aspect(implementation = _aspect_impl, attr_aspects = ["srcs"], attrs = %s)
        def _impl(ctx):
            return []
        root = rule(implementation = _impl, attrs = {
            "dep": attr.label(aspects = [inspect]),
        })
        """
            .formatted(ownsLeaf ? "{\"_dep\": attr.label(default = \"//scope:leaf\")}" : "{}"));
    write(
        "scope/BUILD",
        """
        load(":defs.bzl", "root")
        package(default_visibility = ["//visibility:public"])
        filegroup(name = "leaf")
        filegroup(name = "target", srcs = [":leaf"])
        root(name = "root", dep = ":target")
        """);
    write(
        "queries/BUILD",
        """
        gencquery(name = "report", expression = "filter('^//scope:', deps(//scope:root, 1))",
                 scope = ["//scope:root"], output = "starlark")
        """);
    // Cache the base target without its aspect, which must later analyze over a remote hit.
    addOptions("--experimental_active_directories=");
    assertUploadSuccess("//scope:target");
    addOptions(OFF_MODE_OPTION);
    buildTarget("//queries:report");
    var expected = readContentAsByteArray(getArtifacts("//queries:report").iterator().next());
    assertThat(expected.toStringUtf8())
        .isEqualTo(
            ownsLeaf
                ? "@@//scope:leaf\n@@//scope:root\n@@//scope:target\n"
                : "@@//scope:root\n@@//scope:target\n");

    getSkyframeExecutor().resetEvaluator();
    var droppedState = new AtomicBoolean();
    var pressure =
        new HighWaterMarkLimiter(
            getSkyframeExecutor(),
            SyscallCache.NO_CACHE,
            Options.getDefaults(MemoryPressureOptions.class));
    getSkyframeExecutor()
        .getEvaluator()
        .injectGraphTransformerForTesting(
            NotifyingHelper.makeNotifyingTransformer(
                (key, type, order, context) -> {
                  if (key instanceof ConfiguredTargetKey target
                      && target.getLabel().equals(parseCanonicalUnchecked("//scope:leaf"))
                      && type == NotifyingHelper.EventType.SET_VALUE
                      && order == NotifyingHelper.Order.AFTER
                      && droppedState.compareAndSet(false, true)) {
                    // Evict the suspended aspect's state after its cold prerequisite finishes. On
                    // restart that prerequisite is warm, but the previous physical edge remains.
                    pressure.handleMemoryPressure(
                        MemoryPressureEvent.newBuilder()
                            .setWasFullGc(true)
                            .setTenuredSpaceMaxBytes(100)
                            .setTenuredSpaceUsedBytes(100)
                            .setDuration(Duration.ZERO)
                            .build());
                  }
                }));
    assertDownloadSuccess("//queries:report");
    assertThat(droppedState.get()).isTrue();
    assertThat(
            getSkycacheListener().getCacheHits().stream()
                .filter(key -> key instanceof ActionLookupKey)
                .map(key -> ((ActionLookupKey) key).getLabel()))
        .contains(parseCanonicalUnchecked("//scope:target"));
    assertThat(readContentAsByteArray(getArtifacts("//queries:report").iterator().next()))
        .isEqualTo(expected);
  }

  @Test
  public void gencqueryBaseToolchainsAreNotAspectDependencies(@TestParameter boolean ownsToolchain)
      throws Exception {
    allowExternalRepositories = false;
    reinitializeAndPreserveOptions();
    write(
        "scope/defs.bzl",
        """
        def _toolchain(ctx):
            return [platform_common.ToolchainInfo()]
        implementation = rule(implementation = _toolchain)
        def _impl(ctx):
            return []
        base = rule(implementation = _impl, toolchains = ["//scope:type"])
        def _aspect(target, ctx):
            return []
        inspect = aspect(implementation = _aspect, toolchains = %s)
        root = rule(implementation = _impl, attrs = {"dep": attr.label(aspects = [inspect])})
        """
            .formatted(ownsToolchain ? "[\"//scope:type\"]" : "[]"));
    write(
        "scope/BUILD",
        """
        load(":defs.bzl", "base", "implementation", "root")
        package(default_visibility = ["//visibility:public"])
        toolchain_type(name = "type")
        implementation(name = "implementation")
        toolchain(name = "toolchain", toolchain_type = ":type", toolchain = ":implementation")
        base(name = "target")
        root(name = "root", dep = ":target")
        """);
    write(
        "queries/BUILD",
        """
        gencquery(name = "report", expression = "filter('^//scope:', deps(//scope:root, 1))",
                 scope = ["//scope:root"], output = "starlark")
        """);
    addOptions("--experimental_active_directories=", "--extra_toolchains=//scope:toolchain");
    assertUploadSuccess("//scope:target");
    addOptions(OFF_MODE_OPTION);
    buildTarget("//queries:report");
    var expected = readContentAsByteArray(getArtifacts("//queries:report").iterator().next());
    if (ownsToolchain) {
      assertThat(expected.toStringUtf8()).contains("@@//scope:implementation\n");
    } else {
      assertThat(expected.toStringUtf8()).doesNotContain("@@//scope:implementation\n");
    }
    getSkyframeExecutor().resetEvaluator();
    assertDownloadSuccess("//queries:report");
    assertThat(readContentAsByteArray(getArtifacts("//queries:report").iterator().next()))
        .isEqualTo(expected);
  }

  @Test
  @TestParameters(
      "{changedFile: 'format/format.cquery', newContents: 'def format(target): return \"second\"'}")
  @TestParameters("{changedFile: 'scope/value.bzl', newContents: 'VALUE = \"second\"'}")
  public void cachedQueryTracksSerializedAnalysisInputs(String changedFile, String newContents)
      throws Exception {
    allowExternalRepositories = false;
    reinitializeAndPreserveOptions();
    write("scope/value.bzl", "VALUE = 'first'");
    write(
        "scope/defs.bzl",
        """
        load(":value.bzl", "VALUE")
        Info = provider(fields = ["value"])
        def _impl(ctx):
            return [Info(value = VALUE)]
        leaf = rule(implementation = _impl)
        """);
    write("scope/BUILD", "load(':defs.bzl', 'leaf')", "leaf(name = 'leaf')");
    write("format/BUILD", "exports_files(['format.cquery'])");
    write(
        "format/format.cquery",
        "def format(target): return providers(target)['//scope:defs.bzl%Info'].value");
    write(
        "queries/BUILD",
        """
        gencquery(name = "report", expression = "//scope:leaf", scope = ["//scope:leaf"],
                 output = "starlark", starlark_file = "//format:format.cquery")
        """);
    addOptions("--experimental_active_directories=", "--nobuild");
    assertUploadSuccess("//queries:report");
    getSkyframeExecutor().resetEvaluator();
    addOptions("--build", "--nouse_action_cache");
    // An unrelated edit must allow the serialized analysis hit. No output or action result exists.
    failingStore.changedFiles = ImmutableList.of("unrelated/never_loaded.txt");
    assertDownloadSuccess("//queries:report");
    assertThat(
            getSkycacheListener().getCacheHits().stream()
                .filter(key -> key instanceof ActionLookupKey)
                .map(key -> ((ActionLookupKey) key).getLabel()))
        .contains(parseCanonicalUnchecked("//queries:report"));
    assertThat(
            readContentAsByteArray(getArtifacts("//queries:report").iterator().next())
                .toStringUtf8())
        .isEqualTo("first\n");

    write(changedFile, newContents);
    failingStore.changedFiles = ImmutableList.of(changedFile);
    getSkyframeExecutor().resetEvaluator();
    buildTarget("//queries:report");
    assertThat(
            getSkycacheListener().getCacheHits().stream()
                .filter(key -> key instanceof ActionLookupKey)
                .map(key -> ((ActionLookupKey) key).getLabel()))
        .doesNotContain(parseCanonicalUnchecked("//queries:report"));
    assertThat(
            readContentAsByteArray(getArtifacts("//queries:report").iterator().next())
                .toStringUtf8())
        .isEqualTo("second\n");
  }

  private void writeAppWithExternalAspectData() throws Exception {
    write(
        "MODULE.bazel",
        "bazel_dep(name = 'aspect_data', repo_name = 'assets')",
        "local_path_override(module_name = 'aspect_data', path = 'fixture')");
    write("fixture/MODULE.bazel", "module(name = 'aspect_data')");
    write("fixture/only_aspect/BUILD", "exports_files(['data'])");
    write("fixture/only_aspect/data", "via the aspect");
    write(
        "lib/BUILD",
        """
        package(default_visibility = ["//visibility:public"])
        filegroup(name = "a")
        filegroup(name = "b")
        alias(name = "alias_b", actual = ":b")
        """);
    write(
        "app/defs.bzl",
        """
        Data = provider()
        def _aspect_impl(target, ctx):
            return [Data(file = ctx.file._data)]
        data_aspect = aspect(implementation = _aspect_impl, attrs = {
            "_data": attr.label(allow_single_file = True, default = "@assets//only_aspect:data"),
        })
        def _impl(ctx):
            out = ctx.outputs.executable
            ctx.actions.expand_template(output = out, template = ctx.attr.deps[1][Data].file,
                                        substitutions = {}, is_executable = True)
            return [DefaultInfo(executable = out, runfiles = ctx.runfiles([ctx.attr.deps[1][Data].file]))]
        app = rule(executable = True, implementation = _impl, attrs = {
            "deps": attr.label_list(aspects = [data_aspect]),
        })
        """);
    write(
        "app/BUILD",
        """
        load(":defs.bzl", "app")
        app(name = "seed", deps = ["//lib:a", "//lib:alias_b"])
        app(name = "fresh", deps = ["//lib:a", "//lib:alias_b"])
        """);
  }

  @Test
  public void newAppGetsTransitivePackagesOfCachedLibrariesAndAspects(
      @TestParameter boolean mergedExecution) throws Exception {
    writeAppWithExternalAspectData();
    addOptions(
        "--experimental_active_directories=",
        "--experimental_merged_skyframe_analysis_execution=" + mergedExecution);
    assertUploadSuccess("//app:seed");

    outputBaseName = "relocatedOutputBase";
    reinitializeAndPreserveOptions();
    writeAppWithExternalAspectData();
    assertThat(outputBase.getRelative("external/aspect_data+").exists()).isFalse();
    assertDownloadSuccess("//app:fresh");
    var hits = getSkycacheListener().getCacheHits();
    var libraries =
        ImmutableList.of(
            parseCanonicalUnchecked("//lib:a"), parseCanonicalUnchecked("//lib:alias_b"));
    assertThat(getLabels(filterKeys(hits, ConfiguredTargetKey.class)))
        .containsAtLeastElementsIn(libraries);
    assertThat(getLabels(filterKeys(hits, AspectKey.class))).containsAtLeastElementsIn(libraries);
    var app = Iterables.getOnlyElement(getBuildResultListener().getAnalyzedTargets());
    var mixed = transitivePackages(app);
    var external =
        Iterables.getOnlyElement(Iterables.filter(mixed, p -> p.getName().equals("only_aspect")));
    assertThat(external.sourceRoot().asPath().startsWith(outputBase)).isTrue();
    var runfiles = app.getProvider(RunfilesProvider.class).getDefaultRunfiles();
    var data =
        Iterables.getOnlyElement(
            Iterables.filter(
                runfiles.getAllArtifacts().toList(),
                a -> a.isSourceArtifact() && a.getFilename().equals("data")));
    assertThat(data.getRoot().getRoot()).isEqualTo(external.sourceRoot());
    var manifest = repoMappings(app);
    assertThat(manifest).contains(",assets,aspect_data+");
    var executable = app.getProvider(FilesToRunProvider.class).getExecutable();
    assertThat(readContentAsByteArray(executable).toStringUtf8()).isEqualTo("via the aspect\n");

    write("fixture/only_aspect/data", "edited");
    failingStore.changedFiles = ImmutableList.of("fixture/only_aspect/data");
    buildTarget("//app:fresh");
    assertThat(readContentAsByteArray(executable).toStringUtf8()).isEqualTo("edited\n");

    addOptions(OFF_MODE_OPTION);
    getSkyframeExecutor().resetEvaluator();
    buildTarget("//app:fresh");
    var control = Iterables.getOnlyElement(getBuildResultListener().getAnalyzedTargets());
    assertThat(mixed).containsExactlyElementsIn(transitivePackages(control)).inOrder();
    assertThat(manifest).isEqualTo(repoMappings(control));
  }

  private String repoMappings(ConfiguredTarget target) throws Exception {
    var runfiles = target.getProvider(FilesToRunProvider.class).getRunfilesSupport();
    return readContentAsByteArray(runfiles.getRepoMappingManifest()).toStringUtf8();
  }

  private ImmutableList<Package.Metadata> transitivePackages(ConfiguredTarget target)
      throws Exception {
    var key = target.getLookupKey();
    var value = (ConfiguredObjectValue) getSkyframeExecutor().getEvaluator().getExistingValue(key);
    return value.getTransitivePackages().toList();
  }

  private enum InvalidAnalysisEntry {
    BARE_VALUE,
    MISSING_EDGES,
    MISSING_PACKAGES,
    WRONG_KIND
  }

  @Test
  public void incompleteAnalysisEntryFallsBackOnce(@TestParameter InvalidAnalysisEntry damage)
      throws Exception {
    write("scope/BUILD", "filegroup(name = 'leaf')", "filegroup(name = 'root', srcs = [':leaf'])");
    addOptions("--experimental_active_directories=", "--nobuild");
    assertUploadSuccess("//scope:root");
    var key = ConfiguredTargetKey.fromConfiguredTarget(getConfiguredTarget("//scope:root"));
    var value = getSkyframeExecutor().getEvaluator().getExistingValue(key);
    var deps = getLastSkycacheReaderDeps();
    var codecs = deps.getObjectCodecs();
    var service = deps.getFingerprintValueService();
    var malformed =
        switch (damage) {
          case BARE_VALUE -> value;
          case MISSING_EDGES -> new AnalysisCacheEntry(value, null, null, null);
          case MISSING_PACKAGES -> new AnalysisCacheEntry(value, ImmutableList.of(), null, null);
          case WRONG_KIND ->
              new AnalysisCacheEntry(
                  FileStateValue.NONEXISTENT_FILE_STATE_NODE,
                  ImmutableList.of(),
                  AnalysisCacheEntry.create((ConfiguredObjectValue) value, ImmutableList.of())
                      .packages(),
                  null);
        };
    var serialized = codecs.serializeMemoizedAndBlocking(service, malformed);
    if (serialized.getFutureToBlockWritesOn() != null) {
      serialized.getFutureToBlockWritesOn().get();
    }
    var fingerprint =
        FingerprintValueService.computeFingerprint(service, codecs, key, deps.getSkyValueVersion());
    failingStore.entries.clear();
    failingStore.entries.put(
        ByteString.copyFrom(fingerprint.toBytes()),
        ByteString.copyFrom(new byte[] {(byte) DataType.DATA_TYPE_EMPTY.getNumber()})
            .concat(serialized.getObject())
            .toByteArray());
    getSkyframeExecutor().resetEvaluator();
    addOptions(DOWNLOAD_MODE_OPTION);
    buildTarget("//scope:root");
    // Fallback has cold prerequisites and restarts; the rejected payload must not be retried.
    assertThat(getSkycacheListener().getSerializationExceptionCounts()).isEqualTo(1);
    assertThat(getSkycacheListener().getCacheHits()).isEmpty();
  }

  @Test
  public void buildCommand_uploadsFrontierBytesWithUploadMode() throws Exception {
    setupScenarioWithAspects();
    assertUploadSuccess("//bar:one");

    var serializedKeys = getSkycacheListener().getSerializedKeys();
    assertThat(getLabels(filterKeys(serializedKeys, ConfiguredTargetKey.class)))
        .containsAtLeast(
            parseCanonicalUnchecked("//bar:one"),
            parseCanonicalUnchecked("//bar:two"),
            parseCanonicalUnchecked("//foo:generate_y"),
            parseCanonicalUnchecked("//foo:x.txt"),
            parseCanonicalUnchecked("@@bazel_tools//tools/jdk:toolchain_type"),
            parseCanonicalUnchecked("@@bazel_tools//tools/jdk:dummy_java_toolchain"));
    assertThat(getLabels(filterKeys(serializedKeys, AspectKey.class)))
        .containsAtLeast(parseCanonicalUnchecked("//bar:one"), parseCanonicalUnchecked("//bar:two"));
  }

  @Test
  public void buildCommand_withWriteFailure_reportsErrorAndCompletes() throws Exception {
    setupScenarioWithAspects();

    failingStore.failNextPut();

    addOptions(UPLOAD_MODE_OPTION);
    var thrown = assertThrows(AbruptExitException.class, () -> buildTarget("//bar:one"));
    assertThat(thrown)
        .hasMessageThat()
        .contains("Simulated write failure for " + failingStore.getFailedKey());

    assertThat(failingStore.getFailCounter()).isEqualTo(1);
    assertContainsEvent("Simulated write failure for " + failingStore.getFailedKey());
  }

  @Test
  public void treeArtifactCoverage() throws Exception {
    write(
        "tree/rule.bzl",
        """
        def _tree_rule_impl(ctx):
            dir = ctx.actions.declare_directory(ctx.attr.name + "_dir")
            ctx.actions.run_shell(
                outputs = [dir],
                command = "mkdir -p " + dir.path + " && touch " + dir.path + "/file.txt",
            )
            return [DefaultInfo(files = depset([dir]))]
        tree_rule = rule(
            implementation = _tree_rule_impl,
        )
        """);
    write(
        "tree/BUILD",
        """
        load("//tree:rule.bzl", "tree_rule")
        tree_rule(name = "my_tree")
        """);

    assertUploadSuccess("//tree:my_tree");

    var serializedKeys = getSkycacheListener().getSerializedKeys();

    // Verify that tree artifacts (which are DerivedArtifacts that do not have generating action
    // keys)
    // are serialized as TreeArtifact keys in the frontier.
    var treeArtifacts = filterKeys(serializedKeys, TreeArtifact.class);
    assertThat(treeArtifacts).isNotEmpty();
    assertThat(
            treeArtifacts.stream()
                .map(TreeArtifact::getRootRelativePathString)
                .collect(toImmutableList()))
        .containsExactly("tree/my_tree_dir");
  }

  @Test
  public void constantMetadataCoverage() throws Exception {
    write("bar/BUILD", "genrule(name = 'one', outs = ['one.txt'], cmd = 'touch $@')");
    var unused = getSkyframeExecutor().getWorkspaceStatusArtifacts(events.reporter());
    assertUploadSuccess("//bar:one");

    var serializedKeys = getSkycacheListener().getSerializedKeys();

    // Verify that unshareable artifacts/actions (such as constant metadata artifacts or status
    // actions) are NOT serialized, but they DO exist in the graph (proving we actually filtered
    // them).
    assertThat(
            filterKeys(serializedKeys, ActionLookupData.class).stream()
                .filter(data -> !data.valueIsShareable())
                .collect(toImmutableList()))
        .isEmpty();
    assertThat(
            filterKeys(
                    getSkyframeExecutor().getEvaluator().getInMemoryGraph().getValues().keySet(),
                    ActionLookupData.class)
                .stream()
                .filter(data -> !data.valueIsShareable())
                .collect(toImmutableList()))
        .containsExactly(ActionLookupData.create(WorkspaceStatusValue.BUILD_INFO_KEY, 0));
  }
}
