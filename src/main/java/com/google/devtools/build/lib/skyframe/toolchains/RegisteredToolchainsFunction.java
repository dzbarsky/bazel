// Copyright 2017 The Bazel Authors. All rights reserved.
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

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableSet.toImmutableSet;

import com.google.common.collect.HashBasedTable;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSetMultimap;
import com.google.common.collect.ImmutableTable;
import com.google.common.collect.Table;
import com.google.devtools.build.lib.actions.ActionLookupKey;
import com.google.devtools.build.lib.analysis.AliasProvider;
import com.google.devtools.build.lib.analysis.AliasProvider.TargetMode;
import com.google.devtools.build.lib.analysis.ConfiguredTarget;
import com.google.devtools.build.lib.analysis.ConfiguredTargetValue;
import com.google.devtools.build.lib.analysis.PlatformConfiguration;
import com.google.devtools.build.lib.analysis.RequiredConfigFragmentsProvider;
import com.google.devtools.build.lib.analysis.RuleContext.PrerequisiteValidationContext;
import com.google.devtools.build.lib.analysis.RuleContext.PrerequisiteValidator;
import com.google.devtools.build.lib.analysis.config.BuildConfigurationValue;
import com.google.devtools.build.lib.analysis.config.CommonOptions;
import com.google.devtools.build.lib.analysis.config.ConfigMatchingProvider;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.analysis.config.CoreOptions.IncludeConfigFragmentsEnum;
import com.google.devtools.build.lib.analysis.config.InvalidConfigurationException;
import com.google.devtools.build.lib.analysis.platform.ConstraintCollection;
import com.google.devtools.build.lib.analysis.platform.ConstraintValueInfo;
import com.google.devtools.build.lib.analysis.platform.DeclaredToolchainInfo;
import com.google.devtools.build.lib.analysis.platform.PlatformInfo;
import com.google.devtools.build.lib.analysis.platform.PlatformProviderUtils;
import com.google.devtools.build.lib.bazel.bzlmod.ExternalDepsException;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.cmdline.PackageIdentifier;
import com.google.devtools.build.lib.cmdline.TargetParsingException;
import com.google.devtools.build.lib.events.Event;
import com.google.devtools.build.lib.events.ExtendedEventHandler;
import com.google.devtools.build.lib.packages.Aspect;
import com.google.devtools.build.lib.packages.Attribute;
import com.google.devtools.build.lib.packages.BuildType;
import com.google.devtools.build.lib.packages.NoSuchPackageException;
import com.google.devtools.build.lib.packages.NoSuchTargetException;
import com.google.devtools.build.lib.packages.RawAttributeMapper;
import com.google.devtools.build.lib.packages.Rule;
import com.google.devtools.build.lib.packages.Target;
import com.google.devtools.build.lib.packages.Type;
import com.google.devtools.build.lib.rules.platform.ToolchainRule;
import com.google.devtools.build.lib.server.FailureDetails.Toolchain.Code;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetAndData;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.ConfiguredValueCreationException;
import com.google.devtools.build.lib.skyframe.PackageValue;
import com.google.devtools.build.lib.skyframe.TargetPatternUtil;
import com.google.devtools.build.lib.skyframe.config.BuildConfigurationKey;
import com.google.devtools.build.lib.skyframe.toolchains.ToolchainDeclarationAnalysisValue.Declaration;
import com.google.devtools.build.lib.util.StringUtil;
import com.google.devtools.build.skyframe.SkyFunction;
import com.google.devtools.build.skyframe.SkyFunctionException;
import com.google.devtools.build.skyframe.SkyFunctionException.Transience;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.SkyframeLookupResult;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import javax.annotation.Nullable;

/**
 * {@link SkyFunction} that returns all registered toolchains available for toolchain resolution in
 * a given target configuration.
 *
 * <p>Most toolchain declarations are analyzed once without a configuration by {@link
 * ToolchainDeclarationAnalysisFunction}. This function only analyzes the remaining declarations and the
 * {@code target_settings} of all declarations in the target configuration.
 */
public class RegisteredToolchainsFunction implements SkyFunction {

  @Nullable
  static ImmutableSet<Label> filterToolchainTypes(
      Environment env, Collection<Label> labels, Label requestedType)
      throws InterruptedException {
    SkyframeLookupResult packages =
        env.getValuesAndExceptions(
            labels.stream().map(Label::getPackageIdentifier).collect(toImmutableSet()));
    if (env.valuesMissing()) {
      return null;
    }

    ImmutableMap.Builder<Label, Label> declaredTypes = ImmutableMap.builder();
    for (Label label : labels) {
      Target target = getTarget(packages, label);
      if (target instanceof Rule rule
          && !rule.getRuleClassObject().isStarlark()
          && rule.getRuleClass().equals(ToolchainRule.RULE_NAME)) {
        Label declaredType =
            RawAttributeMapper.of(rule).get(ToolchainRule.TOOLCHAIN_TYPE_ATTR, BuildType.LABEL);
        // Keep malformed declarations for configured target analysis to report.
        if (declaredType != null) {
          declaredTypes.put(label, declaredType);
        }
      }
    }
    ImmutableMap<Label, Label> types = declaredTypes.buildOrThrow();
    ImmutableSet<PackageIdentifier> typePackages =
        types.values().stream().map(Label::getPackageIdentifier).collect(toImmutableSet());
    SkyframeLookupResult typeValues = env.getValuesAndExceptions(typePackages);
    if (env.valuesMissing()) {
      return null;
    }

    ImmutableSet.Builder<Label> result = ImmutableSet.builder();
    for (Label label : labels) {
      Label declaredType = types.get(label);
      // A native toolchain_type always identifies itself. Aliases and other rules still need
      // configuration, since they can resolve to the requested type through a select().
      if (declaredType != null && !declaredType.equals(requestedType)) {
        Target typeTarget = getTarget(typeValues, declaredType);
        if (typeTarget instanceof Rule rule
            && !rule.getRuleClassObject().isStarlark()
            && rule.getRuleClass().equals("toolchain_type")) {
          continue;
        }
      }
      result.add(label);
    }
    return result.build();
  }

  @Nullable
  static ImmutableSet<Label> filterTargetPlatforms(
      Environment env,
      ConfiguredTargetKey platformKey,
      ImmutableSet<Label> labels,
      com.google.devtools.build.lib.analysis.config.BuildOptions noConfigOptions)
      throws InterruptedException {
    Map<ConfiguredTargetKey, PlatformInfo> platforms;
    try {
      platforms = PlatformLookupUtil.getPlatformInfo(ImmutableList.of(platformKey), env);
    } catch (PlatformLookupUtil.InvalidPlatformException e) {
      // The normal resolution path reports invalid platforms.
      return labels;
    }
    if (platforms == null) {
      return null;
    }

    SkyframeLookupResult packages =
        env.getValuesAndExceptions(
            labels.stream().map(Label::getPackageIdentifier).collect(toImmutableSet()));
    if (env.valuesMissing()) {
      return null;
    }
    ImmutableMap.Builder<Label, List<Label>> constraintsBuilder = ImmutableMap.builder();
    for (Label label : labels) {
      Target target = getTarget(packages, label);
      if (isNativeRule(target, ToolchainRule.RULE_NAME)) {
        RawAttributeMapper attributes = RawAttributeMapper.of((Rule) target);
        if (!attributes.get(ToolchainRule.USE_TARGET_PLATFORM_CONSTRAINTS_ATTR, Type.BOOLEAN)) {
          constraintsBuilder.put(
              label,
              attributes.get(ToolchainRule.TARGET_COMPATIBLE_WITH_ATTR, BuildType.LABEL_LIST));
        }
      }
    }
    ImmutableMap<Label, List<Label>> constraints = constraintsBuilder.buildOrThrow();
    ImmutableSet<Label> constraintLabels =
        constraints.values().stream().flatMap(List::stream).collect(toImmutableSet());
    ImmutableMap<Label, Label> nativeConstraints = resolveNativeConstraints(env, constraintLabels);
    if (nativeConstraints == null) {
      return null;
    }
    List<ConstraintValueInfo> constraintValues;
    try {
      constraintValues =
          ConstraintValueLookupUtil.getConstraintValueInfo(
              nativeConstraints.values().stream()
                  .map(
                      label ->
                          ConfiguredTargetKey.builder()
                              .setLabel(label)
                              .setConfigurationKey(BuildConfigurationKey.create(noConfigOptions))
                              .build())
                  .collect(toImmutableSet()),
              env);
    } catch (ConstraintValueLookupUtil.InvalidConstraintValueException e) {
      // Preserve configured target analysis and its error context for malformed declarations.
      return labels;
    }
    if (constraintValues == null) {
      return null;
    }
    ImmutableMap.Builder<Label, ConstraintValueInfo> valuesBuilder = ImmutableMap.builder();
    for (ConstraintValueInfo value : constraintValues) {
      valuesBuilder.put(value.label(), value);
    }
    ImmutableMap<Label, ConstraintValueInfo> values = valuesBuilder.buildOrThrow();
    ImmutableSet.Builder<Label> result = ImmutableSet.builder();
    for (Label label : labels) {
      List<Label> required = constraints.get(label);
      // Configurable constraint aliases still need the original configuration.
      if (required != null && nativeConstraints.keySet().containsAll(required)) {
        List<ConstraintValueInfo> expected =
            required.stream().map(nativeConstraints::get).map(values::get).toList();
        try {
          ConstraintCollection.builder().addConstraints(expected).build();
          if (!platforms.get(platformKey).constraints().containsAll(expected)) {
            continue;
          }
        } catch (ConstraintCollection.DuplicateConstraintException e) {
          // Keep conflicting constraints for the toolchain rule's attribute error.
        }
      }
      result.add(label);
    }
    return result.build();
  }

  @Nullable
  private static ImmutableMap<Label, Label> resolveNativeConstraints(
      Environment env, ImmutableSet<Label> labels) throws InterruptedException {
    Map<Label, Label> aliases = new HashMap<>();
    Set<Label> nativeConstraints = new HashSet<>();
    Set<Label> visited = new HashSet<>();
    ImmutableSet<Label> pending = labels;
    while (!pending.isEmpty()) {
      SkyframeLookupResult packages =
          env.getValuesAndExceptions(
              pending.stream().map(Label::getPackageIdentifier).collect(toImmutableSet()));
      if (env.valuesMissing()) {
        return null;
      }
      visited.addAll(pending);
      ImmutableSet.Builder<Label> next = ImmutableSet.builder();
      for (Label label : pending) {
        Target target = getTarget(packages, label);
        if (isNativeRule(target, "constraint_value")) {
          nativeConstraints.add(label);
        } else if (isNativeRule(target, "alias")) {
          RawAttributeMapper attributes = RawAttributeMapper.of((Rule) target);
          if (!attributes.isConfigurable("actual")) {
            Label actual = attributes.get("actual", BuildType.LABEL);
            if (actual != null) {
              aliases.put(label, actual);
              if (!visited.contains(actual)) {
                next.add(actual);
              }
            }
          }
        }
      }
      pending = next.build();
    }

    ImmutableMap.Builder<Label, Label> resolved = ImmutableMap.builder();
    for (Label label : labels) {
      Label actual = label;
      Set<Label> chain = new HashSet<>();
      while (aliases.containsKey(actual) && chain.add(actual)) {
        actual = aliases.get(actual);
      }
      // Cycles, configurable aliases, and invalid constraints retain normal analysis.
      if (nativeConstraints.contains(actual)) {
        resolved.put(label, actual);
      }
    }
    return resolved.buildOrThrow();
  }

  private static boolean isNativeRule(@Nullable Target target, String ruleClass) {
    return target instanceof Rule rule
        && !rule.getRuleClassObject().isStarlark()
        && rule.getRuleClass().equals(ruleClass);
  }

  @Nullable
  private static Target getTarget(SkyframeLookupResult packages, Label label) {
    try {
      PackageValue value =
          (PackageValue)
              packages.getOrThrow(label.getPackageIdentifier(), NoSuchPackageException.class);
      return value == null ? null : value.getPackage().getTargetOrNull(label.getName());
    } catch (NoSuchPackageException e) {
      // Let configured target analysis report the invalid declaration with its usual context.
      return null;
    }
  }

  private final PrerequisiteValidator prerequisiteValidator;

  public RegisteredToolchainsFunction(PrerequisiteValidator prerequisiteValidator) {
    this.prerequisiteValidator = prerequisiteValidator;
  }

  @Nullable
  @Override
  public SkyValue compute(SkyKey skyKey, Environment env)
      throws SkyFunctionException, InterruptedException {
    RegisteredToolchainsValue.Key key = (RegisteredToolchainsValue.Key) skyKey;
    BuildConfigurationValue configuration =
        (BuildConfigurationValue) env.getValue(key.getConfigurationKey());
    if (configuration == null) {
      return null;
    }

    // Expand the registered toolchains and get the configuration-independent declarations. This
    // is shared by configurations with the same registration, filtering, and analysis flags.
    IncludeConfigFragmentsEnum fragmentMode =
        configuration.getOptions().get(CoreOptions.class).getIncludeRequiredConfigFragmentsProvider();
    // Flag reporting includes toolchains rejected by target platform constraints.
    boolean includeRejected = key.debug() || fragmentMode != IncludeConfigFragmentsEnum.OFF;
    ToolchainDeclarationAnalysisValue declarations;
    try {
      declarations =
          (ToolchainDeclarationAnalysisValue)
              env.getValueOrThrow(
                  ToolchainDeclarationAnalysisValue.Key.create(
                      ToolchainDeclarationsValue.Key.create(
                          configuration.getFragment(PlatformConfiguration.class).getExtraToolchains(),
                          key.restrictToModule()),
                      key.toolchainType(),
                      key.targetPlatformKey(),
                      includeRejected,
                      CommonOptions.noConfigOptions(configuration.getOptions())),
                  InvalidToolchainLabelException.class,
                  ExternalDepsException.class);
    } catch (InvalidToolchainLabelException e) {
      throw new RegisteredToolchainsFunctionException(e, Transience.PERSISTENT);
    } catch (ExternalDepsException e) {
      throw new RegisteredToolchainsFunctionException(e, Transience.PERSISTENT);
    }
    if (declarations == null) {
      return null;
    }

    // Analyze the remaining declarations in this configuration.
    ImmutableSetMultimap.Builder<Label, Label> resolutionFlags = ImmutableSetMultimap.builder();
    Map<Label, DeclaredToolchainInfo> configDependentToolchains =
        configureRegisteredToolchains(
            env,
            configuration,
            declarations.declarations().stream()
                .filter(declaration -> declaration.configIndependentInfo() == null)
                .map(Declaration::label)
                .collect(toImmutableSet()),
            resolutionFlags);
    if (configDependentToolchains == null) {
      return null;
    }
    ImmutableList<DeclaredToolchainInfo> registeredToolchains =
        declarations.declarations().stream()
            .map(
                declaration ->
                    declaration.configIndependentInfo() != null
                        ? declaration.configIndependentInfo()
                        : configDependentToolchains.get(declaration.label()))
            .collect(toImmutableList());

    // Analyze the target settings in this configuration. These are typically shared by many
    // toolchains.
    ImmutableSet<ConfiguredTargetKey> targetSettingKeys =
        registeredToolchains.stream()
            .flatMap(toolchain -> toolchain.targetSettings().stream())
            .map(
                label ->
                    ConfiguredTargetKey.builder()
                        .setLabel(label)
                        .setConfiguration(configuration)
                        .build())
            .collect(toImmutableSet());
    SkyframeLookupResult targetSettingValues = env.getValuesAndExceptions(targetSettingKeys);
    // The target settings are validated as if they were dependencies of the toolchain, which
    // requires the toolchain's rule.
    SkyframeLookupResult toolchainPackages =
        env.getValuesAndExceptions(
            registeredToolchains.stream()
                .filter(toolchain -> !toolchain.targetSettings().isEmpty())
                .map(toolchain -> toolchain.targetLabel().getPackageIdentifier())
                .collect(toImmutableSet()));
    if (env.valuesMissing()) {
      return null;
    }

    // Check which toolchains are valid according to their configuration.
    ImmutableList.Builder<DeclaredToolchainInfo> validToolchains = new ImmutableList.Builder<>();
    // Some toolchains end up with repeated reasons, so use a HashBasedTable to handle duplicates.
    Table<Label, Label, String> rejectedToolchains = key.debug() ? HashBasedTable.create() : null;
    boolean includeTransitiveFlags =
        fragmentMode == IncludeConfigFragmentsEnum.TRANSITIVE
            || fragmentMode == IncludeConfigFragmentsEnum.TRANSITIVE_STARLARK_ONLY;
    for (DeclaredToolchainInfo toolchain : registeredToolchains) {
      try {
        ImmutableList<ConfigMatchingProvider> targetSettings =
            getTargetSettings(
                env,
                toolchain,
                configuration,
                targetSettingValues,
                toolchainPackages,
                includeTransitiveFlags ? resolutionFlags : null);
        if (targetSettings == null) {
          return null;
        }
        Consumer<String> errorHandler =
            key.debug()
                ? message ->
                    rejectedToolchains.put(
                        toolchain.toolchainType().typeLabel(), toolchain.targetLabel(), message)
                : null;
        if (ConfigMatchingUtil.validate(
            toolchain.targetLabel(),
            targetSettings,
            errorHandler,
            ToolchainRule.TARGET_SETTING_ATTR)) {
          validToolchains.add(toolchain);
        }
      } catch (InvalidConfigurationException e) {
        throw new RegisteredToolchainsFunctionException(
            new InvalidToolchainLabelException(toolchain.targetLabel(), e), Transience.PERSISTENT);
      }
    }

    return RegisteredToolchainsValue.create(
        validToolchains.build(),
        rejectedToolchains != null ? ImmutableTable.copyOf(rejectedToolchains) : null,
        resolutionFlags.build());
  }

  /**
   * Returns the {@link ConfigMatchingProvider}s for the target settings of the given toolchain in
   * the target configuration, after validating them as if they were dependencies of the toolchain.
   */
  @Nullable
  private ImmutableList<ConfigMatchingProvider> getTargetSettings(
      Environment env,
      DeclaredToolchainInfo toolchain,
      BuildConfigurationValue configuration,
      SkyframeLookupResult targetSettingValues,
      SkyframeLookupResult toolchainPackages,
      @Nullable ImmutableSetMultimap.Builder<Label, Label> transitiveFlags)
      throws InterruptedException, RegisteredToolchainsFunctionException {
    if (toolchain.targetSettings().isEmpty()) {
      return ImmutableList.of();
    }
    Rule rule = getRule(toolchain.targetLabel(), toolchainPackages);
    Attribute attribute =
        rule.getRuleClassObject()
            .getAttributeProvider()
            .getAttributeByName(ToolchainRule.TARGET_SETTING_ATTR);
    var validationContext =
        new TargetSettingsValidationContext(rule, configuration, env.getListener());
    ImmutableList.Builder<ConfigMatchingProvider> targetSettings = ImmutableList.builder();
    for (Label label : toolchain.targetSettings()) {
      ConfiguredTargetKey settingKey =
          ConfiguredTargetKey.builder().setLabel(label).setConfiguration(configuration).build();
      ConfiguredTargetValue value;
      try {
        value =
            (ConfiguredTargetValue)
                targetSettingValues.getOrThrow(settingKey, ConfiguredValueCreationException.class);
        if (value == null) {
          return null;
        }
      } catch (ConfiguredValueCreationException e) {
        throw new RegisteredToolchainsFunctionException(
            new InvalidToolchainLabelException(toolchain.targetLabel(), e), Transience.PERSISTENT);
      }
      ConfiguredTargetAndData setting =
          ConfiguredTargetAndData.fromExistingConfiguredTargetInSkyframe(value, env);
      if (!setting.getRuleClass().equals(ToolchainRule.TARGET_SETTING_RULE_CLASS)) {
        validationContext.attributeError(
            ToolchainRule.TARGET_SETTING_ATTR,
            String.format(
                "%s is misplaced here (expected %s)",
                AliasProvider.describeTargetWithAliases(setting, TargetMode.WITH_KIND),
                ToolchainRule.TARGET_SETTING_RULE_CLASS));
        continue;
      }
      prerequisiteValidator.validate(validationContext, setting, attribute);
      // target_settings are analyzed here instead of as prerequisites of the toolchain.
      if (transitiveFlags != null) {
        addResolutionFlags(transitiveFlags, toolchain, value.getConfiguredTarget());
      }
      targetSettings.add(setting.getConfiguredTarget().getProvider(ConfigMatchingProvider.class));
    }
    if (validationContext.hasErrors()) {
      throw new RegisteredToolchainsFunctionException(
          new InvalidToolchainLabelException(
              toolchain.targetLabel(), "invalid " + ToolchainRule.TARGET_SETTING_ATTR),
          Transience.PERSISTENT);
    }
    return targetSettings.build();
  }

  private static void addResolutionFlags(
      ImmutableSetMultimap.Builder<Label, Label> flags,
      DeclaredToolchainInfo toolchain,
      ConfiguredTarget target) {
    RequiredConfigFragmentsProvider fragments =
        target.getProvider(RequiredConfigFragmentsProvider.class);
    if (fragments != null) {
      flags.putAll(toolchain.toolchainType().typeLabel(), fragments.starlarkOptions());
    }
  }

  private static Rule getRule(Label label, SkyframeLookupResult packages) {
    PackageValue packageValue = (PackageValue) packages.get(label.getPackageIdentifier());
    try {
      return (Rule) packageValue.getPackage().getTarget(label.getName());
    } catch (NoSuchTargetException e) {
      // The toolchain has already been analyzed successfully.
      throw new IllegalStateException(e);
    }
  }

  /**
   * Reports the errors and warnings about the target settings of a toolchain in the same way as if
   * they were dependencies of it.
   */
  private static final class TargetSettingsValidationContext
      implements PrerequisiteValidationContext {
    private final Rule rule;
    private final BuildConfigurationValue configuration;
    private final ExtendedEventHandler eventHandler;
    private boolean hasErrors = false;

    TargetSettingsValidationContext(
        Rule rule, BuildConfigurationValue configuration, ExtendedEventHandler eventHandler) {
      this.rule = rule;
      this.configuration = configuration;
      this.eventHandler = eventHandler;
    }

    @Override
    public Rule getRule() {
      return rule;
    }

    @Override
    public BuildConfigurationValue getConfiguration() {
      return configuration;
    }

    @Override
    @Nullable
    public Aspect getMainAspect() {
      return null;
    }

    @Override
    public boolean forAspect() {
      return false;
    }

    @Override
    public boolean isStarlarkRuleOrAspect() {
      return false;
    }

    @Override
    public void ruleWarning(String message) {
      eventHandler.handle(Event.warn(rule.getLocation(), prefixRuleMessage(message)));
    }

    @Override
    public void ruleError(String message) {
      hasErrors = true;
      eventHandler.handle(Event.error(rule.getLocation(), prefixRuleMessage(message)));
    }

    @Override
    public void attributeWarning(String attrName, String message) {
      eventHandler.handle(
          Event.warn(rule.getLocation(), prefixAttributeMessage(attrName, message)));
    }

    @Override
    public void attributeError(String attrName, String message) {
      hasErrors = true;
      eventHandler.handle(
          Event.error(rule.getLocation(), prefixAttributeMessage(attrName, message)));
    }

    @Override
    public boolean hasErrors() {
      return hasErrors;
    }

    private String prefixRuleMessage(String message) {
      return String.format("in %s rule %s: %s", rule.getRuleClass(), rule.getLabel(), message);
    }

    private String prefixAttributeMessage(String attrName, String message) {
      return String.format(
          "in %s attribute of %s rule %s: %s",
          attrName, rule.getRuleClass(), rule.getLabel(), message);
    }
  }

  @Nullable
  private static Map<Label, DeclaredToolchainInfo> configureRegisteredToolchains(
      Environment env,
      BuildConfigurationValue configuration,
      Set<Label> labels,
      ImmutableSetMultimap.Builder<Label, Label> resolutionFlags)
      throws InterruptedException, RegisteredToolchainsFunctionException {
    ImmutableSet<ActionLookupKey> keys =
        labels.stream()
            .map(
                label ->
                    ConfiguredTargetKey.builder()
                        .setLabel(label)
                        .setConfiguration(configuration)
                        .build())
            .collect(toImmutableSet());

    SkyframeLookupResult values = env.getValuesAndExceptions(keys);
    Map<Label, DeclaredToolchainInfo> toolchains = new HashMap<>();
    boolean valuesMissing = false;
    for (ActionLookupKey key : keys) {
      Label toolchainLabel = key.getLabel();
      try {
        SkyValue value = values.getOrThrow(key, ConfiguredValueCreationException.class);
        if (value == null) {
          valuesMissing = true;
          continue;
        }

        ConfiguredTarget target = ((ConfiguredTargetValue) value).getConfiguredTarget();
        DeclaredToolchainInfo toolchainInfo = PlatformProviderUtils.declaredToolchainInfo(target);
        if (toolchainInfo == null) {
          throw new RegisteredToolchainsFunctionException(
              new InvalidToolchainLabelException(toolchainLabel), Transience.PERSISTENT);
        }
        toolchains.put(toolchainLabel, toolchainInfo);
        addResolutionFlags(resolutionFlags, toolchainInfo, target);
      } catch (ConfiguredValueCreationException e) {
        throw new RegisteredToolchainsFunctionException(
            new InvalidToolchainLabelException(toolchainLabel, e), Transience.PERSISTENT);
      }
    }

    if (valuesMissing) {
      return null;
    }
    return toolchains;
  }

  /**
   * Used to indicate that the given {@link Label} represents a {@link ConfiguredTarget} which is
   * not a valid {@link DeclaredToolchainInfo} provider.
   */
  public static final class InvalidToolchainLabelException extends ToolchainException {

    public InvalidToolchainLabelException(Label invalidLabel) {
      super(
          formatMessage(
              invalidLabel.getCanonicalForm(),
              "target does not provide the DeclaredToolchainInfo provider"));
    }

    public InvalidToolchainLabelException(TargetPatternUtil.InvalidTargetPatternException e) {
      this(e.getInvalidPattern(), e.getTpe());
    }

    public InvalidToolchainLabelException(String invalidPattern, TargetParsingException e) {
      super(formatMessage(invalidPattern, e.getMessage()), e);
    }

    public InvalidToolchainLabelException(Label invalidLabel, ConfiguredValueCreationException e) {
      super(formatMessage(invalidLabel.getCanonicalForm(), e.getMessage()), e);
    }

    public InvalidToolchainLabelException(Label invalidLabel, String reason) {
      super(formatMessage(invalidLabel.getCanonicalForm(), reason));
    }

    public InvalidToolchainLabelException(Label invalidLabel, InvalidConfigurationException e) {
      super(formatMessage(invalidLabel.getCanonicalForm(), e.getMessage()), e);
    }

    @Override
    protected Code getDetailedCode() {
      return Code.INVALID_TOOLCHAIN;
    }

    private static String formatMessage(String invalidPattern, String reason) {
      return StringUtil.formatNested(
          String.format("invalid registered toolchain '%s'", invalidPattern), reason);
    }
  }

  /**
   * Used to declare all the exception types that can be wrapped in the exception thrown by {@link
   * #compute}.
   */
  public static class RegisteredToolchainsFunctionException extends SkyFunctionException {

    public RegisteredToolchainsFunctionException(
        InvalidToolchainLabelException cause, Transience transience) {
      super(cause, transience);
    }

    public RegisteredToolchainsFunctionException(
        ExternalDepsException cause, Transience transience) {
      super(cause, transience);
    }
  }
}
