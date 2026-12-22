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

package com.google.devtools.build.lib.actions;

import com.google.common.base.Suppliers;
import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Supplier;

/** Reuses exact root-relative path strings across outputs in different configurations. */
public final class ArtifactPathInterner {
  private static volatile Supplier<ArtifactPathInterner> current =
      Suppliers.memoize(ArtifactPathInterner::new);

  // Collisions only affect the hit rate. Weak entries let an artifact drop its relative
  // name when it expands its path, even while the cache is in use.
  private final AtomicReferenceArray<WeakReference<String>> names =
      new AtomicReferenceArray<>(64 * 1024);

  private ArtifactPathInterner() {}

  static String intern(String name) {
    var table = current.get().names;
    int hash = name.hashCode();
    int index = (hash ^ (hash >>> 16)) & (table.length() - 1);
    var ref = table.get(index);
    String previous = ref == null ? null : ref.get();
    if (name.equals(previous)) {
      return previous;
    }
    table.lazySet(index, new WeakReference<>(name));
    return name;
  }

  /** Drop the table when the command finishes. */
  public static void clear() {
    current = Suppliers.memoize(ArtifactPathInterner::new);
  }
}
