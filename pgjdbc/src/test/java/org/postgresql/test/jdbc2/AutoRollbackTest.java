/*
 * Copyright (c) 2004, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.test.jdbc2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.postgresql.PGConnection;
import org.postgresql.PGProperty;
import org.postgresql.core.BaseConnection;
import org.postgresql.core.ServerVersion;
import org.postgresql.core.TransactionState;
import org.postgresql.jdbc.AutoSave;
import org.postgresql.jdbc.PgConnection;
import org.postgresql.jdbc.PreferQueryMode;
import org.postgresql.test.TestUtil;
import org.postgresql.util.PSQLState;
import org.postgresql.util.internal.Throwables;

import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Verifies automatic savepoint rollback and prepared-statement cache invalidation across
 * transaction errors, {@code DEALLOCATE ALL}, {@code DISCARD ALL}, and {@code ALTER TABLE}.
 * Two connections (one per {@code cleanupSavepoints} setting) are reused and reset between cases,
 * so tests in this class execute sequentially on one shared table.
 */
@Execution(ExecutionMode.SAME_THREAD)
public class AutoRollbackTest {
  private static final AtomicInteger COMMIT_COUNTER = new AtomicInteger();
  // Index 0: cleanupSavepoints=false, index 1: cleanupSavepoints=true.
  private static final @Nullable Connection[] CONNECTIONS = new Connection[2];
  private static PreferQueryMode preferQueryMode = PreferQueryMode.EXTENDED;
  private static boolean haveMinimumV83;
  private static boolean haveMinimumV91;
  private static boolean tableDirty;

  private enum FailMode {
    /**
     * Executes {@code select 1/0}, aborting an active transaction unless {@code autosave=always}.
     */
    SELECT,
    /**
     * Executes {@code alter table rollbacktest add q int}, making a cached {@code SELECT *} plan
     * fail unless {@code flushCacheOnDdl} or {@code autosave} handles the invalidation.
     */
    ALTER,
    /**
     * Executes {@code DEALLOCATE ALL}, invalidating server-prepared statements.
     */
    DEALLOCATE,
    /**
     * Executes {@code DISCARD ALL} (valid only with {@code autoCommit=true}), invalidating
     * server-prepared statements.
     */
    DISCARD,
    /**
     * Executes {@code insert ... values (1/0, 'test')} in a batch, aborting an active transaction
     * unless {@code autosave=always}.
     */
    INSERT_BATCH,
  }

  private enum ReturnColumns {
    EXACT("a, str"),
    STAR("*");

    final String cols;

    ReturnColumns(String cols) {
      this.cols = cols;
    }
  }

  private enum TestStatement {
    SELECT("select ${cols} from rollbacktest", 0),
    WITH_INSERT_SELECT(
        "with x as (insert into rollbacktest(a, str) values(43, 'abc') returning ${cols})"
            + "select * from x", 1);

    private final String sql;
    final int rowsInserted;

    TestStatement(String sql, int rowsInserted) {
      this.sql = sql;
      this.rowsInserted = rowsInserted;
    }

    String getSql(ReturnColumns cols) {
      return sql.replace("${cols}", cols.cols);
    }
  }

  private static final EnumSet<FailMode> DEALLOCATES =
      EnumSet.of(FailMode.DEALLOCATE, FailMode.DISCARD);

  private static final EnumSet<FailMode> TRANS_KILLERS =
      EnumSet.of(FailMode.SELECT, FailMode.INSERT_BATCH);

  private static final class ConnectionLease implements AutoCloseable {
    private final boolean cleanupSavepoints;
    final Connection con;
    private boolean dropAddedColumn;
    private final boolean deleteRows;

    ConnectionLease(boolean cleanupSavepoints, Connection con, boolean deleteRows) {
      this.cleanupSavepoints = cleanupSavepoints;
      this.con = con;
      this.deleteRows = deleteRows;
    }

    void markColumnAdded() {
      this.dropAddedColumn = true;
    }

    @Override
    public void close() throws SQLException {
      resetAfterTest(cleanupSavepoints, con, dropAddedColumn, deleteRows);
    }
  }

  @BeforeAll
  static void setUpClass() throws Exception {
    tableDirty = false;
    Connection con = openPooledConnection(false);
    CONNECTIONS[0] = con;
    preferQueryMode = con.unwrap(PGConnection.class).getPreferQueryMode();
    haveMinimumV83 = TestUtil.haveMinimumServerVersion(con, ServerVersion.v8_3);
    haveMinimumV91 = TestUtil.haveMinimumServerVersion(con, ServerVersion.v9_1);
    TestUtil.createUnloggedTable(con, "rollbacktest", "a int, str text");
  }

  @AfterAll
  static void tearDownClass() throws Exception {
    SQLException firstError = null;
    Connection dropCon = CONNECTIONS[0];
    try {
      if (dropCon != null && !dropCon.isClosed()) {
        if (!dropCon.getAutoCommit()) {
          dropCon.rollback();
          dropCon.setAutoCommit(true);
        }
        TestUtil.dropTable(dropCon, "rollbacktest");
      } else {
        try (Connection fresh = TestUtil.openDB()) {
          TestUtil.dropTable(fresh, "rollbacktest");
        }
      }
    } catch (SQLException e) {
      firstError = e;
    }
    for (int i = 0; i < CONNECTIONS.length; i++) {
      Connection con = CONNECTIONS[i];
      CONNECTIONS[i] = null;
      if (con != null) {
        try {
          TestUtil.closeDB(con);
        } catch (SQLException e) {
          if (firstError == null) {
            firstError = e;
          } else {
            Throwables.addSuppressed(firstError, e);
          }
        }
      }
    }
    if (firstError != null) {
      throw firstError;
    }
  }

  private static Connection openPooledConnection(boolean cleanupSavepoints) throws SQLException {
    Properties props = new Properties();
    PGProperty.CLEANUP_SAVEPOINTS.set(props, Boolean.toString(cleanupSavepoints));
    PGProperty.PREPARE_THRESHOLD.set(props, 1);
    return TestUtil.openDB(props);
  }

  private static ConnectionLease acquireConnection(AutoSave autoSave, boolean cleanupSavepoints,
      boolean autoCommit, boolean flushCache, boolean deleteRows) throws SQLException {
    int slot = cleanupSavepoints ? 1 : 0;
    Connection con = CONNECTIONS[slot];
    if (con == null || con.isClosed()) {
      con = openPooledConnection(cleanupSavepoints);
      CONNECTIONS[slot] = con;
    }
    if (tableDirty) {
      if (!con.getAutoCommit()) {
        con.rollback();
        con.setAutoCommit(true);
      }
      BaseConnection base = con.unwrap(BaseConnection.class);
      base.setFlushCacheOnDeallocate(true);
      base.getQueryExecutor().setFlushCacheOnDdl(true);
      TestUtil.createUnloggedTable(con, "rollbacktest", "a int, str text");
      if (haveMinimumV83) {
        try (Statement st = con.createStatement()) {
          st.execute("DEALLOCATE ALL");
        }
      }
      tableDirty = false;
    }
    con.setAutoCommit(autoCommit);
    PGConnection pgConnection = con.unwrap(PGConnection.class);
    pgConnection.setAutosave(autoSave);
    BaseConnection baseConnection = con.unwrap(BaseConnection.class);
    baseConnection.setFlushCacheOnDeallocate(flushCache);
    // Tie flushCacheOnDdl to the same flag so FailMode.ALTER covers both transparent
    // re-prepare (true) and the legacy cached-plan failure path (false).
    baseConnection.getQueryExecutor().setFlushCacheOnDdl(flushCache);
    return new ConnectionLease(cleanupSavepoints, con, deleteRows);
  }

  private static void resetAfterTest(boolean cleanupSavepoints, Connection con,
      boolean dropAddedColumn, boolean deleteRows) throws SQLException {
    int slot = cleanupSavepoints ? 1 : 0;
    if (con.isClosed()) {
      CONNECTIONS[slot] = null;
      tableDirty = true;
      return;
    }
    try {
      if (!con.getAutoCommit()) {
        con.rollback();
        con.setAutoCommit(true);
      }
      BaseConnection baseConnection = con.unwrap(BaseConnection.class);
      baseConnection.setFlushCacheOnDeallocate(true);
      baseConnection.getQueryExecutor().setFlushCacheOnDdl(true);
      StringBuilder cleanupSql = new StringBuilder();
      if (dropAddedColumn) {
        cleanupSql.append("alter table rollbacktest drop column q;");
      }
      if (deleteRows) {
        cleanupSql.append("delete from rollbacktest;");
      }
      if (haveMinimumV83) {
        cleanupSql.append("DEALLOCATE ALL;");
      }
      if (cleanupSql.length() > 0) {
        try (Statement st = con.createStatement()) {
          st.execute(cleanupSql.toString());
        }
      }
    } catch (SQLException e) {
      CONNECTIONS[slot] = null;
      tableDirty = true;
      Throwables.closeAfterFailure(con, e);
      throw e;
    }
  }

  private static boolean[] cleanupOptionsFor(AutoSave autoSave, boolean hasOpenTransaction) {
    if (autoSave == AutoSave.NEVER || !hasOpenTransaction) {
      return new boolean[]{false};
    }
    return new boolean[]{false, true};
  }

  private static boolean[] flushOptionsFor(FailMode failMode) {
    if (DEALLOCATES.contains(failMode) || failMode == FailMode.ALTER) {
      return new boolean[]{true, false};
    }
    return new boolean[]{true};
  }

  private static void assumeFailModeSupported(FailMode failMode) {
    if (failMode == FailMode.DEALLOCATE) {
      assumeTrue(haveMinimumV83, "DEALLOCATE ALL requires PostgreSQL 8.3+");
    } else if (failMode == FailMode.DISCARD) {
      assumeTrue(haveMinimumV83, "DISCARD ALL requires PostgreSQL 8.3+");
    } else if (failMode == FailMode.ALTER) {
      assumeTrue(haveMinimumV83, "Plan invalidation on table redefinition requires PostgreSQL 8.3+");
    }
  }

  private static void assumeStatementSupported(TestStatement testSql) {
    if (testSql == TestStatement.WITH_INSERT_SELECT) {
      assumeTrue(haveMinimumV91, "Data-modifying CTE requires PostgreSQL 9.1+");
    }
  }

  private static void assumeExtendedForUnflushedCache(boolean flushCache) {
    if (!flushCache) {
      assumeTrue(preferQueryMode != PreferQueryMode.SIMPLE,
          "Simple query mode does not use server-prepared statements");
    }
  }

  private static void executeFailure(ConnectionLease lease, Statement statement, FailMode failMode,
      boolean autoCommit) throws SQLException {
    switch (failMode) {
      case SELECT: {
        SQLException e = assertThrows(SQLException.class,
            () -> statement.execute("select 1/0"),
            "select 1/0");
        assertSqlState(PSQLState.DIVISION_BY_ZERO, e, "select 1/0");
        break;
      }
      case DEALLOCATE:
        statement.executeUpdate("DEALLOCATE ALL");
        break;
      case DISCARD:
        statement.executeUpdate("DISCARD ALL");
        break;
      case ALTER:
        statement.executeUpdate("alter table rollbacktest add q int");
        if (autoCommit) {
          lease.markColumnAdded();
        }
        break;
      case INSERT_BATCH: {
        statement.addBatch("insert into rollbacktest(a, str) values (1/0, 'test')");
        SQLException e = assertThrows(SQLException.class,
            statement::executeBatch,
            "insert batch with 1/0");
        assertSqlState(PSQLState.DIVISION_BY_ZERO, e, "insert batch with 1/0");
        break;
      }
      default:
        throw new IllegalArgumentException("Unsupported failMode: " + failMode);
    }
  }

  private static void assertTransactionStateAfterFailure(Connection con, AutoSave autoSave,
      boolean autoCommit, FailMode failMode) throws SQLException {
    TransactionState expected;
    if (autoCommit) {
      expected = TransactionState.IDLE;
    } else if (TRANS_KILLERS.contains(failMode) && autoSave != AutoSave.ALWAYS) {
      expected = TransactionState.FAILED;
    } else {
      expected = TransactionState.OPEN;
    }
    PgConnection pgConnection = con.unwrap(PgConnection.class);
    assertEquals(expected, pgConnection.getTransactionState(),
        () -> "transaction state after " + failMode + " with autoSave=" + autoSave
            + ", autoCommit=" + autoCommit);
  }

  private static void assertRows(Connection con, int expectedRows) throws SQLException {
    assertRows(con, expectedRows, "row count in rollbacktest");
  }

  private static void assertRows(Connection con, int expectedRows, String message)
      throws SQLException {
    try (Statement st = con.createStatement();
        ResultSet rs = st.executeQuery("select count(*) from rollbacktest")) {
      assertTrue(rs.next(), "count(*) result row");
      assertEquals(expectedRows, rs.getInt(1), message);
    }
  }

  private static void assertSqlState(PSQLState expected, SQLException actual, String context) {
    assertEquals(expected.getState(), actual.getSQLState(),
        () -> context + ": " + actual);
  }

  private static void doCommit(Connection con, boolean autoCommit) throws SQLException {
    PgConnection pgCon = con.unwrap(PgConnection.class);
    // commit() is a no-op while TransactionState is IDLE, so start a transaction with a
    // pending change first to force COMMIT to execute on the server.
    if (con.getAutoCommit() || pgCon.getTransactionState() == TransactionState.IDLE) {
      if (con.getAutoCommit()) {
        con.setAutoCommit(false);
      }
      // A distinct literal per call keeps extendedCacheEverything from reusing a deallocated
      // statement, so only COMMIT can fail with "prepared statement does not exist".
      try (Statement st = con.createStatement()) {
        st.executeUpdate("insert into rollbacktest(a, str) values (42, 'commit_"
            + COMMIT_COUNTER.getAndIncrement() + "')");
      }
    }
    con.commit();
    con.setAutoCommit(autoCommit);
  }

  static Stream<Arguments> isValidCases() {
    List<Arguments> cases = new ArrayList<>();
    for (FailMode failMode : FailMode.values()) {
      if (failMode == FailMode.ALTER) {
        continue;
      }
      for (boolean autoCommit : new boolean[]{true, false}) {
        if (failMode == FailMode.DISCARD && !autoCommit) {
          continue;
        }
        for (AutoSave autoSave : AutoSave.values()) {
          for (boolean cleanupSavepoints : cleanupOptionsFor(autoSave, !autoCommit)) {
            for (boolean flushCache : flushOptionsFor(failMode)) {
              cases.add(Arguments.of(autoSave, cleanupSavepoints, autoCommit, failMode, flushCache));
            }
          }
        }
      }
    }
    return cases.stream();
  }

  @ParameterizedTest
  @MethodSource("isValidCases")
  void isValidReturnsTrueAfterFailure(AutoSave autoSave, boolean cleanupSavepoints,
      boolean autoCommit, FailMode failMode, boolean flushCache) throws SQLException {
    assumeFailModeSupported(failMode);
    assumeExtendedForUnflushedCache(flushCache);

    try (ConnectionLease lease = acquireConnection(autoSave, cleanupSavepoints, autoCommit,
        flushCache, autoCommit)) {
      Connection con = lease.con;
      assertTrue(con.isValid(4), "initial isValid(4)");
      try (Statement statement = con.createStatement();
          PreparedStatement ps = con.prepareStatement(TestStatement.SELECT.getSql(ReturnColumns.STAR))) {
        statement.executeUpdate("insert into rollbacktest(a, str) values (0, 'test')");
        ps.executeQuery().close();
        executeFailure(lease, statement, failMode, autoCommit);
        assertTransactionStateAfterFailure(con, autoSave, autoCommit, failMode);
      }
      assertTrue(con.isValid(4), "isValid(4) after " + failMode);
    }
  }

  static Stream<Arguments> commitPersistsRowsCases() {
    List<Arguments> cases = new ArrayList<>();
    for (FailMode failMode : FailMode.values()) {
      if (failMode == FailMode.ALTER) {
        continue;
      }
      for (boolean autoCommit : new boolean[]{true, false}) {
        if (failMode == FailMode.DISCARD && !autoCommit) {
          continue;
        }
        for (AutoSave autoSave : AutoSave.values()) {
          if (!autoCommit && TRANS_KILLERS.contains(failMode) && autoSave != AutoSave.ALWAYS) {
            continue;
          }
          // doCommit() opens a transaction even when autoCommit=true, so the driver can create
          // savepoints in both modes.
          for (boolean cleanupSavepoints : cleanupOptionsFor(autoSave, true)) {
            cases.add(Arguments.of(autoSave, cleanupSavepoints, autoCommit, failMode));
          }
        }
      }
    }
    return cases.stream();
  }

  @ParameterizedTest
  @MethodSource("commitPersistsRowsCases")
  void commitPersistsRowsAfterFailure(AutoSave autoSave, boolean cleanupSavepoints,
      boolean autoCommit, FailMode failMode) throws SQLException {
    assumeFailModeSupported(failMode);

    try (ConnectionLease lease = acquireConnection(autoSave, cleanupSavepoints, autoCommit,
        true, true)) {
      Connection con = lease.con;
      doCommit(con, autoCommit);
      try (Statement statement = con.createStatement();
          PreparedStatement ps = con.prepareStatement(TestStatement.SELECT.getSql(ReturnColumns.STAR))) {
        statement.executeUpdate("insert into rollbacktest(a, str) values (0, 'test')");
        ps.executeQuery().close();
        executeFailure(lease, statement, failMode, autoCommit);
        assertTransactionStateAfterFailure(con, autoSave, autoCommit, failMode);
      }
      doCommit(con, autoCommit);
      assertRows(con, autoCommit ? 3 : 2);
    }
  }

  static Stream<Arguments> commitRollsBackAbortedTransactionCases() {
    List<Arguments> cases = new ArrayList<>();
    for (FailMode failMode : TRANS_KILLERS) {
      for (AutoSave autoSave : new AutoSave[]{AutoSave.NEVER, AutoSave.CONSERVATIVE}) {
        for (boolean cleanupSavepoints : cleanupOptionsFor(autoSave, true)) {
          cases.add(Arguments.of(autoSave, cleanupSavepoints, failMode));
        }
      }
    }
    return cases.stream();
  }

  @ParameterizedTest
  @MethodSource("commitRollsBackAbortedTransactionCases")
  void commitRollsBackAbortedTransaction(AutoSave autoSave, boolean cleanupSavepoints,
      FailMode failMode) throws SQLException {
    try (ConnectionLease lease = acquireConnection(autoSave, cleanupSavepoints, false, true, true)) {
      Connection con = lease.con;
      doCommit(con, false);
      try (Statement statement = con.createStatement();
          PreparedStatement ps = con.prepareStatement(TestStatement.SELECT.getSql(ReturnColumns.STAR))) {
        statement.executeUpdate("insert into rollbacktest(a, str) values (0, 'test')");
        ps.executeQuery().close();
        executeFailure(lease, statement, failMode, false);
        assertTransactionStateAfterFailure(con, autoSave, false, failMode);
      }
      doCommit(con, false);
      assertRows(con, 1,
          "row count after commit on aborted transaction; PostgreSQL rolls back the pending row"
              + " and pgjdbc does not report the silent rollback");
    }
  }

  static Stream<Arguments> commitRollsBackAfterDeallocateCases() {
    List<Arguments> cases = new ArrayList<>();
    for (FailMode failMode : DEALLOCATES) {
      for (boolean autoCommit : new boolean[]{true, false}) {
        if (failMode == FailMode.DISCARD && !autoCommit) {
          continue;
        }
        for (AutoSave autoSave : new AutoSave[]{AutoSave.ALWAYS, AutoSave.CONSERVATIVE}) {
          for (boolean cleanupSavepoints : cleanupOptionsFor(autoSave, true)) {
            cases.add(Arguments.of(autoSave, cleanupSavepoints, autoCommit, failMode));
          }
        }
      }
    }
    return cases.stream();
  }

  @ParameterizedTest
  @MethodSource("commitRollsBackAfterDeallocateCases")
  void commitRollsBackAfterDeallocateWithoutCacheFlush(AutoSave autoSave,
      boolean cleanupSavepoints, boolean autoCommit, FailMode failMode) throws SQLException {
    assumeFailModeSupported(failMode);
    assumeExtendedForUnflushedCache(false);

    try (ConnectionLease lease = acquireConnection(autoSave, cleanupSavepoints, autoCommit,
        false, true)) {
      Connection con = lease.con;
      doCommit(con, autoCommit);
      try (Statement statement = con.createStatement();
          PreparedStatement ps = con.prepareStatement(TestStatement.SELECT.getSql(ReturnColumns.STAR))) {
        statement.executeUpdate("insert into rollbacktest(a, str) values (0, 'test')");
        ps.executeQuery().close();
        executeFailure(lease, statement, failMode, autoCommit);
        assertTransactionStateAfterFailure(con, autoSave, autoCommit, failMode);
      }
      doCommit(con, autoCommit);
      assertRows(con, autoCommit ? 2 : 1,
          "row count after commit retry; current driver retries COMMIT in the transaction aborted"
              + " by INVALID_SQL_STATEMENT_NAME, so PostgreSQL rolls back the pending row");
    }
  }

  static Stream<Arguments> commitDeallocateFailureCases() {
    return Stream.of(
        Arguments.of(true, FailMode.DEALLOCATE),
        Arguments.of(false, FailMode.DEALLOCATE),
        Arguments.of(true, FailMode.DISCARD)
    );
  }

  @ParameterizedTest
  @MethodSource("commitDeallocateFailureCases")
  void commitFailsAfterDeallocateWithoutCacheFlush(boolean autoCommit, FailMode failMode)
      throws SQLException {
    assumeFailModeSupported(failMode);
    assumeExtendedForUnflushedCache(false);

    try (ConnectionLease lease = acquireConnection(AutoSave.NEVER, false, autoCommit, false, true)) {
      Connection con = lease.con;
      doCommit(con, autoCommit);
      try (Statement statement = con.createStatement();
          PreparedStatement ps = con.prepareStatement(TestStatement.SELECT.getSql(ReturnColumns.STAR))) {
        statement.executeUpdate("insert into rollbacktest(a, str) values (0, 'test')");
        ps.executeQuery().close();
        executeFailure(lease, statement, failMode, autoCommit);
        assertTransactionStateAfterFailure(con, AutoSave.NEVER, autoCommit, failMode);
      }
      SQLException e = assertThrows(SQLException.class,
          () -> doCommit(con, autoCommit),
          "commit after " + failMode + " with flushCacheOnDeallocate=false and autosave=NEVER");
      assertSqlState(PSQLState.INVALID_SQL_STATEMENT_NAME, e, "commit after " + failMode);
    }
  }

  static Stream<Arguments> preparedStatementSuccessCases() {
    List<Arguments> cases = new ArrayList<>();
    for (FailMode failMode : FailMode.values()) {
      for (boolean autoCommit : new boolean[]{true, false}) {
        if (failMode == FailMode.DISCARD && !autoCommit) {
          continue;
        }
        for (AutoSave autoSave : AutoSave.values()) {
          if (!autoCommit && TRANS_KILLERS.contains(failMode) && autoSave != AutoSave.ALWAYS) {
            continue;
          }
          for (boolean cleanupSavepoints : cleanupOptionsFor(autoSave, !autoCommit)) {
            for (boolean flushCache : flushOptionsFor(failMode)) {
              if (!autoCommit && autoSave == AutoSave.NEVER && !flushCache
                  && DEALLOCATES.contains(failMode)) {
                continue;
              }
              ReturnColumns[] colVariants = (failMode == FailMode.ALTER && !flushCache)
                  ? ReturnColumns.values()
                  : new ReturnColumns[]{ReturnColumns.STAR};
              for (ReturnColumns cols : colVariants) {
                if (!autoCommit && autoSave == AutoSave.NEVER && !flushCache
                    && failMode == FailMode.ALTER && cols == ReturnColumns.STAR) {
                  continue;
                }
                for (TestStatement testSql : TestStatement.values()) {
                  cases.add(Arguments.of(autoSave, cleanupSavepoints, autoCommit, failMode,
                      flushCache, testSql, cols));
                }
              }
            }
          }
        }
      }
    }
    return cases.stream();
  }

  @ParameterizedTest
  @MethodSource("preparedStatementSuccessCases")
  void preparedStatementSucceedsAfterFailure(AutoSave autoSave, boolean cleanupSavepoints,
      boolean autoCommit, FailMode failMode, boolean flushCache, TestStatement testSql,
      ReturnColumns cols) throws SQLException {
    assumeFailModeSupported(failMode);
    assumeStatementSupported(testSql);
    assumeExtendedForUnflushedCache(flushCache);

    try (ConnectionLease lease = acquireConnection(autoSave, cleanupSavepoints, autoCommit,
        flushCache, autoCommit)) {
      Connection con = lease.con;
      assertRows(con, 0);
      int rowsExpected = 0;
      try (Statement statement = con.createStatement();
          PreparedStatement ps = con.prepareStatement(testSql.getSql(cols))) {
        statement.executeUpdate("insert into rollbacktest(a, str) values (0, 'test')");
        rowsExpected += 1;
        ps.executeQuery().close();
        rowsExpected += testSql.rowsInserted;

        executeFailure(lease, statement, failMode, autoCommit);
        assertTransactionStateAfterFailure(con, autoSave, autoCommit, failMode);

        ps.executeQuery().close();
        rowsExpected += testSql.rowsInserted;
      }
      assertRows(con, rowsExpected);
    }
  }

  static Stream<Arguments> abortedTransactionCases() {
    List<Arguments> cases = new ArrayList<>();
    for (FailMode failMode : TRANS_KILLERS) {
      for (AutoSave autoSave : new AutoSave[]{AutoSave.NEVER, AutoSave.CONSERVATIVE}) {
        for (boolean cleanupSavepoints : cleanupOptionsFor(autoSave, true)) {
          for (TestStatement testSql : TestStatement.values()) {
            cases.add(Arguments.of(autoSave, cleanupSavepoints, failMode, testSql));
          }
        }
      }
    }
    return cases.stream();
  }

  @ParameterizedTest
  @MethodSource("abortedTransactionCases")
  void preparedStatementFailsInAbortedTransaction(AutoSave autoSave, boolean cleanupSavepoints,
      FailMode failMode, TestStatement testSql) throws SQLException {
    assumeStatementSupported(testSql);

    try (ConnectionLease lease = acquireConnection(autoSave, cleanupSavepoints, false, true,
        false)) {
      Connection con = lease.con;
      assertRows(con, 0);
      try (Statement statement = con.createStatement();
          PreparedStatement ps = con.prepareStatement(testSql.getSql(ReturnColumns.STAR))) {
        statement.executeUpdate("insert into rollbacktest(a, str) values (0, 'test')");
        ps.executeQuery().close();

        executeFailure(lease, statement, failMode, false);
        assertTransactionStateAfterFailure(con, autoSave, false, failMode);

        SQLException e = assertThrows(SQLException.class,
            () -> ps.executeQuery().close(),
            "re-executing prepared statement after " + failMode + " with autosave=" + autoSave);
        assertSqlState(PSQLState.IN_FAILED_SQL_TRANSACTION, e,
            "re-executing prepared statement in aborted transaction");
      }
    }
  }

  static Stream<Arguments> testStatements() {
    return Stream.of(TestStatement.values()).map(Arguments::of);
  }

  @ParameterizedTest
  @MethodSource("testStatements")
  void preparedStatementFailsAfterDeallocateWithoutCacheFlush(TestStatement testSql)
      throws SQLException {
    assumeFailModeSupported(FailMode.DEALLOCATE);
    assumeStatementSupported(testSql);
    assumeExtendedForUnflushedCache(false);

    try (ConnectionLease lease = acquireConnection(AutoSave.NEVER, false, false, false, false)) {
      Connection con = lease.con;
      assertRows(con, 0);
      int rowsExpected = 1 + testSql.rowsInserted;
      try (Statement statement = con.createStatement();
          PreparedStatement ps = con.prepareStatement(testSql.getSql(ReturnColumns.STAR))) {
        statement.executeUpdate("insert into rollbacktest(a, str) values (0, 'test')");
        ps.executeQuery().close();

        executeFailure(lease, statement, FailMode.DEALLOCATE, false);
        assertTransactionStateAfterFailure(con, AutoSave.NEVER, false, FailMode.DEALLOCATE);

        SQLException reexecError = assertThrows(SQLException.class,
            () -> ps.executeQuery().close(),
            "re-executing " + testSql + " after DEALLOCATE ALL without cache flush");
        assertSqlState(PSQLState.INVALID_SQL_STATEMENT_NAME, reexecError,
            "re-executing " + testSql + " after DEALLOCATE ALL");
      }
      SQLException subsequentError = assertThrows(SQLException.class,
          () -> assertRows(con, rowsExpected),
          "querying after DEALLOCATE ALL aborted transaction");
      assertSqlState(PSQLState.IN_FAILED_SQL_TRANSACTION, subsequentError,
          "subsequent query after DEALLOCATE ALL failure");
    }
  }

  @ParameterizedTest
  @MethodSource("testStatements")
  void preparedStatementFailsAfterAlterWithoutCacheFlush(TestStatement testSql)
      throws SQLException {
    assumeFailModeSupported(FailMode.ALTER);
    assumeStatementSupported(testSql);
    assumeExtendedForUnflushedCache(false);

    try (ConnectionLease lease = acquireConnection(AutoSave.NEVER, false, false, false, false)) {
      Connection con = lease.con;
      assertRows(con, 0);
      int rowsExpected = 1 + testSql.rowsInserted;
      try (Statement statement = con.createStatement();
          PreparedStatement ps = con.prepareStatement(testSql.getSql(ReturnColumns.STAR))) {
        statement.executeUpdate("insert into rollbacktest(a, str) values (0, 'test')");
        ps.executeQuery().close();

        executeFailure(lease, statement, FailMode.ALTER, false);
        assertTransactionStateAfterFailure(con, AutoSave.NEVER, false, FailMode.ALTER);

        SQLException reexecError = assertThrows(SQLException.class,
            () -> ps.executeQuery().close(),
            "re-executing " + testSql + " with STAR after ALTER TABLE without flushCacheOnDdl");
        assertSqlState(PSQLState.NOT_IMPLEMENTED, reexecError,
            "re-executing " + testSql + " with STAR after ALTER TABLE");
      }
      SQLException subsequentError = assertThrows(SQLException.class,
          () -> assertRows(con, rowsExpected),
          "querying after cached plan failure aborted transaction");
      assertSqlState(PSQLState.IN_FAILED_SQL_TRANSACTION, subsequentError,
          "subsequent query after ALTER TABLE cached plan failure");
    }
  }
}
