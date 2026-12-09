// Copyright 2018 The Bazel Authors. All rights reserved.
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

package com.google.devtools.build.lib.packages;

import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.starlarkbuildapi.core.StructApi;
import java.util.Map;
import net.starlark.java.eval.Dict;
import net.starlark.java.eval.Starlark;
import net.starlark.java.syntax.StarlarkType;
import net.starlark.java.syntax.TypeConstructor;
import net.starlark.java.syntax.Types;

/**
 * The provider for the built-in type {@code struct}.
 *
 * <p>Its singleton instance is {@link StructProvider#STRUCT}.
 */
// We explicitly implement TypeConstructor here to avoid giving StarlarkInfoNoSchema an associated
// struct type constructor.
public final class StructProvider extends BuiltinProvider<StarlarkInfo>
    implements StructApi.StructProviderApi, TypeConstructor {

  /** Provider of "struct" instances. */
  public static final StructProvider STRUCT = new StructProvider();

  private StructProvider() {
    super("struct", StarlarkInfo.class);
  }

  /** Implementation of {@code struct(**kwargs)} function exposed to Starlark. */
  @Override
  public StructImpl createStruct(Dict<String, Object> kwargs) {
    return StarlarkInfo.create(this, kwargs);
  }

  /**
   * Creates a struct with the given field values and message format for unknown fields.
   *
   * <p>The custom message is useful for objects that have fields but aren't exactly used as
   * providers, such as the {@code native} object, and the struct fields of {@code ctx} like {@code
   * ctx.attr}.
   */
  public StarlarkInfo create(Map<String, Object> fields, String errorMessageFormatForUnknownField) {
    return StarlarkInfoWithMessage.createWithCustomMessage(
        this, fields, errorMessageFormatForUnknownField);
  }

  /** Immutable plan for a stream of distinct fields in known declaration order. */
  public static final class FieldLayout {
    private final ImmutableList<String> order;
    private final StarlarkInfoNoSchema.FieldNames names;
    private final int[] slots;

    public FieldLayout(ImmutableList<String> order) {
      this.order = order;
      ImmutableList<String> sorted = ImmutableList.sortedCopyOf(order);
      this.names = StarlarkInfoNoSchema.internNames(sorted);
      this.slots = new int[order.size()];
      for (int i = 0; i < order.size(); i++) {
        if (i > 0 && sorted.get(i).equals(sorted.get(i - 1))) {
          throw new IllegalArgumentException("duplicate struct field");
        }
        slots[i] = java.util.Collections.binarySearch(sorted, order.get(i));
      }
    }

    public Fields newFields() {
      return new Fields(this);
    }
  }

  /** The fixed layout owns its private array until build. Dynamic aspect fields retain map semantics. */
  public static final class Fields {
    private static final Object[] EMPTY = new Object[0];
    private final FieldLayout layout;
    private final Map<String, Object> dynamic;
    private final Object[] values;
    private int index;

    public Fields(int expected) {
      this.dynamic = java.util.HashMap.newHashMap(expected);
      this.layout = null;
      this.values = null;
    }

    private Fields(FieldLayout layout) {
      this.dynamic = null;
      this.layout = layout;
      this.values = layout.slots.length == 0 ? EMPTY : new Object[layout.slots.length];
    }

    public boolean hasDynamicField(String key) {
      return dynamic.containsKey(key);
    }

    public void put(String key, Object value) {
      if (dynamic != null) {
        dynamic.put(key, value);
      } else {
        if (index >= values.length || !layout.order.get(index).equals(key)) {
          throw new IllegalStateException("out-of-order struct field " + key);
        }
        values[layout.slots[index]] = Starlark.checkValid(value);
        index++;
      }
    }

    public StarlarkInfo build(String error) {
      if (dynamic != null) {
        return STRUCT.create(dynamic, error);
      }
      if (index != values.length) {
        throw new IllegalStateException("missing struct fields");
      }
      // No further successful put is possible, even if the builder was retained.
      return new StarlarkInfoWithMessage(
          STRUCT, layout.names, values, java.util.Objects.requireNonNull(error));
    }
  }

  @Override
  public StarlarkType createStarlarkType(ImmutableList<TypeConstructor.Term> argsTuple)
      throws TypeConstructor.Failure {
    return Types.STRUCT_CONSTRUCTOR.createStarlarkType(argsTuple);
  }
}
