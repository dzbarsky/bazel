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
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ArrayBlockingQueue;
import javax.annotation.Nullable;

/** An {@link OutputStream} that decompresses zstd data as it is written. */
public final class ZstdDecompressingOutputStream extends OutputStream {
  private static final int SRC_BUFFER_SIZE = (int) ZstdInputStreamNoFinalizer.recommendedDInSize();
  private static final int DST_BUFFER_SIZE = (int) ZstdInputStreamNoFinalizer.recommendedDOutSize();

  private static final int IDLE_LIMIT = Math.min(32, Runtime.getRuntime().availableProcessors());
  private static final int MAX_POOLED_FRAME_BYTES = 1 << 20;
  private static final int FRAME_MAGIC = Zstd.magicNumber();
  private static final ArrayBlockingQueue<ZstdDecompressCtx> idleContexts =
      new ArrayBlockingQueue<>(IDLE_LIMIT);
  private static final ArrayBlockingQueue<Buffers> idleBuffers =
      new ArrayBlockingQueue<>(IDLE_LIMIT);

  private static final class Buffers {
    final ByteBuffer src = ByteBuffer.allocateDirect(SRC_BUFFER_SIZE);
    final ByteBuffer dst = ByteBuffer.allocateDirect(DST_BUFFER_SIZE);
    final byte[] transfer = new byte[DST_BUFFER_SIZE];
  }

  /** Releases currently idle contexts. Active downloads keep their unfinished frames. */
  public static void clearIdle() {
    idleBuffers.clear();
    for (int i = 0; i < IDLE_LIMIT; i++) {
      var idle = idleContexts.poll();
      if (idle == null) {
        break;
      }
      idle.close();
    }
  }

  private final OutputStream out;
  @Nullable private ZstdDecompressCtx ctx;
  private boolean reusable;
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
    write(ByteBuffer.wrap(b, off, len));
  }

  /** Consumes the remaining bytes without retaining the input buffer. */
  public synchronized void write(ByteBuffer input) throws IOException {
    if (closed) {
      throw new IOException("Stream closed");
    }
    if (writing) {
      throw new IOException("Reentrant write during decompression");
    }
    if (!input.hasRemaining()) {
      return;
    }
    Buffers b = idleBuffers.poll();
    writing = true;
    boolean success = false;
    try {
      if (b == null) {
        b = new Buffers();
      }
      if (input.isDirect()) {
        decompress(input, b);
      } else {
        while (input.hasRemaining()) {
          int n = Math.min(input.remaining(), SRC_BUFFER_SIZE);
          b.src.clear().put(0, input, input.position(), n).limit(n);
          input.position(input.position() + n);
          decompress(b.src, b);
        }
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

  // For modern frames, zstd caps the output history buffer at the declared content size.
  // Without this bound, even a tiny download could leave a large native window in the pool.
  private static boolean hasBoundedFrameSize(ByteBuffer src) {
    if (src.remaining() < Integer.BYTES) {
      return false;
    }
    int magic = src.getInt(src.position());
    if ((src.order() == ByteOrder.LITTLE_ENDIAN ? magic : Integer.reverseBytes(magic))
        != FRAME_MAGIC) {
      return false;
    }
    long size = Zstd.getFrameContentSize(src);
    return size >= 0 && size <= MAX_POOLED_FRAME_BYTES;
  }

  private void decompress(ByteBuffer src, Buffers b) throws IOException {
    int produced;
    do {
      // The destination can close this stream during out.write().
      if (closed) {
        throw new IOException("Stream closed");
      }
      if (ctx == null) {
        reusable = hasBoundedFrameSize(src);
        ctx = idleContexts.poll();
        if (ctx == null) {
          ctx = new ZstdDecompressCtx();
        }
      }
      b.dst.clear();
      try {
        if (ctx.decompressDirectByteBufferStream(b.dst, src)) {
          if (reusable) {
            ctx.reset();
          }
          if (!reusable || !idleContexts.offer(ctx)) {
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
    }
  }
}
