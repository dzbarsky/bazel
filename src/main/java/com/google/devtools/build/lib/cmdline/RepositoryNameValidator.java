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

package com.google.devtools.build.lib.cmdline;

import com.google.common.base.CharMatcher;
import com.google.devtools.build.lib.util.regex.BazelPatterns;
import javax.annotation.Nullable;

/**
 * The canonical place to validate Bazel repository names and Bzlmod module names.
 *
 * <p>To prevent dependency cycles, this class must have no transitive dependencies on {@link
 * Label}, {@link RepositoryName} and friends.
 *
 * <p>Analogous to {@link LabelValidator}.
 */
public final class RepositoryNameValidator {

  private static final CharMatcher VALID_REPO_NAME =
      CharMatcher.inRange('a', 'z')
          .or(CharMatcher.inRange('A', 'Z'))
          .or(CharMatcher.inRange('0', '9'))
          .or(CharMatcher.anyOf("_-.+"))
          .precomputed();

  private RepositoryNameValidator() {}

  /**
   * Performs validity checking of the specified canonical repository name (without leading
   * {@code @@}). Returns {@code null} on success or an error reason otherwise.
   */
  @Nullable
  public static String validateRepositoryName(String name) {
    if (name.isEmpty()) {
      return null;
    }

    // Some special cases for more user-friendly error messages.
    if (name.equals(".") || name.equals("..")) {
      return "repo names are not allowed to be '" + name + "'";
    }

    if (!VALID_REPO_NAME.matchesAllOf(name)) {
      return "repo names may contain only A-Z, a-z, 0-9, '-', '_', '.' and '+'";
    }

    return null;
  }

  /**
   * Validates a repo name provided by the user (without leading {@code @}). Such names have tighter
   * restrictions than canonical repo names; for example, they must start with a letter or number
   * and cannot contain a plus ({@code +}). Returns {@code null} on success or an error reason
   * otherwise.
   */
  @Nullable
  public static String validateUserProvidedRepoName(String name) {
    if (!BazelPatterns.isUserProvidedRepositoryName(name)) {
      return "valid names may contain only A-Z, a-z, 0-9, '-', '_', '.', and must start with a"
          + " letter or a number";
    }
    return null;
  }

  /**
   * Validates a Bzlmod module name. Returns {@code null} on success or an error reason otherwise.
   */
  @Nullable
  public static String validateModuleName(String name) {
    if (!BazelPatterns.isModuleName(name)) {
      return "valid names must 1) only contain lowercase letters (a-z), digits (0-9), dots (.),"
          + " hyphens (-), and underscores (_); 2) begin with a lowercase letter; 3) end with a"
          + " lowercase letter or digit.";
    }
    return null;
  }
}
