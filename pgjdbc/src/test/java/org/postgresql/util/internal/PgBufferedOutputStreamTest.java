/*
 * Copyright (c) 2024, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.util.internal;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.params.provider.Arguments.argumentSet;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import org.postgresql.test.util.StrangeOutputStream;

import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;

public class PgBufferedOutputStreamTest {
  static class AssertBufferedWrites extends FilterOutputStream {
    private @Nullable String writesForbidden;
    int position;
    private int expectedWriteSize;

    AssertBufferedWrites(OutputStream out) {
      super(out);
    }

    @Override
    public void write(int b) throws IOException {
      throw new IllegalArgumentException("Unexpected write(" + b + ")");
    }

    public void forbidWrites(String message) {
      writesForbidden = message;
    }

    @Override
    public void write(byte[] b) throws IOException {
      assertWritesAllowed(b.length);
      write(b, 0, b.length);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      assertWritesAllowed(len);
      assertEquals(expectedWriteSize, len, "write size");
      out.write(b, off, len);
      position += len;
    }

    private void assertWritesAllowed(int len) {
      if (len == 0) {
        fail("Zero-length writes are not allowed");
      }
      if (writesForbidden != null) {
        throw new IllegalStateException(
            "Writes are forbidden: " + writesForbidden
                + ", got write of " + len + " bytes"
                + " at position " + position);
      }
    }

    public void allowWrites(int size) {
      this.expectedWriteSize = size;
      writesForbidden = null;
    }
  }

  @Nested
  class SingleByteTests {
    @Test
    void writeOneByteDoesNotThrow() throws IOException {
      OutputStream baos = new ByteArrayOutputStream();
      PgBufferedOutputStream buf = new PgBufferedOutputStream(baos, 1024);
      for (int i = 0; i < 1024 * 20; i++) {
        buf.write(i & 0xff);
      }
    }

    @Test
    void bufferFlushedOnlyWhenFull() throws IOException {
      AssertBufferedWrites dst = new AssertBufferedWrites(new ByteArrayOutputStream());
      int bufferSize = 128;
      PgBufferedOutputStream out = new PgBufferedOutputStream(dst, bufferSize);
      for (int i = 0; i < bufferSize * 2; i++) {
        if (i > 0 && (i % bufferSize) == 0) {
          dst.allowWrites(bufferSize);
        } else {
          dst.forbidWrites("Data must be buffered");
        }
        out.write(i & 0xff);
      }
    }
  }

  @Nested
  class Int2Tests {
    @Test
    void writeInt2ByteDoesNotThrow() throws IOException {
      OutputStream baos = new ByteArrayOutputStream();
      PgBufferedOutputStream buf = new PgBufferedOutputStream(baos, 1024);
      for (int i = 0; i < 1024 * 20; i++) {
        buf.writeInt2(i);
      }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void bufferFlushedOnlyWhenFull(int offset) throws IOException {
      AssertBufferedWrites dst = new AssertBufferedWrites(new ByteArrayOutputStream());
      int bufferSize = 128;
      PgBufferedOutputStream out = new PgBufferedOutputStream(dst, bufferSize);
      int bufferPosition = offset;
      out.writeZeros(offset);
      for (int i = 0; i < bufferSize * 2; i++) {
        if (bufferSize - bufferPosition < 2) {
          dst.allowWrites(bufferPosition);
          bufferPosition = 0;
        } else {
          dst.forbidWrites("Data must be buffered");
        }
        out.writeInt2(i & 0xffff);
        bufferPosition += 2;
      }
    }
  }

  @Nested
  class Int4Tests {
    @Test
    void writeInt4ByteDoesNotThrow() throws IOException {
      OutputStream baos = new ByteArrayOutputStream();
      PgBufferedOutputStream buf = new PgBufferedOutputStream(baos, 1024);
      for (int i = 0; i < 1024 * 20; i++) {
        buf.writeInt4(i);
      }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    void bufferFlushedOnlyWhenFull(int offset) throws IOException {
      AssertBufferedWrites dst = new AssertBufferedWrites(new ByteArrayOutputStream());
      int bufferSize = 128;
      PgBufferedOutputStream out = new PgBufferedOutputStream(dst, bufferSize);
      int bufferPosition = offset;
      out.writeZeros(offset);
      for (int i = 0; i < bufferSize * 2; i++) {
        if (bufferSize - bufferPosition < 4) {
          dst.allowWrites(bufferPosition);
          bufferPosition = 0;
        } else {
          dst.forbidWrites("Data must be buffered");
        }
        out.writeInt4(i & 0xffff);
        bufferPosition += 4;
      }
    }
  }

  private static final int ZEROS_BUFFER_SIZE = 16;

  public static Iterable<Arguments> zerosOffsetAndNumber() {
    List<Arguments> res = new ArrayList<>();
    for (int offset : new int[]{
        0, 1, 2, 3,
        ZEROS_BUFFER_SIZE - 3, ZEROS_BUFFER_SIZE - 2, ZEROS_BUFFER_SIZE - 1,
        ZEROS_BUFFER_SIZE,
        ZEROS_BUFFER_SIZE + 1, ZEROS_BUFFER_SIZE + 2, ZEROS_BUFFER_SIZE + 3}) {
      for (int numZeros : new int[]{
          1, 2, 3,
          ZEROS_BUFFER_SIZE - 2, ZEROS_BUFFER_SIZE - 1,
          ZEROS_BUFFER_SIZE,
          ZEROS_BUFFER_SIZE + 1, ZEROS_BUFFER_SIZE + 2, ZEROS_BUFFER_SIZE + 3,
          ZEROS_BUFFER_SIZE * 2 - 2, ZEROS_BUFFER_SIZE * 2 - 1,
          ZEROS_BUFFER_SIZE * 2,
          ZEROS_BUFFER_SIZE * 2 + 1, ZEROS_BUFFER_SIZE * 2 + 2, ZEROS_BUFFER_SIZE * 2 + 3}) {
        res.add(arguments(offset, numZeros));
      }
    }
    return res;
  }

  @Nested
  class ZeroTests {
    @ParameterizedTest
    @MethodSource("org.postgresql.util.internal.PgBufferedOutputStreamTest#zerosOffsetAndNumber")
    void bufferFlushedOnlyWhenFull(int offset, int numZeros) throws IOException {
      AssertBufferedWrites dst = new AssertBufferedWrites(new ByteArrayOutputStream());
      int bufferSize = ZEROS_BUFFER_SIZE;
      PgBufferedOutputStream out = new PgBufferedOutputStream(dst, bufferSize);

      if (offset < bufferSize) {
        dst.forbidWrites("Writing less data than the buffer size should not cause flushes");
      } else {
        dst.allowWrites(bufferSize);
      }
      out.writeZeros(offset);
      if (numZeros + offset >= bufferSize) {
        dst.allowWrites(bufferSize);
      }
      out.writeZeros(numZeros);
      dst.allowWrites((numZeros + offset) % bufferSize);
      out.flush();
    }

    @ParameterizedTest
    @MethodSource("org.postgresql.util.internal.PgBufferedOutputStreamTest#zerosOffsetAndNumber")
    void writesZeros(int offset, int numZeros) throws IOException {
      ByteArrayOutputStream baos = new ByteArrayOutputStream();
      int bufferSize = ZEROS_BUFFER_SIZE;
      PgBufferedOutputStream out = new PgBufferedOutputStream(baos, bufferSize);
      // Fill the buffer with non-zero values
      for (int i = 0; i < bufferSize; i++) {
        out.write(0xff);
      }
      // Shift the offset within the buffer
      for (int i = 0; i < offset; i++) {
        out.write(0xfe);
      }
      out.writeZeros(numZeros);
      out.write(0xca);
      out.flush();
      byte[] res = baos.toByteArray();
      assertAll(
          () -> assertEquals(bufferSize + offset + numZeros + 1, res.length,
              () -> "Result should have "
                  + bufferSize + " 0xff prefix bytes, "
                  + offset + " 0xfe offset bytes, "
                  + numZeros + " 0x00 zero bytes"
                  + ", and the final 0xca"
                  + ", result: " + Arrays.toString(res)),
          () -> {
            for (int i = 0; i < bufferSize; i++) {
              int pos = i;
              assertEquals(
                  0xff, res[pos] & 0xff,
                  () -> "bytes [0.." + bufferSize + ") should be 0xff as they were written"
                      + " with single-byte write(0xff) calls to fill the buffer"
                      + ", mismatch at position " + pos
                      + ", result: " + Arrays.toString(res));
            }
          },
          () -> {
            for (int i = 0; i < offset; i++) {
              int pos = bufferSize + i;
              assertEquals(
                  0xfe, res[pos] & 0xff,
                  () -> "bytes [" + bufferSize + ".." + (bufferSize + offset) + ")"
                      + " should be 0xfe as they were written"
                      + " with single-byte write(0xfe) calls to shift the buffer position"
                      + ", mismatch at position " + pos
                      + ", result: " + Arrays.toString(res));
            }
          },
          () -> {
            for (int i = 0; i < numZeros; i++) {
              int pos = bufferSize + offset + i;
              assertEquals(
                  0, res[pos] & 0xff,
                  () -> "bytes [" + (bufferSize + offset) + ".." + (bufferSize + offset + numZeros) + ")"
                      + " should be 0xff as they were written"
                      + " with writeZeros(len)"
                      + ", mismatch at position " + pos
                      + ", result: " + Arrays.toString(res));
            }
          },
          () -> {
            assertEquals(
                0xca, res[bufferSize + offset + numZeros] & 0xff,
                "the last byte should be 0xca as it was written with write(0xca)"
                    + " as a terminator char"
                    + ", result: " + Arrays.toString(res));
          }
      );
    }

    /**
     * {@code flush()} sends the buffer and resets its count, but leaves the 0xff bytes in the
     * array, so {@code writeZeros} starts on an empty buffer that is not zeroed. It used to send
     * those bytes in place of the zeros.
     */
    @ParameterizedTest
    @ValueSource(ints = {1, ZEROS_BUFFER_SIZE - 1, ZEROS_BUFFER_SIZE, ZEROS_BUFFER_SIZE + 1,
        ZEROS_BUFFER_SIZE * 2 + 1})
    void writesZerosWhenTheFlushedBufferStillHoldsEarlierBytes(int numZeros) throws IOException {
      ByteArrayOutputStream baos = new ByteArrayOutputStream();
      int bufferSize = ZEROS_BUFFER_SIZE;
      PgBufferedOutputStream out = new PgBufferedOutputStream(baos, bufferSize);
      for (int i = 0; i < bufferSize; i++) {
        out.write(0xff);
      }
      out.flush();

      out.writeZeros(numZeros);
      out.flush();

      byte[] expected = new byte[bufferSize + numZeros];
      Arrays.fill(expected, 0, bufferSize, (byte) 0xff);
      assertArrayEquals(expected, baos.toByteArray(),
          () -> bufferSize + " bytes of 0xff, flush(), writeZeros(" + numZeros + ")");
    }
  }

  private static final int WRITE_ARRAY_BUFFER_SIZE = 8;

  private static class RecordingOutputStream extends OutputStream {
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    final List<Integer> writeSizes = new ArrayList<>();
    int flushCount;

    @Override
    public void write(int b) {
      fail("Unexpected single-byte write(" + b + ")");
    }

    @Override
    public void write(byte[] b, int off, int len) {
      writeSizes.add(len);
      bytes.write(b, off, len);
    }

    @Override
    public void flush() {
      flushCount++;
    }

    byte[] toByteArray() {
      return bytes.toByteArray();
    }
  }

  private static List<Integer> writes(Integer... sizes) {
    return Arrays.asList(sizes);
  }

  public static List<Arguments> writeByteArrayCases() {
    return Arrays.asList(
        argumentSet("empty buffer, zero length", 0, 0, 0, writes(), writes()),
        argumentSet("empty buffer, zero offset, fits in buffer", 0, 0, 3, writes(), writes(3)),
        argumentSet("empty buffer, non-zero offset, one byte", 0, 3, 1, writes(), writes(1)),
        argumentSet("empty buffer, one byte short of buffer", 0, 3, 7, writes(), writes(7)),
        argumentSet(
            "empty buffer, exact buffer size writes immediately",
            0, 3, 8, writes(8), writes()),
        argumentSet(
            "empty buffer, exceeds buffer writes immediately",
            0, 3, 9, writes(9), writes()),
        argumentSet("one buffered byte, fits with room to spare", 1, 3, 4, writes(), writes(5)),
        argumentSet("partial buffer, zero length", 3, 3, 0, writes(), writes(3)),
        argumentSet("partial buffer, fits with room to spare", 3, 3, 4, writes(), writes(7)),
        argumentSet("partial buffer, fills buffer exactly", 3, 3, 5, writes(8), writes()),
        argumentSet(
            "partial buffer, exceeds buffer by one byte",
            3, 3, 6, writes(8), writes(1)),
        argumentSet(
            "partial buffer, one byte below bypass threshold",
            3, 3, 12, writes(8), writes(7)),
        argumentSet(
            "partial buffer, at bypass threshold",
            3, 3, 13, writes(3, 13), writes()),
        argumentSet(
            "partial buffer, above bypass threshold",
            3, 3, 14, writes(3, 14), writes()),
        argumentSet(
            "full buffer, zero length does not flush",
            8, 3, 0, writes(), writes(8)),
        argumentSet(
            "full buffer, one byte flushes then buffers",
            8, 3, 1, writes(8), writes(1)),
        argumentSet(
            "full buffer, one byte short of buffer flushes then buffers",
            8, 3, 7, writes(8), writes(7)),
        argumentSet(
            "full buffer, exact buffer size flushes then writes immediately",
            8, 3, 8, writes(8, 8), writes()),
        argumentSet(
            "full buffer, exceeds buffer flushes then writes immediately",
            8, 3, 9, writes(8, 9), writes())
    );
  }

  @ParameterizedTest
  @MethodSource("writeByteArrayCases")
  void writeByteArrayWritesExpectedChunks(
      int initialCount,
      int off,
      int len,
      List<Integer> expectedWritesDuringWrite,
      List<Integer> expectedWritesDuringFlush
  ) throws IOException {
    RecordingOutputStream dst = new RecordingOutputStream();
    PgBufferedOutputStream out = new PgBufferedOutputStream(dst, WRITE_ARRAY_BUFFER_SIZE);

    byte[] expectedBytes = new byte[initialCount + len];
    for (int i = 0; i < initialCount; i++) {
      byte value = (byte) (0x10 + i);
      out.write(value);
      expectedBytes[i] = value;
    }

    int trailing = len == 0 ? 0 : 3;
    byte[] source = new byte[off + len + trailing];
    Arrays.fill(source, 0, off, (byte) 0x7e);
    for (int i = 0; i < len; i++) {
      byte value = (byte) (0x20 + i);
      source[off + i] = value;
      expectedBytes[initialCount + i] = value;
    }
    Arrays.fill(source, off + len, source.length, (byte) 0x7f);

    out.write(source, off, len);
    List<Integer> writesDuringWrite = new ArrayList<>(dst.writeSizes);
    int flushesDuringWrite = dst.flushCount;
    dst.writeSizes.clear();
    out.flush();
    List<Integer> writesDuringFlush = new ArrayList<>(dst.writeSizes);
    int flushesAfterFlush = dst.flushCount;

    String context = "write(b, " + off + ", " + len
        + ") with initialCount=" + initialCount
        + ", bufferSize=" + WRITE_ARRAY_BUFFER_SIZE;
    assertAll(
        () -> assertEquals(
            expectedWritesDuringWrite,
            writesDuringWrite,
            () -> "underlying writes during " + context),
        () -> assertEquals(
            0,
            flushesDuringWrite,
            () -> "underlying flush() calls during " + context),
        () -> assertEquals(
            expectedWritesDuringFlush,
            writesDuringFlush,
            () -> "underlying writes during flush() after " + context),
        () -> assertEquals(
            1,
            flushesAfterFlush,
            () -> "underlying flush() calls after flush() following " + context),
        () -> assertArrayEquals(
            expectedBytes,
            dst.toByteArray(),
            () -> "written bytes after " + context)
    );
  }

  @Test
  void writeAndCompare() throws IOException {
    byte[] data = new byte[4 * 1024];
    // Fixed payload so replaying a failing seed reproduces the same input
    new Random(0).nextBytes(data);
    for (int i = 0; i < 200; i++) {
      writeAndCompareOne(ThreadLocalRandom.current().nextLong(), data);
    }
  }

  private void writeAndCompareOne(long seed, byte[] data) throws IOException {
    Random rnd = new Random(seed);
    int bufferSize = rnd.nextInt(64) + 1;
    int writeSize = rnd.nextInt(data.length + 1);
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try {
      PgBufferedOutputStream buffered = new PgBufferedOutputStream(baos, bufferSize);
      StrangeOutputStream out = new StrangeOutputStream(buffered, seed, 0.1);
      out.write(data, 0, writeSize);
      out.flush();
    } catch (RuntimeException | IOException e) {
      e.addSuppressed(new Throwable(
          "seed=" + seed + ", bufferSize=" + bufferSize + ", writeSize=" + writeSize) {
        @Override
        public Throwable fillInStackTrace() {
          return this;
        }
      });
      throw e;
    }
    assertArrayEquals(
        Arrays.copyOf(data, writeSize),
        baos.toByteArray(),
        () -> "seed=" + seed + ", bufferSize=" + bufferSize + ", writeSize=" + writeSize
    );
  }
}
