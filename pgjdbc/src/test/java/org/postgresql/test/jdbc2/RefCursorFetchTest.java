/*
 * Copyright (c) 2021, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.test.jdbc2;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.postgresql.PGConnection;
import org.postgresql.PGProperty;
import org.postgresql.core.ServerVersion;
import org.postgresql.jdbc.PreferQueryMode;
import org.postgresql.test.TestUtil;
import org.postgresql.test.jdbc2.BaseTest4.BinaryMode;
import org.postgresql.util.internal.Nullness;
import org.postgresql.util.internal.Throwables;

import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.AfterParameterizedClassInvocation;
import org.junit.jupiter.params.BeforeParameterizedClassInvocation;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.function.IntFunction;

@ParameterizedClass
@EnumSource(BinaryMode.class)
@Execution(ExecutionMode.SAME_THREAD)
public class RefCursorFetchTest {
  private static final String INVALID_CURSOR_NAME = "34000";
  private static final int LARGE_ROW_BYTES = 4096;
  private static final byte[] LARGE_ROW_TEMPLATE = createLargeRowTemplate();

  private static @Nullable Connection sharedConnection;

  private final BinaryMode binaryMode;

  public RefCursorFetchTest(BinaryMode binaryMode) {
    this.binaryMode = binaryMode;
  }

  enum TransactionEnd {
    COMMIT {
      @Override
      void endTransaction(Connection connection) throws SQLException {
        connection.commit();
      }
    },
    SET_AUTO_COMMIT_TRUE {
      @Override
      void endTransaction(Connection connection) throws SQLException {
        connection.setAutoCommit(true);
      }
    };

    abstract void endTransaction(Connection connection) throws SQLException;
  }

  private static byte[] createLargeRowTemplate() {
    byte[] template = new byte[LARGE_ROW_BYTES];
    Arrays.fill(template, (byte) 0xAB);
    return template;
  }

  private static byte[] expectedRowContent(int rowNumber) {
    return new byte[]{
        (byte) (rowNumber >>> 24),
        (byte) (rowNumber >>> 16),
        (byte) (rowNumber >>> 8),
        (byte) rowNumber
    };
  }

  private static byte[] expectedLargeRowContent(int rowNumber) {
    byte[] expected = LARGE_ROW_TEMPLATE.clone();
    expected[0] = (byte) rowNumber;
    return expected;
  }

  private static Properties connectionProperties(BinaryMode binaryMode) {
    Properties props = new Properties();
    if (binaryMode == BinaryMode.FORCE) {
      BaseTest4.forceBinary(props);
    } else {
      // Keep statement execution one-shot across the shared connection so test order
      // does not toggle server-side preparation after prepareThreshold calls.
      PGProperty.PREPARE_THRESHOLD.set(props, 0);
    }
    return props;
  }

  private static Connection connection() {
    return Nullness.castNonNull(sharedConnection, "sharedConnection");
  }

  private static void assumeExtendedFetchForRefCursor(Connection con) throws SQLException {
    PreferQueryMode mode = con.unwrap(PGConnection.class).getPreferQueryMode();
    assumeTrue(
        mode.compareTo(PreferQueryMode.EXTENDED) >= 0,
        "FETCH ALL runs in simple protocol and ignores fetchSize when preferQueryMode=" + mode);
  }

  @BeforeAll
  static void setUpSchema() throws Exception {
    try (Connection con = TestUtil.openDB()) {
      assumeTrue(TestUtil.haveMinimumServerVersion(con, ServerVersion.v9_0),
          "refcursor test requires PostgreSQL 9.0 or newer");
      BaseTest4.assumeCallableStatementsSupported(con);
      TestUtil.createTable(con, "test_blob", "id int4 NOT NULL, content bytea NOT NULL");
      TestUtil.execute(con,
          "CREATE OR REPLACE FUNCTION test_blob(p_cur OUT REFCURSOR, p_limit int4) AS $body$\n"
              + "BEGIN\n"
              + "  OPEN p_cur FOR SELECT content FROM test_blob ORDER BY id LIMIT p_limit;\n"
              + "END;\n"
              + "$body$ LANGUAGE plpgsql STABLE");
      TestUtil.execute(con,
          "INSERT INTO test_blob (id, content)\n"
              + "SELECT g, decode(lpad(to_hex(g), 8, '0'), 'hex')\n"
              + "FROM generate_series(1, 101) AS g");

      TestUtil.createTable(con, "test_blob_large", "id int4 NOT NULL, content bytea NOT NULL");
      // Force out-of-line TOAST storage: closing the refcursor before the final batch
      // fails only when rows require a TOAST fetch.
      TestUtil.execute(con, "ALTER TABLE test_blob_large ALTER COLUMN content SET STORAGE EXTERNAL");
      TestUtil.execute(con,
          "CREATE OR REPLACE FUNCTION test_blob_large(p_cur OUT REFCURSOR, p_limit int4) AS $body$\n"
              + "BEGIN\n"
              + "  OPEN p_cur FOR SELECT content FROM test_blob_large ORDER BY id LIMIT p_limit;\n"
              + "END;\n"
              + "$body$ LANGUAGE plpgsql STABLE");
      TestUtil.execute(con,
          "INSERT INTO test_blob_large (id, content)\n"
              + "SELECT g, set_byte(decode(repeat('ab', 4096), 'hex'), 0, g)\n"
              + "FROM generate_series(1, 25) AS g");
    }
  }

  @AfterAll
  static void tearDownSchema() throws Exception {
    try (Connection con = TestUtil.openDB()) {
      TestUtil.dropTable(con, "test_blob_large");
      TestUtil.dropFunction(con, "test_blob_large", "int4");
      TestUtil.dropTable(con, "test_blob");
      TestUtil.dropFunction(con, "test_blob", "int4");
    }
  }

  @BeforeParameterizedClassInvocation
  static void openConnection(BinaryMode binaryMode) throws Exception {
    sharedConnection = TestUtil.openDB(connectionProperties(binaryMode));
  }

  @AfterParameterizedClassInvocation
  static void closeConnection() throws SQLException {
    TestUtil.closeDB(sharedConnection);
    sharedConnection = null;
  }

  @BeforeEach
  void resetConnectionState() throws SQLException {
    if (sharedConnection == null || sharedConnection.isClosed()) {
      sharedConnection = TestUtil.openDB(connectionProperties(binaryMode));
    }
    Connection con = connection();
    if (!con.getAutoCommit()) {
      con.rollback();
    }
    con.setAutoCommit(false);
    con.unwrap(PGConnection.class).setDefaultFetchSize(0);
  }

  private static CallableStatement executeRefCursorCall(
      Connection con, String sql, int numRows, @Nullable Integer statementFetchSize)
      throws SQLException {
    CallableStatement call = con.prepareCall(sql);
    try {
      if (statementFetchSize != null) {
        call.setFetchSize(statementFetchSize);
      }
      call.registerOutParameter(1, Types.REF_CURSOR);
      call.setInt(2, numRows);
      call.execute();
      return call;
    } catch (SQLException | RuntimeException | Error e) {
      Throwables.closeAfterFailure(call, e);
      throw e;
    }
  }

  private static void assertReadsAllRows(
      ResultSet rs, int expectedRows, IntFunction<byte[]> expectedContent, String countMessage)
      throws SQLException {
    int count = 0;
    while (rs.next()) {
      count++;
      assertArrayEquals(
          expectedContent.apply(count),
          rs.getBytes(1),
          "content of row " + count);
    }
    assertEquals(expectedRows, count, countMessage);
  }

  private static void assertBufferedRowsThenInvalidCursor(
      ResultSet rs, int expectedBufferedRows, String reason) throws SQLException {
    String suffix = reason.isEmpty() ? "" : "; " + reason;
    for (int i = 1; i <= expectedBufferedRows; i++) {
      assertTrue(
          rs.next(),
          "buffered row " + i + " of " + expectedBufferedRows + suffix);
      assertArrayEquals(
          expectedRowContent(i),
          rs.getBytes(1),
          "content of buffered row " + i);
    }
    SQLException ex = assertThrows(
        SQLException.class,
        rs::next,
        "fetching row " + (expectedBufferedRows + 1) + " after commit" + suffix);
    assertEquals(
        INVALID_CURSOR_NAME,
        ex.getSQLState(),
        () -> "SQLState after commit" + suffix + ": " + ex);
  }

  @ParameterizedTest
  @CsvSource({
      "0, 0",
      "101, 0",
      "0, 9",
      "8, 9",
      "9, 9",
      "10, 9",
      "18, 9",
      "101, 9",
      "50, 50",
      "101, 50"
  })
  void fetchWithinTransactionReadsAllRows(int numRows, int defaultFetchSize) throws SQLException {
    Connection con = connection();
    con.unwrap(PGConnection.class).setDefaultFetchSize(defaultFetchSize);
    try (CallableStatement call = executeRefCursorCall(con, "{? = call test_blob(?)}", numRows, null);
         ResultSet rs = (ResultSet) call.getObject(1)) {
      assertReadsAllRows(rs, numRows, RefCursorFetchTest::expectedRowContent, "row count");
    }
  }

  @ParameterizedTest
  @CsvSource({
      "0, 0, COMMIT",
      "0, 0, SET_AUTO_COMMIT_TRUE",
      "101, 0, COMMIT",
      "101, 0, SET_AUTO_COMMIT_TRUE",
      "0, 9, COMMIT",
      "0, 9, SET_AUTO_COMMIT_TRUE",
      "8, 9, COMMIT",
      "8, 9, SET_AUTO_COMMIT_TRUE",
      "10, 50, COMMIT",
      "10, 50, SET_AUTO_COMMIT_TRUE"
  })
  void fetchAfterCommitSucceedsWhenAllRowsAlreadyBuffered(
      int numRows, int defaultFetchSize, TransactionEnd transactionEnd) throws SQLException {
    Connection con = connection();
    con.unwrap(PGConnection.class).setDefaultFetchSize(defaultFetchSize);
    try (CallableStatement call = executeRefCursorCall(con, "{? = call test_blob(?)}", numRows, null)) {
      transactionEnd.endTransaction(con);
      try (ResultSet rs = (ResultSet) call.getObject(1)) {
        assertReadsAllRows(rs, numRows, RefCursorFetchTest::expectedRowContent, "row count");
      }
    }
  }

  @ParameterizedTest
  @CsvSource({
      "9, 9, COMMIT",
      "9, 9, SET_AUTO_COMMIT_TRUE",
      "10, 9, COMMIT",
      "10, 9, SET_AUTO_COMMIT_TRUE",
      "101, 9, COMMIT",
      "101, 9, SET_AUTO_COMMIT_TRUE",
      "101, 50, COMMIT",
      "101, 50, SET_AUTO_COMMIT_TRUE"
  })
  void fetchAfterCommitFailsWithInvalidCursorName(
      int numRows, int defaultFetchSize, TransactionEnd transactionEnd) throws SQLException {
    Connection con = connection();
    assumeExtendedFetchForRefCursor(con);
    con.unwrap(PGConnection.class).setDefaultFetchSize(defaultFetchSize);
    try (CallableStatement call = executeRefCursorCall(con, "{? = call test_blob(?)}", numRows, null)) {
      transactionEnd.endTransaction(con);
      try (ResultSet rs = (ResultSet) call.getObject(1)) {
        assertBufferedRowsThenInvalidCursor(rs, defaultFetchSize, "");
      }
    }
  }

  @ParameterizedTest
  @CsvSource({
      "9, 0",
      "0, 1",
      "9, 1",
      "0, 9",
      "9, 50"
  })
  void statementFetchSizeWithinTransactionReadsAllRows(
      int defaultFetchSize, int statementFetchSize) throws SQLException {
    int numRows = 20;
    Connection con = connection();
    con.unwrap(PGConnection.class).setDefaultFetchSize(defaultFetchSize);
    try (CallableStatement call =
             executeRefCursorCall(con, "{? = call test_blob(?)}", numRows, statementFetchSize);
         ResultSet rs = (ResultSet) call.getObject(1)) {
      assertReadsAllRows(rs, numRows, RefCursorFetchTest::expectedRowContent, "row count");
    }
  }

  @Test
  void statementFetchSizeAloneDoesNotSuspendRefCursorAfterCommit() throws SQLException {
    int numRows = 20;
    Connection con = connection();
    con.unwrap(PGConnection.class).setDefaultFetchSize(0);
    try (CallableStatement call = executeRefCursorCall(con, "{? = call test_blob(?)}", numRows, 9)) {
      con.commit();
      try (ResultSet rs = (ResultSet) call.getObject(1)) {
        assertReadsAllRows(
            rs,
            numRows,
            RefCursorFetchTest::expectedRowContent,
            "row count; current driver limitation: CallableStatement.setFetchSize(9) is not propagated to refcursor fetching");
      }
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 50})
  void statementFetchSizeDoesNotChangeInitialRefCursorBufferAfterCommit(int statementFetchSize)
      throws SQLException {
    int numRows = 20;
    Connection con = connection();
    assumeExtendedFetchForRefCursor(con);
    con.unwrap(PGConnection.class).setDefaultFetchSize(9);
    try (CallableStatement call =
             executeRefCursorCall(con, "{? = call test_blob(?)}", numRows, statementFetchSize)) {
      con.commit();
      try (ResultSet rs = (ResultSet) call.getObject(1)) {
        assertBufferedRowsThenInvalidCursor(
            rs,
            9,
            "current driver limitation: CallableStatement.setFetchSize(" + statementFetchSize
                + ") is not propagated to the initial refcursor fetch");
      }
    }
  }

  @ParameterizedTest
  @CsvSource({
      "9, 0",
      "9, 5",
      "9, 16",
      "9, 50",
      "0, 9"
  })
  void resultSetFetchSizeWithinTransactionReadsAllRows(
      int defaultFetchSize, int resultSetFetchSize) throws SQLException {
    int numRows = 25;
    Connection con = connection();
    con.unwrap(PGConnection.class).setDefaultFetchSize(defaultFetchSize);
    try (CallableStatement call = executeRefCursorCall(con, "{? = call test_blob(?)}", numRows, null);
         ResultSet rs = (ResultSet) call.getObject(1)) {
      rs.setFetchSize(resultSetFetchSize);
      assertReadsAllRows(rs, numRows, RefCursorFetchTest::expectedRowContent, "row count");
    }
  }

  @Test
  void resultSetFetchSizeAfterCommitSucceedsWhenAllRowsAlreadyBuffered() throws SQLException {
    int numRows = 25;
    Connection con = connection();
    con.unwrap(PGConnection.class).setDefaultFetchSize(0);
    try (CallableStatement call = executeRefCursorCall(con, "{? = call test_blob(?)}", numRows, null)) {
      con.commit();
      try (ResultSet rs = (ResultSet) call.getObject(1)) {
        rs.setFetchSize(9);
        assertReadsAllRows(rs, numRows, RefCursorFetchTest::expectedRowContent, "row count");
      }
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 50})
  void resultSetFetchSizeAfterCommitDoesNotBypassExpiredPortal(int resultSetFetchSize)
      throws SQLException {
    int numRows = 25;
    Connection con = connection();
    assumeExtendedFetchForRefCursor(con);
    con.unwrap(PGConnection.class).setDefaultFetchSize(9);
    try (CallableStatement call = executeRefCursorCall(con, "{? = call test_blob(?)}", numRows, null)) {
      con.commit();
      try (ResultSet rs = (ResultSet) call.getObject(1)) {
        rs.setFetchSize(resultSetFetchSize);
        assertBufferedRowsThenInvalidCursor(rs, 9, "");
      }
    }
  }

  @Test
  void toastedRowsAreReadableAcrossBatches() throws SQLException {
    int numRows = 25;
    Connection con = connection();
    con.unwrap(PGConnection.class).setDefaultFetchSize(9);
    try (CallableStatement call =
             executeRefCursorCall(con, "{? = call test_blob_large(?)}", numRows, null);
         ResultSet rs = (ResultSet) call.getObject(1)) {
      assertReadsAllRows(rs, numRows, RefCursorFetchTest::expectedLargeRowContent, "row count");
    }
  }

  @ParameterizedTest
  @CsvSource({
      "0, 0",
      "20, 0",
      "9, 9",
      "20, 9"
  })
  void refCursorIsClosedOnServerOnceAllRowsAreRead(int numRows, int defaultFetchSize)
      throws SQLException {
    Connection con = connection();
    con.unwrap(PGConnection.class).setDefaultFetchSize(defaultFetchSize);
    try (CallableStatement call = executeRefCursorCall(con, "{? = call test_blob(?)}", numRows, null);
         ResultSet rs = (ResultSet) call.getObject(1)) {
      assertReadsAllRows(rs, numRows, RefCursorFetchTest::expectedRowContent, "row count");
      try (Statement stmt = con.createStatement()) {
        stmt.setFetchSize(0);
        try (ResultSet cursors =
                 stmt.executeQuery("SELECT name, statement FROM pg_cursors WHERE name <> ''")) {
          List<String> openCursors = new ArrayList<>();
          while (cursors.next()) {
            openCursors.add(cursors.getString(1) + ": " + cursors.getString(2));
          }
          assertEquals(
              Collections.emptyList(),
              openCursors,
              "open server cursors in pg_cursors after exhausting ResultSet");
        }
      }
    }
  }

  @Test
  void defaultRowFetchSizePropertyBuffersInitialRefCursorBatch() throws SQLException {
    assumeExtendedFetchForRefCursor(connection());
    Properties props = connectionProperties(binaryMode);
    PGProperty.DEFAULT_ROW_FETCH_SIZE.set(props, 9);
    try (Connection propCon = TestUtil.openDB(props)) {
      propCon.setAutoCommit(false);
      try (CallableStatement call = executeRefCursorCall(propCon, "{? = call test_blob(?)}", 20, null)) {
        propCon.commit();
        try (ResultSet rs = (ResultSet) call.getObject(1)) {
          assertBufferedRowsThenInvalidCursor(rs, 9, "PGProperty.DEFAULT_ROW_FETCH_SIZE=9");
        }
      }
    }
  }

  @Test
  void extendedForPreparedBuffersAllRefCursorRowsAfterCommit() throws SQLException {
    int numRows = 20;
    Properties props = connectionProperties(binaryMode);
    PGProperty.PREFER_QUERY_MODE.set(props, PreferQueryMode.EXTENDED_FOR_PREPARED.value());
    PGProperty.DEFAULT_ROW_FETCH_SIZE.set(props, 9);
    try (Connection propCon = TestUtil.openDB(props)) {
      propCon.setAutoCommit(false);
      try (CallableStatement call = executeRefCursorCall(propCon, "{? = call test_blob(?)}", numRows, null)) {
        propCon.commit();
        try (ResultSet rs = (ResultSet) call.getObject(1)) {
          assertReadsAllRows(
              rs,
              numRows,
              RefCursorFetchTest::expectedRowContent,
              "row count; FETCH ALL runs through a non-prepared Statement in simple protocol under extendedForPrepared and ignores defaultRowFetchSize");
        }
      }
    }
  }
}
