/*
 * Copyright (c) 2026, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.largeobject;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.argumentSet;

import org.postgresql.test.util.StrangeOutputStream;
import org.postgresql.util.internal.Throwables;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;

class BlobOutputStreamTest {
  private static byte[] pattern(int length) {
    byte[] data = new byte[length];
    for (int i = 0; i < length; i++) {
      data[i] = (byte) (i * 31 + (i >>> 8) * 7 + (i >>> 16) * 13 + (i >>> 24) * 19 + 17);
    }
    return data;
  }

  private static void attachSeed(Throwable t, long seed) {
    Throwables.addSuppressed(t, new Throwable("Test seed is " + seed) {
      @Override
      public Throwable fillInStackTrace() {
        return this;
      }
    });
  }

  private static byte[] withPadding(byte[] payload, int prefixLen, int suffixLen) {
    byte[] padded = new byte[prefixLen + payload.length + suffixLen];
    Arrays.fill(padded, 0, prefixLen, (byte) 0xA5);
    System.arraycopy(payload, 0, padded, prefixLen, payload.length);
    Arrays.fill(padded, prefixLen + payload.length, padded.length, (byte) 0x5A);
    return padded;
  }

  static Stream<Arguments> alignmentTierCases() {
    return Stream.of(
        argumentSet("buffer size 1024 uses no alignment",
            1024, 1061, Collections.singletonList(1061), Collections.singletonList(1061)),
        argumentSet("buffer size 2047 rounds to 1024 with no alignment",
            2047, 1061, Collections.singletonList(1061), Collections.singletonList(1061)),
        argumentSet("buffer size 2048 aligns to 2048",
            2048, 2085, Collections.singletonList(2048), Arrays.asList(2048, 37)),
        argumentSet("buffer size 4096 aligns to 2048",
            4096, 6181, Collections.singletonList(6144), Arrays.asList(6144, 37)),
        argumentSet("buffer size 8191 rounds to 4096 and aligns to 2048",
            8191, 6181, Collections.singletonList(6144), Arrays.asList(6144, 37)),
        argumentSet("buffer size 8192 aligns to 8192",
            8192, 10277, Collections.singletonList(8192), Arrays.asList(8192, 2085)),
        argumentSet("buffer size 16384 aligns to 8192",
            16384, 18469, Collections.singletonList(16384), Arrays.asList(16384, 2085)));
  }

  @ParameterizedTest
  @MethodSource("alignmentTierCases")
  void unalignedWriteRespectsBufferSizeAlignmentTier(
      int requestedBufferSize,
      int payloadLength,
      List<Integer> expectedBeforeFlush,
      List<Integer> expectedAfterFlush)
      throws SQLException, IOException {
    InMemoryLargeObject lo = new InMemoryLargeObject();
    byte[] payload = pattern(payloadLength);

    BlobOutputStream out = new BlobOutputStream(lo, requestedBufferSize);
    out.write(payload);
    List<Integer> writesBeforeFlush = new ArrayList<>(lo.getWriteSizes());
    out.flush();

    assertAll(
        () -> assertEquals(expectedBeforeFlush, writesBeforeFlush, "writes issued before flush"),
        () -> assertEquals(expectedAfterFlush, lo.getWriteSizes(), "writes issued after flush"),
        () -> assertArrayEquals(payload, lo.toByteArray(), "stored bytes"));
  }

  @ParameterizedTest
  @ValueSource(ints = {-10, 0})
  void nonPositiveBufferSizeClampsToOneByteBufferForSingleByteWrites(int requestedBufferSize)
      throws SQLException, IOException {
    InMemoryLargeObject lo = new InMemoryLargeObject();
    byte[] expected = {11, 22, 33};

    BlobOutputStream out = new BlobOutputStream(lo, requestedBufferSize);
    for (byte b : expected) {
      out.write(b & 0xFF);
    }
    out.flush();

    assertAll(
        () -> assertEquals(Arrays.asList(1, 1, 1), lo.getWriteSizes(),
            "single-byte writes flush one byte at a time"),
        () -> assertArrayEquals(expected, lo.toByteArray(), "stored bytes"));
  }

  @Test
  void smallWritesStayBufferedUntilFlush() throws SQLException, IOException {
    InMemoryLargeObject lo = new InMemoryLargeObject();
    byte[] expected = pattern(300);
    byte[] first = Arrays.copyOfRange(expected, 0, 100);
    byte[] second = Arrays.copyOfRange(expected, 100, 300);

    BlobOutputStream out = new BlobOutputStream(lo, 4096);
    out.write(first);
    out.write(second);
    List<Integer> writesBeforeFlush = new ArrayList<>(lo.getWriteSizes());
    out.flush();

    assertAll(
        () -> assertEquals(Collections.emptyList(), writesBeforeFlush,
            "writes issued before flush"),
        () -> assertEquals(Collections.singletonList(expected.length), lo.getWriteSizes(),
            "writes issued after flush"),
        () -> assertArrayEquals(expected, lo.toByteArray(), "stored bytes"));
  }

  @Test
  void directWriteFromFreshStreamWithNonZeroOffsetPreservesTailForFlush()
      throws SQLException, IOException {
    InMemoryLargeObject lo = new InMemoryLargeObject();
    int alignedLength = BlobOutputStream.DEFAULT_MAX_BUFFER_SIZE;
    int tail = 123;
    byte[] expected = pattern(alignedLength + tail);
    byte[] padded = withPadding(expected, 19, 11);

    BlobOutputStream out = new BlobOutputStream(lo);
    out.write(padded, 19, expected.length);
    List<Integer> writesBeforeFlush = new ArrayList<>(lo.getWriteSizes());
    out.flush();

    assertAll(
        () -> assertEquals(Collections.singletonList(alignedLength), writesBeforeFlush,
            "aligned direct write before flush"),
        () -> assertEquals(Arrays.asList(alignedLength, tail), lo.getWriteSizes(),
            "writes after flush"),
        () -> assertArrayEquals(expected, lo.toByteArray(), "stored bytes"));
  }

  @Test
  void directAlignedWriteFromFreshStreamLeavesNothingBuffered() throws SQLException, IOException {
    InMemoryLargeObject lo = new InMemoryLargeObject();
    byte[] expected = pattern(BlobOutputStream.DEFAULT_MAX_BUFFER_SIZE);

    BlobOutputStream out = new BlobOutputStream(lo);
    out.write(expected);
    out.flush();

    assertAll(
        () -> assertEquals(Collections.singletonList(expected.length), lo.getWriteSizes(),
            "exact aligned write leaves no tail for flush"),
        () -> assertArrayEquals(expected, lo.toByteArray(), "stored bytes"));
  }

  @Test
  void largeWriteAfterFlushWritesDirectlyWithoutRebuffering() throws SQLException, IOException {
    InMemoryLargeObject lo = new InMemoryLargeObject();
    byte[] expected = pattern(50 + 16384 + 91);
    byte[] first = Arrays.copyOfRange(expected, 0, 50);
    byte[] second = Arrays.copyOfRange(expected, 50, expected.length);

    BlobOutputStream out = new BlobOutputStream(lo, 16384);
    out.write(first);
    out.flush();
    out.write(second);
    List<Integer> writesBeforeFinalFlush = new ArrayList<>(lo.getWriteSizes());
    out.flush();

    assertAll(
        () -> assertEquals(Arrays.asList(50, 16384), writesBeforeFinalFlush,
            "direct aligned write after flush emptied buffer"),
        () -> assertEquals(Arrays.asList(50, 16384, 91), lo.getWriteSizes(),
            "writes after final flush"),
        () -> assertArrayEquals(expected, lo.toByteArray(), "stored bytes"));
  }

  @Test
  void gatheringWriteCombinesBufferedBytesWithInputSliceAndRetainsTail()
      throws SQLException, IOException {
    InMemoryLargeObject lo = new InMemoryLargeObject();
    byte[] expected = pattern(17000);
    byte[] secondSlice = withPadding(Arrays.copyOfRange(expected, 5000, expected.length), 13, 7);

    BlobOutputStream out = new BlobOutputStream(lo, 16384);
    out.write(expected, 0, 5000);
    out.write(secondSlice, 13, 12000);
    List<Integer> writesBeforeFlush = new ArrayList<>(lo.getWriteSizes());
    out.flush();

    assertAll(
        () -> assertEquals(Collections.singletonList(16384), writesBeforeFlush,
            "single aligned gathering write before flush"),
        () -> assertEquals(Arrays.asList(16384, 616), lo.getWriteSizes(),
            "remaining 616-byte tail written on flush"),
        () -> assertArrayEquals(expected, lo.toByteArray(), "stored bytes"));
  }

  @Test
  void gatheringWriteAlignedTotalLeavesNothingBuffered() throws SQLException, IOException {
    InMemoryLargeObject lo = new InMemoryLargeObject();
    byte[] expected = pattern(16384);

    BlobOutputStream out = new BlobOutputStream(lo, 16384);
    out.write(expected, 0, 5000);
    out.write(expected, 5000, 11384);
    out.flush();

    assertAll(
        () -> assertEquals(Collections.singletonList(16384), lo.getWriteSizes(),
            "aligned gathering write leaves no tail for flush"),
        () -> assertArrayEquals(expected, lo.toByteArray(), "stored bytes"));
  }

  @Test
  void bufferOnlyFlushWhenSingleByteWritesFilledBufferBeforeArrayWrite()
      throws SQLException, IOException {
    InMemoryLargeObject lo = new InMemoryLargeObject();
    int bufferSize = 2048;
    int tail = 100;
    byte[] expected = pattern(bufferSize + tail);
    byte[] paddedTail = withPadding(Arrays.copyOfRange(expected, bufferSize, expected.length), 5, 9);

    BlobOutputStream out = new BlobOutputStream(lo, bufferSize);
    for (int i = 0; i < bufferSize; i++) {
      out.write(expected[i] & 0xFF);
    }
    List<Integer> writesAfterSingleBytes = new ArrayList<>(lo.getWriteSizes());
    out.write(paddedTail, 5, tail);
    List<Integer> writesBeforeFlush = new ArrayList<>(lo.getWriteSizes());
    out.flush();

    assertAll(
        () -> assertEquals(Collections.emptyList(), writesAfterSingleBytes,
            "buffer fills to maxBufferSize before flushing"),
        () -> assertEquals(Collections.singletonList(bufferSize), writesBeforeFlush,
            "full buffer flushed while short array write stays buffered"),
        () -> assertEquals(Arrays.asList(bufferSize, tail), lo.getWriteSizes(),
            "short tail written on flush"),
        () -> assertArrayEquals(expected, lo.toByteArray(), "stored bytes"));
  }

  @Test
  void singleByteWritesPreserveAllUnsignedValuesAcrossBufferFlushes()
      throws SQLException, IOException {
    InMemoryLargeObject lo = new InMemoryLargeObject();
    byte[] expected = new byte[256];
    for (int i = 0; i < 256; i++) {
      expected[i] = (byte) i;
    }

    BlobOutputStream out = new BlobOutputStream(lo, 64);
    for (int i = 0; i < 256; i++) {
      out.write(0x100 | i);
    }
    out.flush();

    assertAll(
        () -> assertEquals(Arrays.asList(64, 64, 64, 64), lo.getWriteSizes(),
            "writes flushed in 64-byte chunks"),
        () -> assertArrayEquals(expected, lo.toByteArray(), "stored bytes"));
  }

  @Test
  void zeroLengthWriteIssuesNoWrites() throws SQLException, IOException {
    InMemoryLargeObject lo = new InMemoryLargeObject();
    BlobOutputStream out = new BlobOutputStream(lo, 4096);

    out.write(new byte[16], 4, 0);
    out.flush();

    assertAll(
        () -> assertEquals(Collections.emptyList(), lo.getWriteSizes(), "no writes issued"),
        () -> assertArrayEquals(new byte[0], lo.toByteArray(), "stored bytes"));
  }

  @Test
  void closeFlushesBufferedBytesAndClosesLargeObject() throws SQLException, IOException {
    InMemoryLargeObject lo = new InMemoryLargeObject();
    byte[] expected = pattern(75);
    BlobOutputStream out = new BlobOutputStream(lo, 4096);

    out.write(expected);
    out.close();

    assertAll(
        () -> assertTrue(lo.isClosed(), "underlying LargeObject closed"),
        () -> assertEquals(Collections.singletonList(expected.length), lo.getWriteSizes(),
            "buffered bytes flushed on close"),
        () -> assertArrayEquals(expected, lo.toByteArray(), "stored bytes"));
  }

  @Test
  void secondCloseIsNoOp() throws SQLException, IOException {
    InMemoryLargeObject lo = new InMemoryLargeObject();
    BlobOutputStream out = new BlobOutputStream(lo, 4096);
    out.write(pattern(32));
    out.close();

    out.close();

    assertEquals(Collections.singletonList(32), lo.getWriteSizes(),
        "second close issues no extra writes");
  }

  @Test
  void closedStreamRejectsWritesAndFlush() throws SQLException, IOException {
    InMemoryLargeObject lo = new InMemoryLargeObject();
    BlobOutputStream out = new BlobOutputStream(lo, 4096);
    out.close();

    assertAll(
        () -> assertThrows(IOException.class, () -> out.write(1), "write(int) after close"),
        () -> assertThrows(IOException.class, () -> out.write(new byte[]{1, 2}, 0, 2),
            "write(byte[], int, int) after close"),
        () -> assertThrows(IOException.class, out::flush, "flush() after close"));
  }

  @Test
  void sqlExceptionFromLargeObjectWriteIsWrappedInIOException() throws SQLException {
    InMemoryLargeObject lo = new InMemoryLargeObject();
    SQLException writeError = new SQLException("lowrite failed");
    lo.nextWriteFailure = writeError;

    BlobOutputStream out = new BlobOutputStream(lo, 64);
    IOException thrown = assertThrows(IOException.class, () -> out.write(pattern(64)));

    assertSame(writeError, thrown.getCause(), "underlying SQLException cause");
  }

  @Test
  void sqlExceptionFromSingleByteWriteIsWrappedInIOException() throws SQLException, IOException {
    InMemoryLargeObject lo = new InMemoryLargeObject();
    BlobOutputStream out = new BlobOutputStream(lo, 1);
    out.write(1);

    SQLException writeError = new SQLException("lowrite failed on single-byte flush");
    lo.nextWriteFailure = writeError;
    IOException thrown = assertThrows(IOException.class, () -> out.write(2));

    assertSame(writeError, thrown.getCause(), "underlying SQLException cause");
  }

  @Test
  void sqlExceptionOnFlushIsWrappedInIOException() throws SQLException, IOException {
    InMemoryLargeObject lo = new InMemoryLargeObject();
    BlobOutputStream out = new BlobOutputStream(lo, 64);
    out.write(pattern(10));

    SQLException flushError = new SQLException("lowrite failed on flush");
    lo.nextWriteFailure = flushError;
    IOException thrown = assertThrows(IOException.class, out::flush);

    assertSame(flushError, thrown.getCause(), "underlying SQLException cause");
  }

  @Test
  void sqlExceptionOnCloseIsWrappedInIOException() throws SQLException {
    InMemoryLargeObject lo = new InMemoryLargeObject();
    SQLException closeError = new SQLException("lo_close failed");
    lo.nextCloseFailure = closeError;

    BlobOutputStream out = new BlobOutputStream(lo, 64);
    IOException thrown = assertThrows(IOException.class, out::close);

    assertSame(closeError, thrown.getCause(), "underlying SQLException cause");
  }

  @Test
  void randomizedFragmentedWritesPreserveBytes() throws Throwable {
    int[] bufferSizes = {1, 16, 256, 1024, 2048, 4096, 8192, 16384, 65536};
    double[] flushProbabilities = {0.0, 0.05, 0.2};
    Random runRandom = new Random(ThreadLocalRandom.current().nextLong());

    for (int iteration = 0; iteration < 200; iteration++) {
      long seed = runRandom.nextLong();
      try {
        Random rnd = new Random(seed);
        int bufferSize = bufferSizes[rnd.nextInt(bufferSizes.length)];
        double flushProbability = flushProbabilities[rnd.nextInt(flushProbabilities.length)];
        int payloadLength = rnd.nextInt(bufferSize * 4 + 129);
        byte[] expected = new byte[payloadLength];
        rnd.nextBytes(expected);

        InMemoryLargeObject lo = new InMemoryLargeObject();
        BlobOutputStream blobOut = new BlobOutputStream(lo, bufferSize);
        StrangeOutputStream strangeOut =
            new StrangeOutputStream(blobOut, rnd.nextLong(), flushProbability);

        int offset = 0;
        while (offset < expected.length) {
          int chunk = Math.min(expected.length - offset, rnd.nextInt(bufferSize * 3) + 1);
          strangeOut.write(expected, offset, chunk);
          offset += chunk;
        }
        strangeOut.flush();

        assertArrayEquals(expected, lo.toByteArray(),
            () -> "data mismatch for bufferSize=" + bufferSize
                + ", flushProbability=" + flushProbability
                + ", payloadLength=" + payloadLength + ", seed=" + seed);
      } catch (Throwable t) {
        attachSeed(t, seed);
        throw t;
      }
    }
  }

  @Test
  void randomizedUnflushedWritesObeyChunkAlignment() throws Throwable {
    int[] alignedBufferSizes = {2048, 4096, 8192, 16384, 65536};
    Random runRandom = new Random(ThreadLocalRandom.current().nextLong());

    for (int iteration = 0; iteration < 100; iteration++) {
      long seed = runRandom.nextLong();
      try {
        Random rnd = new Random(seed);
        int bufferSize = alignedBufferSizes[rnd.nextInt(alignedBufferSizes.length)];
        int alignment = bufferSize >= 8192 ? 8192 : 2048;
        int payloadLength = bufferSize + rnd.nextInt(bufferSize * 3 + 129);
        byte[] expected = new byte[payloadLength];
        rnd.nextBytes(expected);

        InMemoryLargeObject lo = new InMemoryLargeObject();
        BlobOutputStream blobOut = new BlobOutputStream(lo, bufferSize);
        StrangeOutputStream strangeOut = new StrangeOutputStream(blobOut, rnd.nextLong(), 0.0);

        int offset = 0;
        while (offset < expected.length) {
          int chunk = Math.min(expected.length - offset, rnd.nextInt(bufferSize * 3) + 1);
          strangeOut.write(expected, offset, chunk);
          offset += chunk;
        }

        List<Integer> writesBeforeFlush = lo.getWriteSizes();
        for (int i = 0; i < writesBeforeFlush.size(); i++) {
          int writeSize = writesBeforeFlush.get(i);
          int writeIndex = i;
          assertEquals(0, writeSize % alignment,
              () -> "unaligned write[" + writeIndex + "]=" + writeSize
                  + " for alignment=" + alignment + ", bufferSize=" + bufferSize
                  + ", payloadLength=" + payloadLength + ", seed=" + seed);
        }

        strangeOut.flush();
        assertArrayEquals(expected, lo.toByteArray(),
            () -> "data mismatch for bufferSize=" + bufferSize
                + ", payloadLength=" + payloadLength + ", seed=" + seed);
      } catch (Throwable t) {
        attachSeed(t, seed);
        throw t;
      }
    }
  }
}
