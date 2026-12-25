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
import static com.google.common.truth.Truth.assertWithMessage;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdOutputStream;
import com.google.protobuf.ByteString;
import com.google.protobuf.UnsafeByteOperations;
import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Random;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link ZstdDecompressingOutputStream}. */
@RunWith(JUnit4.class)
public class ZstdDecompressingOutputStreamTest {
  @Test
  public void splitHeaderWith12KiBFrame() throws IOException {
    assertDecompressesAtEverySplit(
        "28b52ffd4428b52ffd0000050100105401022d0739c8410e7290831ce4200739c84110821084200421019b1cdff3",
        new byte[12469]);
  }

  @Test
  public void splitHeaderWith20KiBFrame() throws IOException {
    assertDecompressesAtEverySplit("28b52ffd40502a4d1800000000003b710200", new byte[20010]);
  }

  @Test
  public void rejectsBlockLargerThanWindowAtEverySplit() throws IOException {
    // One RLE block in a frame with a 1 KiB window.
    assertRejectedAtEverySplit("28b52ffd4000001f0300015a"); // 8 KiB block
    assertRejectedAtEverySplit("28b52ffd4000007f0300045a"); // 32 KiB block
  }

  @Test
  public void zeroWindowLimitsCompressedSizeEvenForEmptyOutput() throws IOException {
    // An empty RLE block occupies one compressed byte. An empty raw block occupies zero.
    assertRejectedAtEverySplit("28b52ffd200003000061");
    assertDecompressesAtEverySplit("28b52ffd2000010000", new byte[0]);
  }

  private static void assertRejectedAtEverySplit(String encoded) throws IOException {
    byte[] frame = HexFormat.of().parseHex(encoded);
    for (int split = 0; split <= frame.length; split++) {
      int length = split;
      try (var decoder = new ZstdDecompressingOutputStream(OutputStream.nullOutputStream())) {
        assertThrows(
            "split at byte " + split,
            IOException.class,
            () -> {
              decoder.write(frame, 0, length);
              decoder.write(frame, length, frame.length - length);
            });
      }
    }
  }

  @Test
  public void acceptsBlocksAsLargeAsWindow() throws IOException {
    byte[] expected = new byte[32768];
    Arrays.fill(expected, (byte) 0x5a);
    // One 32 KiB block with a 32 KiB window.
    assertDecompressesAtEverySplit("28b52ffd4028007f0300045a", expected);
    // Thirty-two 1 KiB blocks with a 1 KiB window.
    assertDecompressesAtEverySplit(
        "28b52ffd4000007f" + "0220005a".repeat(31) + "0320005a", expected);
  }

  @Test
  public void splitHeaderDoesNotDecodeEmbeddedFrame() throws IOException {
    // This frame decodes to a 35-byte raw block followed by 19,975 zeros.
    // From offset 5, the same bytes encode a run of 20,010 'Q's between two skippable frames.
    String embeddedFrame = "28b52ffd40502a4d53710251";
    String skippableHeader = "502a4d1810000000";
    String raw = "000000" + embeddedFrame + skippableHeader + "00".repeat(12);
    byte[] expected = Arrays.copyOf(HexFormat.of().parseHex(raw), 20010);
    assertDecompressesAtEverySplit("28b52ffd40502a4d180100" + raw + "3b700200", expected);
  }

  private static void assertDecompressesAtEverySplit(String frame, byte[] expected)
      throws IOException {
    byte[] bytes = HexFormat.of().parseHex(frame);
    for (int split = 0; split <= bytes.length; split++) {
      var output = new ByteArrayOutputStream();
      try (var decoder = new ZstdDecompressingOutputStream(output)) {
        decoder.write(bytes, 0, split);
        decoder.write(bytes, split, bytes.length - split);
      }
      assertWithMessage("split at byte %s", split).that(output.toByteArray()).isEqualTo(expected);
    }
  }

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
  public void overlappingDecodersPreserveOutput() throws IOException {
    byte[] data = new byte[128 * 1024 + 1];
    new Random(42).nextBytes(data);
    byte[] otherFrame = Zstd.compress(new byte[1024]);
    var result = new ByteArrayOutputStream();
    try (var other = new ZstdDecompressingOutputStream(OutputStream.nullOutputStream())) {
      var destination =
          new FilterOutputStream(result) {
            @Override
            public void write(byte[] b, int off, int len) throws IOException {
              // The first decoder still owns b until this write returns.
              other.write(otherFrame);
              result.write(b, off, len);
            }
          };
      try (var decoder = new ZstdDecompressingOutputStream(destination)) {
        decoder.write(Zstd.compress(data));
      }
    }
    assertThat(result.toByteArray()).isEqualTo(data);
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
  public void largeWriteIsDecompressed() throws IOException {
    byte[] data = new byte[4 * 1024 * 1024];
    for (int i = 0; i < data.length; i++) {
      data[i] = (byte) (i % 251);
    }
    byte[] compressed = Zstd.compress(data);

    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (ZstdDecompressingOutputStream zdos = new ZstdDecompressingOutputStream(baos)) {
      zdos.write(compressed);
    }

    assertThat(baos.toByteArray()).isEqualTo(data);
  }

  @Test
  public void streamAfterIncompleteStreamIsDecompressed() throws IOException {
    Random rand = new Random();
    byte[] data = new byte[1024 * 1024];
    rand.nextBytes(data);
    byte[] compressed = Zstd.compress(data);
    int streams = 2 * Runtime.getRuntime().availableProcessors() + 1;

    for (int i = 0; i < streams; i++) {
      ZstdDecompressingOutputStream zdos =
          new ZstdDecompressingOutputStream(new ByteArrayOutputStream());
      zdos.write(compressed, 0, compressed.length / 2);
      zdos.closeShallow();
    }
    for (int i = 0; i < streams; i++) {
      ByteArrayOutputStream baos = new ByteArrayOutputStream();
      try (ZstdDecompressingOutputStream zdos = new ZstdDecompressingOutputStream(baos)) {
        zdos.write(compressed);
      }
      assertThat(baos.toByteArray()).isEqualTo(data);
    }
  }

  @Test
  public void corruptDataThrowsAndDoesNotAffectLaterStreams() throws IOException {
    byte[] data = "hello world".getBytes(UTF_8);
    byte[] compressed = Zstd.compress(data);
    byte[] corrupt = Arrays.copyOf(compressed, compressed.length);
    corrupt[0] ^= (byte) 0xff;

    ZstdDecompressingOutputStream corruptZdos =
        new ZstdDecompressingOutputStream(new ByteArrayOutputStream());
    assertThrows(IOException.class, () -> corruptZdos.write(corrupt));
    corruptZdos.closeShallow();

    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (ZstdDecompressingOutputStream zdos = new ZstdDecompressingOutputStream(baos)) {
      zdos.write(compressed);
    }
    assertThat(baos.toByteArray()).isEqualTo(data);
  }

  @Test
  public void writeAfterCloseShallowThrows() throws IOException {
    ZstdDecompressingOutputStream zdos =
        new ZstdDecompressingOutputStream(new ByteArrayOutputStream());
    zdos.write(Zstd.compress("hello".getBytes(UTF_8)));
    zdos.closeShallow();

    assertThrows(IOException.class, () -> zdos.write(1));
  }

  @Test
  public void closeDuringDestinationWritePreservesBytes() throws Exception {
    var result = new ByteArrayOutputStream();
    byte[] otherFrame = Zstd.compress(new byte[] {2});
    class Destination extends FilterOutputStream {
      Destination() {
        super(result);
      }

      final ZstdDecompressingOutputStream decoder = new ZstdDecompressingOutputStream(this);

      @Override
      public void write(byte[] b, int off, int len) throws IOException {
        decoder.closeShallow();
        // Give another download the opportunity to reuse every idle context before we read b.
        for (int i = 0; i < Runtime.getRuntime().availableProcessors(); i++) {
          try (var other = new ZstdDecompressingOutputStream(OutputStream.nullOutputStream())) {
            other.write(otherFrame);
          }
        }
        result.write(b, off, len);
      }
    }

    try (var decoder = new Destination().decoder) {
      try {
        decoder.write(Zstd.compress(new byte[] {1}));
      } catch (IOException e) {
        // The destination closed this stream. Check the bytes delivered before it closed.
        assertThat(e).hasMessageThat().contains("closed");
      }
    }

    assertThat(result.toByteArray()).isEqualTo(new byte[] {1});
  }

  @Test
  public void frameSpansTwoResponsesWithEmptyKeepalive() throws Exception {
    byte[] data = new byte[512 * 1024];
    new Random(31).nextBytes(data);
    var frame = ByteString.copyFrom(Zstd.compress(data));
    int split = frame.size() / 2;
    var result = new ByteArrayOutputStream();
    try (var decoder = new ZstdDecompressingOutputStream(result)) {
      decoder.write(frame.substring(0, split));
      decoder.write(ByteString.EMPTY);
      decoder.write(frame.substring(split));
    }
    assertThat(result.toByteArray()).isEqualTo(data);
  }

  @Test
  public void corruptFrameClosesDecoderBeforeRpcCancellation() throws Exception {
    var result = new ByteArrayOutputStream();
    try (var decoder = new ZstdDecompressingOutputStream(result)) {
      var corrupt = assertThrows(IOException.class, () -> decoder.write(new byte[16]));
      assertThat(corrupt).hasMessageThat().contains("Unknown frame descriptor");
      var error =
          assertThrows(IOException.class, () -> decoder.write(Zstd.compress(new byte[] {1})));
      assertThat(error).hasMessageThat().contains("closed");
    }
    assertThat(result.toByteArray()).isEmpty();
  }

  @Test
  public void partialHeaderLeavesDestinationUnopened() throws IOException {
    var destination =
        new ByteArrayOutputStream() {
          @Override
          public void write(byte[] b, int off, int len) {
            throw new AssertionError("Destination opened before any data was available");
          }
        };
    try (var decoder = new ZstdDecompressingOutputStream(destination)) {
      decoder.write(Zstd.compress(new byte[] {1}), 0, 5);
    }
  }

  @Test
  public void poolUnknownSizeFrameOnlyWithBoundedWindow() throws IOException {
    for (String descriptor : new String[] {"58", "59", "80"}) {
      // No content size. Last block is three uncompressed bytes, "abc".
      byte[] frame = HexFormat.of().parseHex("28b52ffd00" + descriptor + "190000616263");
      var input =
          ByteBuffer.allocateDirect(1 + frame.length).put((byte) 0).put(frame).flip().position(1);
      for (int n = 0; n < 6; n++) {
        assertThat(ZstdDecompressingOutputStream.canPoolAfterFrame(input.limit(1 + n))).isFalse();
      }
      input.limit(input.capacity());
      assertThat(ZstdDecompressingOutputStream.canPoolAfterFrame(input))
          .isEqualTo(descriptor.equals("58"));
      var output = new ByteArrayOutputStream();
      try (var decoder = new ZstdDecompressingOutputStream(output)) {
        decoder.write(UnsafeByteOperations.unsafeWrap(input));
      }
      assertThat(output.toString(UTF_8)).isEqualTo("abc");
    }
  }

  @Test
  public void poolRequiresCompleteModernHeader() {
    assertThat(canPool("28b52ffd0458")).isTrue(); // Complete header with checksum flag.
    assertThat(canPool("28b52ffd0158")).isFalse(); // Dictionary ID has not arrived yet.
    assertThat(canPool("28b52ffde00100000000000000")).isFalse(); // Eight-byte size.
    assertThat(canPool("27b52ffd0070")).isFalse(); // Legacy format.
  }

  private static boolean canPool(String header) {
    var bytes = HexFormat.of().parseHex(header);
    return ZstdDecompressingOutputStream.canPoolAfterFrame(
        ByteBuffer.allocateDirect(bytes.length).put(bytes).flip());
  }

  @Test
  public void decodesCompleteFrameSpanningTwoProtobufBuffers() throws IOException {
    // zstd doesn't need to allocate the declared 256 MiB window when
    // it can decode the complete 512-byte raw block in one call.
    var halfBlock = "5a".repeat(256);
    var first = ByteString.fromHex("28b52ffd40900001011000" + halfBlock);
    var response = first.concat(ByteString.fromHex(halfBlock));
    assertThat(response.asReadOnlyByteBufferList()).hasSize(2);

    var output = new ByteArrayOutputStream();
    try (var decoder = new ZstdDecompressingOutputStream(output)) {
      decoder.write(response);
    }
    assertThat(output.toString(UTF_8)).isEqualTo("Z".repeat(512));
  }
}
