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

import org.postgresql.test.util.StrangeInputStream;
import org.postgresql.util.internal.Throwables;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;

class BlobInputStreamTest {
  private static byte[] pattern(int length) {
    byte[] data = new byte[length];
    for (int i = 0; i < length; i++) {
      data[i] = (byte) (i * 29 + (i >>> 8) * 11 + (i >>> 16) * 17 + (i >>> 24) * 23 + 7);
    }
    return data;
  }

  private static byte[] readAll(InputStream in, int chunkSize) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[chunkSize];
    int n;
    while ((n = in.read(buf)) != -1) {
      out.write(buf, 0, n);
    }
    return out.toByteArray();
  }

  @Test
  void emptyLargeObjectReturnsEndOfStream() throws SQLException, IOException {
    BlobInputStream singleByteStream = new BlobInputStream(new InMemoryLargeObject(new byte[0]));
    BlobInputStream arrayStream = new BlobInputStream(new InMemoryLargeObject(new byte[0]));

    assertAll(
        () -> assertEquals(-1, singleByteStream.read(), "read() on empty large object"),
        () -> assertEquals(-1, arrayStream.read(new byte[16], 0, 16),
            "read(byte[], int, int) on empty large object"));
  }

  @Test
  void zeroLengthReadReturnsZeroWithoutReadingLargeObject() throws SQLException, IOException {
    InMemoryLargeObject lo = new InMemoryLargeObject(pattern(32));
    BlobInputStream in = new BlobInputStream(lo);
    byte[] dest = new byte[8];
    Arrays.fill(dest, (byte) 0x55);

    int count = in.read(dest, 2, 0);

    byte[] expectedDest = new byte[8];
    Arrays.fill(expectedDest, (byte) 0x55);
    assertAll(
        () -> assertEquals(0, count, "read(dest, 2, 0)"),
        () -> assertEquals(Collections.emptyList(), lo.getReadRequestSizes(), "no underlying reads"),
        () -> assertArrayEquals(expectedDest, dest, "destination buffer unchanged"));
  }

  @Test
  void singleByteReadReturnsUnsignedValuesAndEndOfStream() throws SQLException, IOException {
    byte[] data = new byte[256];
    for (int i = 0; i < 256; i++) {
      data[i] = (byte) i;
    }
    InMemoryLargeObject lo = new InMemoryLargeObject(data);
    BlobInputStream in = new BlobInputStream(lo, 64);

    for (int i = 0; i < 256; i++) {
      assertEquals(i, in.read(), "byte at index " + i);
    }
    assertEquals(-1, in.read(), "read() at end of stream");
  }

  @Test
  void bufferedReadWithNonZeroOffsetWritesOnlyTargetSlice() throws SQLException, IOException {
    byte[] data = pattern(32);
    InMemoryLargeObject lo = new InMemoryLargeObject(data);
    BlobInputStream in = new BlobInputStream(lo, 16);

    byte[] dest = new byte[20];
    Arrays.fill(dest, (byte) 0xCC);
    int count = in.read(dest, 5, 10);

    byte[] expected = new byte[20];
    Arrays.fill(expected, (byte) 0xCC);
    System.arraycopy(data, 0, expected, 5, 10);

    assertAll(
        () -> assertEquals(10, count, "buffered slice byte count"),
        () -> assertArrayEquals(expected, dest, "buffered slice contents"));
  }

  @Test
  void directReadWithNonZeroOffsetWritesOnlyTargetSlice() throws SQLException, IOException {
    byte[] data = pattern(40);
    InMemoryLargeObject lo = new InMemoryLargeObject(data);
    BlobInputStream in = new BlobInputStream(lo, 16);

    byte[] dest = new byte[40];
    Arrays.fill(dest, (byte) 0xDD);
    int count = in.read(dest, 3, 30);

    byte[] expected = new byte[40];
    Arrays.fill(expected, (byte) 0xDD);
    System.arraycopy(data, 0, expected, 3, 30);

    assertAll(
        () -> assertEquals(30, count, "direct slice byte count"),
        () -> assertEquals(Collections.singletonList(30), lo.getReadRequestSizes(),
            "single direct read request"),
        () -> assertArrayEquals(expected, dest, "direct slice contents"));
  }

  @Test
  void bufferedReadsGrowFromInitialSizeToMaxBufferSize() throws SQLException, IOException {
    int totalBytes = 1024 * 1024;
    byte[] expected = pattern(totalBytes);
    InMemoryLargeObject lo = new InMemoryLargeObject(expected);
    BlobInputStream in = new BlobInputStream(lo);

    byte[] actual = readAll(in, 4096);
    List<Integer> requestSizes = lo.getReadRequestSizes();
    int largestRequest = Collections.max(requestSizes);

    assertAll(
        () -> assertArrayEquals(expected, actual, "stream bytes"),
        () -> assertEquals(BlobInputStream.INITIAL_BUFFER_SIZE, requestSizes.get(0),
            "first underlying read uses INITIAL_BUFFER_SIZE"),
        () -> assertEquals(BlobInputStream.DEFAULT_MAX_BUFFER_SIZE, largestRequest,
            "underlying reads grow up to DEFAULT_MAX_BUFFER_SIZE without exceeding it"),
        () -> assertTrue(requestSizes.size() < totalBytes / BlobInputStream.INITIAL_BUFFER_SIZE,
            () -> "expected buffer growth to issue fewer reads than fixed 64 KiB reads, got "
                + requestSizes));
  }

  @Test
  void maxBufferSizeLimitsUnderlyingReadSize() throws SQLException, IOException {
    byte[] expected = pattern(40960);
    InMemoryLargeObject lo = new InMemoryLargeObject(expected);
    BlobInputStream in = new BlobInputStream(lo, 16384);

    byte[] actual = readAll(in, 4096);

    assertAll(
        () -> assertArrayEquals(expected, actual, "stream bytes"),
        () -> assertEquals(
            Arrays.asList(16384, 16384, 16384, 16384),
            lo.getReadRequestSizes(),
            "underlying read request sizes limited by maxBufferSize"));
  }

  @Test
  void readLargerThanNextBufferSizeReadsDirectlyFromLargeObject() throws SQLException, IOException {
    byte[] expected = pattern(25000);
    InMemoryLargeObject lo = new InMemoryLargeObject(expected);
    BlobInputStream in = new BlobInputStream(lo, 8192);

    byte[] dest = new byte[25000];
    int first = in.read(dest, 0, 3000);
    int second = in.read(dest, 3000, 22000);

    assertAll(
        () -> assertEquals(3000, first, "initial buffered read count"),
        () -> assertEquals(22000, second, "combined buffer drain and direct read count"),
        () -> assertEquals(Arrays.asList(8192, 16808), lo.getReadRequestSizes(),
            "first call fills 8192-byte buffer, second reads remaining 16808 bytes directly"),
        () -> assertArrayEquals(expected, dest, "stream bytes"));
  }

  @Test
  void zeroLimitReturnsEndOfStreamImmediately() throws SQLException, IOException {
    InMemoryLargeObject singleByteLo = new InMemoryLargeObject(pattern(64));
    InMemoryLargeObject arrayLo = new InMemoryLargeObject(pattern(64));
    BlobInputStream singleByteStream = new BlobInputStream(singleByteLo, 64, 0);
    BlobInputStream arrayStream = new BlobInputStream(arrayLo, 64, 0);

    assertAll(
        () -> assertEquals(-1, singleByteStream.read(), "read() with limit=0"),
        () -> assertEquals(Collections.emptyList(), singleByteLo.getReadRequestSizes(),
            "no underlying reads for read()"),
        () -> assertEquals(-1, arrayStream.read(new byte[16], 0, 16),
            "read(byte[], int, int) with limit=0"),
        () -> assertEquals(Collections.emptyList(), arrayLo.getReadRequestSizes(),
            "no underlying reads for read(byte[], int, int)"));
  }

  @Test
  void limitStopsReadsRelativeToInitialLargeObjectOffset() throws SQLException, IOException {
    byte[] full = pattern(100);
    InMemoryLargeObject lo = new InMemoryLargeObject(full);
    lo.seek(25);
    BlobInputStream in = new BlobInputStream(lo, 16, 30);

    byte[] dest = new byte[50];
    int firstByte = in.read();
    int remaining = in.read(dest, 0, dest.length);
    int afterLimit = in.read();

    byte[] expectedRemaining = Arrays.copyOfRange(full, 26, 55);
    assertAll(
        () -> assertEquals(full[25] & 0xFF, firstByte, "first byte at offset 25"),
        () -> assertEquals(29, remaining, "remaining bytes up to limit"),
        () -> assertArrayEquals(expectedRemaining, Arrays.copyOf(dest, remaining), "limited slice"),
        () -> assertEquals(-1, afterLimit, "read past limit"));
  }

  @Test
  void limitLargerThanObjectEndsAtObjectLength() throws SQLException, IOException {
    byte[] expected = pattern(50);
    InMemoryLargeObject lo = new InMemoryLargeObject(expected);
    BlobInputStream in = new BlobInputStream(lo, 16, 200);

    assertArrayEquals(expected, readAll(in, 32), "reads stop at actual object length");
  }

  @Test
  void resetWithoutMarkRewindsToInitialLargeObjectOffset() throws SQLException, IOException {
    byte[] full = pattern(64);
    InMemoryLargeObject lo = new InMemoryLargeObject(full);
    lo.seek(10);
    BlobInputStream in = new BlobInputStream(lo, 16);

    int initialByte = in.read();
    in.reset();
    int rereadByte = in.read();

    assertAll(
        () -> assertTrue(in.markSupported(), "markSupported()"),
        () -> assertEquals(full[10] & 0xFF, initialByte, "initial byte"),
        () -> assertEquals(full[10] & 0xFF, rereadByte, "byte after reset"));
  }

  @Test
  void markAndResetRewindToMarkedPosition() throws SQLException, IOException {
    byte[] full = pattern(100);
    InMemoryLargeObject lo = new InMemoryLargeObject(full);
    lo.seek(10);
    BlobInputStream in = new BlobInputStream(lo, 16);

    in.read();
    in.mark(100);
    byte[] firstRead = new byte[25];
    int firstCount = in.read(firstRead, 0, firstRead.length);
    in.reset();
    byte[] reread = new byte[25];
    int secondCount = in.read(reread, 0, reread.length);

    byte[] expected = Arrays.copyOfRange(full, 11, 36);
    assertAll(
        () -> assertEquals(25, firstCount, "first read after mark"),
        () -> assertEquals(25, secondCount, "reread after reset"),
        () -> assertArrayEquals(expected, firstRead, "first read bytes"),
        () -> assertArrayEquals(expected, reread, "bytes reread after reset"));
  }

  @ParameterizedTest
  @ValueSource(longs = {-5L, 0L})
  void nonPositiveSkipReturnsZeroWithoutAdvancing(long distance) throws SQLException, IOException {
    byte[] data = pattern(32);
    InMemoryLargeObject lo = new InMemoryLargeObject(data);
    BlobInputStream in = new BlobInputStream(lo, 16);

    int firstByte = in.read();
    long skipped = in.skip(distance);
    int nextByte = in.read();

    assertAll(
        () -> assertEquals(data[0] & 0xFF, firstByte, "first byte"),
        () -> assertEquals(0L, skipped, "skip(" + distance + ")"),
        () -> assertEquals(data[1] & 0xFF, nextByte, "next byte unchanged"));
  }

  @Test
  void skipWithinBufferAdvancesWithoutSeeking() throws SQLException, IOException {
    byte[] data = pattern(64);
    InMemoryLargeObject lo = new InMemoryLargeObject(data);
    BlobInputStream in = new BlobInputStream(lo, 64);

    in.read();
    long skipped = in.skip(10);
    int nextByte = in.read();

    assertAll(
        () -> assertEquals(10L, skipped, "bytes skipped inside buffer"),
        () -> assertEquals(0, lo.getSeekCallCount(), "no seek issued"),
        () -> assertEquals(data[11] & 0xFF, nextByte, "byte after in-buffer skip"));
  }

  @Test
  void skipPastBufferSeeksLargeObject() throws SQLException, IOException {
    byte[] data = pattern(200);
    InMemoryLargeObject lo = new InMemoryLargeObject(data);
    BlobInputStream in = new BlobInputStream(lo, 64);

    in.read();
    long skipped = in.skip(100);
    int nextByte = in.read();

    assertAll(
        () -> assertEquals(100L, skipped, "bytes skipped past buffer"),
        () -> assertEquals(1, lo.getSeekCallCount(), "seek issued once"),
        () -> assertEquals(data[101] & 0xFF, nextByte, "byte after seek"));
  }

  @Test
  void skipClampsToLimitWithoutOverflow() throws SQLException, IOException {
    byte[] data = pattern(200);
    InMemoryLargeObject lo = new InMemoryLargeObject(data);
    BlobInputStream in = new BlobInputStream(lo, 64, 150);

    in.read();
    long skipped = in.skip(Long.MAX_VALUE);

    assertAll(
        () -> assertEquals(149L, skipped, "skip(Long.MAX_VALUE) clamped to remaining limit"),
        () -> assertEquals(-1, in.read(), "read after skipping to limit"));
  }

  @Test
  void skipPastEndOfObjectReachesEndOfStream() throws SQLException, IOException {
    InMemoryLargeObject lo = new InMemoryLargeObject(pattern(32));
    BlobInputStream in = new BlobInputStream(lo, 16);

    long skipped = in.skip(500);

    assertAll(
        () -> assertEquals(500L, skipped, "skip past end"),
        () -> assertEquals(-1, in.read(), "read after skipping past end"));
  }

  @Test
  void skipAndResetBeyond32BitOffsetUseSeek64() throws SQLException, IOException {
    InMemoryLargeObject lo = new InMemoryLargeObject(pattern(32));
    BlobInputStream in = new BlobInputStream(lo, 16);
    long targetOffset = Integer.MAX_VALUE + 1L;

    long skipped = in.skip(targetOffset);
    in.mark(16);
    in.skip(100);
    in.reset();

    assertAll(
        () -> assertEquals(targetOffset, skipped, "skipped distance beyond Integer.MAX_VALUE"),
        () -> assertEquals(targetOffset, lo.getPosition(), "position restored by 64-bit reset"),
        () -> assertEquals(0, lo.getSeek32CallCount(), "32-bit seek() not used beyond 32-bit offset"),
        () -> assertEquals(3, lo.getSeek64CallCount(), "64-bit seek64() used for both skips and reset"));
  }

  @Test
  void pre93ServerFallsBackTo32BitTell() throws SQLException, IOException {
    byte[] data = pattern(16);
    InMemoryLargeObject lo = new InMemoryLargeObject(data, 90200);
    BlobInputStream in = new BlobInputStream(lo, 16);

    assertEquals(data[0] & 0xFF, in.read(), "first byte on pre-9.3 server");
    assertAll(
        () -> assertEquals(1, lo.getTell32CallCount(), "32-bit tell() called"),
        () -> assertEquals(0, lo.getTell64CallCount(), "64-bit tell64() not called"));
  }

  @Test
  void closeClosesLargeObjectAndRejectsSubsequentOperations() throws SQLException, IOException {
    InMemoryLargeObject lo = new InMemoryLargeObject(pattern(32));
    BlobInputStream in = new BlobInputStream(lo, 16);

    in.close();
    in.close();

    assertAll(
        () -> assertTrue(lo.isClosed(), "underlying LargeObject closed"),
        () -> assertThrows(IOException.class, in::read, "read() after close"),
        () -> assertThrows(IOException.class, () -> in.read(new byte[4], 0, 4),
            "read(byte[], int, int) after close"),
        () -> assertThrows(IOException.class, in::reset, "reset() after close"),
        () -> assertThrows(IOException.class, () -> in.skip(1), "skip(1) after close"));
  }

  @Test
  void sqlExceptionFromLargeObjectReadIsWrappedInIOException() throws SQLException {
    InMemoryLargeObject lo = new InMemoryLargeObject(pattern(32));
    SQLException readError = new SQLException("loread failed");
    lo.nextReadFailure = readError;

    BlobInputStream in = new BlobInputStream(lo, 16);
    IOException thrown = assertThrows(IOException.class, () -> in.read(new byte[8], 0, 8));

    assertSame(readError, thrown.getCause(), "underlying SQLException cause");
  }

  @Test
  void sqlExceptionDuringInitialPositionLookupIsWrappedInIOException() throws SQLException {
    InMemoryLargeObject lo = new InMemoryLargeObject(pattern(32));
    SQLException tellError = new SQLException("lo_tell64 failed");
    lo.nextTellFailure = tellError;

    BlobInputStream in = new BlobInputStream(lo, 16);
    IOException thrown = assertThrows(IOException.class, in::read);

    assertSame(tellError, thrown.getCause(), "underlying SQLException cause");
  }

  @Test
  void sqlExceptionDuringResetIsWrappedInIOException() throws SQLException, IOException {
    InMemoryLargeObject lo = new InMemoryLargeObject(pattern(64));
    BlobInputStream in = new BlobInputStream(lo, 32);
    in.read();

    SQLException seekError = new SQLException("lo_lseek failed");
    lo.nextSeekFailure = seekError;
    IOException thrown = assertThrows(IOException.class, in::reset);

    assertSame(seekError, thrown.getCause(), "underlying SQLException cause");
  }

  @Test
  void randomizedFragmentedReadsMatchExpectedSlice() throws Throwable {
    int[] bufferSizes = {16, 256, 1024, 4096, 16384, 65536};
    Random runRandom = new Random(ThreadLocalRandom.current().nextLong());

    for (int iteration = 0; iteration < 200; iteration++) {
      long seed = runRandom.nextLong();
      try {
        Random rnd = new Random(seed);
        int bufferSize = bufferSizes[rnd.nextInt(bufferSizes.length)];
        int payloadLength = rnd.nextInt(bufferSize * 2 + 129);
        byte[] full = new byte[payloadLength];
        rnd.nextBytes(full);

        int initialOffset = payloadLength == 0 ? 0 : rnd.nextInt(Math.min(payloadLength, 256) + 1);
        int limitMode = rnd.nextInt(4);
        long limit;
        if (limitMode == 0) {
          limit = -1;
        } else if (limitMode == 1) {
          limit = 0;
        } else if (limitMode == 2) {
          limit = rnd.nextInt(Math.max(1, payloadLength - initialOffset + 1));
        } else {
          limit = (payloadLength - initialOffset) + rnd.nextInt(512) + 1L;
        }

        int expectedEnd = limit == -1
            ? payloadLength
            : (int) Math.min(payloadLength, initialOffset + limit);
        byte[] expected = Arrays.copyOfRange(full, initialOffset, expectedEnd);

        InMemoryLargeObject lo = new InMemoryLargeObject(full);
        if (initialOffset > 0) {
          lo.seek(initialOffset);
        }
        BlobInputStream blobIn = new BlobInputStream(lo, bufferSize, limit);
        ByteArrayOutputStream actual = new ByteArrayOutputStream(expected.length);
        try (StrangeInputStream strangeIn = new StrangeInputStream(rnd.nextLong(), blobIn)) {
          byte[] chunkBuf = new byte[rnd.nextInt(Math.max(1, bufferSize * 2)) + 1];
          int n;
          while ((n = strangeIn.read(chunkBuf)) != -1) {
            actual.write(chunkBuf, 0, n);
          }
        }

        assertArrayEquals(expected, actual.toByteArray(),
            () -> "data mismatch for bufferSize=" + bufferSize
                + ", payloadLength=" + payloadLength
                + ", initialOffset=" + initialOffset
                + ", limit=" + limit
                + ", seed=" + seed);
      } catch (Throwable t) {
        Throwables.addSuppressed(t, new Throwable("Test seed is " + seed) {
          @Override
          public Throwable fillInStackTrace() {
            return this;
          }
        });
        throw t;
      }
    }
  }
}
