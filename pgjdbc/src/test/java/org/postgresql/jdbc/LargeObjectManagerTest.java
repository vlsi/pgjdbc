/*
 * Copyright (c) 2021, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.junit.jupiter.params.provider.Arguments.argumentSet;

import org.postgresql.PGConnection;
import org.postgresql.core.ServerVersion;
import org.postgresql.largeobject.BlobInputStream;
import org.postgresql.largeobject.BlobOutputStream;
import org.postgresql.largeobject.LargeObject;
import org.postgresql.largeobject.LargeObjectManager;
import org.postgresql.test.TestUtil;
import org.postgresql.test.util.StrangeInputStream;
import org.postgresql.test.util.StrangeOutputStream;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;
import org.postgresql.util.internal.Throwables;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;

class LargeObjectManagerTest {

  /*
   * It is possible for PostgreSQL to send a ParameterStatus message after an ErrorResponse
   * Receiving such a message should not lead to an invalid connection state
   * See https://github.com/pgjdbc/pgjdbc/issues/2237
   *
   * Note: This test is skipped when autosave is enabled because with autosave, a savepoint
   * is created before the SET statement. When a subsequent error occurs, PostgreSQL doesn't
   * send ParameterStatus to reset the parameter because it expects the client might
   * ROLLBACK TO SAVEPOINT to recover. This is expected autosave behavior - protecting
   * previous successful statements from being rolled back.
   */
  @Test
  void openWithErrorAndSubsequentParameterStatusMessageShouldLeaveConnectionInUsableStateAndUpdateParameterStatus() throws Exception {
    try (PgConnection con = (PgConnection) TestUtil.openDB()) {
      assumeTrue(TestUtil.haveMinimumServerVersion(con, ServerVersion.v9_0));
      assumeTrue(con.getAutosave() == AutoSave.NEVER,
          "Test requires autosave=never because autosave creates savepoints that prevent "
              + "PostgreSQL from sending ParameterStatus on error");
      con.setAutoCommit(false);
      String originalApplicationName = con.getParameterStatus("application_name");
      try (Statement statement = con.createStatement()) {
        statement.execute("begin;");
        // Set transaction application_name to trigger ParameterStatus message after error
        // https://www.postgresql.org/docs/14/protocol-flow.html#PROTOCOL-ASYNC
        String updatedApplicationName = "LargeObjectManagerTest-application-name";
        statement.execute("set application_name to '" + updatedApplicationName + "'");

        LargeObjectManager loManager = con.getLargeObjectAPI();
        try {
          loManager.open(0, false);
          fail("Succeeded in opening a nonexistent large object");
        } catch (PSQLException e) {
          assertEquals(PSQLState.UNDEFINED_OBJECT.getState(), e.getSQLState());
        }

        // Should be reset to original application name
        assertEquals(originalApplicationName, con.getParameterStatus("application_name"));
      }
    }
  }

  static Stream<Arguments> writeThenReadCases() {
    return Stream.of(
        argumentSet("empty payload", 0, 0, 0),
        argumentSet("small buffered payload (1024 bytes)", 1024, 1024, 0),
        argumentSet("multi-chunk payload crossing initial read buffer (70 KiB)", 70 * 1024, 70 * 1024, 0),
        argumentSet("direct write with offset and unaligned tail (600 KiB + 123)",
            600 * 1024 + 123, 600 * 1024 + 123, 19),
        argumentSet("gathering write with unaligned tail (600 KiB + 123)",
            600 * 1024 + 123, 1000, 19));
  }

  @ParameterizedTest
  @MethodSource("writeThenReadCases")
  void objectWriteThenReadRoundTrips(int totalLength, int firstChunkLength, int writeOffset)
      throws SQLException, IOException {
    byte[] expected = new byte[totalLength];
    for (int i = 0; i < totalLength; i++) {
      expected[i] = (byte) (i * 31 + (i >>> 8) * 7 + (i >>> 16) * 13 + (i >>> 24) * 19 + 17);
    }
    byte[] source = new byte[writeOffset + totalLength + writeOffset];
    Arrays.fill(source, (byte) 0xA5);
    System.arraycopy(expected, 0, source, writeOffset, totalLength);

    try (PgConnection con = (PgConnection) TestUtil.openDB()) {
      // Leave the transaction uncommitted so closing the connection rolls back the large object
      // without risking a cleanup failure in finally that would mask an assertion or server error.
      con.setAutoCommit(false);
      LargeObjectManager lom = con.unwrap(PGConnection.class).getLargeObjectAPI();
      long loId = lom.createLO();
      try (LargeObject lo = lom.open(loId)) {
        // Do not close the stream before reading: BlobOutputStream.close() closes the LargeObject.
        OutputStream os = lo.getOutputStream();
        if (firstChunkLength > 0) {
          os.write(source, writeOffset, firstChunkLength);
        }
        if (totalLength > firstChunkLength) {
          os.write(source, writeOffset + firstChunkLength, totalLength - firstChunkLength);
        }
        os.flush();

        assertEquals(totalLength, lo.tell(), "LargeObject position after flush");

        lo.seek(0);
        byte[] actual = readFully(lo.getInputStream(), totalLength);
        assertArrayEquals(expected, actual, "bytes read back from large object");
      }
    }
  }

  @Test
  void fragmentedStreamRoundTripsAgainstServer() throws Throwable {
    int streamBufferSize = 16 * 1024;
    try (PgConnection con = (PgConnection) TestUtil.openDB()) {
      con.setAutoCommit(false);
      LargeObjectManager lom = con.unwrap(PGConnection.class).getLargeObjectAPI();
      for (int i = 0; i < 5; i++) {
        long seed = ThreadLocalRandom.current().nextLong();
        fragmentedRoundTrip(lom, seed, streamBufferSize);
      }
    }
  }

  private void fragmentedRoundTrip(LargeObjectManager lom, long seed, int streamBufferSize)
      throws SQLException, IOException {
    try {
      long loId = lom.createLO();
      try (LargeObject lo = lom.open(loId)) {
        Random rnd = new Random(seed);
        int expectedLength = rnd.nextInt(streamBufferSize * 5 + 129);
        byte[] expected = new byte[expectedLength];
        rnd.nextBytes(expected);

        // Do not close the stream before reading: BlobOutputStream.close() closes the LargeObject.
        OutputStream os = new BlobOutputStream(lo, streamBufferSize);
        StrangeOutputStream strangeOut = new StrangeOutputStream(os, rnd.nextLong(), 0.1);
        int offset = 0;
        while (offset < expectedLength) {
          int chunk = Math.min(expectedLength - offset, rnd.nextInt(streamBufferSize * 3) + 1);
          strangeOut.write(expected, offset, chunk);
          offset += chunk;
        }
        strangeOut.flush();

        assertEquals(expectedLength, lo.tell(), "LargeObject position after writing seed=" + seed);

        lo.seek(0);

        ByteArrayOutputStream actual = new ByteArrayOutputStream(expectedLength);
        byte[][] readBuffers = new byte[][]{new byte[1024], new byte[8192], new byte[32 * 1024]};
        try (StrangeInputStream strangeIn =
            new StrangeInputStream(rnd.nextLong(), new BlobInputStream(lo, streamBufferSize))) {
          while (true) {
            byte[] buf = readBuffers[rnd.nextInt(readBuffers.length)];
            int read = strangeIn.read(buf);
            if (read == -1) {
              break;
            }
            actual.write(buf, 0, read);
          }
        }

        assertArrayEquals(expected, actual.toByteArray(),
            () -> "bytes mismatch for length=" + expectedLength + ", seed=" + seed + ", loId=" + loId);
      }
      lom.delete(loId);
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

  private static byte[] readFully(InputStream in, int expectedLength) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream(expectedLength);
    byte[] buf = new byte[8192];
    int n;
    while ((n = in.read(buf)) != -1) {
      out.write(buf, 0, n);
    }
    return out.toByteArray();
  }

  /**
   * A genuine auto-commit connection (autoCommit=true and no open transaction) must still refuse
   * large object operations: the {@code lo_*} handles would be scoped to a transaction that gets
   * committed away immediately. This pins the negative side of the {@code requireTransaction()}
   * guard so a future refactoring cannot silently drop it.
   *
   * @see <a href="https://github.com/pgjdbc/pgjdbc/issues/4309">Issue #4309</a>
   */
  @Test
  void refusesInAutoCommitModeWithoutTransaction() throws Exception {
    try (PgConnection con = (PgConnection) TestUtil.openDB()) {
      assertTrue(con.getAutoCommit(), "Connection is expected to start in auto-commit mode");

      LargeObjectManager lom = con.getLargeObjectAPI();

      PSQLException createException =
          assertThrows(PSQLException.class, lom::createLO,
              "createLO() must be refused in auto-commit mode with no open transaction");
      assertEquals(PSQLState.NO_ACTIVE_SQL_TRANSACTION.getState(), createException.getSQLState(),
          "SQLState of the auto-commit refusal");

      assertThrows(PSQLException.class, () -> lom.open(1L, LargeObjectManager.READWRITE),
          "open() must be refused in auto-commit mode with no open transaction");
    }
  }

  @Test
  void closedLargeObjectThrowsException() throws Exception {
    try (PgConnection con = (PgConnection) TestUtil.openDB()) {
      assumeTrue(TestUtil.haveMinimumServerVersion(con, ServerVersion.v9_0));
      con.setAutoCommit(false);

      LargeObjectManager lom = con.getLargeObjectAPI();
      long loId = lom.createLO();
      LargeObject lo = lom.open(loId, LargeObjectManager.WRITE);

      // Close the large object
      lo.close();

      // Now try to use methods on the closed object - they should all throw PSQLException
      try {
        lo.read(10);
        fail("Expected PSQLException when calling read() on closed LargeObject");
      } catch (PSQLException e) {
        assertEquals(PSQLState.OBJECT_NOT_IN_STATE.getState(), e.getSQLState());
      }

      try {
        lo.write(new byte[]{1, 2, 3});
        fail("Expected PSQLException when calling write() on closed LargeObject");
      } catch (PSQLException e) {
        assertEquals(PSQLState.OBJECT_NOT_IN_STATE.getState(), e.getSQLState());
      }

      try {
        lo.seek(0);
        fail("Expected PSQLException when calling seek() on closed LargeObject");
      } catch (PSQLException e) {
        assertEquals(PSQLState.OBJECT_NOT_IN_STATE.getState(), e.getSQLState());
      }

      try {
        lo.tell();
        fail("Expected PSQLException when calling tell() on closed LargeObject");
      } catch (PSQLException e) {
        assertEquals(PSQLState.OBJECT_NOT_IN_STATE.getState(), e.getSQLState());
      }

      try {
        lo.size();
        fail("Expected PSQLException when calling size() on closed LargeObject");
      } catch (PSQLException e) {
        assertEquals(PSQLState.OBJECT_NOT_IN_STATE.getState(), e.getSQLState());
      }

      try {
        lo.truncate(0);
        fail("Expected PSQLException when calling truncate() on closed LargeObject");
      } catch (PSQLException e) {
        assertEquals(PSQLState.OBJECT_NOT_IN_STATE.getState(), e.getSQLState());
      }

      try {
        lo.getInputStream();
        fail("Expected PSQLException when calling getInputStream() on closed LargeObject");
      } catch (PSQLException e) {
        assertEquals(PSQLState.OBJECT_NOT_IN_STATE.getState(), e.getSQLState());
      }

      try {
        lo.getOutputStream();
        fail("Expected PSQLException when calling getOutputStream() on closed LargeObject");
      } catch (PSQLException e) {
        assertEquals(PSQLState.OBJECT_NOT_IN_STATE.getState(), e.getSQLState());
      }

      // Clean up
      lom.delete(loId);
      con.commit();
    }
  }
}
