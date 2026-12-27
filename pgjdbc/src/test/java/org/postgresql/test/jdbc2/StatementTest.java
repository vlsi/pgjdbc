/*
 * Copyright (c) 2004, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.test.jdbc2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.postgresql.PGProperty;
import org.postgresql.core.ServerVersion;
import org.postgresql.jdbc.PgStatement;
import org.postgresql.test.TestUtil;
import org.postgresql.test.util.StrangeProxyServer;
import org.postgresql.util.PSQLState;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Random;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

@Execution(ExecutionMode.CONCURRENT)
class StatementTest {
  private static final String TEST_LOCK_RESOURCE = "StatementTest.test_lock";

  private Connection con;

  @BeforeAll
  static void createTables() throws Exception {
    try (Connection con = TestUtil.openDB()) {
      TestUtil.createTable(con, "test_lock", "name text");
    }
  }

  @AfterAll
  static void dropTables() throws Exception {
    try (Connection con = TestUtil.openDB()) {
      TestUtil.dropTable(con, "test_lock");
    }
  }

  @BeforeEach
  void setUp() throws Exception {
    con = TestUtil.openDB();
  }

  @AfterEach
  void tearDown() throws Exception {
    con.close();
  }

  private void createTestStatementTable() throws SQLException {
    TestUtil.createTempTable(con, "test_statement", "i int");
  }

  private void createEscapeTestTable() throws SQLException {
    TestUtil.createTempTable(con, "escapetest",
        "ts timestamp, d date, t time, \")\" varchar(5), \"\"\"){a}'\" text ");
  }

  @Test
  void close() throws SQLException {
    Statement stmt = con.createStatement();
    stmt.close();

    try {
      stmt.getResultSet();
      fail("statements should not be re-used after close");
    } catch (SQLException ex) {
    }
  }

  @Test
  void resultSetClosed() throws SQLException {
    Statement stmt = con.createStatement();
    ResultSet rs = stmt.executeQuery("select 1");
    stmt.close();
    assertTrue(rs.isClosed());
  }

  /**
   * Closing a Statement twice is not an error.
   */
  @Test
  void doubleClose() throws SQLException {
    Statement stmt = con.createStatement();
    stmt.close();
    stmt.close();
  }

  @Test
  void multiExecute() throws SQLException {
    createTestStatementTable();
    Statement stmt = con.createStatement();
    assertTrue(stmt.execute("SELECT 1 as a; UPDATE test_statement SET i=1; SELECT 2 as b, 3 as c"));

    ResultSet rs = stmt.getResultSet();
    assertTrue(rs.next());
    assertEquals(1, rs.getInt(1));
    rs.close();

    assertFalse(stmt.getMoreResults());
    assertEquals(0, stmt.getUpdateCount());

    assertTrue(stmt.getMoreResults());
    rs = stmt.getResultSet();
    assertTrue(rs.next());
    assertEquals(2, rs.getInt(1));
    rs.close();

    assertFalse(stmt.getMoreResults());
    assertEquals(-1, stmt.getUpdateCount());
    stmt.close();
  }

  @Test
  void emptyQuery() throws SQLException {
    Statement stmt = con.createStatement();
    stmt.execute("");
    assertNull(stmt.getResultSet());
    assertFalse(stmt.getMoreResults());
  }

  @Test
  void updateCount() throws SQLException {
    createTestStatementTable();
    Statement stmt = con.createStatement();
    int count;

    count = stmt.executeUpdate("INSERT INTO test_statement VALUES (3)");
    assertEquals(1, count);
    count = stmt.executeUpdate("INSERT INTO test_statement VALUES (3)");
    assertEquals(1, count);

    count = stmt.executeUpdate("UPDATE test_statement SET i=4");
    assertEquals(2, count);

    count = stmt.executeUpdate("CREATE TEMP TABLE another_table (a int)");
    assertEquals(0, count);

    if (TestUtil.haveMinimumServerVersion(con, ServerVersion.v9_0)) {
      count = stmt.executeUpdate("CREATE TEMP TABLE yet_another_table AS SELECT x FROM generate_series(1,10) x");
      assertEquals(10, count);
    }
  }

  @Test
  void escapeProcessing() throws SQLException {
    createTestStatementTable();
    createEscapeTestTable();
    TestUtil.createTempTable(con, "comparisontest", "str1 varchar(5), str2 varchar(15)");
    TestUtil.execute(con, TestUtil.insertSQL("comparisontest", "str1,str2", "'_abcd','_found'"));
    TestUtil.execute(con, TestUtil.insertSQL("comparisontest", "str1,str2", "'%abcd','%found'"));
    Statement stmt = con.createStatement();
    int count;

    count = stmt.executeUpdate("insert into escapetest (ts) values ({ts '1900-01-01 00:00:00'})");
    assertEquals(1, count);

    count = stmt.executeUpdate("insert into escapetest (d) values ({d '1900-01-01'})");
    assertEquals(1, count);

    count = stmt.executeUpdate("insert into escapetest (t) values ({t '00:00:00'})");
    assertEquals(1, count);

    ResultSet rs = stmt.executeQuery("select {fn version()} as version");
    assertTrue(rs.next());

    // check nested and multiple escaped functions
    rs = stmt.executeQuery("select {fn version()} as version, {fn log({fn log(3.0)})} as log");
    assertTrue(rs.next());
    assertEquals(Math.log(Math.log(3)), rs.getDouble(2), 0.00001);

    stmt.executeUpdate("UPDATE escapetest SET \")\" = 'a', \"\"\"){a}'\" = 'b'");

    // check "difficult" values
    rs = stmt.executeQuery("select {fn concat(')',escapetest.\")\")} as concat"
        + ", {fn concat('{','}')} "
        + ", {fn concat('''','\"')} "
        + ", {fn concat(\"\"\"){a}'\", '''}''')} "
        + " FROM escapetest");
    assertTrue(rs.next());
    assertEquals(")a", rs.getString(1));
    assertEquals("{}", rs.getString(2));
    assertEquals("'\"", rs.getString(3));
    assertEquals("b'}'", rs.getString(4));

    count = stmt.executeUpdate("create temp table b (i int)");
    assertEquals(0, count);

    rs = stmt.executeQuery("select * from {oj test_statement a left outer join b on (a.i=b.i)} ");
    assertFalse(rs.next());
    // test escape character
    rs = stmt
        .executeQuery("select str2 from comparisontest where str1 like '|_abcd' {escape '|'} ");
    assertTrue(rs.next());
    assertEquals("_found", rs.getString(1));
    rs = stmt
        .executeQuery("select str2 from comparisontest where str1 like '|%abcd' {escape '|'} ");
    assertTrue(rs.next());
    assertEquals("%found", rs.getString(1));
  }

  @Test
  void preparedFunction() throws SQLException {
    PreparedStatement pstmt = con.prepareStatement("SELECT {fn concat('a', ?)}");
    pstmt.setInt(1, 5);
    ResultSet rs = pstmt.executeQuery();
    assertTrue(rs.next());
    assertEquals("a5", rs.getString(1));
  }

  @Test
  void dollarInComment() throws SQLException {
    PreparedStatement pstmt = con.prepareStatement("SELECT /* $ */ {fn curdate()}");
    ResultSet rs = pstmt.executeQuery();
    assertTrue(rs.next());
    assertNotNull(rs.getString(1), "{fn curdate()} should be not null");
  }

  @Test
  void dollarInCommentTwoComments() throws SQLException {
    PreparedStatement pstmt = con.prepareStatement("SELECT /* $ *//* $ */ {fn curdate()}");
    ResultSet rs = pstmt.executeQuery();
    assertTrue(rs.next());
    assertNotNull(rs.getString(1), "{fn curdate()} should be not null");
  }

  @Test
  void numericFunctions() throws SQLException {
    Statement stmt = con.createStatement();

    ResultSet rs = stmt.executeQuery("select {fn abs(-2.3)} as abs ");
    assertTrue(rs.next());
    assertEquals(2.3f, rs.getFloat(1), 0.00001);

    rs = stmt.executeQuery("select {fn acos(-0.6)} as acos ");
    assertTrue(rs.next());
    assertEquals(Math.acos(-0.6), rs.getDouble(1), 0.00001);

    rs = stmt.executeQuery("select {fn asin(-0.6)} as asin ");
    assertTrue(rs.next());
    assertEquals(Math.asin(-0.6), rs.getDouble(1), 0.00001);

    rs = stmt.executeQuery("select {fn atan(-0.6)} as atan ");
    assertTrue(rs.next());
    assertEquals(Math.atan(-0.6), rs.getDouble(1), 0.00001);

    rs = stmt.executeQuery("select {fn atan2(-2.3,7)} as atan2 ");
    assertTrue(rs.next());
    assertEquals(Math.atan2(-2.3, 7), rs.getDouble(1), 0.00001);

    rs = stmt.executeQuery("select {fn ceiling(-2.3)} as ceiling ");
    assertTrue(rs.next());
    assertEquals(-2, rs.getDouble(1), 0.00001);

    rs = stmt.executeQuery("select {fn cos(-2.3)} as cos, {fn cot(-2.3)} as cot ");
    assertTrue(rs.next());
    assertEquals(Math.cos(-2.3), rs.getDouble(1), 0.00001);
    assertEquals(1 / Math.tan(-2.3), rs.getDouble(2), 0.00001);

    rs = stmt.executeQuery("select {fn degrees({fn pi()})} as degrees ");
    assertTrue(rs.next());
    assertEquals(180, rs.getDouble(1), 0.00001);

    rs = stmt.executeQuery("select {fn exp(-2.3)}, {fn floor(-2.3)},"
        + " {fn log(2.3)},{fn log10(2.3)},{fn mod(3,2)}");
    assertTrue(rs.next());
    assertEquals(Math.exp(-2.3), rs.getDouble(1), 0.00001);
    assertEquals(-3, rs.getDouble(2), 0.00001);
    assertEquals(Math.log(2.3), rs.getDouble(3), 0.00001);
    assertEquals(Math.log(2.3) / Math.log(10), rs.getDouble(4), 0.00001);
    assertEquals(1, rs.getDouble(5), 0.00001);

    rs = stmt.executeQuery("select {fn pi()}, {fn power(7,-2.3)},"
        + " {fn radians(-180)},{fn round(3.1294,2)}");
    assertTrue(rs.next());
    assertEquals(Math.PI, rs.getDouble(1), 0.00001);
    assertEquals(Math.pow(7, -2.3), rs.getDouble(2), 0.00001);
    assertEquals(-Math.PI, rs.getDouble(3), 0.00001);
    assertEquals(3.13, rs.getDouble(4), 0.00001);

    rs = stmt.executeQuery("select {fn sign(-2.3)}, {fn sin(-2.3)},"
        + " {fn sqrt(2.3)},{fn tan(-2.3)},{fn truncate(3.1294,2)}");
    assertTrue(rs.next());
    assertEquals(-1, rs.getInt(1));
    assertEquals(Math.sin(-2.3), rs.getDouble(2), 0.00001);
    assertEquals(Math.sqrt(2.3), rs.getDouble(3), 0.00001);
    assertEquals(Math.tan(-2.3), rs.getDouble(4), 0.00001);
    assertEquals(3.12, rs.getDouble(5), 0.00001);
  }

  @Test
  void stringFunctions() throws SQLException {
    Statement stmt = con.createStatement();
    ResultSet rs = stmt.executeQuery(
        "select {fn ascii(' test')},{fn char(32)}"
        + ",{fn concat('ab','cd')}"
        + ",{fn lcase('aBcD')},{fn left('1234',2)},{fn length('123 ')}"
        + ",{fn locate('bc','abc')},{fn locate('bc','abc',3)}");
    assertTrue(rs.next());
    assertEquals(32, rs.getInt(1));
    assertEquals(" ", rs.getString(2));
    assertEquals("abcd", rs.getString(3));
    assertEquals("abcd", rs.getString(4));
    assertEquals("12", rs.getString(5));
    assertEquals(3, rs.getInt(6));
    assertEquals(2, rs.getInt(7));
    assertEquals(0, rs.getInt(8));

    rs = stmt.executeQuery(
        "SELECT {fn insert('abcdef',3,2,'xxxx')}"
        + ",{fn replace('abcdbc','bc','x')}");
    assertTrue(rs.next());
    assertEquals("abxxxxef", rs.getString(1));
    assertEquals("axdx", rs.getString(2));

    rs = stmt.executeQuery(
        "select {fn ltrim(' ab')},{fn repeat('ab',2)}"
        + ",{fn right('abcde',2)},{fn rtrim('ab ')}"
        + ",{fn space(3)},{fn substring('abcd',2,2)}"
        + ",{fn ucase('aBcD')}");
    assertTrue(rs.next());
    assertEquals("ab", rs.getString(1));
    assertEquals("abab", rs.getString(2));
    assertEquals("de", rs.getString(3));
    assertEquals("ab", rs.getString(4));
    assertEquals("   ", rs.getString(5));
    assertEquals("bc", rs.getString(6));
    assertEquals("ABCD", rs.getString(7));
  }

  @Test
  void rightWithNegativeOrCompoundLength() throws SQLException {
    Statement stmt = con.createStatement();
    ResultSet rs = stmt.executeQuery(
        "select {fn right('abcde',-1)}, {fn right('abcde',1+1)}, 'x\n-1 --'");
    assertTrue(rs.next());
    assertEquals("", rs.getString(1));
    assertEquals("de", rs.getString(2));
    assertEquals("x\n-1 --", rs.getString(3));
  }

  @Test
  void dateFuncWithParam() throws SQLException {
    // Prior to 8.0 there is not an interval + timestamp operator,
    // so timestampadd does not work.
    //

    PreparedStatement ps = con.prepareStatement(
        "SELECT {fn timestampadd(SQL_TSI_QUARTER, ? ,{fn now()})}, {fn timestampadd(SQL_TSI_MONTH, ?, {fn now()})} ");
    ps.setInt(1, 4);
    ps.setInt(2, 12);
    ResultSet rs = ps.executeQuery();
    assertTrue(rs.next());
    assertEquals(rs.getTimestamp(1), rs.getTimestamp(2));
  }

  @Test
  void dateFunctions() throws SQLException {
    Statement stmt = con.createStatement();
    ResultSet rs = stmt.executeQuery("select {fn curdate()},{fn curtime()}"
        + ",{fn dayname({fn now()})}, {fn dayofmonth({fn now()})}"
        + ",{fn dayofweek({ts '2005-01-17 12:00:00'})},{fn dayofyear({fn now()})}"
        + ",{fn hour({fn now()})},{fn minute({fn now()})}"
        + ",{fn month({fn now()})}"
        + ",{fn monthname({fn now()})},{fn quarter({fn now()})}"
        + ",{fn second({fn now()})},{fn week({fn now()})}"
        + ",{fn year({fn now()})} ");
    assertTrue(rs.next());
    // ensure sunday =>1 and monday =>2
    assertEquals(2, rs.getInt(5));

    // Prior to 8.0 there is not an interval + timestamp operator,
    // so timestampadd does not work.
    //

    // second
    rs = stmt.executeQuery(
        "select {fn timestampdiff(SQL_TSI_SECOND,{fn now()},{fn timestampadd(SQL_TSI_SECOND,3,{fn now()})})} ");
    assertTrue(rs.next());
    assertEquals(3, rs.getInt(1));
    // MINUTE
    rs = stmt.executeQuery(
        "select {fn timestampdiff(SQL_TSI_MINUTE,{fn now()},{fn timestampadd(SQL_TSI_MINUTE,3,{fn now()})})} ");
    assertTrue(rs.next());
    assertEquals(3, rs.getInt(1));
    // HOUR
    rs = stmt.executeQuery(
        "select {fn timestampdiff(SQL_tsi_HOUR,{fn now()},{fn timestampadd(SQL_TSI_HOUR,3,{fn now()})})} ");
    assertTrue(rs.next());
    assertEquals(3, rs.getInt(1));
    // day
    rs = stmt.executeQuery(
        "select {fn timestampdiff(SQL_TSI_DAY,{fn now()},{fn timestampadd(SQL_TSI_DAY,-3,{fn now()})})} ");
    assertTrue(rs.next());
    int res = rs.getInt(1);
    if (res != -3 && res != -2) {
      // set TimeZone='America/New_York';
      // select CAST(-3 || ' day' as interval);
      // interval
      //----------
      // -3 days
      //
      // select CAST(-3 || ' day' as interval)+now();
      //           ?column?
      //-------------------------------
      // 2018-03-08 07:59:13.586895-05
      //
      // select CAST(-3 || ' day' as interval)+now()-now();
      //     ?column?
      //-------------------
      // -2 days -23:00:00
      fail("CAST(-3 || ' day' as interval)+now()-now() is expected to return -3 or -2. Actual value is " + res);
    }
    // WEEK => extract week from interval is not supported by backend
    // rs = stmt.executeQuery("select {fn timestampdiff(SQL_TSI_WEEK,{fn now()},{fn
    // timestampadd(SQL_TSI_WEEK,3,{fn now()})})} ");
    // assertTrue(rs.next());
    // assertEquals(3,rs.getInt(1));
    // MONTH => backend assume there are 0 month in an interval of 92 days...
    // rs = stmt.executeQuery("select {fn timestampdiff(SQL_TSI_MONTH,{fn now()},{fn
    // timestampadd(SQL_TSI_MONTH,3,{fn now()})})} ");
    // assertTrue(rs.next());
    // assertEquals(3,rs.getInt(1));
    // QUARTER => backend assume there are 1 quarter even in 270 days...
    // rs = stmt.executeQuery("select {fn timestampdiff(SQL_TSI_QUARTER,{fn now()},{fn
    // timestampadd(SQL_TSI_QUARTER,3,{fn now()})})} ");
    // assertTrue(rs.next());
    // assertEquals(3,rs.getInt(1));
    // YEAR
    // rs = stmt.executeQuery("select {fn timestampdiff(SQL_TSI_YEAR,{fn now()},{fn
    // timestampadd(SQL_TSI_YEAR,3,{fn now()})})} ");
    // assertTrue(rs.next());
    // assertEquals(3,rs.getInt(1));
  }

  @Test
  void systemFunctions() throws SQLException {
    Statement stmt = con.createStatement();
    ResultSet rs = stmt.executeQuery(
        "select {fn ifnull(null,'2')}"
        + ",{fn user()} ");
    assertTrue(rs.next());
    assertEquals("2", rs.getString(1));
    assertEquals(TestUtil.getUser(), rs.getString(2));

    rs = stmt.executeQuery("select {fn database()} ");
    assertTrue(rs.next());
    assertEquals(TestUtil.getDatabase(), rs.getString(1));
  }

  @Test
  void warningsAreCleared() throws SQLException {
    Statement stmt = con.createStatement();
    // Will generate a NOTICE: for primary key index creation
    stmt.execute("CREATE TEMP TABLE unused (a int primary key)");
    stmt.executeQuery("SELECT 1");
    // Executing another query should clear the warning from the first one.
    assertNull(stmt.getWarnings());
    stmt.close();
  }

  @Test
  @ResourceLock(TEST_LOCK_RESOURCE)
  void warningsAreAvailableAsap()
      throws Exception {
    try (Connection outerLockCon = TestUtil.openDB()) {
      outerLockCon.setAutoCommit(false);
      //Acquire an exclusive lock so we can block the notice generating statement
      outerLockCon.createStatement().execute("LOCK TABLE test_lock IN ACCESS EXCLUSIVE MODE;");
      con.createStatement()
              .execute("CREATE OR REPLACE FUNCTION pg_temp.notify_then_sleep() RETURNS VOID AS "
                  + "$BODY$ "
                  + "BEGIN "
                  + "RAISE NOTICE 'Test 1'; "
                  + "RAISE NOTICE 'Test 2'; "
                  + "LOCK TABLE test_lock IN ACCESS EXCLUSIVE MODE; "
                  + "END "
                  + "$BODY$ "
                  + "LANGUAGE plpgsql;");
      con.createStatement().execute("SET SESSION client_min_messages = 'NOTICE'");
      //If we never receive the two warnings the statement will just hang, so set a timeout
      con.createStatement().execute("SET SESSION statement_timeout = 10000");
      final PreparedStatement preparedStatement = con.prepareStatement("SELECT pg_temp.notify_then_sleep()");
      final Callable<Void> warningReader = new Callable<Void>() {
        @Override
        public Void call() throws SQLException, InterruptedException {
          while (true) {
            SQLWarning warning = preparedStatement.getWarnings();
            if (warning != null) {
              assertEquals("Test 1", warning.getMessage(), "First warning received not first notice raised");
              SQLWarning next = warning.getNextWarning();
              if (next != null) {
                assertEquals("Test 2", next.getMessage(), "Second warning received not second notice raised");
                //Release the lock so that the notice generating statement can end.
                outerLockCon.commit();
                return null;
              }
            }
            //Break the loop on InterruptedException
            Thread.sleep(0);
          }
        }
      };
      ExecutorService executorService = Executors.newSingleThreadExecutor();
      try {
        Future<Void> future = executorService.submit(warningReader);
        //Statement should only finish executing once we have
        //received the two notices and released the outer lock.
        preparedStatement.execute();

        //If test takes longer than 10 seconds its a failure.
        future.get(10, TimeUnit.SECONDS);
      } finally {
        executorService.shutdownNow();
      }
    }
  }

  /**
   * Demonstrates a safe approach to concurrently reading the latest
   * warnings while periodically clearing them.
   *
   * <p>One drawback of this approach is that it requires the reader to make it to the end of the
   * warning chain before clearing it, so long as your warning processing step is not very slow,
   * this should happen more or less instantaneously even if you receive a lot of warnings.</p>
   */
  @Test
  void concurrentWarningReadAndClear()
      throws SQLException, InterruptedException, ExecutionException, TimeoutException {
    final int iterations = 1000;
    con.createStatement()
        .execute("CREATE OR REPLACE FUNCTION pg_temp.notify_loop() RETURNS VOID AS "
            + "$BODY$ "
            + "BEGIN "
            + "FOR i IN 1.. " + iterations + " LOOP "
            + "  RAISE NOTICE 'Warning %', i; "
            + "END LOOP; "
            + "END "
            + "$BODY$ "
            + "LANGUAGE plpgsql;");
    con.createStatement().execute("SET SESSION client_min_messages = 'NOTICE'");
    final PreparedStatement statement = con.prepareStatement("SELECT pg_temp.notify_loop()");
    final Callable<Void> warningReader = new Callable<Void>() {
      @Override
      public Void call() throws SQLException, InterruptedException {
        SQLWarning lastProcessed = null;
        int warnings = 0;
        //For production code replace this with some condition that
        //ends after the statement finishes execution
        while (warnings < iterations) {
          SQLWarning warn = statement.getWarnings();
          //if next linked warning has value use that, otherwise keep using latest head
          if (lastProcessed != null && lastProcessed.getNextWarning() != null) {
            warn = lastProcessed.getNextWarning();
          }
          if (warn != null) {
            warnings++;
            //System.out.println("Processing " + warn.getMessage());
            assertEquals("Warning " + warnings, warn.getMessage(), "Received warning out of expected order");
            lastProcessed = warn;
            //If the processed warning was the head of the chain clear
            if (warn == statement.getWarnings()) {
              //System.out.println("Clearing warnings");
              statement.clearWarnings();
            }
          } else {
            //Not required for this test, but a good idea adding some delay for production code
            //to avoid high cpu usage while the query is running and no warnings are coming in.
            //Alternatively use JDK9's Thread.onSpinWait()
            Thread.sleep(10);
          }
        }
        assertEquals("Warning " + iterations, lastProcessed.getMessage(), "Didn't receive expected last warning");
        return null;
      }
    };

    final ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      final Future warningReaderThread = executor.submit(warningReader);
      statement.execute();
      // If the reader does not return after 10 seconds, it failed.
      warningReaderThread.get(10, TimeUnit.SECONDS);
    } finally {
      executor.shutdownNow();
    }
  }

  /**
   * The parser tries to break multiple statements into individual queries as required by the V3
   * extended query protocol. It can be a little overzealous sometimes and this test ensures we keep
   * multiple rule actions together in one statement.
   */
  @Test
  void parsingSemiColons() throws SQLException {
    createTestStatementTable();
    createEscapeTestTable();
    Statement stmt = con.createStatement();
    stmt.execute(
        "CREATE RULE r1 AS ON INSERT TO escapetest DO (DELETE FROM test_statement ; INSERT INTO test_statement VALUES (1); INSERT INTO test_statement VALUES (2); );");
    stmt.executeUpdate("INSERT INTO escapetest(ts) VALUES (NULL)");
    ResultSet rs = stmt.executeQuery("SELECT i from test_statement ORDER BY i");
    assertTrue(rs.next());
    assertEquals(1, rs.getInt(1));
    assertTrue(rs.next());
    assertEquals(2, rs.getInt(1));
    assertFalse(rs.next());
  }

  @Test
  void parsingDollarQuotes() throws SQLException {
    // dollar-quotes are supported in the backend since version 8.0
    Statement st = con.createStatement();
    ResultSet rs;

    rs = st.executeQuery("SELECT '$a$ ; $a$'");
    assertTrue(rs.next());
    assertEquals("$a$ ; $a$", rs.getObject(1));
    rs.close();

    rs = st.executeQuery("SELECT $$;$$");
    assertTrue(rs.next());
    assertEquals(";", rs.getObject(1));
    rs.close();

    rs = st.executeQuery("SELECT $OR$$a$'$b$a$$OR$ WHERE '$a$''$b$a$'=$OR$$a$'$b$a$$OR$OR ';'=''");
    assertTrue(rs.next());
    assertEquals("$a$'$b$a$", rs.getObject(1));
    assertFalse(rs.next());
    rs.close();

    rs = st.executeQuery("SELECT $B$;$b$B$");
    assertTrue(rs.next());
    assertEquals(";$b", rs.getObject(1));
    rs.close();

    rs = st.executeQuery("SELECT $c$c$;$c$");
    assertTrue(rs.next());
    assertEquals("c$;", rs.getObject(1));
    rs.close();

    rs = st.executeQuery("SELECT $A0$;$A0$ WHERE ''=$t$t$t$ OR ';$t$'=';$t$'");
    assertTrue(rs.next());
    assertEquals(";", rs.getObject(1));
    assertFalse(rs.next());
    rs.close();

    st.executeQuery("SELECT /* */$$;$$/**//*;*/").close();
    st.executeQuery("SELECT /* */--;\n$$a$$/**/--\n--;\n").close();

    st.close();
  }

  @Test
  void unbalancedParensParseError() throws SQLException {
    createTestStatementTable();
    Statement stmt = con.createStatement();
    try {
      stmt.executeQuery("SELECT i FROM test_statement WHERE (1 > 0)) ORDER BY i");
      fail("Should have thrown a parse error.");
    } catch (SQLException sqle) {
    }
  }

  @Test
  void executeUpdateFailsOnSelect() throws SQLException {
    Statement stmt = con.createStatement();
    try {
      stmt.executeUpdate("SELECT 1");
      fail("Should have thrown an error.");
    } catch (SQLException sqle) {
    }
  }

  @Test
  void executeUpdateFailsOnMultiStatementSelect() throws SQLException {
    Statement stmt = con.createStatement();
    try {
      stmt.executeUpdate("/* */; SELECT 1");
      fail("Should have thrown an error.");
    } catch (SQLException sqle) {
    }
  }

  @Test
  void setQueryTimeout() throws SQLException {
    try (Statement stmt = con.createStatement()) {
      stmt.setQueryTimeout(1);
      long start = System.nanoTime();
      SQLException sqle = assertThrows(SQLException.class,
          () -> stmt.execute("select pg_sleep(10)"),
          "select pg_sleep(10) with 1 s query timeout");
      long durationNanos = System.nanoTime() - start;
      assertEquals(PSQLState.QUERY_CANCELED.getState(), sqle.getSQLState(),
          () -> "select pg_sleep(10) with 1 s query timeout: " + sqle);
      assertTrue(durationNanos <= TimeUnit.SECONDS.toNanos(5),
          () -> "1 s query timeout took " + TimeUnit.NANOSECONDS.toMillis(durationNanos) + " ms");
    }
  }

  @Test
  void longQueryTimeout() throws SQLException {
    Statement stmt = con.createStatement();
    stmt.setQueryTimeout(Integer.MAX_VALUE);
    assertEquals(Integer.MAX_VALUE,
        stmt.getQueryTimeout(),
        "setQueryTimeout(Integer.MAX_VALUE)");
    stmt.setQueryTimeout(Integer.MAX_VALUE - 1);
    assertEquals(Integer.MAX_VALUE - 1,
        stmt.getQueryTimeout(),
        "setQueryTimeout(Integer.MAX_VALUE-1)");
  }

  /**
   * A 1 ms timeout on one statement does not cancel the next statement on the same connection.
   */
  @Test
  void shortQueryTimeout() throws SQLException {
    final long start = System.nanoTime();
    final long budgetNanos = TimeUnit.SECONDS.toNanos(2);
    final long cancelDeadlineNanos = TimeUnit.SECONDS.toNanos(15);
    final int targetOutcomes = 15;
    // Escalate sleep length if timer granularity or cancel-socket setup exceeds the current step.
    final double[] sleepSeconds = {0.001, 0.005, 0.02, 0.05, 0.15, 0.5, 1.0, 2.0};
    int sleepStepIndex = 0;
    int sleepAttemptsWithoutCancel = 0;
    int cancels = 0;
    int completions = 0;

    try (Statement stmt = con.createStatement();
         Statement stmt2 = con.createStatement()) {
      ((PgStatement) stmt).setQueryTimeoutMs(1);
      stmt2.setQueryTimeout(0);

      // Subtract and compare to stay correct across a nanoTime() overflow; see its Javadoc.
      while ((cancels < targetOutcomes || completions < targetOutcomes)
          && (System.nanoTime() - start < budgetNanos
              || ((cancels == 0 || completions == 0)
                  && System.nanoTime() - start < cancelDeadlineNanos))) {
        boolean runFast = completions < targetOutcomes
            && (cancels >= targetOutcomes || (cancels + completions) % 2 == 0);
        String sql = runFast ? "select 1;" : "select pg_sleep(" + sleepSeconds[sleepStepIndex] + ");";
        try (ResultSet rs = stmt.executeQuery(sql)) {
          assertTrue(rs.next(), sql);
          completions++;
          if (!runFast) {
            sleepAttemptsWithoutCancel++;
          }
        } catch (SQLException e) {
          assertEquals(
              PSQLState.QUERY_CANCELED.getState(),
              e.getSQLState(),
              () -> "timed-out query (" + sql + "): " + e);
          cancels++;
          sleepAttemptsWithoutCancel = 0;
        }
        if (cancels < targetOutcomes
            && sleepAttemptsWithoutCancel >= 2
            && sleepStepIndex + 1 < sleepSeconds.length) {
          sleepStepIndex++;
          sleepAttemptsWithoutCancel = 0;
        }
        // Keep stmt2 in flight for 3 ms so any stale cancel from stmt lands on it.
        try (ResultSet rs2 = stmt2.executeQuery("select 1 from pg_sleep(0.003);")) {
          assertTrue(rs2.next(), "stmt2 select 1 from pg_sleep(0.003)");
          assertEquals(1, rs2.getInt(1), "stmt2 select 1 from pg_sleep(0.003)");
        }
      }
    }
    final int observedCancels = cancels;
    final int observedCompletions = completions;
    final double finalSleepSeconds = sleepSeconds[sleepStepIndex];
    assertTrue(observedCancels > 0,
        () -> "Expected at least one QUERY_CANCELED on stmt (completions=" + observedCompletions
            + ", sleep=" + finalSleepSeconds + "s)");
    assertTrue(observedCompletions > 0,
        () -> "Expected at least one completed query on stmt (cancels=" + observedCancels + ")");
  }

  @Test
  void setQueryTimeoutWithSleep() throws SQLException, InterruptedException {
    // Check that the timeout starts at execute(), not at setQueryTimeoutMs().
    try (Statement stmt = con.createStatement()) {
      ((PgStatement) stmt).setQueryTimeoutMs(150);
      Thread.sleep(300);
      SQLException sqle = assertThrows(SQLException.class,
          () -> stmt.execute("select pg_sleep(5)"),
          "select pg_sleep(5) with 150 ms query timeout after 300 ms sleep");
      assertEquals(PSQLState.QUERY_CANCELED.getState(), sqle.getSQLState(),
          () -> "select pg_sleep(5) with 150 ms query timeout: " + sqle);
    }
  }

  @Test
  void setQueryTimeoutOnPrepared() throws SQLException {
    // Check that a timeout set on a prepared statement applies to every execution.
    try (PreparedStatement pstmt = con.prepareStatement("select pg_sleep(5)")) {
      ((PgStatement) pstmt).setQueryTimeoutMs(150);
      for (int i = 1; i <= 3; i++) {
        final int execution = i;
        SQLException sqle = assertThrows(SQLException.class, () -> {
          try (ResultSet rs = pstmt.executeQuery()) {
            // Expected to be canceled before returning.
          }
        }, () -> "PreparedStatement execution #" + execution + " with 150 ms query timeout");
        assertEquals(PSQLState.QUERY_CANCELED.getState(), sqle.getSQLState(),
            () -> "PreparedStatement execution #" + execution + ": " + sqle);
      }
    }
  }

  @Test
  void setQueryTimeoutWithoutExecute() throws SQLException {
    // Check that a timeout set on one statement does not affect another.
    try (Statement stmt1 = con.createStatement();
         Statement stmt2 = con.createStatement()) {
      ((PgStatement) stmt1).setQueryTimeoutMs(100);
      stmt2.setQueryTimeout(0);

      try (ResultSet rs = stmt2.executeQuery("SELECT pg_sleep(0.3)")) {
        assertTrue(rs.next(), "SELECT pg_sleep(0.3)");
      }
    }
  }

  @Test
  void resultSetTwice() throws SQLException {
    Statement stmt = con.createStatement();

    ResultSet rs = stmt.executeQuery("select {fn abs(-2.3)} as abs ");
    assertNotNull(rs);

    ResultSet rsOther = stmt.getResultSet();
    assertNotNull(rsOther);
  }

  @Test
  @Timeout(30)
  void cancelQueryWithBrokenNetwork() throws Exception {
    // Check that stmt.cancel() does not hang if the network stops forwarding packets.
    ExecutorService executor = Executors.newCachedThreadPool();
    try (StrangeProxyServer proxyServer = new StrangeProxyServer(TestUtil.getServer(), TestUtil.getPort())) {
      Properties props = new Properties();
      TestUtil.setTestUrlProperty(props, PGProperty.PG_HOST, "localhost");
      TestUtil.setTestUrlProperty(props, PGProperty.PG_PORT, String.valueOf(proxyServer.getServerPort()));
      PGProperty.CANCEL_SIGNAL_TIMEOUT.set(props, 1);

      try (Connection conn = TestUtil.openDB(props); Statement stmt = conn.createStatement()) {
        stmt.execute("SET SESSION client_min_messages = 'NOTICE'");
        stmt.setQueryTimeout(0);
        Future<Boolean> queryFuture = executor.submit(() ->
            stmt.execute("DO $$ BEGIN RAISE NOTICE 'start'; PERFORM pg_sleep(60); END $$;"));

        long waitStart = System.nanoTime();
        long waitBudgetNanos = TimeUnit.SECONDS.toNanos(10);
        while (stmt.getWarnings() == null) {
          if (queryFuture.isDone()) {
            queryFuture.get();
            fail("Query finished before emitting the start notice");
          }
          if (System.nanoTime() - waitStart >= waitBudgetNanos) {
            fail("Timed out after 10 s waiting for start notice from in-flight query; last warnings: null");
          }
          Thread.sleep(5);
        }

        proxyServer.stopForwardingAllClients();

        Future<Void> cancelFuture = executor.submit(() -> {
          stmt.cancel();
          return null;
        });
        try {
          cancelFuture.get(10, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
          fail("Timed out after 10 s waiting for stmt.cancel() with cancelSignalTimeout=1s", e);
        } finally {
          // The network is still blocked, so the query thread is still waiting on the socket.
          // Abort the connection and close proxy sockets so implicit conn.close() and any hung
          // cancel socket return immediately.
          conn.abort(executor);
          proxyServer.closeAllClients();
        }
      }
    } finally {
      executor.shutdownNow();
    }
  }

  /*
  We are going to use this test to test version 3.2 since the only change in 3.2 is the width of the
  cancel key. We need a test that does a cancel. We call this below once without changing the
  protocol version and once with protocol version 3.2
   */
  private void closePrivateInProgressStatement() throws Exception {
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try (Connection outerLockCon = TestUtil.openDB()) {
      outerLockCon.setAutoCommit(false);
      //Acquire an exclusive lock so we can block the notice generating statement
      outerLockCon.createStatement().execute("LOCK TABLE test_lock IN ACCESS EXCLUSIVE MODE;");

      con.createStatement().execute("SET SESSION client_min_messages = 'NOTICE'");
      con.createStatement()
          .execute("CREATE OR REPLACE FUNCTION pg_temp.notify_then_sleep() RETURNS VOID AS "
              + "$BODY$ "
              + "BEGIN "
              + "RAISE NOTICE 'start';"
              + "LOCK TABLE test_lock IN ACCESS EXCLUSIVE MODE;"
              + "END "
              + "$BODY$ "
              + "LANGUAGE plpgsql;");
      int cancels = 0;
      for (int i = 0; i < 100; i++) {
        final Statement st = con.createStatement();
        executor.submit(new Callable<Void>() {
          @Override
          public Void call() throws Exception {
            long start = System.nanoTime();
            while (st.getWarnings() == null) {
              long dt = System.nanoTime() - start;
              if (dt > TimeUnit.SECONDS.toNanos(10)) {
                throw new IllegalStateException("Expected to receive a notice within 10 seconds");
              }
            }
            st.close();
            return null;
          }
        });
        st.setQueryTimeout(120);
        try {
          st.execute("select pg_temp.notify_then_sleep()");
        } catch (SQLException e) {
          assertEquals(
              PSQLState.QUERY_CANCELED.getState(),
              e.getSQLState(),
              "Query is expected to be cancelled via st.close(), got " + e.getMessage()
          );
          cancels++;
          break;
        } finally {
          TestUtil.closeQuietly(st);
        }
      }
      assertNotEquals(0, cancels, "At least one QUERY_CANCELED state is expected");
    } finally {
      executor.shutdown();
    }
  }

  @Test
  @Timeout(10)
  @ResourceLock(TEST_LOCK_RESOURCE)
  void closeInProgressStatement() throws Exception {
    closePrivateInProgressStatement();
  }

  @Test
  @Timeout(10)
  @ResourceLock(TEST_LOCK_RESOURCE)
  void closeInProgressStatementProtocol32() throws Exception {
    assumeTrue(TestUtil.haveMinimumServerVersion(con, ServerVersion.v11));
    Properties props = new Properties();
    con.close();
    PGProperty.PROTOCOL_VERSION.set(props, "3.2");
    con = TestUtil.openDB(props);
    closePrivateInProgressStatement();
  }

  @Test
  @Timeout(30)
  void concurrentIsValid() throws Throwable {
    ExecutorService executor = Executors.newCachedThreadPool();
    try {
      List<Future<?>> results = new ArrayList<>();
      Random rnd = new Random();
      for (int i = 0; i < 10; i++) {
        Future<?> future = executor.submit(() -> {
          try {
            for (int j = 0; j < 50; j++) {
              con.isValid(2);
              try (PreparedStatement ps =
                       con.prepareStatement("select * from generate_series(1,?) as x(id)")) {
                int limit = rnd.nextInt(10);
                ps.setInt(1, limit);
                try (ResultSet r = ps.executeQuery()) {
                  int cnt = 0;
                  String callName = "generate_series(1, " + limit + ") in thread "
                      + Thread.currentThread().getName();
                  while (r.next()) {
                    cnt++;
                    assertEquals(cnt, r.getInt(1), callName + ", row " + cnt);
                  }
                  assertEquals(limit, cnt, callName + " number of rows");
                }
              }
            }
          } catch (SQLException e) {
            throw new RuntimeException(e);
          }
        });
        results.add(future);
      }
      for (Future<?> result : results) {
        // Propagate exception if any
        result.get();
      }
    } catch (ExecutionException e) {
      throw e.getCause();
    } finally {
      executor.shutdown();
      executor.awaitTermination(10, TimeUnit.SECONDS);
    }
  }

  @Test
  @Timeout(40)
  void fastCloses() throws Exception {
    // Closing a Statement from another thread while executeQuery() runs must never deadlock or
    // hang. A close that lands while the query is still in flight cancels it, and every cancel
    // opens a fresh socket to the backend (the protocol mandates a separate connection for cancel
    // requests). Short-lived sockets are expensive on Windows, so the loop stops once all three
    // race outcomes (canceled, closed without cancel, and completed) have been observed enough
    // times, after 1000 iterations, or once the wall-clock budget is spent, keeping the test well
    // inside @Timeout on slow runners.
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      final Random rnd = new Random();
      final long start = System.nanoTime();
      final long budgetNanos = TimeUnit.SECONDS.toNanos(10);
      final int targetPerOutcome = 15;
      // Escalate sleep length if cancel-socket setup exceeds the current step.
      final double[] sleepSeconds = {0.01, 0.05, 0.2, 0.5, 1.0, 2.0};
      int sleepStepIndex = 0;
      int cancelAttemptsWithoutCancel = 0;
      int iterations = 0;
      int canceled = 0;
      int closedWithoutCancel = 0;
      int succeeded = 0;
      // Subtract and compare to stay correct across a nanoTime() overflow; see its Javadoc.
      while (iterations < 1000
          && (canceled < targetPerOutcome
              || closedWithoutCancel < targetPerOutcome
              || succeeded < targetPerOutcome)
          && System.nanoTime() - start < budgetNanos) {
        iterations++;
        // Cycle across three schedules so every race outcome gets hit:
        // 0: immediate close against select 1 (mostly OBJECT_NOT_IN_STATE)
        // 1: brief delay before close against escalating pg_sleep(...) (in-flight QUERY_CANCELED)
        // 2: brief delay before close against select 1 (close near or after completion)
        final int mode;
        if (canceled < targetPerOutcome && iterations % 3 == 0) {
          mode = 1;
        } else if (succeeded < targetPerOutcome && iterations % 3 == 1) {
          mode = 2;
        } else if (closedWithoutCancel < targetPerOutcome) {
          mode = 0;
        } else if (canceled < targetPerOutcome) {
          mode = 1;
        } else {
          mode = 2;
        }
        String sql = (mode == 1)
            ? "select pg_sleep(" + sleepSeconds[sleepStepIndex] + ")"
            : "select 1";
        Future<Void> closeFuture = null;
        Throwable queryFailure = null;
        try (Statement st = con.createStatement()) {
          closeFuture = executor.submit((Callable<Void>) () -> {
            if (mode == 1) {
              Thread.sleep(1);
            } else if (mode == 2) {
              Thread.sleep(5);
            } else if (rnd.nextInt(10) > 8) {
              Thread.yield();
            }
            st.close();
            return null;
          });
          st.executeQuery(sql).close();
          // Acceptable: the close landed after the query finished.
          succeeded++;
          if (mode == 1) {
            cancelAttemptsWithoutCancel++;
          }
        } catch (SQLException e) {
          // The close may cancel the in-flight query (QUERY_CANCELED) or close the statement
          // before execution begins or before the post-execution checkClosed() call
          // (OBJECT_NOT_IN_STATE); any other state is a failure.
          String sqlState = e.getSQLState();
          if (PSQLState.QUERY_CANCELED.getState().equals(sqlState)) {
            canceled++;
            cancelAttemptsWithoutCancel = 0;
          } else if (PSQLState.OBJECT_NOT_IN_STATE.getState().equals(sqlState)) {
            closedWithoutCancel++;
            if (mode == 1) {
              cancelAttemptsWithoutCancel++;
            }
          } else {
            queryFailure = new AssertionError(
                "Query is expected to succeed or be canceled via st.close(), got SQLState "
                    + sqlState + ": " + e.getMessage(), e);
          }
        } catch (Throwable t) {
          queryFailure = t;
        } finally {
          if (closeFuture != null) {
            try {
              closeFuture.get(10, TimeUnit.SECONDS);
            } catch (Throwable t) {
              Throwable waitError = (t instanceof TimeoutException)
                  ? new AssertionError(
                      "Timed out after 10 s waiting for background st.close() on iteration "
                          + iterations, t)
                  : t;
              if (queryFailure != null) {
                queryFailure.addSuppressed(waitError);
              } else {
                queryFailure = waitError;
              }
            }
          }
        }
        if (queryFailure != null) {
          if (queryFailure instanceof Error) {
            throw (Error) queryFailure;
          }
          if (queryFailure instanceof Exception) {
            throw (Exception) queryFailure;
          }
          throw new AssertionError(queryFailure);
        }
        if (canceled < targetPerOutcome
            && cancelAttemptsWithoutCancel >= 2
            && sleepStepIndex + 1 < sleepSeconds.length) {
          sleepStepIndex++;
          cancelAttemptsWithoutCancel = 0;
        }
      }
      final int totalIterations = iterations;
      final int totalCanceled = canceled;
      final int totalClosedWithoutCancel = closedWithoutCancel;
      final int totalSucceeded = succeeded;
      final double finalSleepSeconds = sleepSeconds[sleepStepIndex];
      assertTrue(totalCanceled > 0,
          () -> "Expected at least one QUERY_CANCELED in fastCloses (iterations=" + totalIterations
              + ", canceled=" + totalCanceled
              + ", closedWithoutCancel=" + totalClosedWithoutCancel
              + ", succeeded=" + totalSucceeded
              + ", sleep=" + finalSleepSeconds + "s)");
    } finally {
      executor.shutdown();
      executor.awaitTermination(10, TimeUnit.SECONDS);
    }
  }

  /**
   * Closing {@link PreparedStatement} instances from concurrent threads while another thread
   * prepares and closes statements on the same connection does not throw
   * {@link java.util.ConcurrentModificationException}.
   */
  @Test
  void sideStatementFinalizers() throws Exception {
    final int workerCount = 4;
    final int totalLeaks = 2000;
    final Object poison = new Object();
    final BlockingQueue<Object> toClose = new ArrayBlockingQueue<>(64);
    final AtomicInteger closedLeaks = new AtomicInteger();
    final AtomicReference<Throwable> cleanupFailure = new AtomicReference<>();

    ExecutorService executor = Executors.newFixedThreadPool(workerCount);
    try {
      List<Future<?>> workers = new ArrayList<>(workerCount);
      for (int w = 0; w < workerCount; w++) {
        workers.add(executor.submit(() -> {
          try {
            while (true) {
              Object item = toClose.take();
              if (item == poison) {
                break;
              }
              if (cleanupFailure.get() == null) {
                try {
                  ((PreparedStatement) item).close();
                  closedLeaks.incrementAndGet();
                } catch (Throwable t) {
                  cleanupFailure.compareAndSet(null, t);
                }
              }
            }
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        }));
      }

      for (int q = 0; q < totalLeaks && cleanupFailure.get() == null; q++) {
        for (int i = 0; i < 5; i++) {
          try (PreparedStatement ps = con.prepareStatement("select " + (i + q))) {
            // Churn statementCache on the main thread while workers call close().
          }
        }
        PreparedStatement leaked = con.prepareStatement("select /*leak*/ " + q);
        toClose.put(leaked);
      }

      for (int w = 0; w < workerCount; w++) {
        toClose.put(poison);
      }
      for (Future<?> worker : workers) {
        worker.get(10, TimeUnit.SECONDS);
      }
    } finally {
      executor.shutdownNow();
      executor.awaitTermination(10, TimeUnit.SECONDS);
    }

    if (cleanupFailure.get() != null) {
      throw new IllegalStateException("Detected failure in cleanup thread", cleanupFailure.get());
    }
    assertEquals(totalLeaks, closedLeaks.get(), "closed statements");
  }

  /**
   * Test that $JAVASCRIPT$ protects curly braces from JDBC {fn now()} kind of syntax.
   * @throws SQLException if something goes wrong
   */
  @Test
  void javaScriptFunction() throws SQLException {
    String str = "  var _modules = {};\n"
        + "  var _current_stack = [];\n"
        + "\n"
        + "  // modules start\n"
        + "  _modules[\"/root/aidbox/fhirbase/src/core\"] = {\n"
        + "  init:  function(){\n"
        + "    var exports = {};\n"
        + "    _current_stack.push({file: \"core\", dir: \"/root/aidbox/fhirbase/src\"})\n"
        + "    var module = {exports: exports};";

    PreparedStatement ps = null;
    try {
      ps = con.prepareStatement("select $JAVASCRIPT$" + str + "$JAVASCRIPT$");
      ResultSet rs = ps.executeQuery();
      rs.next();
      assertEquals(str, rs.getString(1), "JavaScript code has been protected with $JAVASCRIPT$");
    } finally {
      TestUtil.closeQuietly(ps);
    }
  }

  @Test
  void unterminatedDollarQuotes() throws SQLException {
    ensureSyntaxException("dollar quotes", "CREATE OR REPLACE FUNCTION update_on_change() RETURNS TRIGGER AS $$\n"
        + "BEGIN");
  }

  @Test
  void unterminatedNamedDollarQuotes() throws SQLException {
    ensureSyntaxException("dollar quotes", "CREATE OR REPLACE FUNCTION update_on_change() RETURNS TRIGGER AS $ABC$\n"
        + "BEGIN");
  }

  @Test
  void unterminatedComment() throws SQLException {
    ensureSyntaxException("block comment", "CREATE OR REPLACE FUNCTION update_on_change() RETURNS TRIGGER AS /* $$\n"
        + "BEGIN $$");
  }

  @Test
  void unterminatedLiteral() throws SQLException {
    ensureSyntaxException("string literal", "CREATE OR REPLACE FUNCTION update_on_change() 'RETURNS TRIGGER AS $$\n"
        + "BEGIN $$");
  }

  @Test
  void unterminatedIdentifier() throws SQLException {
    ensureSyntaxException("string literal", "CREATE OR REPLACE FUNCTION \"update_on_change() RETURNS TRIGGER AS $$\n"
        + "BEGIN $$");
  }

  private void ensureSyntaxException(String errorType, String sql) throws SQLException {
    PreparedStatement ps = null;
    try {
      ps = con.prepareStatement(sql);
      ps.executeUpdate();
      fail("Query with unterminated " + errorType + " should fail");
    } catch (SQLException e) {
      assertEquals(PSQLState.SYNTAX_ERROR.getState(), e.getSQLState(), "Query should fail with unterminated " + errorType);
    } finally {
      TestUtil.closeQuietly(ps);
    }
  }
}
