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
package com.google.devtools.build.lib.remote;

import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import build.bazel.remote.execution.v2.Digest;
import com.google.common.hash.HashFunction;
import com.google.common.hash.Hashing;
import com.google.devtools.build.lib.remote.util.DigestUtil;
import com.google.devtools.build.lib.util.DeterministicWriter;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.bazel.BazelHashFunctions;
import com.google.devtools.build.lib.vfs.SyscallCache;
import com.google.protobuf.ByteString;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Unit tests for {@link DigestUtil}. */
@RunWith(JUnit4.class)
public final class DigestUtilTest {

  private static List<DigestHashFunction> hashFunctions() {
    // Ensure BazelHashFunctions static initializer runs so BLAKE3 / GITSHA1 are registered.
    var unused = BazelHashFunctions.GITSHA1;
    var unused2 = BazelHashFunctions.BLAKE3;
    return new ArrayList<>(DigestHashFunction.getPossibleHashFunctions());
  }

  @Test
  public void computeAndHash_matchesReferenceHashFunction() throws Exception {
    byte[] payload = new byte[12_345];
    for (int i = 0; i < payload.length; i++) {
      payload[i] = (byte) (i * 31 + 17);
    }

    for (DigestHashFunction hashFn : hashFunctions()) {
      DigestUtil digestUtil = new DigestUtil(SyscallCache.NO_CACHE, hashFn);
      assertThat(digestUtil.getDigestHashFunction()).isSameInstanceAs(hashFn);

      HashFunction ref = hashFn.getHashFunction();

      // Empty payload
      Digest emptyExpected =
          Digest.newBuilder().setHash(ref.hashBytes(new byte[0]).toString()).setSizeBytes(0).build();
      assertThat(digestUtil.compute(new byte[0])).isEqualTo(emptyExpected);
      assertThat(digestUtil.compute(payload, 50, 0)).isEqualTo(emptyExpected);
      assertThat(digestUtil.compute(ByteString.EMPTY)).isEqualTo(emptyExpected);
      assertThat(digestUtil.compute((DeterministicWriter) out -> {})).isEqualTo(emptyExpected);

      // Full array
      Digest fullExpected =
          Digest.newBuilder()
              .setHash(ref.hashBytes(payload).toString())
              .setSizeBytes(payload.length)
              .build();
      assertThat(digestUtil.compute(payload)).isEqualTo(fullExpected);
      assertThat(digestUtil.hash(payload)).isEqualTo(ref.hashBytes(payload).asBytes());

      // Slice
      int off = 113;
      int len = 4099;
      Digest sliceExpected =
          Digest.newBuilder()
              .setHash(ref.hashBytes(payload, off, len).toString())
              .setSizeBytes(len)
              .build();
      assertThat(digestUtil.compute(payload, off, len)).isEqualTo(sliceExpected);
      assertThat(digestUtil.hash(payload, off, len))
          .isEqualTo(ref.hashBytes(payload, off, len).asBytes());

      // Multi-chunk rope ByteString
      ByteString rope =
          ByteString.copyFrom(payload, 0, 1000)
              .concat(ByteString.copyFrom(payload, 1000, 5000))
              .concat(ByteString.copyFrom(payload, 6000, payload.length - 6000));
      assertThat(digestUtil.compute(rope)).isEqualTo(fullExpected);

      // DeterministicWriter mixing single-byte and array writes
      DeterministicWriter writer =
          out -> {
            out.write(payload[0] & 0xFF);
            out.write(payload, 1, 999);
            out.write(payload, 1000, 0);
            out.write(payload, 1000, payload.length - 1000);
          };
      assertThat(digestUtil.compute(writer)).isEqualTo(fullExpected);
    }
  }

  @Test
  public void computeDeterministicWriter_nonReusableHashFunctionFallback() throws Exception {
    byte[] data = "deterministic writer fallback payload".getBytes(UTF_8);
    HashFunction nonReusable = Hashing.murmur3_128();
    Digest expected =
        Digest.newBuilder()
            .setHash(nonReusable.hashBytes(data).toString())
            .setSizeBytes(data.length)
            .build();
    Digest actual =
        DigestUtil.compute(
            out -> {
              out.write(data[0] & 0xFF);
              out.write(data, 1, data.length - 1);
            },
            nonReusable);
    assertThat(actual).isEqualTo(expected);
  }

  @Test
  public void hashSegments_matchesConcatenatedHash() throws Exception {
    byte[] seg1 = "first-segment-with-trailing-garbage".getBytes(UTF_8);
    byte[] seg2 = "second-segment-extra".getBytes(UTF_8);
    byte[] seg3 = "third-segment-pad".getBytes(UTF_8);
    int len1 = 13;
    int len2 = 14;
    int len3 = 13;

    ByteArrayOutputStream combined = new ByteArrayOutputStream();
    combined.write(seg1, 0, len1);
    combined.write(seg2, 0, len2);
    combined.write(seg3, 0, len3);
    byte[] expectedBytes = combined.toByteArray();

    for (DigestHashFunction hashFn : hashFunctions()) {
      DigestUtil digestUtil = new DigestUtil(SyscallCache.NO_CACHE, hashFn);
      byte[] scratch = new byte[64];
      Arrays.fill(scratch, (byte) 0x5A);

      int digestLen = digestUtil.hashSegments(seg1, len1, seg2, len2, seg3, len3, scratch);
      byte[] expectedHash = hashFn.getHashFunction().hashBytes(expectedBytes).asBytes();
      assertThat(digestLen).isEqualTo(expectedHash.length);
      assertThat(Arrays.copyOf(scratch, digestLen)).isEqualTo(expectedHash);

      Digest fromScratch = DigestUtil.buildDigest(scratch, digestLen, expectedBytes.length);
      assertThat(fromScratch).isEqualTo(digestUtil.compute(expectedBytes));

      // All-empty segments
      int emptyLen = digestUtil.hashSegments(seg1, 0, seg2, 0, seg3, 0, scratch);
      assertThat(DigestUtil.buildDigest(scratch, emptyLen, 0))
          .isEqualTo(digestUtil.compute(new byte[0]));
    }
  }

  @Test
  public void buildDigestWithLength_rejectsInvalidLength() {
    byte[] hash = new byte[32];
    assertThrows(IllegalArgumentException.class, () -> DigestUtil.buildDigest(hash, 0, 10));
    assertThrows(IllegalArgumentException.class, () -> DigestUtil.buildDigest(hash, -1, 10));
    assertThrows(IllegalArgumentException.class, () -> DigestUtil.buildDigest(hash, 33, 10));
  }

  @Test
  public void concurrentComputeAndHashSegments_isolatedPerThread() throws Exception {
    DigestUtil digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    ExecutorService executor = Executors.newFixedThreadPool(4);
    try {
      List<Callable<Void>> tasks = new ArrayList<>();
      for (int t = 0; t < 4; t++) {
        final int threadId = t;
        tasks.add(
            () -> {
              byte[] scratch = new byte[32];
              for (int i = 0; i < 200; i++) {
                byte[] a = ("t" + threadId + "-a-" + i).getBytes(UTF_8);
                byte[] b = ("t" + threadId + "-b-" + (i * 7)).getBytes(UTF_8);
                byte[] c = new byte[i % 17];
                Arrays.fill(c, (byte) (threadId + i));

                int len = digestUtil.hashSegments(a, a.length, b, b.length, c, c.length, scratch);
                Digest segDigest =
                    DigestUtil.buildDigest(scratch, len, a.length + b.length + c.length);

                ByteString rope =
                    ByteString.copyFrom(a)
                        .concat(ByteString.copyFrom(b))
                        .concat(ByteString.copyFrom(c));
                assertThat(segDigest).isEqualTo(digestUtil.compute(rope));
                assertThat(digestUtil.compute(rope.toByteArray())).isEqualTo(segDigest);
              }
              return null;
            });
      }
      for (Future<Void> f : executor.invokeAll(tasks)) {
        f.get();
      }
    } finally {
      executor.shutdownNow();
    }
  }
}
