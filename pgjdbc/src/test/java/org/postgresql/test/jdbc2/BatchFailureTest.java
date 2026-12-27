/*
 * Copyright (c) 2004, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.test.jdbc2;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.postgresql.PGProperty;
import org.postgresql.test.TestUtil;
import org.postgresql.test.jdbc2.BaseTest4.AutoCommit;

import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Stream;

public class BatchFailureTest {
  private static final String TABLE_NAME = "batch_failure_test";
  private static final String EXISTING_KEY = "key-2";

  // QueryExecutorImpl flushes after 255 queued queries (64000 / 250 with strict '<') and again
  // after 510 (and every 83 for RETURNING varchar(512)). Using 520 rows with MIDDLE_ROW at 260
  // crosses both flush thresholds and splits rewritten batches into multiple BatchedQuery blocks.
  private static final int BATCH_SIZE = 520;
  private static final int MIDDLE_ROW = 260;
  private static final int ALMOST_LAST_ROW = 517;

  private static Connection conNoRewrite;
  private static Connection conRewrite;

  enum BatchType {
    SIMPLE {
      @Override
      public Statement createStatement(Connection con) throws SQLException {
        return con.createStatement();
      }
    },
    PREPARED {
      @Override
      public Statement createStatement(Connection con) throws SQLException {
        return con.prepareStatement("INSERT INTO " + TABLE_NAME + "(id) VALUES (?)");
      }
    },
    PREPARED_WITH_GENERATED {
      @Override
      public Statement createStatement(Connection con) throws SQLException {
        return con.prepareStatement(
            "INSERT INTO " + TABLE_NAME + "(id) VALUES (?)", new String[]{"id"});
      }
    };

    public abstract Statement createStatement(Connection con) throws SQLException;

    public void addRow(Statement statement, String value) throws SQLException {
      switch (this) {
        case SIMPLE:
          statement.addBatch("INSERT INTO " + TABLE_NAME + "(id) VALUES ('" + value + "')");
          break;
        case PREPARED:
        case PREPARED_WITH_GENERATED:
          PreparedStatement ps = (PreparedStatement) statement;
          ps.setString(1, value);
          ps.addBatch();
          break;
      }
    }
  }

  private enum FailMode {
    SELECT_PARSE, SELECT_RUNTIME, DUP_KEY;

    public boolean supports(BatchType batchType) {
      return batchType == BatchType.SIMPLE ^ this == DUP_KEY;
    }

    public void injectFailure(Statement statement, BatchType batchType) throws SQLException {
      switch (this) {
        case SELECT_RUNTIME:
          statement.addBatch("select 0/count(*) where 1=2");
          break;
        case SELECT_PARSE:
          statement.addBatch("seeeeleeeect 1");
          break;
        case DUP_KEY:
          batchType.addRow(statement, EXISTING_KEY);
          break;
        default:
          throw new IllegalArgumentException("Unexpected value " + this);
      }
    }
  }

  private enum FailPosition {
    FIRST_ROW, SECOND_ROW, MIDDLE, ALMOST_LAST_ROW, LAST_ROW
  }

  @BeforeAll
  static void setUpClass() throws Exception {
    conNoRewrite = openConnection(false);
    conRewrite = openConnection(true);
    TestUtil.createUnloggedTable(
        conNoRewrite, TABLE_NAME, "id varchar(512) primary key, data varchar(512)");
    try (Statement stmt = conNoRewrite.createStatement()) {
      stmt.executeUpdate("INSERT INTO " + TABLE_NAME + "(id) VALUES ('" + EXISTING_KEY + "')");
    }
  }

  @AfterAll
  static void tearDownClass() throws SQLException {
    try {
      TestUtil.closeDB(conRewrite);
    } finally {
      try {
        if (conNoRewrite != null) {
          resetConnection(conNoRewrite);
          TestUtil.dropTable(conNoRewrite, TABLE_NAME);
        }
      } finally {
        TestUtil.closeDB(conNoRewrite);
      }
    }
  }

  private static Connection openConnection(boolean insertRewrite) throws SQLException {
    Properties props = new Properties();
    PGProperty.REWRITE_BATCHED_INSERTS.set(props, insertRewrite);
    // Disable statement caching so each test starts with a fresh, undescribed CachedQuery.
    PGProperty.PREPARED_STATEMENT_CACHE_QUERIES.set(props, 0);
    return TestUtil.openDB(props);
  }

  private static void resetConnection(@Nullable Connection con) throws SQLException {
    if (con != null && !con.getAutoCommit()) {
      con.rollback();
      con.setAutoCommit(true);
    }
  }

  private static Connection connectionFor(boolean insertRewrite) {
    return insertRewrite ? conRewrite : conNoRewrite;
  }

  @BeforeEach
  void deleteInsertedRows() throws SQLException {
    try (Statement stmt = conNoRewrite.createStatement()) {
      stmt.executeUpdate("DELETE FROM " + TABLE_NAME + " WHERE id <> '" + EXISTING_KEY + "'");
    }
  }

  @AfterEach
  void resetConnections() throws SQLException {
    try {
      resetConnection(conNoRewrite);
    } finally {
      resetConnection(conRewrite);
    }
  }

  static Stream<Arguments> succeedingCases() {
    List<Arguments> cases = new ArrayList<>();
    for (BatchType batchType : BatchType.values()) {
      for (AutoCommit autoCommit : AutoCommit.values()) {
        cases.add(Arguments.of(batchType, autoCommit, false));
        if (batchType == BatchType.PREPARED) {
          cases.add(Arguments.of(batchType, autoCommit, true));
        }
      }
    }
    // Smoke cases: SIMPLE wraps single-row BatchedQuery (!hasRewrites path in BatchResultHandler),
    // and reWriteBatchedInserts=true is ignored for RETURNING queries.
    cases.add(Arguments.of(BatchType.SIMPLE, AutoCommit.YES, true));
    cases.add(Arguments.of(BatchType.PREPARED_WITH_GENERATED, AutoCommit.YES, true));
    return cases.stream();
  }

  static Stream<Arguments> failingCases() {
    List<Arguments> cases = new ArrayList<>();
    for (BatchType batchType : BatchType.values()) {
      for (FailMode failMode : FailMode.values()) {
        if (!failMode.supports(batchType)) {
          continue;
        }
        for (FailPosition failPosition : FailPosition.values()) {
          for (AutoCommit autoCommit : AutoCommit.values()) {
            cases.add(Arguments.of(batchType, autoCommit, failMode, failPosition, false));
            if (batchType == BatchType.PREPARED) {
              cases.add(Arguments.of(batchType, autoCommit, failMode, failPosition, true));
            }
          }
        }
      }
    }
    // Smoke cases: SIMPLE wraps single-row BatchedQuery (!hasRewrites path in BatchResultHandler),
    // and reWriteBatchedInserts=true is ignored for RETURNING queries.
    for (AutoCommit autoCommit : AutoCommit.values()) {
      cases.add(Arguments.of(
          BatchType.SIMPLE, autoCommit, FailMode.SELECT_RUNTIME, FailPosition.MIDDLE, true));
      cases.add(Arguments.of(
          BatchType.PREPARED_WITH_GENERATED, autoCommit, FailMode.DUP_KEY, FailPosition.MIDDLE,
          true));
    }
    return cases.stream();
  }

  @ParameterizedTest
  @MethodSource("succeedingCases")
  void batchInsertsAllRows(BatchType batchType, AutoCommit autoCommit, boolean insertRewrite)
      throws SQLException {
    Connection con = connectionFor(insertRewrite);
    con.setAutoCommit(autoCommit == AutoCommit.YES);

    int expectedInsertedRows = 1 + BATCH_SIZE;
    int[] batchResult;
    List<String> keys = new ArrayList<>();
    try (Statement statement = batchType.createStatement(con)) {
      batchType.addRow(statement, "key-1");
      for (int i = 0; i < BATCH_SIZE; i++) {
        batchType.addRow(statement, "key_" + i);
      }
      batchResult = statement.executeBatch();
      collectGeneratedKeys(statement, batchType, keys);
    }

    if (!con.getAutoCommit()) {
      con.commit();
    }

    int actualInsertedRows = countTableRows(con) - 1;
    assertAll(
        () -> assertEquals(
            expectedInsertedRows,
            batchResult.length,
            () -> "executeBatch() update count length, batchResult="
                + Arrays.toString(batchResult)),
        () -> assertEquals(
            expectedInsertedRows,
            countSucceededEntries(batchResult),
            () -> "executeBatch() succeeded entry count, batchResult="
                + Arrays.toString(batchResult)),
        () -> assertEquals(
            expectedInsertedRows,
            actualInsertedRows,
            () -> "inserted rows in " + TABLE_NAME + ", batchResult="
                + Arrays.toString(batchResult)),
        () -> assertGeneratedKeys(batchType, actualInsertedRows, keys, null));
  }

  @ParameterizedTest
  @MethodSource("failingCases")
  void failingBatchReportsUpdateCountsMatchingInsertedRows(BatchType batchType,
      AutoCommit autoCommit, FailMode failMode, FailPosition failPosition, boolean insertRewrite)
      throws SQLException {
    Connection con = connectionFor(insertRewrite);
    con.setAutoCommit(autoCommit == AutoCommit.YES);

    int expectedBatchLength = 2 + BATCH_SIZE;
    BatchUpdateException ex;
    List<String> keys = new ArrayList<>();
    try (Statement statement = batchType.createStatement(con)) {
      populateFailingBatch(statement, batchType, failMode, failPosition);
      ex = assertThrows(
          BatchUpdateException.class,
          statement::executeBatch,
          () -> "executeBatch() with " + failMode + " at " + failPosition);
      collectGeneratedKeys(statement, batchType, keys);
    }

    if (!con.getAutoCommit()) {
      con.commit();
    }

    int[] batchResult = ex.getUpdateCounts();
    int expectedInsertedRows = countSucceededEntries(batchResult);
    int actualInsertedRows = countTableRows(con) - 1;
    boolean expectFlushedRows = autoCommit == AutoCommit.YES
        && !(batchType == BatchType.PREPARED && insertRewrite)
        && (failPosition == FailPosition.MIDDLE
            || failPosition == FailPosition.ALMOST_LAST_ROW
            || failPosition == FailPosition.LAST_ROW);

    assertAll(
        () -> assertEquals(
            expectedBatchLength,
            batchResult.length,
            () -> "executeBatch() update count length for " + failMode + " at " + failPosition
                + ", batchResult=" + Arrays.toString(batchResult) + ", exception=" + ex),
        () -> assertEquals(
            expectedInsertedRows,
            actualInsertedRows,
            () -> "inserted rows in " + TABLE_NAME
                + " should match non-error update counts, batchResult="
                + Arrays.toString(batchResult) + ", exception=" + ex),
        () -> {
          if (expectFlushedRows) {
            assertTrue(
                actualInsertedRows > 0,
                () -> "deadlock-risk flush should commit rows before " + failPosition
                    + ", actualInsertedRows=" + actualInsertedRows + ", exception=" + ex);
          }
        },
        () -> assertGeneratedKeys(batchType, actualInsertedRows, keys, ex));
  }

  private static void populateFailingBatch(Statement statement, BatchType batchType,
      FailMode failMode, FailPosition failPosition) throws SQLException {
    if (failPosition == FailPosition.FIRST_ROW) {
      failMode.injectFailure(statement, batchType);
    }

    batchType.addRow(statement, "key-1");

    if (failPosition == FailPosition.SECOND_ROW) {
      failMode.injectFailure(statement, batchType);
    }

    for (int i = 0; i < BATCH_SIZE; i++) {
      batchType.addRow(statement, "key_" + i);
      if ((failPosition == FailPosition.ALMOST_LAST_ROW && i == ALMOST_LAST_ROW)
          || (failPosition == FailPosition.MIDDLE && i == MIDDLE_ROW)) {
        failMode.injectFailure(statement, batchType);
      }
    }

    if (failPosition == FailPosition.LAST_ROW) {
      failMode.injectFailure(statement, batchType);
    }
  }

  private static void collectGeneratedKeys(Statement statement, BatchType batchType,
      List<String> keys) throws SQLException {
    if (batchType != BatchType.PREPARED_WITH_GENERATED) {
      return;
    }
    try (ResultSet rs = statement.getGeneratedKeys()) {
      while (rs.next()) {
        keys.add(rs.getString(1));
      }
    }
  }

  private static int countSucceededEntries(int[] batchResult) {
    int succeeded = 0;
    for (int count : batchResult) {
      if (count != Statement.EXECUTE_FAILED) {
        succeeded++;
      }
    }
    return succeeded;
  }

  private static void assertGeneratedKeys(BatchType batchType, int actualInsertedRows,
      List<String> keys, @Nullable BatchUpdateException ex) {
    if (batchType != BatchType.PREPARED_WITH_GENERATED) {
      return;
    }
    String exceptionSuffix = ex == null ? "" : ", exception=" + ex;
    Set<String> uniqueKeys = new HashSet<>(keys);
    assertAll(
        "generated keys",
        () -> assertEquals(
            keys.size(),
            uniqueKeys.size(),
            () -> "unique generated keys count for " + keys + exceptionSuffix),
        () -> assertEquals(
            actualInsertedRows,
            keys.size(),
            () -> "generated keys count for " + keys + exceptionSuffix));
  }

  private static int countTableRows(Connection con) throws SQLException {
    try (Statement stmt = con.createStatement();
         ResultSet rs = stmt.executeQuery("SELECT count(*) FROM " + TABLE_NAME)) {
      assertTrue(rs.next(), "count(*) must return 1 row");
      return rs.getInt(1);
    }
  }
}
