// Copyright 2020 The Bazel Authors. All rights reserved.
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

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static com.google.devtools.build.lib.packages.Attribute.attr;
import static com.google.devtools.build.lib.packages.BuildType.LABEL_LIST;
import static com.google.devtools.build.lib.skyframe.BzlLoadValue.keyForBuild;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.eventbus.EventBus;
import com.google.devtools.build.lib.actions.ActionConflictException;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.analysis.config.BuildConfigurationValue;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.CoreOptions.IncludeConfigFragmentsEnum;
import com.google.devtools.build.lib.analysis.config.Fragment;
import com.google.devtools.build.lib.analysis.config.FragmentOptions;
import com.google.devtools.build.lib.analysis.config.RequiresOptions;
import com.google.devtools.build.lib.analysis.util.BuildViewTestCase;
import com.google.devtools.build.lib.analysis.util.MockRule;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.packages.AspectDefinition;
import com.google.devtools.build.lib.packages.AspectParameters;
import com.google.devtools.build.lib.packages.BuildType;
import com.google.devtools.build.lib.packages.NativeAspectClass;
import com.google.devtools.build.lib.packages.RuleClass;
import com.google.devtools.build.lib.packages.StarlarkProvider;
import com.google.devtools.build.lib.packages.StructImpl;
import com.google.devtools.build.lib.rules.cpp.CppOptions;
import com.google.devtools.build.lib.rules.java.JavaConfiguration;
import com.google.devtools.build.lib.rules.java.JavaOptions;
import com.google.devtools.build.lib.skyframe.AspectKeyCreator.AspectKey;
import com.google.devtools.build.lib.testutil.TestConstants;
import com.google.devtools.build.lib.testutil.TestRuleClassProvider;
import com.google.devtools.build.lib.util.FileTypeSet;
import com.google.devtools.build.lib.vfs.ModifiedFileSet;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.common.options.Option;
import com.google.devtools.common.options.OptionDocumentationCategory;
import com.google.devtools.common.options.OptionEffectTag;
import com.google.devtools.common.options.OptionsClass;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Tests for {@link RequiredConfigFragmentsProvider}. */
@RunWith(TestParameterInjector.class)
public final class RequiredConfigFragmentsTest extends BuildViewTestCase {

  @OptionsClass
  public abstract static class AOptions extends FragmentOptions {
    @Option(
        name = "a_option",
        defaultValue = "",
        documentationCategory = OptionDocumentationCategory.UNCATEGORIZED,
        effectTags = {OptionEffectTag.UNKNOWN})
    public abstract String getAOption();
  }

  /**
   * Public for {@link com.google.devtools.build.lib.analysis.config.FragmentFactory}'s
   * reflection-based construction.
   */
  @RequiresOptions(options = {AOptions.class})
  public static final class TestFragmentA extends Fragment {
    public TestFragmentA(BuildOptions options) {}
  }

  /**
   * Public for {@link com.google.devtools.build.lib.analysis.config.FragmentFactory}'s
   * reflection-based construction.
   */
  public static final class TestFragmentB extends Fragment {
    public TestFragmentB(BuildOptions options) {}
  }

  @Override
  protected ConfiguredRuleClassProvider createRuleClassProvider() {
    ConfiguredRuleClassProvider.Builder builder =
        new ConfiguredRuleClassProvider.Builder()
            .addRuleDefinition(new RuleThatAttachesAspect())
            .addRuleDefinition(REQUIRES_FRAGMENT_A)
            .addRuleDefinition(REQUIRES_FRAGMENT_B)
            .addNativeAspectClass(ASPECT_WITH_CONFIG_FRAGMENT_REQUIREMENTS)
            .addConfigurationFragment(TestFragmentA.class)
            .addConfigurationFragment(TestFragmentB.class);
    TestRuleClassProvider.addStandardRules(builder);
    return builder.build();
  }

  private static final MockRule REQUIRES_FRAGMENT_A =
      () ->
          MockRule.define(
              "requires_fragment_a",
              (builder, env) ->
                  builder
                      .add(
                          attr("deps", BuildType.LABEL_LIST).allowedFileTypes(FileTypeSet.ANY_FILE))
                      .requiresConfigurationFragments(TestFragmentA.class));

  private static final MockRule REQUIRES_FRAGMENT_B =
      () ->
          MockRule.define(
              "requires_fragment_b",
              (builder, env) -> builder.requiresConfigurationFragments(TestFragmentB.class));

  @Test
  public void provideTransitiveRequiredFragmentsMode() throws Exception {
    useConfiguration("--include_config_fragments_provider=transitive");
    scratch.file(
        "a/BUILD",
        """
        requires_fragment_b(name = "b")

        requires_fragment_a(
            name = "a",
            deps = [":b"],
        )
        """);

    RequiredConfigFragmentsProvider aTransitiveFragments =
        getConfiguredTarget("//a:a").getProvider(RequiredConfigFragmentsProvider.class);
    assertThat(aTransitiveFragments.fragmentClasses())
        .containsAtLeast(TestFragmentA.class, TestFragmentB.class);
  }

  @Test
  public void configSettingProvideTransitiveRequiresFragment() throws Exception {
    useConfiguration("--include_config_fragments_provider=transitive");
    scratch.file(
        "a/BUILD",
        """
        config_setting(
            name = "config_on_native",
            values = {"compilation_mode": "dbg"},
        )

        config_setting(
            name = "config_on_a",
            values = {"a_option": "foo"},
        )
        """);

    assertThat(
            getConfiguredTarget("//a:config_on_a")
                .getProvider(RequiredConfigFragmentsProvider.class)
                .optionsClasses())
        .contains(AOptions.class);
    assertThat(
            getConfiguredTarget("//a:config_on_native")
                .getProvider(RequiredConfigFragmentsProvider.class)
                .optionsClasses())
        .doesNotContain(AOptions.class);
  }

  @Test
  public void provideDirectRequiredFragmentsMode() throws Exception {
    useConfiguration("--include_config_fragments_provider=direct");
    scratch.file(
        "a/BUILD",
        """
        requires_fragment_b(name = "b")

        requires_fragment_a(
            name = "a",
            deps = [":b"],
        )
        """);

    RequiredConfigFragmentsProvider aDirectFragments =
        getConfiguredTarget("//a:a").getProvider(RequiredConfigFragmentsProvider.class);
    assertThat(aDirectFragments.fragmentClasses()).contains(TestFragmentA.class);
    assertThat(aDirectFragments.fragmentClasses()).doesNotContain(TestFragmentB.class);
  }

  @Test
  public void configSettingProvideDirectRequiresFragment() throws Exception {
    useConfiguration("--include_config_fragments_provider=direct");
    scratch.file(
        "a/BUILD",
        """
        config_setting(
            name = "config_on_native",
            values = {"compilation_mode": "dbg"},
        )

        config_setting(
            name = "config_on_a",
            values = {"a_option": "foo"},
        )
        """);

    assertThat(
            getConfiguredTarget("//a:config_on_a")
                .getProvider(RequiredConfigFragmentsProvider.class)
                .optionsClasses())
        .contains(AOptions.class);
    assertThat(
            getConfiguredTarget("//a:config_on_native")
                .getProvider(RequiredConfigFragmentsProvider.class)
                .optionsClasses())
        .doesNotContain(AOptions.class);
  }

  @Test
  public void requiresMakeVariablesSuppliedByDefine() throws Exception {
    useConfiguration("--include_config_fragments_provider=direct", "--define", "myvar=myval");
    scratch.file(
        "a/BUILD",
        """
        genrule(
            name = "myrule",
            srcs = [],
            outs = ["myrule.out"],
            cmd = "echo $(myvar) $(COMPILATION_MODE) > $@",
        )
        """);
    RequiredConfigFragmentsProvider requiredFragments =
        getConfiguredTarget("//a:myrule").getProvider(RequiredConfigFragmentsProvider.class);
    assertThat(requiredFragments.defines()).containsExactly("myvar");
  }

  @Test
  public void starlarkExpandMakeVariables() throws Exception {
    useConfiguration("--include_config_fragments_provider=direct", "--define=myvar=myval");
    scratch.file(
        "a/defs.bzl",
        """
        def _impl(ctx):
            print(ctx.expand_make_variables("dummy attribute", "string with $(myvar)!", {}))

        simple_rule = rule(
            implementation = _impl,
            attrs = {},
        )
        """);
    scratch.file(
        "a/BUILD",
        """
        load("//a:defs.bzl", "simple_rule")

        simple_rule(name = "simple")
        """);
    RequiredConfigFragmentsProvider requiredFragments =
        getConfiguredTarget("//a:simple").getProvider(RequiredConfigFragmentsProvider.class);
    assertThat(requiredFragments.defines()).containsExactly("myvar");
  }

  @Test
  public void starlarkCtxVar() throws Exception {
    useConfiguration(
        "--include_config_fragments_provider=direct", "--define=required_var=1,irrelevant_var=1");
    scratch.file(
        "a/defs.bzl",
        """
        def _impl(ctx):
            # Defined, so reported as required.
            if "required_var" not in ctx.var:
                fail("Missing required_var")

            # Not defined, so not reported as required.
            if "prohibited_var" in ctx.var:
                fail("Not allowed to set prohibited_var")

            # Present but not a define variable, so not reported as required.
            if "COMPILATION_MODE" not in ctx.var:
                fail("Missing COMPILATION_MODE")

        simple_rule = rule(
            implementation = _impl,
            attrs = {},
        )
        """);
    scratch.file(
        "a/BUILD",
        """
        load("//a:defs.bzl", "simple_rule")

        simple_rule(name = "simple")
        """);
    RequiredConfigFragmentsProvider requiredFragments =
        getConfiguredTarget("//a:simple").getProvider(RequiredConfigFragmentsProvider.class);
    assertThat(requiredFragments.defines()).containsExactly("required_var");
  }

  @Test
  public void starlarkCtxVarItems_tracksAllDefines() throws Exception {
    assertCtxVarMethodIsCallable("items");
  }

  @Test
  public void starlarkCtxVarKeys_isCallable() throws Exception {
    assertCtxVarMethodIsCallable("keys");
  }

  @Test
  public void starlarkCtxVarValues_isCallable() throws Exception {
    assertCtxVarMethodIsCallable("values");
  }

  private void assertCtxVarMethodIsCallable(String method) throws Exception {
    useConfiguration(
        "--include_config_fragments_provider=direct", "--define=first=1", "--define=second=2");
    scratch.file(
        "a/defs.bzl",
        "def _impl(ctx):",
        "    result = ctx.var." + method + "()",
        "    if not result:",
        "        fail('ctx.var method returned no values')",
        "simple_rule = rule(implementation = _impl)");
    scratch.file(
        "a/BUILD",
        "load('//a:defs.bzl', 'simple_rule')",
        "simple_rule(name = 'simple')");
    RequiredConfigFragmentsProvider requiredFragments =
        getConfiguredTarget("//a:simple").getProvider(RequiredConfigFragmentsProvider.class);
    if (method.equals("items")) {
      assertThat(requiredFragments.defines()).containsExactly("first", "second");
    }
  }

  /**
   * Aspect that requires fragments both in its definition and through {@link
   * #addAspectImplSpecificRequiredConfigFragments}.
   */
  private static final class AspectWithConfigFragmentRequirements extends NativeAspectClass
      implements ConfiguredAspectFactory {
    private static final Class<JavaConfiguration> REQUIRED_FRAGMENT = JavaConfiguration.class;
    private static final String REQUIRED_DEFINE = "myvar";

    @Override
    public AspectDefinition getDefinition(AspectParameters params) {
      return new AspectDefinition.Builder(this)
          .requiresConfigurationFragments(REQUIRED_FRAGMENT)
          .build();
    }

    @Override
    public ConfiguredAspect create(
        Label targetLabel,
        ConfiguredTarget ct,
        RuleContext ruleContext,
        AspectParameters params,
        RepositoryName toolsRepository)
        throws ActionConflictException, InterruptedException {
      return new ConfiguredAspect.Builder(ruleContext).build();
    }

    @Override
    public void addAspectImplSpecificRequiredConfigFragments(
        RequiredConfigFragmentsProvider.Builder requiredFragments) {
      requiredFragments.addDefine(REQUIRED_DEFINE);
    }
  }

  private static final AspectWithConfigFragmentRequirements
      ASPECT_WITH_CONFIG_FRAGMENT_REQUIREMENTS = new AspectWithConfigFragmentRequirements();

  /** Rule that attaches {@link AspectWithConfigFragmentRequirements} to its deps. */
  public static final class RuleThatAttachesAspect
      implements RuleDefinition, RuleConfiguredTargetFactory {
    @Override
    public RuleClass build(RuleClass.Builder builder, RuleDefinitionEnvironment env) {
      return builder
          .add(
              attr("deps", LABEL_LIST)
                  .allowedFileTypes(FileTypeSet.NO_FILE)
                  .aspect(ASPECT_WITH_CONFIG_FRAGMENT_REQUIREMENTS))
          .build();
    }

    @Override
    public Metadata getMetadata() {
      return RuleDefinition.Metadata.builder()
          .name("rule_that_attaches_aspect")
          .ancestors(BaseRuleClasses.NativeBuildRule.class)
          .factoryClass(RuleThatAttachesAspect.class)
          .build();
    }

    @Override
    @Nullable
    public ConfiguredTarget create(RuleContext ruleContext)
        throws ActionConflictException, InterruptedException {
      return new RuleConfiguredTargetBuilder(ruleContext)
          .addProvider(RunfilesProvider.EMPTY)
          .build();
    }
  }

  @Test
  public void aspectRequiresFragments() throws Exception {
    scratch.file(
        "a/BUILD",
        """
        rule_that_attaches_aspect(
            name = "parent",
            deps = [":dep"],
        )

        rule_that_attaches_aspect(name = "dep")
        """);
    useConfiguration("--include_config_fragments_provider=transitive");
    RequiredConfigFragmentsProvider requiredFragments =
        getConfiguredTarget("//a:parent").getProvider(RequiredConfigFragmentsProvider.class);
    assertThat(requiredFragments.fragmentClasses())
        .contains(AspectWithConfigFragmentRequirements.REQUIRED_FRAGMENT);
    assertThat(requiredFragments.defines())
        .containsExactly(AspectWithConfigFragmentRequirements.REQUIRED_DEFINE);
  }

  private void writeStarlarkTransitionsAndAllowList() throws Exception {
    scratch.overwriteFile(
        "tools/allowlists/function_transition_allowlist/BUILD",
        """
        package_group(
            name = "function_transition_allowlist",
            packages = [
                "//a/...",
            ],
        )
        """);
    scratch.file(
        "transitions/defs.bzl",
        """
        def _java_write_transition_impl(settings, attr):
            return {"//command_line_option:javacopt": ["foo"]}

        java_write_transition = transition(
            implementation = _java_write_transition_impl,
            inputs = [],
            outputs = ["//command_line_option:javacopt"],
        )

        def _cpp_read_transition_impl(settings, attr):
            return {}

        cpp_read_transition = transition(
            implementation = _cpp_read_transition_impl,
            inputs = ["//command_line_option:copt"],
            outputs = [],
        )
        """);
    scratch.file("transitions/BUILD");
  }

  @Test
  public void starlarkRuleTransitionReadsFragment() throws Exception {
    writeStarlarkTransitionsAndAllowList();
    scratch.file(
        "a/defs.bzl",
        """
        load("//transitions:defs.bzl", "cpp_read_transition")

        def _impl(ctx):
            pass

        has_cpp_aware_rule_transition = rule(
            implementation = _impl,
            cfg = cpp_read_transition,
        )
        """);
    scratch.file(
        "a/BUILD",
        """
        load("//a:defs.bzl", "has_cpp_aware_rule_transition")

        has_cpp_aware_rule_transition(name = "cctarget")
        """);
    useConfiguration("--include_config_fragments_provider=direct");
    RequiredConfigFragmentsProvider requiredFragments =
        getConfiguredTarget("//a:cctarget").getProvider(RequiredConfigFragmentsProvider.class);
    assertThat(requiredFragments.optionsClasses()).contains(CppOptions.class);
    assertThat(requiredFragments.optionsClasses()).doesNotContain(JavaOptions.class);
  }

  @Test
  public void starlarkRuleTransitionWritesFragment() throws Exception {
    writeStarlarkTransitionsAndAllowList();
    scratch.file(
        "a/defs.bzl",
        """
        load("//transitions:defs.bzl", "java_write_transition")

        def _impl(ctx):
            pass

        has_java_aware_rule_transition = rule(
            implementation = _impl,
            cfg = java_write_transition,
        )
        """);
    scratch.file(
        "a/BUILD",
        """
        load("//a:defs.bzl", "has_java_aware_rule_transition")

        has_java_aware_rule_transition(name = "javatarget")
        """);
    useConfiguration("--include_config_fragments_provider=direct");
    RequiredConfigFragmentsProvider requiredFragments =
        getConfiguredTarget("//a:javatarget").getProvider(RequiredConfigFragmentsProvider.class);
    assertThat(requiredFragments.optionsClasses()).contains(JavaOptions.class);
    assertThat(requiredFragments.optionsClasses()).doesNotContain(CppOptions.class);
  }

  @Test
  public void starlarkAttrTransition() throws Exception {
    writeStarlarkTransitionsAndAllowList();
    scratch.file(
        "a/defs.bzl",
        """
        load("//transitions:defs.bzl", "cpp_read_transition", "java_write_transition")

        def _impl(ctx):
            pass

        has_java_aware_attr_transition = rule(
            implementation = _impl,
            attrs = {
                "deps": attr.label_list(cfg = java_write_transition),
            },
        )
        has_cpp_aware_rule_transition = rule(
            implementation = _impl,
            cfg = cpp_read_transition,
        )
        """);
    scratch.file(
        "a/BUILD",
        """
        load("//a:defs.bzl", "has_cpp_aware_rule_transition", "has_java_aware_attr_transition")

        has_cpp_aware_rule_transition(name = "ccchild")

        has_java_aware_attr_transition(
            name = "javaparent",
            deps = [":ccchild"],
        )
        """);
    useConfiguration("--include_config_fragments_provider=direct");
    RequiredConfigFragmentsProvider requiredFragments =
        getConfiguredTarget("//a:javaparent").getProvider(RequiredConfigFragmentsProvider.class);
    // We consider the attribute transition over the parent -> child edge a property of the parent.
    assertThat(requiredFragments.optionsClasses()).contains(JavaOptions.class);
    // But not the child's rule transition.
    assertThat(requiredFragments.optionsClasses()).doesNotContain(CppOptions.class);
  }

  @Test
  public void starlarkAttrTransitionOnlyRequiredIfAttributeHasDeps() throws Exception {
    writeStarlarkTransitionsAndAllowList();
    scratch.file(
        "a/defs.bzl",
        """
        string_flag = rule(
            implementation = lambda ctx: [],
            build_setting = config.string(flag = True),
        )

        def _noop_transition_impl(settings, attr):
            return {}

        read_label_dep_flag = transition(
            implementation = _noop_transition_impl,
            inputs = ["//a:label_dep_flag"],
            outputs = [],
        )

        read_list_deps_flag = transition(
            implementation = _noop_transition_impl,
            inputs = ["//a:list_deps_flag"],
            outputs = [],
        )

        read_dict_deps_flag = transition(
            implementation = _noop_transition_impl,
            inputs = ["//a:dict_deps_flag"],
            outputs = [],
        )

        simple_rule = rule(implementation = lambda ctx: [])

        attr_transitions_rule = rule(
            implementation = lambda ctx: [],
            attrs = {
                "label_dep": attr.label(cfg = read_label_dep_flag),
                "list_deps": attr.label_list(cfg = read_list_deps_flag),
                "dict_deps": attr.label_keyed_string_dict(cfg = read_dict_deps_flag),
            },
        )
        """);
    scratch.file(
        "a/BUILD",
        """
        load(":defs.bzl", "attr_transitions_rule", "simple_rule", "string_flag")

        string_flag(
            name = "label_dep_flag",
            build_setting_default = "",
        )

        string_flag(
            name = "list_deps_flag",
            build_setting_default = "",
        )

        string_flag(
            name = "dict_deps_flag",
            build_setting_default = "",
        )

        string_flag(
            name = "select_flag",
            build_setting_default = "off",
        )

        config_setting(
            name = "select_flag_on",
            flag_values = {":select_flag": "on"},
        )

        simple_rule(name = "dep")

        attr_transitions_rule(name = "unset")

        attr_transitions_rule(
            name = "explicitly_empty",
            dict_deps = {},
            label_dep = None,
            list_deps = [],
        )

        attr_transitions_rule(
            name = "all_set",
            dict_deps = {":dep": "value"},
            label_dep = ":dep",
            list_deps = [":dep"],
        )

        attr_transitions_rule(
            name = "list_set",
            list_deps = [":dep"],
        )

        attr_transitions_rule(
            name = "list_select",
            list_deps = select({
                ":select_flag_on": [":dep"],
                "//conditions:default": [],
            }),
        )
        """);
    Label labelDepFlag = Label.parseCanonicalUnchecked("//a:label_dep_flag");
    Label listDepsFlag = Label.parseCanonicalUnchecked("//a:list_deps_flag");
    Label dictDepsFlag = Label.parseCanonicalUnchecked("//a:dict_deps_flag");
    Label selectFlag = Label.parseCanonicalUnchecked("//a:select_flag");

    useConfiguration("--include_config_fragments_provider=transitive_starlark_only");
    assertThat(getRequiredStarlarkOptions("//a:unset")).isEmpty();
    assertThat(getRequiredStarlarkOptions("//a:explicitly_empty")).isEmpty();
    assertThat(getRequiredStarlarkOptions("//a:all_set"))
        .containsExactly(labelDepFlag, listDepsFlag, dictDepsFlag);
    assertThat(getRequiredStarlarkOptions("//a:list_set")).containsExactly(listDepsFlag);
    // The select() resolves to an empty list, so only the flag read by the select() is required.
    assertThat(getRequiredStarlarkOptions("//a:list_select")).containsExactly(selectFlag);

    useConfiguration(
        "--include_config_fragments_provider=transitive_starlark_only", "--//a:select_flag=on");
    assertThat(getRequiredStarlarkOptions("//a:list_select"))
        .containsExactly(selectFlag, listDepsFlag);
  }

  private ImmutableSet<Label> getRequiredStarlarkOptions(String label) throws Exception {
    return getConfiguredTarget(label)
        .getProvider(RequiredConfigFragmentsProvider.class)
        .starlarkOptions();
  }

  @Test
  public void aspectInheritsTransitiveFragmentsFromBaseCT(
      @TestParameter({"DIRECT", "TRANSITIVE"}) IncludeConfigFragmentsEnum setting)
      throws Exception {
    writeStarlarkTransitionsAndAllowList();
    scratch.file(
        "a/defs.bzl",
        """
        A1Info = provider()

        def _a1_impl(target, ctx):
            return []

        a1 = aspect(implementation = _a1_impl)

        def _java_depender_impl(ctx):
            return []

        java_depender = rule(
            implementation = _java_depender_impl,
            fragments = ["java"],
            attrs = {},
        )

        def _r_impl(ctx):
            return []

        r = rule(
            implementation = _r_impl,
            attrs = {"dep": attr.label(aspects = [a1])},
        )
        """);
    scratch.file(
        "a/BUILD",
        """
        load(":defs.bzl", "java_depender", "r")

        java_depender(name = "lib")

        r(
            name = "r",
            dep = ":lib",
        )
        """);

    useConfiguration("--include_config_fragments_provider=" + setting);
    getConfiguredTarget("//a:r");
    RequiredConfigFragmentsProvider requiredFragments =
        getAspect("//a:defs.bzl%a1").getProvider(RequiredConfigFragmentsProvider.class);

    if (setting == IncludeConfigFragmentsEnum.TRANSITIVE) {
      assertThat(requiredFragments.fragmentClasses()).contains(JavaConfiguration.class);
    } else {
      assertThat(requiredFragments.fragmentClasses()).doesNotContain(JavaConfiguration.class);
    }
  }

  @Test
  public void aspectInheritsTransitiveFragmentsFromRequiredAspect(
      @TestParameter({"DIRECT", "TRANSITIVE"}) IncludeConfigFragmentsEnum setting)
      throws Exception {
    scratch.file(
        "a/defs.bzl",
        """
        A1Info = provider()

        def _a1_impl(target, ctx):
            return A1Info(var = ctx.var.get("my_var", "0"))

        a1 = aspect(implementation = _a1_impl, provides = [A1Info])

        A2Info = provider()

        def _a2_impl(target, ctx):
            return A2Info()

        a2 = aspect(implementation = _a2_impl, required_aspect_providers = [A1Info])

        def _simple_rule_impl(ctx):
            return []

        simple_rule = rule(
            implementation = _simple_rule_impl,
            attrs = {},
        )

        def _r_impl(ctx):
            return []

        r = rule(
            implementation = _r_impl,
            attrs = {"dep": attr.label(aspects = [a1, a2])},
        )
        """);
    scratch.file(
        "a/BUILD",
        """
        load(":defs.bzl", "r", "simple_rule")

        simple_rule(name = "lib")

        r(
            name = "r",
            dep = ":lib",
        )
        """);

    useConfiguration("--include_config_fragments_provider=" + setting, "--define", "my_var=1");
    getConfiguredTarget("//a:r");
    RequiredConfigFragmentsProvider requiredFragments =
        getAspect("//a:defs.bzl%a2").getProvider(RequiredConfigFragmentsProvider.class);

    if (setting == IncludeConfigFragmentsEnum.TRANSITIVE) {
      assertThat(requiredFragments.defines()).contains("my_var");
    } else {
      assertThat(requiredFragments.defines()).doesNotContain("my_var");
    }
  }

  @Test
  public void invalidStarlarkFragmentsFiltered() throws Exception {
    scratch.file(
        "a/defs.bzl",
        """
        def _my_rule_impl(ctx):
            pass

        my_rule = rule(implementation = _my_rule_impl, fragments = ["java", "doesnotexist"])
        """);
    scratch.file(
        "a/BUILD",
        """
        load(":defs.bzl", "my_rule")

        my_rule(name = "example")
        """);

    useConfiguration("--include_config_fragments_provider=direct");
    RequiredConfigFragmentsProvider requiredFragments =
        getConfiguredTarget("//a:example").getProvider(RequiredConfigFragmentsProvider.class);

    assertThat(requiredFragments.fragmentClasses()).contains(JavaConfiguration.class);
  }

  @Test
  public void aspectInErrorWithAllowAnalysisFailures() throws Exception {
    scratch.file(
        "a/defs.bzl",
        """
        def _error_aspect_impl(target, ctx):
            fail(ctx.var["FAIL_MESSAGE"])

        error_aspect = aspect(implementation = _error_aspect_impl)

        def _my_rule_impl(ctx):
            pass

        my_rule = rule(
            implementation = _my_rule_impl,
            attrs = {"dep": attr.label(aspects = [error_aspect])},
        )
        """);
    scratch.file(
        "a/BUILD",
        """
        load(":defs.bzl", "error_aspect", "my_rule")

        my_rule(name = "a")

        my_rule(
            name = "b",
            dep = ":a",
        )
        """);

    useConfiguration(
        "--allow_analysis_failures",
        "--define=FAIL_MESSAGE=abc",
        "--include_config_fragments_provider=direct");
    getConfiguredTarget("//a:b");
    RequiredConfigFragmentsProvider requiredFragments =
        getAspect("//a:defs.bzl%error_aspect").getProvider(RequiredConfigFragmentsProvider.class);

    assertThat(requiredFragments.defines()).containsExactly("FAIL_MESSAGE");
  }

  @Test
  public void configuredTargetInErrorWithAllowAnalysisFailures() throws Exception {
    scratch.file(
        "a/defs.bzl",
        """
        def _error_rule_impl(ctx):
            fail(ctx.var["FAIL_MESSAGE"])

        error_rule = rule(implementation = _error_rule_impl)
        """);
    scratch.file(
        "a/BUILD",
        """
        load(":defs.bzl", "error_rule")

        error_rule(name = "error")
        """);

    useConfiguration(
        "--allow_analysis_failures",
        "--define=FAIL_MESSAGE=abc",
        "--include_config_fragments_provider=direct");
    RequiredConfigFragmentsProvider requiredFragments =
        getConfiguredTarget("//a:error").getProvider(RequiredConfigFragmentsProvider.class);

    assertThat(requiredFragments.defines()).containsExactly("FAIL_MESSAGE");
  }

  @Test
  public void aliasWithSelectResolvesToConfigSetting() throws Exception {
    scratch.file(
        "a/BUILD",
        String.format(
            """
            config_setting(
                name = "define_x",
                define_values = {"x": "1"},
            )

            config_setting(
                name = "k8",
                constraint_values = ["%s"]
            )

            alias(
                name = "alias_to_setting",
                actual = select({":define_x": ":k8"}),
            )

            genrule(
                name = "gen",
                outs = ["gen.out"],
                cmd = select({":alias_to_setting": "touch $@"}),
            )
            """,
            TestConstants.CONSTRAINTS_PACKAGE_ROOT + "cpu:x86_64"));

    useConfiguration(
        "--define=x=1",
        "--platforms=" + TestConstants.PLATFORM_LABEL,
        "--include_config_fragments_provider=transitive");
    RequiredConfigFragmentsProvider requiredFragments =
        getConfiguredTarget("//a:gen").getProvider(RequiredConfigFragmentsProvider.class);

    assertThat(requiredFragments.defines()).containsExactly("x");
  }

  @Test
  public void provideTransitiveStarlarkOnlyMode() throws Exception {
    useConfiguration(
        "--include_config_fragments_provider=transitive_starlark_only", "--define=my_var=1");
    scratch.file(
        "a/defs.bzl",
        """
        string_flag = rule(
            implementation = lambda ctx: [],
            build_setting = config.string(flag = True),
        )
        def _impl(ctx):
            ctx.var.get("my_var") # forces dep on the --define
        my_rule = rule(
            implementation = _impl,
            fragments = ["java"], # forces dep on the Java fragment
            attrs = {"deps": attr.label_list()},
        )
        """);
    scratch.file(
        "a/BUILD",
        """
        load("//a:defs.bzl", "my_rule", "string_flag")

        string_flag(
            name = "my_flag",
            build_setting_default = "default",
        )

        my_rule(
            name = "b",
            deps = [":my_flag"],
        )

        my_rule(
            name = "a",
            deps = [":b"],
        )
        """);

    RequiredConfigFragmentsProvider aFragments =
        getConfiguredTarget("//a:a").getProvider(RequiredConfigFragmentsProvider.class);
    assertThat(aFragments.starlarkOptions())
        .containsExactly(Label.parseCanonicalUnchecked("//a:my_flag"));
    assertThat(aFragments.fragmentClasses()).isEmpty();
    assertThat(aFragments.optionsClasses()).isEmpty();
    assertThat(aFragments.defines()).isEmpty();
  }

  @Test
  public void toolchainTargetSettingsFlagsAreRequired(@TestParameter({"on", "off"}) String flag)
      throws Exception {
    scratch.file(
        "a/defs.bzl",
        """
        def _flag_impl(ctx):
            return []

        string_flag = rule(
            implementation = _flag_impl,
            build_setting = config.string(flag = True),
        )

        def _toolchain_impl(ctx):
            return [platform_common.ToolchainInfo()]

        my_toolchain = rule(implementation = _toolchain_impl)

        def _rule_impl(ctx):
            return []

        my_rule = rule(
            implementation = _rule_impl,
            toolchains = ["//a:toolchain_type"],
        )
        """);
    scratch.file(
        "a/BUILD",
        """
        load(":defs.bzl", "my_rule", "my_toolchain", "string_flag")

        string_flag(
            name = "flag",
            build_setting_default = "off",
        )

        config_setting(
            name = "flag_on",
            flag_values = {":flag": "on"},
        )

        toolchain_type(name = "toolchain_type")

        my_toolchain(name = "flagged_impl")

        my_toolchain(name = "default_impl")

        toolchain(
            name = "flagged",
            target_settings = [":flag_on"],
            toolchain = ":flagged_impl",
            toolchain_type = ":toolchain_type",
        )

        toolchain(
            name = "default",
            toolchain = ":default_impl",
            toolchain_type = ":toolchain_type",
        )

        my_rule(name = "consumer")
        """);

    useConfiguration(
        "--extra_toolchains=//a:flagged,//a:default",
        "--include_config_fragments_provider=transitive",
        "--//a:flag=" + flag);
    RequiredConfigFragmentsProvider requiredFragments =
        getConfiguredTarget("//a:consumer").getProvider(RequiredConfigFragmentsProvider.class);

    // The flag picks the toolchain, so it's required whether or not the flagged toolchain matched.
    assertThat(requiredFragments.starlarkOptions())
        .contains(Label.parseCanonicalUnchecked("//a:flag"));
  }

  /**
   * Writes a library that two configurations share and an aspect on it that reads {@code
   * //a:aspect_flag}. {@code //a:consumer} applies the aspect and returns its {@code AspectInfo}.
   * The {@code with_settings} targets evaluate the consumer with the given flag values.
   */
  private void writeTrimmedAspectFiles() throws Exception {
    scratch.overwriteFile(
        "tools/allowlists/function_transition_allowlist/BUILD",
        """
        package_group(
            name = "function_transition_allowlist",
            packages = [
                "//a/...",
            ],
        )
        """);
    scratch.file(
        "a/defs.bzl",
        """
        FlagInfo = provider(fields = ["value"])
        AspectInfo = provider(fields = ["value", "file"])
        ValuesInfo = provider(fields = ["values", "files"])

        def _flag_impl(ctx):
            return [FlagInfo(value = ctx.build_setting_value)]

        string_flag = rule(
            implementation = _flag_impl,
            build_setting = config.string(flag = True),
        )

        def _reader_impl(ctx):
            return [FlagInfo(value = ctx.attr._flag[FlagInfo].value)]

        flag_reader = rule(
            implementation = _reader_impl,
            attrs = {"_flag": attr.label(default = "//a:aspect_flag")},
        )

        def _reader_aspect_impl(target, ctx):
            value = ctx.attr._reader[FlagInfo].value
            out = ctx.actions.declare_file(target.label.name + ".aspect")
            ctx.actions.write(out, value)
            return [AspectInfo(value = value, file = out)]

        reader_aspect = aspect(
            implementation = _reader_aspect_impl,
            attrs = {"_reader": attr.label(default = "//a:reader")},
        )

        def _library_impl(ctx):
            return []

        library = rule(implementation = _library_impl)

        def _consumer_impl(ctx):
            return [ctx.attr.dep[AspectInfo]]

        consumer = rule(
            implementation = _consumer_impl,
            attrs = {
                "dep": attr.label(aspects = [reader_aspect]),
                "_consumer_flag": attr.label(default = "//a:consumer_flag"),
            },
        )

        def _settings_transition_impl(settings, attr):
            return {
                "//a:aspect_flag": attr.aspect_flag,
                "//a:consumer_flag": attr.consumer_flag,
            }

        settings_transition = transition(
            implementation = _settings_transition_impl,
            inputs = [],
            outputs = ["//a:aspect_flag", "//a:consumer_flag"],
        )

        def _with_settings_impl(ctx):
            return [ctx.attr.dep[AspectInfo]]

        with_settings = rule(
            implementation = _with_settings_impl,
            cfg = settings_transition,
            attrs = {
                "dep": attr.label(),
                "aspect_flag": attr.string(),
                "consumer_flag": attr.string(),
            },
        )

        def _collect_impl(ctx):
            return [ValuesInfo(
                values = [dep[AspectInfo].value for dep in ctx.attr.deps],
                files = [dep[AspectInfo].file for dep in ctx.attr.deps],
            )]

        collect = rule(
            implementation = _collect_impl,
            attrs = {"deps": attr.label_list()},
        )
        """);
    scratch.file(
        "a/BUILD",
        """
        load(
            ":defs.bzl",
            "collect",
            "consumer",
            "flag_reader",
            "library",
            "string_flag",
            "with_settings",
        )

        string_flag(
            name = "aspect_flag",
            build_setting_default = "default",
        )

        string_flag(
            name = "consumer_flag",
            build_setting_default = "default",
        )

        flag_reader(name = "reader")

        library(name = "lib")

        consumer(
            name = "consumer",
            dep = ":lib",
        )

        alias(
            name = "lib_alias",
            actual = ":lib",
        )

        consumer(
            name = "alias_consumer",
            dep = ":lib_alias",
        )

        with_settings(
            name = "one",
            aspect_flag = "one",
            consumer_flag = "x",
            dep = ":consumer",
        )

        with_settings(
            name = "two",
            aspect_flag = "two",
            consumer_flag = "x",
            dep = ":consumer",
        )

        with_settings(
            name = "one_other_consumer_flag",
            aspect_flag = "one",
            consumer_flag = "y",
            dep = ":consumer",
        )

        with_settings(
            name = "alias_one",
            aspect_flag = "one",
            consumer_flag = "x",
            dep = ":alias_consumer",
        )

        with_settings(
            name = "alias_two",
            aspect_flag = "two",
            consumer_flag = "x",
            dep = ":alias_consumer",
        )

        collect(
            name = "aspect_flag_differs",
            deps = [
                ":one",
                ":two",
            ],
        )

        collect(
            name = "consumer_flag_differs",
            deps = [
                ":one",
                ":one_other_consumer_flag",
            ],
        )

        collect(
            name = "aspect_flag_differs_through_alias",
            deps = [
                ":alias_one",
                ":alias_two",
            ],
        )
        """);
    useConfiguration("--include_config_fragments_provider=transitive", "--trim_configured_targets");
  }

  private StructImpl getValuesInfo(String label) throws Exception {
    return (StructImpl)
        getConfiguredTarget(label)
            .get(
                new StarlarkProvider.Key(
                    keyForBuild(Label.parseCanonicalUnchecked("//a:defs.bzl")), "ValuesInfo"));
  }

  @Test
  public void trimmedAspectUsesRequesterConfiguration() throws Exception {
    writeTrimmedAspectFiles();

    StructImpl info = getValuesInfo("//a:aspect_flag_differs");

    // Only the aspect reads //a:aspect_flag.
    assertThat((List<?>) info.getValue("values")).containsExactly("one", "two").inOrder();
    List<?> files = (List<?>) info.getValue("files");
    assertThat(files.get(0)).isNotEqualTo(files.get(1));
  }

  @Test
  public void trimmedAspectThroughAliasUsesRequesterConfiguration() throws Exception {
    writeTrimmedAspectFiles();

    StructImpl info = getValuesInfo("//a:aspect_flag_differs_through_alias");

    assertThat((List<?>) info.getValue("values")).containsExactly("one", "two").inOrder();
  }

  @Test
  public void trimmedAspectKeepsItsOutputWhenAnUnreadSettingDiffers() throws Exception {
    writeTrimmedAspectFiles();

    StructImpl info = getValuesInfo("//a:consumer_flag_differs");

    // Both aspects return the same value, but each owns its output.
    assertThat((List<?>) info.getValue("values")).containsExactly("one", "one").inOrder();
    List<?> files = (List<?>) info.getValue("files");
    assertThat(files.get(0)).isNotEqualTo(files.get(1));
  }

  @Test
  public void trimmedAspectsThatWriteTheSameFilesAgreeAfterNativeOptionTransitions()
      throws Exception {
    scratch.file(
        "c/defs.bzl",
        """
        FlagInfo = provider(fields = ["value"])
        SharedInfo = provider(fields = ["file", "files"])
        LinkInfo = provider(fields = ["paths"])

        def _string_flag_impl(ctx):
            return [FlagInfo(value = ctx.build_setting_value)]

        string_flag = rule(
            implementation = _string_flag_impl,
            build_setting = config.string(flag = True),
        )

        def _reader_impl(ctx):
            return [FlagInfo(value = ctx.attr._flag[FlagInfo].value)]

        flag_reader = rule(
            implementation = _reader_impl,
            attrs = {"_flag": attr.label(default = "//c:extra_flag")},
        )

        # Both aspects write <name>.shared, like go_proto_aspect_services and
        # go_proto_aspect_no_services write the same Go archives.
        def _shared_impl(target, ctx):
            out = ctx.actions.declare_file(target.label.name + ".shared")
            ctx.actions.write(
                out,
                "\\n".join([dep[SharedInfo].file.path for dep in ctx.rule.attr.deps]),
            )
            return [SharedInfo(
                file = out,
                files = depset(
                    [out],
                    transitive = [dep[SharedInfo].files for dep in ctx.rule.attr.deps],
                ),
            )]

        aspect_with_extra = aspect(
            implementation = _shared_impl,
            attr_aspects = ["deps"],
            attrs = {"_extra": attr.label(default = "//c:reader")},
        )

        plain_aspect = aspect(
            implementation = _shared_impl,
            attr_aspects = ["deps"],
        )

        def _library_impl(ctx):
            return []

        library = rule(
            implementation = _library_impl,
            attrs = {"deps": attr.label_list()},
        )

        def _consumer_impl(ctx):
            return [ctx.attr.dep[SharedInfo]]

        consumer_with_extra = rule(
            implementation = _consumer_impl,
            attrs = {"dep": attr.label(aspects = [aspect_with_extra])},
        )

        plain_consumer = rule(
            implementation = _consumer_impl,
            attrs = {"dep": attr.label(aspects = [plain_aspect])},
        )

        # Like the configuration of exec_binary tools: changes a native option and a build setting
        # that only aspect_with_extra requires.
        def _tool_transition_impl(settings, attr):
            return {
                "//command_line_option:features": ["tool"],
                "//c:extra_flag": "x",
            }

        tool_transition = transition(
            implementation = _tool_transition_impl,
            inputs = [],
            outputs = ["//command_line_option:features", "//c:extra_flag"],
        )

        # Like a linker, gets the files that both aspects write for //c:d.
        def _tool_impl(ctx):
            return [LinkInfo(paths = [
                file.path
                for dep in ctx.attr.deps
                for file in dep[SharedInfo].files.to_list()
                if file.basename == "d.shared"
            ])]

        tool = rule(
            implementation = _tool_impl,
            cfg = tool_transition,
            attrs = {"deps": attr.label_list()},
        )

        def _top_impl(ctx):
            return [ctx.attr.tool[LinkInfo]]

        top = rule(
            implementation = _top_impl,
            attrs = {"tool": attr.label()},
        )
        """);
    scratch.file(
        "c/BUILD",
        """
        load(
            ":defs.bzl",
            "consumer_with_extra",
            "flag_reader",
            "library",
            "plain_consumer",
            "string_flag",
            "tool",
            "top",
        )

        string_flag(
            name = "extra_flag",
            build_setting_default = "default",
        )

        flag_reader(name = "reader")

        library(name = "d")

        library(
            name = "q1",
            deps = [":d"],
        )

        library(
            name = "q2",
            deps = [":d"],
        )

        consumer_with_extra(
            name = "consumer_with_extra",
            dep = ":q1",
        )

        plain_consumer(
            name = "plain_consumer",
            dep = ":q2",
        )

        tool(
            name = "tool",
            deps = [
                ":consumer_with_extra",
                ":plain_consumer",
            ],
        )

        top(
            name = "top",
            tool = ":tool",
        )
        """);
    useConfiguration("--include_config_fragments_provider=transitive", "--trim_configured_targets");

    StructImpl info =
        (StructImpl)
            getConfiguredTarget("//c:top")
                .get(
                    new StarlarkProvider.Key(
                        keyForBuild(Label.parseCanonicalUnchecked("//c:defs.bzl")), "LinkInfo"));

    // In the tool's configuration, only aspect_with_extra requires //c:extra_flag, which differs
    // from the top-level configuration. Both aspects must still evaluate //c:d in one
    // configuration, or the tool gets two different files for //c:d.
    List<?> paths = (List<?>) info.getValue("paths");
    assertThat(paths).hasSize(2);
    assertThat(paths.get(0)).isEqualTo(paths.get(1));
  }

  @Test
  public void trimmedAspectPreservesCustomExecScopePartnerFlag() throws Exception {
    scratch.overwriteFile(
        "tools/allowlists/function_transition_allowlist/BUILD",
        """
        package_group(
            name = "function_transition_allowlist",
            packages = [
                "//d/...",
            ],
        )
        """);
    scratch.file(
        "d/defs.bzl",
        """
        FlagInfo = provider(fields = ["value"])
        AspectInfo = provider(fields = ["target_value", "exec_value"])

        def _string_flag_impl(ctx):
            return [FlagInfo(value = ctx.build_setting_value)]

        string_flag = rule(
            implementation = _string_flag_impl,
            build_setting = config.string(flag = True),
            attrs = {"scope": attr.string(default = "universal")},
        )

        def _reader_impl(ctx):
            return [FlagInfo(value = ctx.attr._flag[FlagInfo].value)]

        flag_reader = rule(
            implementation = _reader_impl,
            attrs = {"_flag": attr.label(default = "//d:target_flag")},
        )

        def _aspect_impl(target, ctx):
            return [AspectInfo(
                target_value = ctx.attr._target_reader[FlagInfo].value,
                exec_value = ctx.attr._exec_reader[FlagInfo].value,
            )]

        exec_aspect = aspect(
            implementation = _aspect_impl,
            attrs = {
                "_target_reader": attr.label(default = "//d:reader"),
                "_exec_reader": attr.label(default = "//d:reader", cfg = "exec"),
            },
        )

        def _library_impl(ctx):
            return []

        library = rule(implementation = _library_impl)

        def _set_flags_impl(settings, attr):
            return {
                "//d:target_flag": "custom_target",
                "//d:host_flag": attr.host_val,
            }

        set_flags = transition(
            implementation = _set_flags_impl,
            inputs = [],
            outputs = ["//d:target_flag", "//d:host_flag"],
        )

        def _consumer_impl(ctx):
            return [ctx.attr.dep[AspectInfo]]

        consumer = rule(
            implementation = _consumer_impl,
            cfg = set_flags,
            attrs = {
                "dep": attr.label(aspects = [exec_aspect]),
                "host_val": attr.string(),
            },
        )
        """);
    scratch.file(
        "d/BUILD",
        """
        load(":defs.bzl", "consumer", "flag_reader", "library", "string_flag")

        string_flag(
            name = "host_flag",
            build_setting_default = "host_default",
            scope = "universal",
        )

        string_flag(
            name = "target_flag",
            build_setting_default = "target_default",
            scope = "exec:--//d:host_flag",
        )

        flag_reader(name = "reader")

        library(name = "lib")

        consumer(
            name = "consumer_one",
            dep = ":lib",
            host_val = "host_one",
        )

        consumer(
            name = "consumer_two",
            dep = ":lib",
            host_val = "host_two",
        )
        """);
    useConfiguration(
        "--incompatible_exclude_starlark_flags_from_exec_config",
        "--include_config_fragments_provider=transitive",
        "--trim_configured_targets");

    StarlarkProvider.Key aspectInfoKey =
        new StarlarkProvider.Key(
            keyForBuild(Label.parseCanonicalUnchecked("//d:defs.bzl")), "AspectInfo");
    StructImpl infoOne = (StructImpl) getConfiguredTarget("//d:consumer_one").get(aspectInfoKey);
    StructImpl infoTwo = (StructImpl) getConfiguredTarget("//d:consumer_two").get(aspectInfoKey);

    assertThat(infoOne.getValue("target_value")).isEqualTo("custom_target");
    assertThat(infoOne.getValue("exec_value")).isEqualTo("host_one");
    assertThat(infoTwo.getValue("target_value")).isEqualTo("custom_target");
    assertThat(infoTwo.getValue("exec_value")).isEqualTo("host_two");
  }

  private void writeTrimmingRules() throws Exception {
    scratch.overwriteFile(
        "tools/allowlists/function_transition_allowlist/BUILD",
        """
        package_group(
            name = "function_transition_allowlist",
            packages = ["//a/..."],
        )
        """);
    scratch.file(
        "a/defs.bzl",
        """
        string_flag = rule(
            implementation = lambda ctx: [],
            build_setting = config.string(flag = True),
        )

        simple_rule = rule(
            implementation = lambda ctx: [],
            attrs = {"deps": attr.label_list()},
        )

        exempt_rule = rule(
            implementation = lambda ctx: [],
            attrs = {"deps": attr.label_list()},
        )

        set_flag = transition(
            implementation = lambda settings, attr: {"//a:flag": attr.flag_val},
            inputs = [],
            outputs = ["//a:flag"],
        )

        with_flag = rule(
            implementation = lambda ctx: [],
            cfg = set_flag,
            attrs = {
                "deps": attr.label_list(),
                "flag_val": attr.string(),
            },
        )
        """);
  }

  @Test
  public void trimConfiguredTargets_preservesTargetIdentity() throws Exception {
    writeTrimmingRules();
    scratch.file(
        "a/BUILD",
        """
        load(":defs.bzl", "simple_rule", "string_flag", "with_flag")

        string_flag(
            name = "flag",
            build_setting_default = "default",
        )

        simple_rule(name = "unrequired")

        simple_rule(
            name = "required",
            deps = [":flag"],
        )

        with_flag(
            name = "cfg_one",
            deps = [":unrequired", ":required"],
            flag_val = "one",
        )

        with_flag(
            name = "cfg_two",
            deps = [":unrequired", ":required"],
            flag_val = "two",
        )

        simple_rule(
            name = "top",
            deps = [":cfg_one", ":cfg_two"],
        )
        """);
    useConfiguration("--trim_configured_targets");

    ConfiguredTarget top = getConfiguredTarget("//a:top");
    ConfiguredTarget cfgOne = getDirectPrerequisite(top, "//a:cfg_one");
    ConfiguredTarget cfgTwo = getDirectPrerequisite(top, "//a:cfg_two");

    assertThat(getDirectPrerequisite(cfgOne, "//a:unrequired"))
        .isNotSameInstanceAs(getDirectPrerequisite(cfgTwo, "//a:unrequired"));
    assertThat(getDirectPrerequisite(cfgOne, "//a:required"))
        .isNotSameInstanceAs(getDirectPrerequisite(cfgTwo, "//a:required"));
  }

  @Test
  public void trimConfiguredTargets_attrTransitionOnEmptyAttribute() throws Exception {
    writeTrimmingRules();
    scratch.file(
        "a/attr_transition_defs.bzl",
        """
        read_flag = transition(
            implementation = lambda settings, attr: {},
            inputs = ["//a:flag"],
            outputs = [],
        )

        reads_flag_on_attr = rule(
            implementation = lambda ctx: [],
            attrs = {"deps": attr.label_list(cfg = read_flag)},
        )
        """);
    scratch.file(
        "a/BUILD",
        """
        load(":attr_transition_defs.bzl", "reads_flag_on_attr")
        load(":defs.bzl", "simple_rule", "string_flag", "with_flag")

        string_flag(
            name = "flag",
            build_setting_default = "default",
        )

        simple_rule(name = "leaf")

        reads_flag_on_attr(name = "empty_attr")

        reads_flag_on_attr(
            name = "nonempty_attr",
            deps = [":leaf"],
        )

        with_flag(
            name = "cfg_one",
            deps = [":empty_attr", ":nonempty_attr"],
            flag_val = "one",
        )

        with_flag(
            name = "cfg_two",
            deps = [":empty_attr", ":nonempty_attr"],
            flag_val = "two",
        )

        simple_rule(
            name = "top",
            deps = [":cfg_one", ":cfg_two"],
        )
        """);
    useConfiguration(
        "--include_config_fragments_provider=transitive_starlark_only",
        "--trim_configured_targets");

    ConfiguredTarget top = getConfiguredTarget("//a:top");
    ConfiguredTarget cfgOne = getDirectPrerequisite(top, "//a:cfg_one");
    ConfiguredTarget cfgTwo = getDirectPrerequisite(top, "//a:cfg_two");

    for (ConfiguredTarget config : ImmutableList.of(cfgOne, cfgTwo)) {
      assertThat(
              getDirectPrerequisite(config, "//a:empty_attr")
                  .getProvider(RequiredConfigFragmentsProvider.class)
                  .starlarkOptions())
          .isEmpty();
      assertThat(
              getDirectPrerequisite(config, "//a:nonempty_attr")
                  .getProvider(RequiredConfigFragmentsProvider.class)
                  .starlarkOptions())
          .containsExactly(Label.parseCanonicalUnchecked("//a:flag"));
    }
  }

  @Test
  public void trimConfiguredTargetsExemptRules() throws Exception {
    writeTrimmingRules();
    scratch.file(
        "a/BUILD",
        """
        load(":defs.bzl", "exempt_rule", "simple_rule", "string_flag", "with_flag")

        string_flag(
            name = "flag",
            build_setting_default = "default",
        )

        string_flag(
            name = "other_flag",
            build_setting_default = "default",
        )

        exempt_rule(
            name = "exempt",
            deps = [":other_flag"],
        )

        filegroup(
            name = "fg",
            srcs = [":exempt"],
        )

        alias(
            name = "wrapped_exempt",
            actual = ":fg",
        )

        simple_rule(
            name = "parent_of_exempt",
            deps = [":wrapped_exempt"],
        )

        with_flag(
            name = "cfg_one",
            deps = [":exempt", ":wrapped_exempt"],
            flag_val = "one",
        )

        with_flag(
            name = "cfg_two",
            deps = [":exempt", ":wrapped_exempt"],
            flag_val = "two",
        )

        simple_rule(
            name = "top",
            deps = [":cfg_one", ":cfg_two"],
        )
        """);
    useConfiguration(
        "--include_config_fragments_provider=transitive_starlark_only",
        "--trim_configured_targets",
        "--trim_configured_targets_exempt_rules=exempt_rule");

    ConfiguredTarget top = getConfiguredTarget("//a:top");
    ConfiguredTarget cfgOne = getDirectPrerequisite(top, "//a:cfg_one");
    ConfiguredTarget cfgTwo = getDirectPrerequisite(top, "//a:cfg_two");

    assertThat(getDirectPrerequisite(cfgOne, "//a:exempt"))
        .isNotSameInstanceAs(getDirectPrerequisite(cfgTwo, "//a:exempt"));
    assertThat(getDirectPrerequisite(cfgOne, "//a:wrapped_exempt"))
        .isNotSameInstanceAs(getDirectPrerequisite(cfgTwo, "//a:wrapped_exempt"));

    // Exempt rules still populate RequiredConfigFragmentsProvider for non-exempt parents.
    RequiredConfigFragmentsProvider parentFragments =
        getConfiguredTarget("//a:parent_of_exempt")
            .getProvider(RequiredConfigFragmentsProvider.class);
    assertThat(parentFragments.starlarkOptions())
        .containsExactly(Label.parseCanonicalUnchecked("//a:other_flag"));
  }

  private void invalidateFiles(String... paths) throws Exception {
    ModifiedFileSet.Builder builder = ModifiedFileSet.builder();
    for (String path : paths) {
      builder.modify(PathFragment.create(path));
    }
    skyframeExecutor.invalidateFilesUnderPathForTesting(
        reporter, builder.build(), Root.fromPath(rootDirectory));
  }

  private void writeTwoFlagTrimmingSetup() throws Exception {
    scratch.overwriteFile(
        "tools/allowlists/function_transition_allowlist/BUILD",
        """
        package_group(
            name = "function_transition_allowlist",
            packages = ["//a/..."],
        )
        """);
    scratch.file(
        "a/defs.bzl",
        """
        string_flag = rule(
            implementation = lambda ctx: [],
            build_setting = config.string(flag = True),
        )

        simple_rule = rule(
            implementation = lambda ctx: [],
            attrs = {"deps": attr.label_list()},
        )

        def _gen_impl(ctx):
            out = ctx.actions.declare_file("shared.out")
            ctx.actions.write(out, ctx.attr.content)
            return [DefaultInfo(files = depset([out]))]

        gen_rule = rule(
            implementation = _gen_impl,
            attrs = {"content": attr.string()},
        )

        set_f1 = transition(
            implementation = lambda settings, attr: {"//flags1:f1": "on"},
            inputs = [],
            outputs = ["//flags1:f1"],
        )

        set_f2 = transition(
            implementation = lambda settings, attr: {"//flags2:f2": "on"},
            inputs = [],
            outputs = ["//flags2:f2"],
        )

        with_f1 = rule(
            implementation = lambda ctx: [],
            cfg = set_f1,
            attrs = {"deps": attr.label_list()},
        )

        with_f2 = rule(
            implementation = lambda ctx: [],
            cfg = set_f2,
            attrs = {"deps": attr.label_list()},
        )
        """);
    scratch.file(
        "flags1/BUILD",
        """
        load("//a:defs.bzl", "string_flag")

        package(default_visibility = ["//visibility:public"])

        string_flag(
            name = "f1",
            build_setting_default = "default",
        )
        """);
    scratch.file(
        "flags2/BUILD",
        """
        load("//a:defs.bzl", "string_flag")

        package(default_visibility = ["//visibility:public"])

        string_flag(
            name = "f2",
            build_setting_default = "default",
        )
        """);
  }

  private static ConfiguredTarget findTargetByLabel(
      Iterable<ConfiguredTarget> targets, String label) {
    Label expected = Label.parseCanonicalUnchecked(label);
    for (ConfiguredTarget target : targets) {
      if (target.getOriginalLabel().equals(expected)) {
        return target;
      }
    }
    throw new AssertionError("Target not found: " + label);
  }

  @Test
  public void trimConfiguredTargets_retargetedAliasReturnsCurrentOutput() throws Exception {
    writeTrimmingRules();
    useConfiguration("--trim_configured_targets", "--trim_configured_targets_exempt_rules=genrule");

    for (String actual : ImmutableList.of("before", "after")) {
      scratch.overwriteFile(
          "a/BUILD",
          """
          load(":defs.bzl", "simple_rule", "string_flag", "with_flag")
          string_flag(name = "flag", build_setting_default = "default")
          genrule(name = "before", outs = ["before.txt"], cmd = "touch $@")
          genrule(name = "after", outs = ["after.txt"], cmd = "touch $@")
          alias(name = "alias", actual = ":%s")
          filegroup(name = "wrapper", srcs = [":alias"])
          deps = [":wrapper", ":before", ":after"]
          with_flag(name = "one", deps = deps, flag_val = "one")
          with_flag(name = "two", deps = deps, flag_val = "two")
          simple_rule(name = "top", deps = [":one", ":two"])
          """
              .formatted(actual));
      invalidateFiles("a/BUILD");
      var result =
          update(
              ImmutableList.of("//a:top"),
              /* keepGoing= */ false,
              LOADING_PHASE_THREADS,
              /* doAnalysis= */ true,
              new EventBus());
      var top = Iterables.getOnlyElement(result.getTargetsToBuild());
      for (String config : ImmutableList.of("//a:one", "//a:two")) {
        var branch = getDirectPrerequisite(top, config);
        assertThat(getFilesToBuild(getDirectPrerequisite(branch, "//a:wrapper")).getSingleton())
            .isEqualTo(
                getFilesToBuild(getDirectPrerequisite(branch, "//a:" + actual)).getSingleton());
      }
    }
  }

  @Test
  public void trimConfiguredTargets_incrementalBrokenUnrequiredFlag() throws Exception {
    writeTwoFlagTrimmingSetup();
    scratch.file(
        "a/BUILD",
        """
        load(":defs.bzl", "simple_rule", "with_f1", "with_f2")

        simple_rule(name = "lib")

        with_f1(
            name = "consumer_one",
            deps = [":lib"],
        )

        with_f2(
            name = "consumer_two",
            deps = [":lib"],
        )
        """);
    useConfiguration(
        "--include_config_fragments_provider=transitive_starlark_only",
        "--trim_configured_targets");

    AnalysisResult result1 =
        update(
            ImmutableList.of("//a:consumer_one", "//a:consumer_two"),
            /* keepGoing= */ false,
            LOADING_PHASE_THREADS,
            /* doAnalysis= */ true,
            new EventBus());
    ConfiguredTarget consumerOne =
        findTargetByLabel(result1.getTargetsToBuild(), "//a:consumer_one");
    ConfiguredTarget consumerTwo =
        findTargetByLabel(result1.getTargetsToBuild(), "//a:consumer_two");
    ConfiguredTarget lib1 = getDirectPrerequisite(consumerOne, "//a:lib");
    ConfiguredTarget lib2 = getDirectPrerequisite(consumerTwo, "//a:lib");
    assertThat(lib1).isNotSameInstanceAs(lib2);

    Label brokenFlag = Label.parseCanonicalUnchecked("//flags1:f1");
    Label survivingFlag = Label.parseCanonicalUnchecked("//flags2:f2");
    scratch.overwriteFile("flags1/BUILD", "syntax error {{{");
    invalidateFiles("flags1/BUILD");

    AnalysisResult result2 =
        update(
            ImmutableList.of("//a:consumer_two"),
            /* keepGoing= */ false,
            LOADING_PHASE_THREADS,
            /* doAnalysis= */ true,
            new EventBus());
    assertThat(result2.hasError()).isFalse();
    ConfiguredTarget rebuiltConsumer = Iterables.getOnlyElement(result2.getTargetsToBuild());
    ConfiguredTarget rebuiltLib = getDirectPrerequisite(rebuiltConsumer, "//a:lib");
    BuildConfigurationValue rebuiltConfig = getConfiguration(rebuiltLib);
    assertThat(rebuiltConfig.getOptions().getStarlarkOptions()).containsEntry(survivingFlag, "on");
    assertThat(rebuiltConfig.getOptions().getStarlarkOptions()).doesNotContainKey(brokenFlag);
  }

  @Test
  public void trimConfiguredTargets_incrementalTargetEdit() throws Exception {
    writeTwoFlagTrimmingSetup();
    scratch.file(
        "a/BUILD",
        """
        load(":defs.bzl", "simple_rule", "with_f1", "with_f2")

        simple_rule(name = "lib")

        with_f1(
            name = "consumer_one",
            deps = [":lib"],
        )

        with_f2(
            name = "consumer_two",
            deps = [":lib"],
        )
        """);
    useConfiguration(
        "--include_config_fragments_provider=transitive_starlark_only",
        "--trim_configured_targets");

    AnalysisResult result1 =
        update(
            ImmutableList.of("//a:consumer_one", "//a:consumer_two"),
            /* keepGoing= */ false,
            LOADING_PHASE_THREADS,
            /* doAnalysis= */ true,
            new EventBus());
    ConfiguredTarget consumerOne =
        findTargetByLabel(result1.getTargetsToBuild(), "//a:consumer_one");
    ConfiguredTarget consumerTwo =
        findTargetByLabel(result1.getTargetsToBuild(), "//a:consumer_two");
    ConfiguredTarget lib1 = getDirectPrerequisite(consumerOne, "//a:lib");
    assertThat(lib1).isNotSameInstanceAs(getDirectPrerequisite(consumerTwo, "//a:lib"));

    Label flag = Label.parseCanonicalUnchecked("//flags2:f2");

    scratch.overwriteFile(
        "a/BUILD",
        String.format(
            """
            load(":defs.bzl", "simple_rule", "with_f1", "with_f2")

            simple_rule(
                name = "lib",
                deps = ["%s"],
            )

            with_f1(
                name = "consumer_one",
                deps = [":lib"],
            )

            with_f2(
                name = "consumer_two",
                deps = [":lib"],
            )
            """,
            flag));
    invalidateFiles("a/BUILD");

    AnalysisResult result2 =
        update(
            ImmutableList.of("//a:consumer_two"),
            /* keepGoing= */ false,
            LOADING_PHASE_THREADS,
            /* doAnalysis= */ true,
            new EventBus());
    ConfiguredTarget rebuiltConsumer = Iterables.getOnlyElement(result2.getTargetsToBuild());
    ConfiguredTarget rebuiltLib = getDirectPrerequisite(rebuiltConsumer, "//a:lib");
    assertThat(rebuiltLib.getProvider(RequiredConfigFragmentsProvider.class).starlarkOptions())
        .containsExactly(flag);
    assertThat(getConfiguration(rebuiltLib).getOptions().getStarlarkOptions())
        .containsEntry(flag, "on");
  }

  @Test
  public void trimConfiguredTargets_incrementalActionConflictDetection() throws Exception {
    writeTwoFlagTrimmingSetup();
    scratch.file(
        "a/BUILD",
        """
        load(":defs.bzl", "gen_rule", "with_f1", "with_f2")

        gen_rule(
            name = "lib",
            content = "from_lib",
        )

        gen_rule(
            name = "conflict_gen",
            content = "from_conflict",
        )

        with_f1(
            name = "consumer_one",
            deps = [":lib"],
        )

        with_f2(
            name = "consumer_two",
            deps = [":lib"],
        )

        with_f1(
            name = "conflict_one",
            deps = [":conflict_gen"],
        )

        with_f2(
            name = "conflict_two",
            deps = [":conflict_gen"],
        )
        """);
    useConfiguration(
        "--include_config_fragments_provider=transitive_starlark_only",
        "--trim_configured_targets");

    // Build 1 shares //a:lib across consumer_one and consumer_two.
    AnalysisResult result1 =
        update(
            ImmutableList.of("//a:consumer_one", "//a:consumer_two"),
            /* keepGoing= */ false,
            LOADING_PHASE_THREADS,
            /* doAnalysis= */ true,
            new EventBus());
    ConfiguredTarget consumerOne =
        findTargetByLabel(result1.getTargetsToBuild(), "//a:consumer_one");
    ConfiguredTarget consumerTwo =
        findTargetByLabel(result1.getTargetsToBuild(), "//a:consumer_two");
    ConfiguredTarget lib1 = getDirectPrerequisite(consumerOne, "//a:lib");
    assertThat(lib1).isNotSameInstanceAs(getDirectPrerequisite(consumerTwo, "//a:lib"));

    // The cached writer still conflicts with a fresh writer in the same configuration.
    reporter.removeHandler(failFastHandler);
    assertThrows(
        ViewCreationFailedException.class,
        () ->
            update(
                ImmutableList.of("//a:consumer_two", "//a:conflict_two"),
                /* keepGoing= */ false,
                LOADING_PHASE_THREADS,
                /* doAnalysis= */ true,
                new EventBus()));
    assertContainsEvent("file 'a/shared.out' is generated by these conflicting actions");
  }

  @Test
  public void trimConfiguredTargets_sharedTargetAnalysisError(@TestParameter boolean keepGoing)
      throws Exception {
    writeTrimmingRules();
    scratch.file(
        "a/fail_defs.bzl",
        """
        failing_rule = rule(
            implementation = lambda ctx: fail("boom_in_shared_rule"),
        )
        """);
    scratch.file(
        "a/BUILD",
        """
        load(":defs.bzl", "string_flag", "with_flag")
        load(":fail_defs.bzl", "failing_rule")

        string_flag(
            name = "flag",
            build_setting_default = "default",
        )

        failing_rule(name = "failing")

        with_flag(
            name = "cfg_one",
            deps = [":failing"],
            flag_val = "one",
        )

        with_flag(
            name = "cfg_two",
            deps = [":failing"],
            flag_val = "two",
        )
        """);
    useConfiguration(
        "--include_config_fragments_provider=transitive_starlark_only",
        "--trim_configured_targets");

    reporter.removeHandler(failFastHandler);
    if (keepGoing) {
      AnalysisResult result =
          update(
              ImmutableList.of("//a:cfg_one", "//a:cfg_two"),
              /* keepGoing= */ true,
              LOADING_PHASE_THREADS,
              /* doAnalysis= */ true,
              new EventBus());
      assertThat(result.hasError()).isTrue();
      assertThat(result.getTargetsToBuild()).isEmpty();
    } else {
      assertThrows(
          ViewCreationFailedException.class,
          () ->
              update(
                  ImmutableList.of("//a:cfg_one", "//a:cfg_two"),
                  /* keepGoing= */ false,
                  LOADING_PHASE_THREADS,
                  /* doAnalysis= */ true,
                  new EventBus()));
    }
    assertContainsEvent("boom_in_shared_rule");
  }

  @Test
  public void configFeatureFlagIncludedInRequiredFragments() throws Exception {
    scratch.file(
        "a/BUILD",
        """
        config_feature_flag(
            name = "flag_a",
            allowed_values = ["on", "off"],
            default_value = "off",
        )

        config_setting(
            name = "flag_a_on",
            flag_values = {":flag_a": "on"},
        )

        genrule(
            name = "gen_from_src",
            srcs = [":flag_a"],
            outs = ["gen_from_src.out"],
            cmd = "touch $@",
        )

        genrule(
            name = "gen_from_select",
            srcs = select({
                ":flag_a_on": [],
                "//conditions:default": [],
            }),
            outs = ["gen_from_select.out"],
            cmd = "touch $@",
        )
        """);
    useConfiguration("--include_config_fragments_provider=transitive");

    RequiredConfigFragmentsProvider srcFragments =
        getConfiguredTarget("//a:gen_from_src").getProvider(RequiredConfigFragmentsProvider.class);
    assertThat(srcFragments.starlarkOptions())
        .contains(Label.parseCanonicalUnchecked("//a:flag_a"));

    RequiredConfigFragmentsProvider selectFragments =
        getConfiguredTarget("//a:gen_from_select")
            .getProvider(RequiredConfigFragmentsProvider.class);
    assertThat(selectFragments.starlarkOptions())
        .contains(Label.parseCanonicalUnchecked("//a:flag_a"));
  }

  @Test
  public void customExecScopePartnerFlagIncludedInRequiredFragments() throws Exception {
    scratch.file(
        "a/defs.bzl",
        """
        def _flag_impl(ctx):
            return []

        string_flag = rule(
            implementation = _flag_impl,
            build_setting = config.string(flag = True),
            attrs = {"scope": attr.string(default = "universal")},
        )
        """);
    scratch.file(
        "a/BUILD",
        """
        load(":defs.bzl", "string_flag")

        string_flag(
            name = "host_flag",
            build_setting_default = "host_default",
            scope = "universal",
        )

        string_flag(
            name = "target_flag",
            build_setting_default = "target_default",
            scope = "exec:--//a:host_flag",
        )

        genrule(
            name = "gen",
            srcs = [":target_flag"],
            outs = ["gen.out"],
            cmd = "touch $@",
        )
        """);
    useConfiguration("--include_config_fragments_provider=transitive");

    RequiredConfigFragmentsProvider requiredFragments =
        getConfiguredTarget("//a:gen").getProvider(RequiredConfigFragmentsProvider.class);
    assertThat(requiredFragments.starlarkOptions())
        .containsAtLeast(
            Label.parseCanonicalUnchecked("//a:target_flag"),
            Label.parseCanonicalUnchecked("//a:host_flag"));
  }

  @Test
  public void trimmedAspect_splitTransitionPreservesBranchesForAspectFlag() throws Exception {
    writeTrimmingRules();
    scratch.overwriteFile(
        "a/defs.bzl",
        """
        FlagInfo = provider(fields = ["value"])
        SplitInfo = provider(fields = ["by_key"])

        string_flag = rule(
            implementation = lambda ctx: FlagInfo(value = ctx.build_setting_value),
            build_setting = config.string(flag = True),
        )

        reader = rule(
            implementation = lambda ctx: FlagInfo(value = ctx.attr._flag[FlagInfo].value),
            attrs = {"_flag": attr.label(default = "//a:aspect_flag")},
        )

        reading_aspect = aspect(
            implementation = lambda target, ctx: [FlagInfo(value = ctx.attr._reader[FlagInfo].value)],
            attrs = {"_reader": attr.label(default = "//a:reader")},
        )

        leaf = rule(implementation = lambda ctx: [])

        split_on_aspect_flag = transition(
            implementation = lambda settings, attr: {
                "one": {"//a:aspect_flag": "one"},
                "two": {"//a:aspect_flag": "two"},
            },
            inputs = [],
            outputs = ["//a:aspect_flag"],
        )

        splitter = rule(
            implementation = lambda ctx: [
                SplitInfo(
                    by_key = {k: v[FlagInfo].value for k, v in ctx.split_attr.dep.items()},
                ),
            ],
            attrs = {
                "dep": attr.label(cfg = split_on_aspect_flag, aspects = [reading_aspect]),
            },
        )
        """);
    scratch.file(
        "a/BUILD",
        """
        load(":defs.bzl", "leaf", "reader", "splitter", "string_flag")

        string_flag(
            name = "aspect_flag",
            build_setting_default = "default",
        )

        reader(name = "reader")

        leaf(name = "lib")

        splitter(
            name = "top",
            dep = ":lib",
        )
        """);
    useConfiguration(
        "--include_config_fragments_provider=transitive_starlark_only",
        "--trim_configured_targets");

    StructImpl info =
        (StructImpl)
            getConfiguredTarget("//a:top")
                .get(
                    new StarlarkProvider.Key(
                        keyForBuild(Label.parseCanonicalUnchecked("//a:defs.bzl")), "SplitInfo"));
    assertThat((Map<?, ?>) info.getValue("by_key")).containsExactly("one", "one", "two", "two");
  }

  private void writeTwoFlagTrimmedAspectSetup() throws Exception {
    scratch.overwriteFile(
        "tools/allowlists/function_transition_allowlist/BUILD",
        """
        package_group(
            name = "function_transition_allowlist",
            packages = ["//a/..."],
        )
        """);
    scratch.file(
        "a/defs.bzl",
        """
        AspectInfo = provider(fields = ["file"])

        string_flag = rule(
            implementation = lambda ctx: [],
            build_setting = config.string(flag = True),
        )

        def _aspect_impl(target, ctx):
            out = ctx.actions.declare_file(target.label.name + ".aspect")
            ctx.actions.write(out, "from_aspect")
            return [AspectInfo(file = out), OutputGroupInfo(aspect_out = depset([out]))]

        writer_aspect = aspect(implementation = _aspect_impl)

        simple_rule = rule(
            implementation = lambda ctx: [],
            attrs = {"deps": attr.label_list()},
        )

        def _conflict_gen_impl(ctx):
            out = ctx.actions.declare_file("lib.aspect")
            ctx.actions.write(out, "from_conflict")
            return [DefaultInfo(files = depset([out]))]

        conflict_gen = rule(implementation = _conflict_gen_impl)

        def _consumer_impl(ctx):
            return [ctx.attr.dep[AspectInfo]]

        set_f1 = transition(
            implementation = lambda settings, attr: {"//flags1:f1": "on"},
            inputs = [],
            outputs = ["//flags1:f1"],
        )

        set_f2 = transition(
            implementation = lambda settings, attr: {"//flags2:f2": "on"},
            inputs = [],
            outputs = ["//flags2:f2"],
        )

        with_f1_aspect = rule(
            implementation = _consumer_impl,
            cfg = set_f1,
            attrs = {"dep": attr.label(aspects = [writer_aspect])},
        )

        with_f2_aspect = rule(
            implementation = _consumer_impl,
            cfg = set_f2,
            attrs = {"dep": attr.label(aspects = [writer_aspect])},
        )

        with_f1 = rule(
            implementation = lambda ctx: [],
            cfg = set_f1,
            attrs = {"dep": attr.label()},
        )

        with_f2 = rule(
            implementation = lambda ctx: [],
            cfg = set_f2,
            attrs = {"dep": attr.label()},
        )
        """);
    scratch.file(
        "flags1/BUILD",
        """
        load("//a:defs.bzl", "string_flag")

        package(default_visibility = ["//visibility:public"])

        string_flag(
            name = "f1",
            build_setting_default = "default",
        )
        """);
    scratch.file(
        "flags2/BUILD",
        """
        load("//a:defs.bzl", "string_flag")

        package(default_visibility = ["//visibility:public"])

        string_flag(
            name = "f2",
            build_setting_default = "default",
        )
        """);
    scratch.file(
        "a/BUILD",
        """
        load(
            ":defs.bzl",
            "conflict_gen",
            "simple_rule",
            "with_f1",
            "with_f1_aspect",
            "with_f2",
            "with_f2_aspect",
        )

        simple_rule(name = "lib")

        conflict_gen(name = "conflict_gen")

        with_f1_aspect(
            name = "consumer_one",
            dep = ":lib",
        )

        with_f2_aspect(
            name = "consumer_two",
            dep = ":lib",
        )

        with_f1(
            name = "conflict_one",
            dep = ":conflict_gen",
        )

        with_f2(
            name = "conflict_two",
            dep = ":conflict_gen",
        )
        """);
  }

  private Artifact getAspectInfoFile(ConfiguredTarget target) throws Exception {
    StructImpl info =
        (StructImpl)
            target.get(
                new StarlarkProvider.Key(
                    keyForBuild(Label.parseCanonicalUnchecked("//a:defs.bzl")), "AspectInfo"));
    return (Artifact) info.getValue("file");
  }

  @Test
  public void trimmedAspect_incrementalBrokenUnrequiredFlag() throws Exception {
    writeTwoFlagTrimmedAspectSetup();
    useConfiguration(
        "--include_config_fragments_provider=transitive_starlark_only",
        "--trim_configured_targets");

    AnalysisResult result1 =
        update(
            ImmutableList.of("//a:consumer_one", "//a:consumer_two"),
            /* keepGoing= */ false,
            LOADING_PHASE_THREADS,
            /* doAnalysis= */ true,
            new EventBus());
    ConfiguredTarget consumerOne =
        findTargetByLabel(result1.getTargetsToBuild(), "//a:consumer_one");
    ConfiguredTarget consumerTwo =
        findTargetByLabel(result1.getTargetsToBuild(), "//a:consumer_two");
    Artifact file1 = getAspectInfoFile(consumerOne);
    Artifact file2 = getAspectInfoFile(consumerTwo);
    assertThat(file1).isNotEqualTo(file2);

    Label brokenFlag = Label.parseCanonicalUnchecked("//flags1:f1");
    Label survivingFlag = Label.parseCanonicalUnchecked("//flags2:f2");
    scratch.overwriteFile("flags1/BUILD", "syntax error {{{");
    invalidateFiles("flags1/BUILD");

    AnalysisResult result2 =
        update(
            ImmutableList.of("//a:consumer_two"),
            /* keepGoing= */ false,
            LOADING_PHASE_THREADS,
            /* doAnalysis= */ true,
            new EventBus());
    assertThat(result2.hasError()).isFalse();
    ConfiguredTarget rebuiltConsumer = Iterables.getOnlyElement(result2.getTargetsToBuild());
    Artifact rebuiltFile = getAspectInfoFile(rebuiltConsumer);
    assertThat(rebuiltFile.getExecPathString())
        .contains(getConfiguration(consumerTwo).getMnemonic());
    BuildOptions rebuiltOwnerOptions =
        ((AspectKey) rebuiltFile.getArtifactOwner()).getConfigurationKey().getOptions();
    assertThat(rebuiltOwnerOptions.getStarlarkOptions()).containsEntry(survivingFlag, "on");
    assertThat(rebuiltOwnerOptions.getStarlarkOptions()).doesNotContainKey(brokenFlag);
  }

  @Test
  public void trimmedAspect_incrementalActionConflictDetection() throws Exception {
    writeTwoFlagTrimmedAspectSetup();
    useConfiguration(
        "--include_config_fragments_provider=transitive_starlark_only",
        "--trim_configured_targets");

    AnalysisResult result1 =
        update(
            ImmutableList.of("//a:consumer_one", "//a:consumer_two"),
            /* keepGoing= */ false,
            LOADING_PHASE_THREADS,
            /* doAnalysis= */ true,
            new EventBus());
    ConfiguredTarget consumerOne =
        findTargetByLabel(result1.getTargetsToBuild(), "//a:consumer_one");
    ConfiguredTarget consumerTwo =
        findTargetByLabel(result1.getTargetsToBuild(), "//a:consumer_two");
    Artifact file1 = getAspectInfoFile(consumerOne);
    assertThat(file1).isNotEqualTo(getAspectInfoFile(consumerTwo));

    // The cached writer still conflicts with a fresh writer in the same configuration.
    reporter.removeHandler(failFastHandler);
    assertThrows(
        ViewCreationFailedException.class,
        () ->
            update(
                ImmutableList.of("//a:consumer_two", "//a:conflict_two"),
                /* keepGoing= */ false,
                LOADING_PHASE_THREADS,
                /* doAnalysis= */ true,
                new EventBus()));
    assertContainsEvent("file 'a/lib.aspect' is generated by these conflicting actions");
  }

  @Test
  public void trimmedAspect_dependentAspectSeesTargetActionsThroughAlias() throws Exception {
    scratch.overwriteFile(
        "tools/allowlists/function_transition_allowlist/BUILD",
        """
        package_group(
            name = "function_transition_allowlist",
            packages = ["//a/..."],
        )
        """);
    scratch.file(
        "a/defs.bzl",
        """
        BuildSettingInfo = provider(fields = ["value"])
        BaseAspectInfo = provider(fields = ["file"])
        InspectorInfo = provider(fields = ["action_outputs"])

        string_flag = rule(
            implementation = lambda ctx: BuildSettingInfo(value = ctx.build_setting_value),
            build_setting = config.string(flag = True),
        )

        def _base_aspect_impl(target, ctx):
            val = ctx.attr._aspect_flag[BuildSettingInfo].value
            out = ctx.actions.declare_file(target.label.name + "_" + val + ".base_aspect")
            ctx.actions.write(out, val)
            return [BaseAspectInfo(file = out.path)]

        base_aspect = aspect(
            implementation = _base_aspect_impl,
            attrs = {
                "_aspect_flag": attr.label(default = "//a:aspect_flag"),
            },
            provides = [BaseAspectInfo],
        )

        def _inspector_aspect_impl(target, ctx):
            outputs = [
                a.outputs.to_list()[0].path
                for a in target.actions
                if a.outputs.to_list() and a.outputs.to_list()[0].basename.endswith(".base_aspect")
            ]
            dep = getattr(ctx.rule.attr, "dep", None)
            if dep != None and InspectorInfo in dep:
                outputs = outputs + dep[InspectorInfo].action_outputs
            return [InspectorInfo(action_outputs = outputs)]

        inspector_aspect = aspect(
            implementation = _inspector_aspect_impl,
            attr_aspects = ["dep"],
            required_aspect_providers = [BaseAspectInfo],
        )

        leaf_rule = rule(implementation = lambda ctx: [])

        wrapper_rule = rule(
            implementation = lambda ctx: [ctx.attr.dep[BaseAspectInfo]],
            attrs = {
                "dep": attr.label(aspects = [base_aspect]),
                "_unreq_flag": attr.label(default = "//a:unreq_flag"),
            },
        )

        def _set_flags_impl(settings, attr):
            return {
                "//a:aspect_flag": attr.aspect_val,
                "//a:unreq_flag": attr.unreq_val,
            }

        set_flags = transition(
            implementation = _set_flags_impl,
            inputs = [],
            outputs = ["//a:aspect_flag", "//a:unreq_flag"],
        )

        consumer = rule(
            implementation = lambda ctx: [ctx.attr.dep[InspectorInfo]],
            cfg = set_flags,
            attrs = {
                "dep": attr.label(aspects = [inspector_aspect]),
                "aspect_val": attr.string(),
                "unreq_val": attr.string(),
            },
        )
        """);
    scratch.file(
        "a/BUILD",
        """
        load(":defs.bzl", "consumer", "leaf_rule", "string_flag", "wrapper_rule")

        string_flag(
            name = "aspect_flag",
            build_setting_default = "default",
        )

        string_flag(
            name = "unreq_flag",
            build_setting_default = "default",
        )

        leaf_rule(name = "lib")
        alias(name = "lib_alias", actual = ":lib")

        wrapper_rule(
            name = "wrapper",
            dep = ":lib_alias",
        )

        consumer(
            name = "c_x",
            dep = ":wrapper",
            aspect_val = "v0",
            unreq_val = "x",
        )

        consumer(
            name = "c_y",
            dep = ":wrapper",
            aspect_val = "v0",
            unreq_val = "y",
        )
        """);
    useConfiguration(
        "--include_config_fragments_provider=transitive_starlark_only",
        "--trim_configured_targets");

    AnalysisResult result =
        update(
            ImmutableList.of("//a:c_x", "//a:c_y"),
            /* keepGoing= */ false,
            LOADING_PHASE_THREADS,
            /* doAnalysis= */ true,
            new EventBus());
    StarlarkProvider.Key infoKey =
        new StarlarkProvider.Key(
            keyForBuild(Label.parseCanonicalUnchecked("//a:defs.bzl")), "InspectorInfo");

    StructImpl infoX =
        (StructImpl) findTargetByLabel(result.getTargetsToBuild(), "//a:c_x").get(infoKey);
    StructImpl infoY =
        (StructImpl) findTargetByLabel(result.getTargetsToBuild(), "//a:c_y").get(infoKey);
    List<?> outputsX = (List<?>) infoX.getValue("action_outputs");
    List<?> outputsY = (List<?>) infoY.getValue("action_outputs");
    assertThat(outputsX).hasSize(1);
    assertThat((String) outputsX.get(0)).endsWith("lib_v0.base_aspect");
    assertThat(outputsY).hasSize(1);
    assertThat((String) outputsY.get(0)).endsWith("lib_v0.base_aspect");
    assertThat(outputsY).isNotEqualTo(outputsX);

    Label libLabel = Label.parseCanonicalUnchecked("//a:lib_alias");
    ImmutableList<AspectValue> aliasedBaseAspects =
        skyframeExecutor.getEvaluator().getInMemoryGraph().getAllNodeEntries().stream()
            .filter(entry ->
                entry.getKey() instanceof AspectKey aspectKey
                    && aspectKey.getLabel().equals(libLabel)
                    && aspectKey.getAspectName().contains("base_aspect")
                    && entry.getValue() instanceof AspectValue aspectValue
                    && AspectValue.isForAliasTarget(aspectValue))
            .map(entry -> (AspectValue) entry.getValue())
            .collect(toImmutableList());
    assertThat(aliasedBaseAspects).isNotEmpty();
    for (AspectValue aliased : aliasedBaseAspects) {
      assertThat(aliased.getActions()).isEmpty();
      assertThat(aliased.getActionsForStarlark()).hasSize(1);
    }
  }

  @Test
  public void trimmedAspect_doesNotShareAcrossDistinctBaseTargetConfigurationsOnIncrementalBuild()
      throws Exception {
    scratch.overwriteFile(
        "tools/allowlists/function_transition_allowlist/BUILD",
        """
        package_group(
            name = "function_transition_allowlist",
            packages = ["//a/..."],
        )
        """);
    scratch.file(
        "a/defs.bzl",
        """
        BuildSettingInfo = provider(fields = ["value"])
        AspectInfo = provider(fields = ["base_out", "f1"])
        PairInfo = provider(fields = ["target_out", "aspect_base_out", "f1"])

        string_flag = rule(
            implementation = lambda ctx: BuildSettingInfo(value = ctx.build_setting_value),
            build_setting = config.string(flag = True),
        )

        def _leaf_impl(ctx):
            out = ctx.actions.declare_file(ctx.label.name + ".out")
            ctx.actions.write(out, "ok")
            return [DefaultInfo(files = depset([out]))]

        leaf_rule = rule(implementation = _leaf_impl)

        def _my_aspect_impl(target, ctx):
            f1 = ctx.attr._f1[BuildSettingInfo].value
            base_out = target[DefaultInfo].files.to_list()[0].path
            return [AspectInfo(base_out = base_out, f1 = f1)]

        my_aspect = aspect(
            implementation = _my_aspect_impl,
            attrs = {"_f1": attr.label(default = "//a:f1")},
        )

        def _set_flags_impl(settings, attr):
            return {
                "//a:f1": attr.f1_val,
                "//a:f2": attr.f2_val,
            }

        set_flags = transition(
            implementation = _set_flags_impl,
            inputs = [],
            outputs = ["//a:f1", "//a:f2"],
        )

        def _plain_consumer_impl(ctx):
            out = ctx.attr.dep[DefaultInfo].files.to_list()[0].path
            return [PairInfo(target_out = out, aspect_base_out = "", f1 = "")]

        plain_consumer = rule(
            implementation = _plain_consumer_impl,
            cfg = set_flags,
            attrs = {
                "dep": attr.label(),
                "f1_val": attr.string(),
                "f2_val": attr.string(),
            },
        )

        def _aspect_consumer_impl(ctx):
            target_out = ctx.attr.dep[DefaultInfo].files.to_list()[0].path
            aspect_info = ctx.attr.dep[AspectInfo]
            return [
                PairInfo(
                    target_out = target_out,
                    aspect_base_out = aspect_info.base_out,
                    f1 = aspect_info.f1,
                )
            ]

        aspect_consumer = rule(
            implementation = _aspect_consumer_impl,
            cfg = set_flags,
            attrs = {
                "dep": attr.label(aspects = [my_aspect]),
                "f1_val": attr.string(),
                "f2_val": attr.string(),
            },
        )
        """);
    scratch.file(
        "a/BUILD",
        """
        load(":defs.bzl", "aspect_consumer", "leaf_rule", "plain_consumer", "string_flag")

        string_flag(name = "f1", build_setting_default = "default")
        string_flag(name = "f2", build_setting_default = "default")

        leaf_rule(name = "lib")

        plain_consumer(name = "plain_b1", dep = ":lib", f1_val = "x", f2_val = "1")
        plain_consumer(name = "plain_c3", dep = ":lib", f1_val = "y", f2_val = "2")

        aspect_consumer(name = "aspect_c3", dep = ":lib", f1_val = "y", f2_val = "2")
        aspect_consumer(name = "aspect_b2", dep = ":lib", f1_val = "y", f2_val = "1")
        aspect_consumer(name = "aspect_b1", dep = ":lib", f1_val = "x", f2_val = "1")
        aspect_consumer(name = "aspect_b3", dep = ":lib", f1_val = "x", f2_val = "2")
        """);
    useConfiguration(
        "--include_config_fragments_provider=transitive_starlark_only",
        "--trim_configured_targets");

    StarlarkProvider.Key pairInfoKey =
        new StarlarkProvider.Key(
            keyForBuild(Label.parseCanonicalUnchecked("//a:defs.bzl")), "PairInfo");

    AnalysisResult build1 =
        update(
            ImmutableList.of("//a:plain_b1", "//a:plain_c3"),
            /* keepGoing= */ false,
            LOADING_PHASE_THREADS,
            /* doAnalysis= */ true,
            new EventBus());
    StructImpl plainB1Info =
        (StructImpl) findTargetByLabel(build1.getTargetsToBuild(), "//a:plain_b1").get(pairInfoKey);
    StructImpl plainC3Info =
        (StructImpl) findTargetByLabel(build1.getTargetsToBuild(), "//a:plain_c3").get(pairInfoKey);
    String build1LibOut = (String) plainB1Info.getValue("target_out");
    assertThat(plainC3Info.getValue("target_out")).isNotEqualTo(build1LibOut);

    String cachedConsumer = "//a:aspect_b1";
    String freshConsumer = "//a:aspect_b3";
    AnalysisResult build2 =
        update(
            ImmutableList.of(cachedConsumer, freshConsumer),
            /* keepGoing= */ false,
            LOADING_PHASE_THREADS,
            /* doAnalysis= */ true,
            new EventBus());
    StructImpl cachedInfo =
        (StructImpl) findTargetByLabel(build2.getTargetsToBuild(), cachedConsumer).get(pairInfoKey);
    StructImpl freshInfo =
        (StructImpl) findTargetByLabel(build2.getTargetsToBuild(), freshConsumer).get(pairInfoKey);
    String cachedTargetOut = (String) cachedInfo.getValue("target_out");
    String freshTargetOut = (String) freshInfo.getValue("target_out");
    assertThat(cachedTargetOut).isEqualTo(build1LibOut);
    assertThat(freshTargetOut).isNotEqualTo(cachedTargetOut);
    assertThat(cachedInfo.getValue("f1")).isEqualTo("x");
    assertThat(freshInfo.getValue("f1")).isEqualTo("x");
    assertThat(cachedInfo.getValue("aspect_base_out")).isEqualTo(cachedTargetOut);
    assertThat(freshInfo.getValue("aspect_base_out")).isEqualTo(freshTargetOut);
  }

  @Test
  public void trimmedDependentAspect_doesNotShareAcrossDistinctBaseAspectsOnIncrementalBuild()
      throws Exception {
    scratch.overwriteFile(
        "tools/allowlists/function_transition_allowlist/BUILD",
        """
        package_group(
            name = "function_transition_allowlist",
            packages = ["//a/..."],
        )
        """);
    scratch.file(
        "a/defs.bzl",
        """
        BuildSettingInfo = provider(fields = ["value"])
        BaseAspectInfo = provider(fields = ["base_aspect_out"])
        InspectorInfo = provider(fields = ["seen_base_aspect_out"])
        PairInfo = provider(fields = ["direct_base_aspect_out", "inspector_seen_base_aspect_out"])

        string_flag = rule(
            implementation = lambda ctx: BuildSettingInfo(value = ctx.build_setting_value),
            build_setting = config.string(flag = True),
        )

        leaf_rule = rule(implementation = lambda ctx: [])

        def _base_aspect_impl(target, ctx):
            f1 = ctx.attr._f1[BuildSettingInfo].value
            out = ctx.actions.declare_file(target.label.name + "_" + f1 + ".base_aspect")
            ctx.actions.write(out, f1)
            return [BaseAspectInfo(base_aspect_out = out.path)]

        base_aspect = aspect(
            implementation = _base_aspect_impl,
            attrs = {"_f1": attr.label(default = "//a:f1")},
            provides = [BaseAspectInfo],
        )

        def _inspector_aspect_impl(target, ctx):
            return [InspectorInfo(seen_base_aspect_out = target[BaseAspectInfo].base_aspect_out)]

        inspector_aspect = aspect(
            implementation = _inspector_aspect_impl,
            required_aspect_providers = [BaseAspectInfo],
        )

        def _set_flags_impl(settings, attr):
            return {
                "//a:f1": attr.f1_val,
                "//a:f2": attr.f2_val,
            }

        set_flags = transition(
            implementation = _set_flags_impl,
            inputs = [],
            outputs = ["//a:f1", "//a:f2"],
        )

        plain_consumer = rule(
            implementation = lambda ctx: [],
            cfg = set_flags,
            attrs = {
                "dep": attr.label(),
                "f1_val": attr.string(),
                "f2_val": attr.string(),
            },
        )

        base_consumer = rule(
            implementation = lambda ctx: [ctx.attr.dep[BaseAspectInfo]],
            cfg = set_flags,
            attrs = {
                "dep": attr.label(aspects = [base_aspect]),
                "f1_val": attr.string(),
                "f2_val": attr.string(),
            },
        )

        def _inspector_consumer_impl(ctx):
            return [
                PairInfo(
                    direct_base_aspect_out = ctx.attr.dep[BaseAspectInfo].base_aspect_out,
                    inspector_seen_base_aspect_out =
                        ctx.attr.dep[InspectorInfo].seen_base_aspect_out,
                )
            ]

        inspector_consumer = rule(
            implementation = _inspector_consumer_impl,
            cfg = set_flags,
            attrs = {
                "dep": attr.label(aspects = [base_aspect, inspector_aspect]),
                "f1_val": attr.string(),
                "f2_val": attr.string(),
            },
        )
        """);
    scratch.file(
        "a/BUILD",
        """
        load(
            ":defs.bzl",
            "base_consumer",
            "inspector_consumer",
            "leaf_rule",
            "plain_consumer",
            "string_flag",
        )

        string_flag(name = "f1", build_setting_default = "default")
        string_flag(name = "f2", build_setting_default = "default")

        leaf_rule(name = "lib")

        plain_consumer(name = "plain_ca", dep = ":lib", f1_val = "v0", f2_val = "a")
        plain_consumer(name = "plain_cb", dep = ":lib", f1_val = "v0", f2_val = "b")
        base_consumer(name = "base_ca", dep = ":lib", f1_val = "v0", f2_val = "a")

        inspector_consumer(name = "inspect_ca", dep = ":lib", f1_val = "v0", f2_val = "a")
        inspector_consumer(name = "inspect_cb", dep = ":lib", f1_val = "v0", f2_val = "b")
        """);
    useConfiguration(
        "--include_config_fragments_provider=transitive_starlark_only",
        "--trim_configured_targets");

    update(
        ImmutableList.of("//a:plain_ca", "//a:plain_cb", "//a:base_ca"),
        /* keepGoing= */ false,
        LOADING_PHASE_THREADS,
        /* doAnalysis= */ true,
        new EventBus());

    // One inspector reuses a cached base aspect while the other requests a fresh one.
    AnalysisResult build2 =
        update(
            ImmutableList.of("//a:inspect_ca", "//a:inspect_cb"),
            /* keepGoing= */ false,
            LOADING_PHASE_THREADS,
            /* doAnalysis= */ true,
            new EventBus());
    StarlarkProvider.Key pairInfoKey =
        new StarlarkProvider.Key(
            keyForBuild(Label.parseCanonicalUnchecked("//a:defs.bzl")), "PairInfo");
    StructImpl infoCa =
        (StructImpl)
            findTargetByLabel(build2.getTargetsToBuild(), "//a:inspect_ca").get(pairInfoKey);
    StructImpl infoCb =
        (StructImpl)
            findTargetByLabel(build2.getTargetsToBuild(), "//a:inspect_cb").get(pairInfoKey);
    String directBaseOutCa = (String) infoCa.getValue("direct_base_aspect_out");
    String directBaseOutCb = (String) infoCb.getValue("direct_base_aspect_out");
    assertThat(directBaseOutCa).isNotEqualTo(directBaseOutCb);
    assertThat(infoCa.getValue("inspector_seen_base_aspect_out")).isEqualTo(directBaseOutCa);
    assertThat(infoCb.getValue("inspector_seen_base_aspect_out")).isEqualTo(directBaseOutCb);
  }

  private void checkActionlessObservation(String ruleExpression, String aspectExpression)
      throws Exception {
    writeTrimmingRules();
    scratch.file(
        "a/observe.bzl",
        """
        load(":defs.bzl", "set_flag")

        Value = provider(fields = ["value"])
        observe = rule(implementation = lambda ctx: [Value(value = %1$s)])
        _observe = aspect(implementation = lambda target, ctx: [Value(value = %2$s)])

        def _check(ctx):
            expected = %1$s
            for dep in [ctx.attr.rule_dep, ctx.attr.aspect_dep]:
                if dep[Value].value != expected:
                    fail("%%s returned %%s, expected %%s" %% (dep.label, dep[Value].value, expected))

        check = rule(
            implementation = _check,
            cfg = set_flag,
            attrs = {
                "flag_val": attr.string(),
                "rule_dep": attr.label(default = ":observer"),
                "aspect_dep": attr.label(default = ":base", aspects = [_observe]),
            },
        )
        """
            .formatted(ruleExpression, aspectExpression));
    scratch.file(
        "a/BUILD",
        """
        load(":defs.bzl", "string_flag")
        load(":observe.bzl", "check", "observe")

        string_flag(name = "flag", build_setting_default = "")
        observe(name = "observer")
        filegroup(name = "base")

        check(name = "red", flag_val = "red")
        check(name = "blue", flag_val = "blue")
        filegroup(name = "both", srcs = [":red", ":blue"])
        """);
    useConfiguration("--include_config_fragments_provider=transitive", "--trim_configured_targets");

    assertThat(getConfiguredTarget("//a:both")).isNotNull();
  }

  @Test
  public void trimming_preservesConfigurationExposedByActionlessImplementation(
      @TestParameter({
            "ctx.bin_dir.path",
            "ctx.genfiles_dir.path",
            "ctx.configuration",
            "ctx.var['BINDIR']",
            "ctx.expand_make_variables('dep', '$(GENDIR)', {})",
          })
          String expression)
      throws Exception {
    checkActionlessObservation(expression, expression);
  }

  @Test
  public void trimming_preservesBaseRuleMakeVariablesExposedByAspect() throws Exception {
    checkActionlessObservation("ctx.var['BINDIR']", "ctx.rule.var['BINDIR']");
  }

  @Test
  public void trimming_preservesIdentityWhenForwardingExecutablePaths() throws Exception {
    writeTrimmingRules();
    scratch.file(
        "a/paths.bzl",
        """
        load(":defs.bzl", "set_flag")

        def _binary(ctx):
            ctx.actions.write(ctx.outputs.executable, "", is_executable = True)

        binary = rule(implementation = _binary, executable = True)
        ExePathInfo = provider(fields = ["path"])

        def _exe(cfg):
            return attr.label(default = ":bin", executable = True, cfg = cfg)

        def _forward(cfg):
            return rule(
                implementation = lambda ctx: [ExePathInfo(path = ctx.executable.bin.path)],
                attrs = {"bin": _exe(cfg)},
            )

        target_path = _forward("target")
        exec_path = _forward("exec")

        def _check(ctx):
            if ctx.executable.app.root.path != ctx.bin_dir.path:
                fail(ctx.executable.app.path + " should be in " + ctx.bin_dir.path)
            if ctx.attr.app_path[ExePathInfo].path != ctx.executable.app.path:
                fail("wrong path to the app")
            if ctx.attr.tool_path[ExePathInfo].path != ctx.executable.tool.path:
                fail("wrong path to the tool")

        check = rule(
            implementation = _check,
            cfg = set_flag,
            attrs = {
                "flag_val": attr.string(),
                "app": _exe("target"),
                "app_path": attr.label(default = ":app_path"),
                "tool": _exe("exec"),
                "tool_path": attr.label(default = ":tool_path"),
            },
        )
        """);
    scratch.file(
        "a/BUILD",
        """
        load(":defs.bzl", "string_flag")
        load(":paths.bzl", "binary", "check", "exec_path", "target_path")

        string_flag(name = "flag", build_setting_default = "")
        binary(name = "bin")
        target_path(name = "app_path")
        exec_path(name = "tool_path")

        check(name = "red", flag_val = "red")
        check(name = "blue", flag_val = "blue")
        filegroup(name = "both", srcs = [":red", ":blue"])
        """);
    useConfiguration(
        "--incompatible_exclude_starlark_flags_from_exec_config",
        "--include_config_fragments_provider=transitive",
        "--trim_configured_targets");

    ConfiguredTarget both = getConfiguredTarget("//a:both");

    var red = getDirectPrerequisite(both, "//a:red");
    var blue = getDirectPrerequisite(both, "//a:blue");
    var redToolPath = getDirectPrerequisite(red, "//a:tool_path");
    var blueToolPath = getDirectPrerequisite(blue, "//a:tool_path");
    assertThat(redToolPath).isNotSameInstanceAs(blueToolPath);
    // Both exec transitions drop the only setting that differs between red and blue.
    assertThat(getDirectPrerequisite(redToolPath, "//a:bin"))
        .isSameInstanceAs(getDirectPrerequisite(blueToolPath, "//a:bin"));
  }

  @Test
  public void aspectSeesSameInputAsItsBaseAfterWarmingOneSplitBranch() throws Exception {
    scratch.overwriteFile(
        "tools/allowlists/function_transition_allowlist/BUILD",
        "package_group(name = 'function_transition_allowlist', packages = ['//a/...'])");
    scratch.file(
        "a/defs.bzl",
        """
        Mode = provider()
        mode = rule(
            implementation = lambda ctx: [Mode(value = ctx.build_setting_value)],
            build_setting = config.string(),
        )

        Edge = provider()
        def _node(ctx):
            out = ctx.actions.declare_file(ctx.label.name)
            ctx.actions.write(out, "")
            dep = ctx.attr.dep[Edge].out if ctx.attr.dep else None
            return [Edge(out = out, dep = dep)]

        node = rule(implementation = _node, attrs = {"dep": attr.label()})

        def _check(target, ctx):
            if ctx.rule.attr.dep:
                used = target[Edge].dep
                actual = ctx.rule.attr.dep[Edge].out
                if used != actual:
                    fail("In mode {}, base used {} but aspect got {}".format(
                        ctx.attr._mode[Mode].value, used.path, actual.path,
                    ))
            return []

        check = aspect(implementation = _check, attrs = {"_mode": attr.label(default = "//a:mode")})

        def _split(settings, attr):
            return [{"//a:mode": value} for value in attr.modes]

        client = rule(implementation = lambda ctx: [], attrs = {
            "modes": attr.string_list(),
            "dep": attr.label(
                cfg = transition(implementation = _split, inputs = [], outputs = ["//a:mode"]),
                aspects = [check],
            ),
        })
        """);
    scratch.file(
        "a/BUILD",
        """
        load(":defs.bzl", "client", "mode", "node")
        mode(name = "mode", build_setting_default = "")
        node(name = "leaf")
        node(name = "parent", dep = ":leaf")
        client(name = "warm", modes = ["a"], dep = ":leaf")
        client(name = "both", modes = ["a", "b"], dep = ":parent")
        """);
    useConfiguration(
        "--include_config_fragments_provider=transitive_starlark_only",
        "--trim_configured_targets");

    // Cache just the leaf in mode a. A shared parent that points to this cached leaf must
    // not be returned to an aspect whose direct dependency owns a different output.
    for (String label : ImmutableList.of("//a:warm", "//a:both")) {
      update(
          ImmutableList.of(label),
          /* keepGoing= */ false,
          LOADING_PHASE_THREADS,
          /* doAnalysis= */ true,
          new EventBus());
    }
  }
}
