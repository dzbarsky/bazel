// Copyright 2021 The Bazel Authors. All rights reserved.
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
package com.google.devtools.build.lib.remote.zstd;

import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.github.luben.zstd.BufferPool;
import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdOutputStream;
import com.google.devtools.build.lib.remote.zstd.ZstdDecompressingOutputStream.TransferBufferPool;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link ZstdDecompressingOutputStream}. */
@RunWith(JUnit4.class)
public class ZstdDecompressingOutputStreamTest {
  @Test
  public void decompressionWorks() throws IOException {
    Random rand = new Random();
    byte[] data = new byte[50];
    rand.nextBytes(data);
    byte[] compressed = Zstd.compress(data);

    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (ZstdDecompressingOutputStream zdos = new ZstdDecompressingOutputStream(baos)) {
      zdos.write(compressed);
      zdos.flush();
    }

    assertThat(baos.toByteArray()).isEqualTo(data);
  }

  @Test
  public void streamCanBeDecompressedOneByteAtATime() throws IOException {
    Random rand = new Random();
    byte[] data = new byte[50];
    rand.nextBytes(data);
    byte[] compressed = Zstd.compress(data);

    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (ZstdDecompressingOutputStream zdos = new ZstdDecompressingOutputStream(baos)) {
      for (byte b : compressed) {
        zdos.write(b);
      }
      zdos.flush();
    }

    assertThat(baos.toByteArray()).isEqualTo(data);
  }

  @Test
  public void bytesWrittenMatchesDecompressedBytes() throws IOException {
    byte[] data = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA".getBytes(UTF_8);

    ByteArrayOutputStream compressed = new ByteArrayOutputStream();
    try (ZstdOutputStream zos = new ZstdOutputStream(compressed)) {
      zos.setCloseFrameOnFlush(true);
      for (int i = 0; i < data.length; i++) {
        zos.write(data[i]);
        if (i % 5 == 0) {
          // Create multiple frames of 5 bytes each.
          zos.flush();
        }
      }
    }

    ByteArrayOutputStream decompressed = new ByteArrayOutputStream();
    try (ZstdDecompressingOutputStream zdos = new ZstdDecompressingOutputStream(decompressed)) {
      for (byte b : compressed.toByteArray()) {
        zdos.write(b);
        zdos.flush();
      }
    }
    assertThat(decompressed.toByteArray()).isEqualTo(data);
  }

  @Test
  public void largePayloadChunkedWithOffsetsAndBoundsChecks() throws IOException {
    byte[] data = new byte[512 * 1024 + 137];
    new Random(42).nextBytes(data);
    // Mix compressible and incompressible regions so multiple blocks are emitted.
    for (int i = 0; i < 128 * 1024; i++) {
      data[i] = (byte) (i % 13);
    }
    byte[] compressed = Zstd.compress(data);

    // Pad around compressed bytes to exercise non-zero offsets.
    byte[] padded = new byte[compressed.length + 19];
    System.arraycopy(compressed, 0, padded, 7, compressed.length);

    ByteArrayOutputStream decompressed = new ByteArrayOutputStream();
    try (ZstdDecompressingOutputStream zdos = new ZstdDecompressingOutputStream(decompressed)) {
      assertThrows(IndexOutOfBoundsException.class, () -> zdos.write(padded, -1, 1));
      assertThrows(
          IndexOutOfBoundsException.class, () -> zdos.write(padded, padded.length, 1));
      zdos.write(padded, 7, 0);

      int pos = 7;
      int end = 7 + compressed.length;
      int[] chunkSizes = {1, 13, 257, 4096, 32768, 999};
      int step = 0;
      while (pos < end) {
        int len = Math.min(chunkSizes[step++ % chunkSizes.length], end - pos);
        zdos.write(padded, pos, len);
        pos += len;
      }
    }

    assertThat(decompressed.toByteArray()).isEqualTo(data);
  }

  @Test
  public void bufferPool_acquiredAndReleasedOnCloseAndCloseShallow() throws IOException {
    byte[] data = new byte[64 * 1024];
    new Random(7).nextBytes(data);
    byte[] compressed = Zstd.compress(data);

    AtomicInteger gets = new AtomicInteger();
    AtomicInteger releases = new AtomicInteger();
    BufferPool trackingPool =
        new BufferPool() {
          @Override
          public ByteBuffer get(int capacity) {
            gets.incrementAndGet();
            return ByteBuffer.allocate(capacity);
          }

          @Override
          public void release(ByteBuffer buffer) {
            releases.incrementAndGet();
          }
        };

    // Test closeShallow() releases Zstd buffer without closing underlying OutputStream.
    AtomicBoolean underlyingClosed = new AtomicBoolean(false);
    ByteArrayOutputStream out1 =
        new ByteArrayOutputStream() {
          @Override
          public void close() {
            underlyingClosed.set(true);
          }
        };
    ZstdDecompressingOutputStream zdos1 = new ZstdDecompressingOutputStream(out1, trackingPool);
    zdos1.write(compressed);
    zdos1.closeShallow();
    assertThat(out1.toByteArray()).isEqualTo(data);
    assertThat(underlyingClosed.get()).isFalse();
    assertThat(gets.get()).isEqualTo(1);
    assertThat(releases.get()).isEqualTo(1);

    // Test close() releases Zstd buffer and closes underlying OutputStream.
    ByteArrayOutputStream out2 =
        new ByteArrayOutputStream() {
          @Override
          public void close() {
            underlyingClosed.set(true);
          }
        };
    try (ZstdDecompressingOutputStream zdos2 =
        new ZstdDecompressingOutputStream(out2, trackingPool)) {
      zdos2.write(compressed);
    }
    assertThat(out2.toByteArray()).isEqualTo(data);
    assertThat(underlyingClosed.get()).isTrue();
    assertThat(gets.get()).isEqualTo(2);
    assertThat(releases.get()).isEqualTo(2);
  }

  @Test
  public void transferBufferPool_reusedAcrossWritesAndReleasedOnWriteFailure() throws IOException {
    byte[] data = new byte[128 * 1024];
    new Random(99).nextBytes(data);
    byte[] compressed = Zstd.compress(data);

    var transferPool = new TransferBufferPool(/* maxBuffers= */ 1, /* bufferSize= */ 16 * 1024);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (var zdos =
        new ZstdDecompressingOutputStream(
            out, com.github.luben.zstd.RecyclingBufferPool.INSTANCE, transferPool)) {
      int mid = compressed.length / 2;
      zdos.write(compressed, 0, mid);
      zdos.write(compressed, mid, compressed.length - mid);
    }
    assertThat(out.toByteArray()).isEqualTo(data);
    assertThat(transferPool.createdCount()).isEqualTo(1);

    // Verify transfer buffer is returned even when downstream OutputStream throws IOException.
    OutputStream failingOut =
        new OutputStream() {
          @Override
          public void write(int b) throws IOException {
            throw new IOException("downstream failed");
          }

          @Override
          public void write(byte[] b, int off, int len) throws IOException {
            throw new IOException("downstream failed");
          }
        };
    try (var zdos =
        new ZstdDecompressingOutputStream(
            failingOut, com.github.luben.zstd.RecyclingBufferPool.INSTANCE, transferPool)) {
      assertThrows(IOException.class, () -> zdos.write(compressed));
    }
    assertThat(transferPool.createdCount()).isEqualTo(1);
    byte[] reacquired = transferPool.acquire();
    assertThat(reacquired).isNotNull();
    transferPool.release(reacquired);
  }

  @Test
  public void defaultTransferBufferPoolCapacity_clampedToRange() {
    assertThat(ZstdDecompressingOutputStream.defaultTransferBufferPoolCapacity(1)).isEqualTo(64);
    assertThat(ZstdDecompressingOutputStream.defaultTransferBufferPoolCapacity(4)).isEqualTo(64);
    assertThat(ZstdDecompressingOutputStream.defaultTransferBufferPoolCapacity(16)).isEqualTo(256);
    assertThat(ZstdDecompressingOutputStream.defaultTransferBufferPoolCapacity(64)).isEqualTo(512);
  }

  @Test
  public void concurrentDecompression_preservesDataIntegrity() throws Exception {
    int threads = 8;
    int iterations = 16;
    ExecutorService executor = Executors.newFixedThreadPool(threads);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int t = 0; t < threads; t++) {
        int seed = t;
        futures.add(
            executor.submit(
                () -> {
                  Random rand = new Random(seed);
                  for (int i = 0; i < iterations; i++) {
                    byte[] data = new byte[32 * 1024 + (i * 511)];
                    rand.nextBytes(data);
                    byte[] compressed = Zstd.compress(data);
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    try (var zdos = new ZstdDecompressingOutputStream(out)) {
                      int split = compressed.length / 3;
                      zdos.write(compressed, 0, split);
                      zdos.write(compressed, split, compressed.length - split);
                    }
                    assertThat(out.toByteArray()).isEqualTo(data);
                  }
                  return null;
                }));
      }
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      executor.shutdownNow();
    }
  }
}
