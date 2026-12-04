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
//
package com.google.devtools.build.lib.vfs;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.devtools.build.lib.vfs.FileSystem.DigestBufferPool;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Unit tests for {@link FileSystem.DigestBufferPool} and {@link FileSystem#computeDigest}. */
@RunWith(JUnit4.class)
public final class FileSystemDigestBufferPoolTest {

  @Test
  public void defaultDigestBufferPoolCapacity_clampedToRange() {
    assertThat(FileSystem.defaultDigestBufferPoolCapacity(1)).isEqualTo(64);
    assertThat(FileSystem.defaultDigestBufferPoolCapacity(2)).isEqualTo(64);
    assertThat(FileSystem.defaultDigestBufferPoolCapacity(4)).isEqualTo(64);
    assertThat(FileSystem.defaultDigestBufferPoolCapacity(8)).isEqualTo(128);
    assertThat(FileSystem.defaultDigestBufferPoolCapacity(16)).isEqualTo(256);
    assertThat(FileSystem.defaultDigestBufferPoolCapacity(32)).isEqualTo(512);
    assertThat(FileSystem.defaultDigestBufferPoolCapacity(64)).isEqualTo(512);
    assertThat(FileSystem.defaultDigestBufferPoolCapacity(128)).isEqualTo(512);
  }

  @Test
  public void fallbackDigestBufferSize_clampedToRange() {
    assertThat(FileSystem.fallbackDigestBufferSize(-1)).isEqualTo(4 * 1024);
    assertThat(FileSystem.fallbackDigestBufferSize(0)).isEqualTo(4 * 1024);
    assertThat(FileSystem.fallbackDigestBufferSize(128)).isEqualTo(4 * 1024);
    assertThat(FileSystem.fallbackDigestBufferSize(4 * 1024)).isEqualTo(4 * 1024);
    assertThat(FileSystem.fallbackDigestBufferSize(12345)).isEqualTo(12345);
    assertThat(FileSystem.fallbackDigestBufferSize(64 * 1024)).isEqualTo(64 * 1024);
    assertThat(FileSystem.fallbackDigestBufferSize(256 * 1024)).isEqualTo(64 * 1024);
    assertThat(FileSystem.fallbackDigestBufferSize(Integer.MAX_VALUE)).isEqualTo(64 * 1024);
  }

  @Test
  public void pool_lazilyAllocatesReusesAndBoundsCapacity() {
    var pool = new DigestBufferPool(2, 1024);
    assertThat(pool.createdCount()).isEqualTo(0);

    byte[] first = pool.acquire();
    assertThat(first).isNotNull();
    assertThat(first.length).isEqualTo(1024);
    assertThat(pool.createdCount()).isEqualTo(1);

    // Releasing allows immediate reuse without allocating a second buffer.
    pool.release(first);
    byte[] reused = pool.acquire();
    assertThat(reused).isSameInstanceAs(first);
    assertThat(pool.createdCount()).isEqualTo(1);

    // Second concurrent acquire allocates up to capacity, third overflows to null.
    byte[] second = pool.acquire();
    assertThat(second).isNotNull();
    assertThat(second).isNotSameInstanceAs(first);
    assertThat(pool.createdCount()).isEqualTo(2);
    assertThat(pool.acquire()).isNull();
    assertThat(pool.createdCount()).isEqualTo(2);

    pool.release(reused);
    pool.release(second);
    assertThat(pool.acquire()).isNotNull();
    assertThat(pool.acquire()).isNotNull();
    assertThat(pool.acquire()).isNull();
    assertThat(pool.createdCount()).isEqualTo(2);
  }

  @Test
  public void pool_concurrentAcquireReleaseNeverSharesBufferOrExceedsCapacity() throws Exception {
    int maxBuffers = 8;
    int threads = 24;
    int iterations = 200;
    var pool = new DigestBufferPool(maxBuffers, 512);
    Set<byte[]> inUse = ConcurrentHashMap.newKeySet();
    AtomicInteger overflowCount = new AtomicInteger();
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(threads);
    try {
      List<Future<?>> futures = new ArrayList<>(threads);
      for (int t = 0; t < threads; t++) {
        futures.add(
            executor.submit(
                () -> {
                  start.await();
                  for (int i = 0; i < iterations; i++) {
                    byte[] buf = pool.acquire();
                    if (buf == null) {
                      overflowCount.incrementAndGet();
                      Thread.yield();
                      continue;
                    }
                    try {
                      assertThat(inUse.add(buf)).isTrue();
                      assertThat(buf.length).isEqualTo(512);
                      if ((i & 7) == 0) {
                        Thread.yield();
                      }
                    } finally {
                      assertThat(inUse.remove(buf)).isTrue();
                      pool.release(buf);
                    }
                  }
                  return null;
                }));
      }
      start.countDown();
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      executor.shutdownNow();
    }

    assertThat(pool.createdCount()).isAtMost(maxBuffers);
    assertThat(inUse).isEmpty();
    // Drain pool to verify all created buffers were returned intact.
    List<byte[]> drained = new ArrayList<>();
    byte[] buf;
    while ((buf = pool.acquire()) != null) {
      drained.add(buf);
    }
    assertThat(drained).hasSize(pool.createdCount());
  }

  @Test
  public void computeDigest_releasesPooledBufferOnIoException() {
    var pool = new DigestBufferPool(1, 4096);
    var hasher = DigestHashFunction.SHA256.getHashFunction().newHasher();
    InputStream failingStream =
        new InputStream() {
          @Override
          public int read() throws IOException {
            throw new IOException("boom");
          }
        };

    assertThrows(IOException.class, () -> FileSystem.computeDigest(failingStream, hasher, pool));

    // The single pooled buffer must have been returned to the pool.
    assertThat(pool.createdCount()).isEqualTo(1);
    byte[] reacquired = pool.acquire();
    assertThat(reacquired).isNotNull();
    pool.release(reacquired);
  }

  @Test
  public void computeDigest_fallbackSizesBufferFromAvailableHint() throws Exception {
    byte[] payload = new byte[100_000];
    for (int i = 0; i < payload.length; i++) {
      payload[i] = (byte) (i * 31);
    }
    byte[] expected = DigestHashFunction.SHA256.getHashFunction().hashBytes(payload).asBytes();
    var emptyPool = new DigestBufferPool(0, 64 * 1024);

    assertFallbackBufferSize(emptyPool, payload, expected, /* availableHint= */ 100, 4 * 1024);
    assertFallbackBufferSize(emptyPool, payload, expected, /* availableHint= */ 12345, 12345);
    assertFallbackBufferSize(emptyPool, payload, expected, /* availableHint= */ 100_000, 64 * 1024);
    assertFallbackBufferSize(emptyPool, payload, expected, /* availableHint= */ 0, 4 * 1024);

    // Throwing available() should fall back safely to the minimum fallback size.
    AtomicInteger observedBufferLength = new AtomicInteger(-1);
    var delegate = new ByteArrayInputStream(payload);
    InputStream wrappedThrowingAvailable =
        new InputStream() {
          @Override
          public int available() throws IOException {
            throw new IOException("stat failed");
          }

          @Override
          public int read() {
            return delegate.read();
          }

          @Override
          public int read(byte[] b, int off, int len) {
            observedBufferLength.compareAndSet(-1, b.length);
            return delegate.read(b, off, len);
          }
        };

    byte[] actual =
        FileSystem.computeDigest(
            wrappedThrowingAvailable,
            DigestHashFunction.SHA256.getHashFunction().newHasher(),
            emptyPool);
    assertThat(actual).isEqualTo(expected);
    assertThat(observedBufferLength.get()).isEqualTo(4 * 1024);
  }

  private static void assertFallbackBufferSize(
      DigestBufferPool pool,
      byte[] payload,
      byte[] expectedDigest,
      int availableHint,
      int expectedBufferLength)
      throws IOException {
    AtomicInteger observedBufferLength = new AtomicInteger(-1);
    var delegate = new ByteArrayInputStream(payload);
    InputStream hintedStream =
        new InputStream() {
          @Override
          public int available() {
            return availableHint;
          }

          @Override
          public int read() {
            return delegate.read();
          }

          @Override
          public int read(byte[] b, int off, int len) {
            observedBufferLength.compareAndSet(-1, b.length);
            return delegate.read(b, off, len);
          }
        };

    byte[] actual =
        FileSystem.computeDigest(
            hintedStream, DigestHashFunction.SHA256.getHashFunction().newHasher(), pool);
    assertThat(actual).isEqualTo(expectedDigest);
    assertThat(observedBufferLength.get()).isEqualTo(expectedBufferLength);
  }

  @Test
  public void fileSystemGetDigest_computesCorrectDigestForVariousSizes() throws Exception {
    FileSystem fs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    Path dir = fs.getPath("/dir");
    dir.createDirectory();

    for (int size : new int[] {0, 17, 4096, 65536, 150_000}) {
      byte[] data = new byte[size];
      for (int i = 0; i < size; i++) {
        data[i] = (byte) (i ^ 0x5A);
      }
      Path file = dir.getChild("file_" + size);
      FileSystemUtils.writeContent(file, data);
      byte[] expected = DigestHashFunction.SHA256.getHashFunction().hashBytes(data).asBytes();
      assertThat(fs.getDigest(file.asFragment())).isEqualTo(expected);
    }

    assertThrows(IOException.class, () -> fs.getDigest(dir.getChild("missing").asFragment()));
  }
}
