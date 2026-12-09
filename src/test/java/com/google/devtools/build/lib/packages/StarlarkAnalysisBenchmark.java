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

package com.google.devtools.build.lib.packages;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import net.starlark.java.eval.Module;
import net.starlark.java.eval.Mutability;
import net.starlark.java.eval.Starlark;
import net.starlark.java.eval.StarlarkCallable;
import net.starlark.java.eval.StarlarkInt;
import net.starlark.java.eval.StarlarkSemantics;
import net.starlark.java.eval.StarlarkThread;
import net.starlark.java.syntax.ParserInput;

/** Reports median thread CPU nanoseconds and allocated bytes per iteration, result and steps. */
public final class StarlarkAnalysisBenchmark {
  private StarlarkAnalysisBenchmark() {}

  private static final ThreadMXBean BEAN =
      (ThreadMXBean) ManagementFactory.getThreadMXBean();
  private static final int COUNT = 16384;
  private static final int SAMPLES = 11;
  // Keep the timed result observable even when all iterations return the same value.
  private static volatile Object sink;

  @FunctionalInterface
  private interface Work {
    Object run() throws Exception;
  }

  private static void measure(String name, StarlarkThread thread, Work work) throws Exception {
    long[] times = new long[SAMPLES];
    long[] bytes = new long[SAMPLES];
    Object expected = work.run();
    long steps = -1;
    for (int trial = -14; trial < SAMPLES; trial++) {
      long before = thread.getExecutedSteps();
      long allocation = BEAN.getCurrentThreadAllocatedBytes();
      long start = BEAN.getCurrentThreadCpuTime();
      Object value = work.run();
      long duration = BEAN.getCurrentThreadCpuTime() - start;
      long used = BEAN.getCurrentThreadAllocatedBytes() - allocation;
      sink = value;
      long delta = thread.getExecutedSteps() - before;
      if (!value.equals(expected) || (steps >= 0 && delta != steps)) {
        throw new AssertionError(name + " changed value or step count");
      }
      steps = delta;
      if (trial >= 0) {
        times[trial] = duration;
        bytes[trial] = used;
      }
    }
    Arrays.sort(times);
    Arrays.sort(bytes);
    System.out.printf(java.util.Locale.ROOT, "%s\t%.2f\t%.2f\t%s\t%d%n",
        name, times[SAMPLES / 2] / (double) COUNT,
        bytes[SAMPLES / 2] / (double) COUNT, expected, steps);
  }

  public static void main(String[] args) throws Exception {
    if (!BEAN.isThreadCpuTimeSupported() || !BEAN.isThreadAllocatedMemorySupported()) {
      throw new IllegalStateException("A HotSpot JDK with CPU and allocation counters is needed");
    }
    BEAN.setThreadCpuTimeEnabled(true);
    BEAN.setThreadAllocatedMemoryEnabled(true);
    var fields = new LinkedHashMap<String, Object>();
    for (int i = 0; i < 32; i++) {
      fields.put("member_" + i, StarlarkInt.of(i));
    }
    var record = StarlarkInfo.create(StructProvider.STRUCT, fields);
    try (var mu = Mutability.create("analysis bench")) {
      var thread = StarlarkThread.createTransient(mu, StarlarkSemantics.DEFAULT);
      var module = Module.create();
      module.setGlobal("record", record);
      var input = ParserInput.fromString("""
          def pick(x, y=7, z=11):
              return y
          def direct(n):
              value = 0
              for i in range(n):
                  value = pick(i)
              return value
          def keyword(n):
              value = 0
              for i in range(n):
                  value = pick(z=12, x=i, y=i)
              return value
          def nested(n):
              value = 0
              for i in range(n):
                  value = pick(pick(i), pick(i, y=pick(i)))
              return value
          def string_methods(n):
              path = "bazel-out/k8-fastbuild/bin/library.py"
              d = {path: 17}
              value = 0
              for i in range(n):
                  if path.startswith("bazel-out/") and path.endswith(".py"):
                      value = d.get(path) + len(path)
              return value
          def fields(n):
              row = record
              value = 0
              for i in range(n):
                  value = row.member_23
              return value
          def control(n):
              x, y = 1, 2
              for i in range(n):
                  temp = x
                  x = y
                  y = temp
              return x
          """, "analysis_bench.bzl");
      Starlark.execFile(input, module, thread);
      String[] names = fields.keySet().toArray(String[]::new);
      for (int i = 0; i < names.length; i++) {
        if (!record.getValue(names[i]).equals(StarlarkInt.of(i))) {
          throw new AssertionError(names[i]);
        }
      }
      if (record.getValue("missing") != null) {
        throw new AssertionError("missing field");
      }
      measure("java_struct", thread, () -> {
        int checksum = 0;
        for (int i = 0; i < COUNT; i++) {
          checksum += record.getValue(names[i & 31]).hashCode();
        }
        return checksum;
      });
      StarlarkInt n = StarlarkInt.of(COUNT);
      for (String name : List.of("direct", "keyword", "nested", "string_methods", "fields", "control")) {
        var fn = (StarlarkCallable) module.getGlobal(name);
        measure(name, thread, () -> Starlark.positionalOnlyCall(thread, fn, n));
      }
    }
  }
}
