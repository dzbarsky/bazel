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

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdDecompressCtx;
import com.github.luben.zstd.ZstdException;
import com.github.luben.zstd.ZstdIOException;
import com.github.luben.zstd.ZstdInputStreamNoFinalizer;
import com.google.protobuf.ByteString;
import com.google.protobuf.UnsafeByteOperations;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;
import javax.annotation.Nullable;

/** An {@link OutputStream} that decompresses zstd data as it is written. */
public final class ZstdDecompressingOutputStream extends OutputStream {
  private static final int SRC_BUFFER_SIZE = (int) ZstdInputStreamNoFinalizer.recommendedDInSize();
  private static final int DST_BUFFER_SIZE = 16 * 1024;

  private static final int IDLE_BUFFER_LIMIT = 32;
  private static final int MAX_WINDOW_LOG = 21;
  // RFC 8878 §3.1.1.1.2. Higher descriptors always encode larger windows.
  private static final int MAX_WINDOW_DESCRIPTOR = (MAX_WINDOW_LOG - 10) << 3;
  private static final int CHECKSUM_FLAG = 1 << 2;
  private static final int FRAME_MAGIC = Zstd.magicNumber();
  private static final int CONTEXT_LIMIT = 16;
  // A stalled download can keep the history buffer from a previous frame alive.
  // Count a pooled context until we close it, including while it is busy.
  private static final Semaphore contextSlots = new Semaphore(CONTEXT_LIMIT);
  private static final ArrayBlockingQueue<ZstdDecompressCtx> idleContexts =
      new ArrayBlockingQueue<>(CONTEXT_LIMIT);
  private static final ArrayBlockingQueue<Buffers> idleBuffers =
      new ArrayBlockingQueue<>(IDLE_BUFFER_LIMIT);

  private static final class Buffers {
    final ByteBuffer src = ByteBuffer.allocateDirect(SRC_BUFFER_SIZE);
    final ByteBuffer dst = ByteBuffer.allocateDirect(DST_BUFFER_SIZE);
    final byte[] transfer = new byte[DST_BUFFER_SIZE];
  }

  /** Releases currently idle contexts. Active downloads keep their unfinished frames. */
  public static void clearIdle() {
    idleBuffers.clear();
    for (int i = 0; i < CONTEXT_LIMIT; i++) {
      var idle = idleContexts.poll();
      if (idle == null) {
        break;
      }
      idle.close();
      contextSlots.release();
    }
  }

  private final OutputStream out;
  @Nullable private ZstdDecompressCtx ctx;
  private boolean pooled;
  private boolean writing;
  private boolean closed;

  public ZstdDecompressingOutputStream(OutputStream out) {
    this.out = out;
  }

  @Override
  public void write(int b) throws IOException {
    write(new byte[] {(byte) b}, 0, 1);
  }

  @Override
  public void write(byte[] b, int off, int len) throws IOException {
    write(UnsafeByteOperations.unsafeWrap(b, off, len));
  }

  /** Decompresses a ByteStream response without retaining its data. */
  public synchronized void write(ByteString input) throws IOException {
    if (closed) {
      throw new IOException("Stream closed");
    }
    if (writing) {
      throw new IOException("Reentrant write during decompression");
    }
    if (input.isEmpty()) {
      return;
    }
    Buffers b = idleBuffers.poll();
    writing = true;
    boolean success = false;
    try {
      if (b == null) {
        b = new Buffers();
      }
      // Keep the same decoder input boundaries regardless of how protobuf
      // partitions the response. zstd can decode a complete frame in place
      // even when its declared window exceeds the streaming memory limit.
      for (int offset = 0; offset < input.size(); ) {
        int end = offset + Math.min(SRC_BUFFER_SIZE, input.size() - offset);
        var chunk = offset == 0 && end == input.size() ? input : input.substring(offset, end);
        chunk.copyTo(b.src.clear());
        decompress(b.src.flip(), b);
        offset = end;
      }
      success = true;
    } finally {
      writing = false;
      if (!success) {
        closeShallow();
      }
      // The destination has now finished reading transfer. A stalled RPC needs no buffers.
      if (b != null) {
        idleBuffers.offer(b);
      }
    }
  }

  // Bound the native history buffer that a completed frame leaves in the pool.
  static boolean canPoolAfterFrame(ByteBuffer src) {
    // Magic, frame header descriptor, and at least one byte of window or content size.
    if (src.remaining() < 6) {
      return false;
    }
    int pos = src.position();
    int magic = src.getInt(pos);
    if ((src.order() == ByteOrder.LITTLE_ENDIAN ? magic : Integer.reverseBytes(magic))
        != FRAME_MAGIC) {
      return false;
    }
    // Bazel's streaming compressor writes six-byte headers with no content size or dictionary.
    int descriptor = Byte.toUnsignedInt(src.get(pos + 4));
    if ((descriptor & ~CHECKSUM_FLAG) == 0) {
      return Byte.toUnsignedInt(src.get(pos + 5)) <= MAX_WINDOW_DESCRIPTOR;
    }
    // zstd-jni stores the size in a size_t, which can truncate it on 32-bit JVMs.
    if ((descriptor >>> 6) == 3) {
      return false;
    }
    // zstd caps the output history buffer at the declared content size.
    long size = Zstd.getFrameContentSize(src);
    return size >= 0 && size <= (1 << MAX_WINDOW_LOG);
  }

  private void decompress(ByteBuffer src, Buffers b) throws IOException {
    int produced;
    do {
      // The destination can close this stream during out.write().
      if (closed) {
        throw new IOException("Stream closed");
      }
      if (ctx == null) {
        pooled = canPoolAfterFrame(src);
        ctx = pooled ? idleContexts.poll() : null;
        if (ctx == null) {
          ctx = new ZstdDecompressCtx();
          pooled = pooled && contextSlots.tryAcquire();
        }
      }
      b.dst.clear();
      try {
        if (ctx.decompressDirectByteBufferStream(b.dst, src)) {
          // At end of frame zstd is ready to decode the next frame.
          if (pooled) {
            idleContexts.add(ctx);
          } else {
            ctx.close();
          }
          ctx = null;
        }
      } catch (ZstdException e) {
        throw new ZstdIOException(-Math.abs(e.getErrorCode()));
      }
      produced = b.dst.position();
      if (produced > 0) {
        b.dst.flip().get(b.transfer, 0, produced);
        out.write(b.transfer, 0, produced);
      }
      // A full output buffer can leave decoded bytes to drain from an unfinished frame.
    } while (src.hasRemaining() || (ctx != null && produced == DST_BUFFER_SIZE));
  }

  @Override
  public void close() throws IOException {
    closeShallow();
    out.close();
  }

  /** Releases the unfinished frame, if any, without closing the destination. */
  public synchronized void closeShallow() {
    closed = true;
    if (ctx != null) {
      ctx.close();
      ctx = null;
      if (pooled) {
        contextSlots.release();
      }
    }
  }
}
