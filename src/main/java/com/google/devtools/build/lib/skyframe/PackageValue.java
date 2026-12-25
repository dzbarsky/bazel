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

import com.google.common.base.Preconditions;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.concurrent.ThreadSafety.Immutable;
import com.google.devtools.build.lib.concurrent.ThreadSafety.ThreadSafe;
import com.google.devtools.build.lib.packages.Package;
import com.google.devtools.build.lib.packages.Packageoid;
import com.google.devtools.build.lib.skyframe.serialization.autocodec.AutoCodec;
import com.google.devtools.build.skyframe.SkyFunction.LookupEnvironment;
import javax.annotation.Nullable;

/**
 * A Skyframe value representing a package.
 *
 * <p>The corresponding {@link com.google.devtools.build.skyframe.SkyKey} is {@link
 * com.google.devtools.build.lib.cmdline.PackageIdentifier}.
 */
@AutoCodec(explicitlyAllowClass = Package.class)
@Immutable
@ThreadSafe
public class PackageValue implements PackageoidValue {
  private final Package pkg;

  // Set only when PackageFunction records a Skyframe dependency on StarlarkBuiltinsValue.
  @Nullable private final transient StarlarkBuiltinsValue builtins;

  @AutoCodec.Instantiator
  public PackageValue(Package pkg) {
    this(pkg, null);
  }

  PackageValue(Package pkg, @Nullable StarlarkBuiltinsValue builtins) {
    this.pkg = Preconditions.checkNotNull(pkg);
    this.builtins = builtins;
  }

  /**
   * Returns the builtins used to analyze {@code label}, or null if a dependency is unavailable.
   *
   * <p>Configured targets and aspects already depend on their package. If the package depends on
   * {@link StarlarkBuiltinsValue}, a builtins change invalidates them through the package because
   * {@link PackageoidValue} disables change pruning.
   */
  @Nullable
  static StarlarkBuiltinsValue getBuiltinsForAnalysis(LookupEnvironment env, Label label)
      throws InterruptedException {
    var value = (PackageValue) env.getValue(label.getPackageIdentifier());
    if (value == null) {
      return null;
    }
    if (value.builtins != null) {
      return value.builtins;
    }
    // Inlined loads, packages assembled from pieces and deserialized packages omit this field.
    return (StarlarkBuiltinsValue) env.getValue(StarlarkBuiltinsValue.key());
  }

  /**
   * Returns the package. This package may contain errors, in which case the caller should throw a
   * {@link com.google.devtools.build.lib.packages.BuildFileContainsErrorsException} if an
   * error-free package is needed. See also {@link PackageErrorFunction} for the case where
   * encountering a package with errors should shut down the build but the caller can handle
   * packages with errors.
   */
  public Package getPackage() {
    return pkg;
  }

  @Override
  public Packageoid getPackageoid() {
    return getPackage();
  }

  @Override
  public String toString() {
    return "<PackageValue name=" + pkg.getName() + ">";
  }
}
