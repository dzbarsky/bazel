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

import com.github.luben.zstd.BufferPool;
import com.github.luben.zstd.RecyclingBufferPool;
import com.github.luben.zstd.ZstdInputStreamNoFinalizer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/** An {@link OutputStream} that uses zstd to decompress the content. */
public final class ZstdDecompressingOutputStream extends OutputStream {
  private static final int TRANSFER_BUFFER_SIZE = 16 * 1024;
  private static final int MIN_TRANSFER_BUFFER_POOL_SIZE = 64;
  private static final int MAX_TRANSFER_BUFFER_POOL_SIZE = 512;

  static int defaultTransferBufferPoolCapacity(int availableProcessors) {
    return Math.clamp(
        (long) availableProcessors * 16L,
        MIN_TRANSFER_BUFFER_POOL_SIZE,
        MAX_TRANSFER_BUFFER_POOL_SIZE);
  }

  /**
   * A lazily populated, bounded pool of transfer buffers shared across decompression writes so
   * per-write {@code InputStream.transferTo} allocations are avoided without retaining buffers on
   * unclosed streams.
   */
  static final class TransferBufferPool {
    private final ConcurrentLinkedQueue<byte[]> buffers = new ConcurrentLinkedQueue<>();
    private final AtomicInteger createdCount = new AtomicInteger();
    private final int maxBuffers;
    private final int bufferSize;

    TransferBufferPool(int maxBuffers, int bufferSize) {
      this.maxBuffers = maxBuffers;
      this.bufferSize = bufferSize;
    }

    byte[] acquire() {
      byte[] buffer = buffers.poll();
      if (buffer != null) {
        return buffer;
      }
      while (true) {
        int current = createdCount.get();
        if (current >= maxBuffers) {
          return null;
        }
        if (createdCount.compareAndSet(current, current + 1)) {
          try {
            return new byte[bufferSize];
          } catch (Throwable t) {
            createdCount.decrementAndGet();
            throw t;
          }
        }
      }
    }

    void release(byte[] buffer) {
      buffers.offer(buffer);
    }

    int createdCount() {
      return createdCount.get();
    }
  }

  private static final class TransferBuffersHolder {
    static final TransferBufferPool POOL =
        new TransferBufferPool(
            defaultTransferBufferPoolCapacity(Runtime.getRuntime().availableProcessors()),
            TRANSFER_BUFFER_SIZE);
  }

  private final OutputStream out;
  private final TransferBufferPool transferBufferPool;
  private final byte[] singleByte = new byte[1];
  private byte[] innerBuf;
  private int innerPos;
  private int innerEnd;
  private final ZstdInputStreamNoFinalizer zis;

  public ZstdDecompressingOutputStream(OutputStream out) throws IOException {
    this(out, RecyclingBufferPool.INSTANCE, TransferBuffersHolder.POOL);
  }

  ZstdDecompressingOutputStream(OutputStream out, BufferPool bufferPool) throws IOException {
    this(out, bufferPool, TransferBuffersHolder.POOL);
  }

  ZstdDecompressingOutputStream(
      OutputStream out, BufferPool bufferPool, TransferBufferPool transferBufferPool)
      throws IOException {
    this.out = out;
    this.transferBufferPool = transferBufferPool;
    zis =
        new ZstdInputStreamNoFinalizer(
                new InputStream() {
                  @Override
                  public int read() {
                    if (innerPos >= innerEnd) {
                      return -1;
                    }
                    return innerBuf[innerPos++] & 0xff;
                  }

                  @Override
                  public int read(byte[] b, int off, int len) {
                    Objects.checkFromIndexSize(off, len, b.length);
                    if (len == 0) {
                      return 0;
                    }
                    int available = innerEnd - innerPos;
                    if (available <= 0) {
                      return -1;
                    }
                    int toCopy = Math.min(len, available);
                    System.arraycopy(innerBuf, innerPos, b, off, toCopy);
                    innerPos += toCopy;
                    return toCopy;
                  }

                  @Override
                  public int available() {
                    return innerEnd - innerPos;
                  }
                },
                bufferPool)
            .setContinuous(true);
  }

  @Override
  public void write(int b) throws IOException {
    singleByte[0] = (byte) b;
    write(singleByte, 0, 1);
  }

  @Override
  public void write(byte[] b) throws IOException {
    write(b, 0, b.length);
  }

  @Override
  public void write(byte[] b, int off, int len) throws IOException {
    Objects.requireNonNull(b);
    Objects.checkFromIndexSize(off, len, b.length);
    innerBuf = b;
    innerPos = off;
    innerEnd = off + len;
    byte[] pooled = transferBufferPool.acquire();
    byte[] buffer = pooled != null ? pooled : new byte[TRANSFER_BUFFER_SIZE];
    try {
      int read;
      while ((read = zis.read(buffer, 0, buffer.length)) != -1) {
        if (read > 0) {
          out.write(buffer, 0, read);
        }
      }
    } finally {
      innerBuf = null;
      innerPos = 0;
      innerEnd = 0;
      if (pooled != null) {
        transferBufferPool.release(pooled);
      }
    }
  }

  @Override
  public void close() throws IOException {
    closeShallow();
    out.close();
  }

  /**
   * Free resources related to decompression without closing the underlying {@link OutputStream}.
   */
  public void closeShallow() throws IOException {
    zis.close();
  }
}
