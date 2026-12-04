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
package com.google.devtools.build.lib.vfs;

import static com.google.common.truth.Truth.assertThat;

import com.google.common.collect.ImmutableList;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.junit.runners.Parameterized.Parameter;
import org.junit.runners.Parameterized.Parameters;

/**
 * Tests different {@link DigestHashFunction} for consistency between the MessageDigests and the
 * HashFunctions that it exposes.
 */
@RunWith(Parameterized.class)
public class DigestHashFunctionsTest {
  @Parameters(name = "{index}: digestHashFunction={0}")
  public static Collection<DigestHashFunction[]> hashFunctions() {
    // TODO(b/112537387): Remove the array-ification and return Collection<DigestHashFunction>. This
    // is possible in Junit4.12, but 4.11 requires the array. Bazel 0.18 will have Junit4.12, so
    // this can change then.
    return DigestHashFunction.getPossibleHashFunctions()
        .stream()
        .map(dhf -> new DigestHashFunction[] {dhf})
        .collect(ImmutableList.toImmutableList());
  }

  @Parameter public DigestHashFunction digestHashFunction;

  private void assertHashFunctionAndMessageDigestEquivalentForInput(byte[] input) {
    byte[] hashFunctionOutput = digestHashFunction.getHashFunction().hashBytes(input).asBytes();
    byte[] messageDigestOutput = digestHashFunction.newMessageDigest().digest(input);
    assertThat(hashFunctionOutput).isEqualTo(messageDigestOutput);
  }

  @Test
  public void emptyDigestIsConsistent() {
    assertHashFunctionAndMessageDigestEquivalentForInput(new byte[] {});
  }

  @Test
  public void shortDigestIsConsistent() {
    assertHashFunctionAndMessageDigestEquivalentForInput("Bazel".getBytes(StandardCharsets.UTF_8));
  }

  @Test
  public void hashBytes_matchesHashFunctionAcrossSizesAndSlices() {
    byte[] empty = new byte[0];
    byte[] small = "Bazel-thread-local".getBytes(StandardCharsets.UTF_8);
    byte[] large = new byte[10_000];
    for (int i = 0; i < large.length; i++) {
      large[i] = (byte) (i * 31 + 7);
    }

    assertThat(digestHashFunction.hashBytes(empty))
        .isEqualTo(digestHashFunction.getHashFunction().hashBytes(empty).asBytes());
    assertThat(digestHashFunction.hashBytes(small))
        .isEqualTo(digestHashFunction.getHashFunction().hashBytes(small).asBytes());
    assertThat(digestHashFunction.hashBytes(large))
        .isEqualTo(digestHashFunction.getHashFunction().hashBytes(large).asBytes());
    assertThat(digestHashFunction.hashBytes(large, 137, 4099))
        .isEqualTo(digestHashFunction.getHashFunction().hashBytes(large, 137, 4099).asBytes());
    // Reuse after a large payload (exercises reset/trim paths such as GitSha1).
    assertThat(digestHashFunction.hashBytes(small))
        .isEqualTo(digestHashFunction.getHashFunction().hashBytes(small).asBytes());
  }

  @Test
  public void acquireRelease_reentrantAndMultithreaded() throws Exception {
    byte[] outerData = "outer-payload-data".getBytes(StandardCharsets.UTF_8);
    byte[] innerData = "inner-payload-data".getBytes(StandardCharsets.UTF_8);
    byte[] expectedOuter = digestHashFunction.getHashFunction().hashBytes(outerData).asBytes();
    byte[] expectedInner = digestHashFunction.getHashFunction().hashBytes(innerData).asBytes();

    var outer = digestHashFunction.acquireMessageDigest();
    try {
      outer.update(outerData, 0, 6);
      var inner = digestHashFunction.acquireMessageDigest();
      try {
        assertThat(inner).isNotSameInstanceAs(outer);
        inner.update(innerData);
        assertThat(inner.digest()).isEqualTo(expectedInner);
      } finally {
        digestHashFunction.releaseMessageDigest(inner);
      }
      outer.update(outerData, 6, outerData.length - 6);
      assertThat(outer.digest()).isEqualTo(expectedOuter);
    } finally {
      digestHashFunction.releaseMessageDigest(outer);
    }

    int threadCount = 8;
    var latch = new java.util.concurrent.CountDownLatch(threadCount);
    var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
    var threads = new java.util.ArrayList<Thread>(threadCount);
    for (int t = 0; t < threadCount; t++) {
      int tid = t;
      Thread thread =
          new Thread(
              () -> {
                try {
                  latch.countDown();
                  latch.await();
                  for (int i = 0; i < 100; i++) {
                    byte[] payload = ("thread-" + tid + "-iter-" + i).getBytes(StandardCharsets.UTF_8);
                    byte[] actual = digestHashFunction.hashBytes(payload);
                    byte[] expected =
                        digestHashFunction.getHashFunction().hashBytes(payload).asBytes();
                    assertThat(actual).isEqualTo(expected);
                  }
                } catch (Throwable e) {
                  failure.compareAndSet(null, e);
                }
              });
      threads.add(thread);
      thread.start();
    }
    for (Thread thread : threads) {
      thread.join();
    }
    if (failure.get() != null) {
      throw new AssertionError(failure.get());
    }
  }
}
