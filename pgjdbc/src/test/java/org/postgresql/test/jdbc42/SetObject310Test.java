/*
 * Copyright (c) 2004, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.test.jdbc42;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.postgresql.test.TestUtil;
import org.postgresql.test.jdbc2.BaseTest4;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.MethodSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneId;
import java.time.chrono.IsoEra;
import java.time.temporal.ChronoField;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

@ParameterizedClass
@MethodSource("data")
public class SetObject310Test extends BaseTest4 {
  static final int MAX_REPORTED_MISMATCHES = 20;

  // PostgreSQL interprets POSIX GMT+12 / GMT-13 with inverted signs (UTC-12 / UTC+13).
  private static final List<String> SESSION_TIME_ZONES = Arrays.asList(
      "UTC",
      "Africa/Casablanca",
      "America/Adak",
      "Atlantic/Azores",
      "Europe/Moscow",
      "Pacific/Apia",
      "Pacific/Niue",
      "GMT+12",
      "GMT-13"
  );

  public SetObject310Test(BaseTest4.BinaryMode binaryMode) {
    setBinaryMode(binaryMode);
  }

  public static Iterable<Object[]> data() {
    Collection<Object[]> ids = new ArrayList<>();
    for (BaseTest4.BinaryMode binaryMode : BaseTest4.BinaryMode.values()) {
      ids.add(new Object[]{binaryMode});
    }
    return ids;
  }

  @BeforeAll
  public static void createTables() throws Exception {
    try (Connection con = TestUtil.openDB()) {
      TestUtil.createTable(con, "testsetobj310",
          "id integer,"
              + "timestamp_without_time_zone_column timestamp without time zone,"
              + "timestamp_without_time_zone_typed_column timestamp without time zone,"
              + "timestamp_with_time_zone_column timestamp with time zone,"
              + "timestamp_with_time_zone_typed_column timestamp with time zone,"
              + "date_column date,"
              + "time_without_time_zone_column time without time zone,"
              + "time_with_time_zone_column time with time zone"
      );
    }
  }

  @AfterAll
  public static void dropTables() throws Exception {
    try (Connection con = TestUtil.openDB()) {
      TestUtil.dropTable(con, "testsetobj310");
    }
  }

  @Override
  public void setUp() throws Exception {
    super.setUp();
    if (binaryMode == BinaryMode.FORCE) {
      assumeBinaryModeForce();
    }
    TestUtil.execute(con, "delete from testsetobj310");
  }

  private void insert(Object data, String columnName, Integer type) throws SQLException {
    try (PreparedStatement ps = con.prepareStatement(TestUtil.insertSQL("testsetobj310", columnName, "?"))) {
      if (type != null) {
        ps.setObject(1, data, type);
      } else {
        ps.setObject(1, data);
      }
      assertEquals(1, ps.executeUpdate());
    }
  }

  private String readString(String columnName) throws SQLException {
    try (Statement st = con.createStatement();
         ResultSet rs = st.executeQuery(TestUtil.selectSQL("testsetobj310", columnName))) {
      assertNotNull(rs);
      assertTrue(rs.next());
      return rs.getString(1);
    }
  }

  private void insertWithoutType(Object data, String columnName) throws SQLException {
    insert(data, columnName, null);
  }

  private <T> T insertThenReadWithoutType(Object data, String columnName, Class<T> expectedType) throws SQLException {
    return insertThenReadWithoutType(data, columnName, expectedType, true);
  }

  private <T> T insertThenReadWithoutType(Object data, String columnName, Class<T> expectedType, boolean checkRoundtrip) throws SQLException {
    insert(data, columnName, null);

    try (Statement st = con.createStatement();
         ResultSet rs = st.executeQuery(TestUtil.selectSQL("testsetobj310", columnName))) {
      assertNotNull(rs);
      assertTrue(rs.next());
      if (checkRoundtrip) {
        assertEquals(data, rs.getObject(1, data.getClass()), "Roundtrip set/getObject with type should return same result");
      }
      return expectedType.cast(rs.getObject(1));
    }
  }

  private <T> T insertThenReadWithType(Object data, int sqlType, String columnName, Class<T> expectedType) throws SQLException {
    return insertThenReadWithType(data, sqlType, columnName, expectedType, true);
  }

  private <T> T insertThenReadWithType(Object data, int sqlType, String columnName, Class<T> expectedType, boolean checkRoundtrip) throws SQLException {
    insert(data, columnName, sqlType);

    try (Statement st = con.createStatement();
         ResultSet rs = st.executeQuery(TestUtil.selectSQL("testsetobj310", columnName))) {
      assertNotNull(rs);
      assertTrue(rs.next());
      if (checkRoundtrip) {
        assertEquals(
            data,
            rs.getObject(1, data.getClass()),
            "Roundtrip set/getObject with type should return same result");
      }
      return expectedType.cast(rs.getObject(1));
    }
  }

  @Test
  public void testSetLocalDateTime() throws SQLException {
    List<String> datesToTest = getDatesToTest();
    List<LocalDateTime> inputs = new ArrayList<>(datesToTest.size());
    List<String> expectedStrings = new ArrayList<>(datesToTest.size());
    for (String date : datesToTest) {
      inputs.add(LocalDateTime.parse(date));
      expectedStrings.add(date.replace('T', ' '));
    }
    assertLocalDateTimes(inputs, expectedStrings);
  }

  @Test
  public void testSetOffsetDateTime() throws SQLException {
    List<String> zoneIdsToTest = getZoneIdsToTest();
    List<String> datesToTest = getDatesToTest();
    List<OffsetDateTimeCase> cases = new ArrayList<>(zoneIdsToTest.size() * datesToTest.size());
    for (String zoneId : zoneIdsToTest) {
      ZoneId dataZone = ZoneId.of(zoneId);
      for (String date : datesToTest) {
        OffsetDateTime data = LocalDateTime.parse(date).atZone(dataZone).toOffsetDateTime();
        cases.add(new OffsetDateTimeCase(dataZone, data));
      }
    }

    List<String> mismatches = new ArrayList<>();
    int totalMismatches = 0;
    con.setAutoCommit(false);
    try {
      try (PreparedStatement ps = con.prepareStatement(
          "INSERT INTO testsetobj310"
              + " (id, timestamp_with_time_zone_column, timestamp_with_time_zone_typed_column)"
              + " VALUES (?, ?, ?)")) {
        for (int i = 0; i < cases.size(); i++) {
          OffsetDateTime data = cases.get(i).value;
          ps.setInt(1, i);
          ps.setObject(2, data);
          ps.setObject(3, data, Types.TIMESTAMP_WITH_TIMEZONE);
          ps.addBatch();
        }
        ps.executeBatch();
      }

      try (Statement st = con.createStatement()) {
        for (String sessionTimeZone : SESSION_TIME_ZONES) {
          st.execute("SET TIME ZONE '" + sessionTimeZone + "'");
          int rowCount = 0;
          try (ResultSet rs = st.executeQuery(
              "SELECT timestamp_with_time_zone_column, timestamp_with_time_zone_typed_column"
                  + " FROM testsetobj310 ORDER BY id")) {
            while (rs.next()) {
              if (rowCount < cases.size()) {
                OffsetDateTimeCase testCase = cases.get(rowCount);
                String noType = rs.getString(1);
                String withType = rs.getString(2);
                Instant expectedInstant = testCase.value.toInstant();
                totalMismatches += checkOffsetTimestamp(
                    expectedInstant, noType,
                    "OffsetDateTime=" + testCase.value + " (dataZone=" + testCase.dataZone
                        + "), sessionTimeZone=" + sessionTimeZone + ", setObject(int, Object)",
                    mismatches);
                totalMismatches += checkOffsetTimestamp(
                    expectedInstant, withType,
                    "OffsetDateTime=" + testCase.value + " (dataZone=" + testCase.dataZone
                        + "), sessionTimeZone=" + sessionTimeZone
                        + ", setObject(int, Object, TIMESTAMP_WITH_TIMEZONE)",
                    mismatches);
              }
              rowCount++;
            }
          }
          if (rowCount != cases.size()) {
            totalMismatches++;
            if (mismatches.size() < MAX_REPORTED_MISMATCHES) {
              mismatches.add("Row count for sessionTimeZone=" + sessionTimeZone
                  + ": expected <" + cases.size() + "> but was <" + rowCount + ">");
            }
          }
        }
      }
    } finally {
      try {
        con.rollback();
      } finally {
        con.setAutoCommit(true);
      }
    }

    assertNoMismatches(mismatches, totalMismatches, "testSetOffsetDateTime");
  }

  private static int checkOffsetTimestamp(
      Instant expectedInstant, String raw, String context, List<String> mismatches) {
    try {
      Instant actualInstant = parseBackendTimestamp(raw).toInstant();
      if (expectedInstant.equals(actualInstant)) {
        return 0;
      }
      if (mismatches.size() < MAX_REPORTED_MISMATCHES) {
        mismatches.add(context + ", raw=" + raw
            + ": expected <" + expectedInstant + "> but was <" + actualInstant + ">");
      }
      return 1;
    } catch (RuntimeException e) {
      if (mismatches.size() < MAX_REPORTED_MISMATCHES) {
        mismatches.add(context + ", raw=" + raw + ": threw " + e);
      }
      return 1;
    }
  }

  static void assertNoMismatches(List<String> mismatches, int totalMismatches, String context) {
    if (totalMismatches > 0) {
      StringBuilder message = new StringBuilder();
      message.append(totalMismatches).append(" mismatch(es) in ").append(context)
          .append(" (showing first ").append(mismatches.size()).append("):");
      for (String mismatch : mismatches) {
        message.append('\n').append("  ").append(mismatch);
      }
      fail(message.toString());
    }
  }

  private void assertLocalDateTimes(List<LocalDateTime> inputs, List<String> expectedStrings) throws SQLException {
    List<Executable> assertions = new ArrayList<>(inputs.size() * 2 + 1);
    con.setAutoCommit(false);
    try {
      try (PreparedStatement ps = con.prepareStatement(
          "INSERT INTO testsetobj310"
              + " (id, timestamp_without_time_zone_column, timestamp_without_time_zone_typed_column)"
              + " VALUES (?, ?, ?)")) {
        for (int i = 0; i < inputs.size(); i++) {
          LocalDateTime value = inputs.get(i);
          ps.setInt(1, i);
          ps.setObject(2, value);
          ps.setObject(3, value, Types.TIMESTAMP);
          ps.addBatch();
        }
        ps.executeBatch();
      }

      int rowCount = 0;
      try (Statement st = con.createStatement();
           ResultSet rs = st.executeQuery(
               "SELECT timestamp_without_time_zone_column, timestamp_without_time_zone_typed_column"
                   + " FROM testsetobj310 ORDER BY id")) {
        while (rs.next()) {
          if (rowCount < inputs.size()) {
            LocalDateTime input = inputs.get(rowCount);
            String expected = expectedStrings.get(rowCount);
            String noType = rs.getString(1);
            String withType = rs.getString(2);
            assertions.add(() -> assertEquals(
                expected,
                noType,
                () -> "LocalDateTime=" + input + ", setObject(int, Object)"));
            assertions.add(() -> assertEquals(
                expected,
                withType,
                () -> "LocalDateTime=" + input + ", setObject(int, Object, TIMESTAMP)"));
          }
          rowCount++;
        }
      }
      int actualRowCount = rowCount;
      assertions.add(() -> assertEquals(inputs.size(), actualRowCount, "Row count from testsetobj310"));
    } finally {
      try {
        con.rollback();
      } finally {
        con.setAutoCommit(true);
      }
    }

    assertAll(assertions);
  }

  static List<String> getDatesToTest() {
    return Arrays.asList("2015-09-03T12:00:00", "2015-06-30T23:59:58",
            "1997-06-30T23:59:59", "1997-07-01T00:00:00", "2012-06-30T23:59:59", "2012-07-01T00:00:00",
            "2015-06-30T23:59:59", "2015-07-01T00:00:00", "2005-12-31T23:59:59", "2006-01-01T00:00:00",
            "2008-12-31T23:59:59", "2009-01-01T00:00:00", /* "2015-06-30T23:59:60", */ "2015-07-31T00:00:00",
            "2015-07-31T00:00:01", "2015-07-31T00:00:00.000001",

            // On 2000-03-26 02:00:00 Moscow went to DST, thus local time became 03:00:00
            "2000-03-26T01:59:59", "2000-03-26T02:00:00", "2000-03-26T02:00:01", "2000-03-26T02:59:59",
            "2000-03-26T03:00:00", "2000-03-26T03:00:01", "2000-03-26T03:59:59", "2000-03-26T04:00:00",
            "2000-03-26T04:00:01", "2000-03-26T04:00:00.000001",

            // This is a pre-1970 date, so check if it is rounded properly
            "1950-07-20T02:00:00",

            // Ensure the calendar is proleptic
            "1582-09-30T00:00:00", "1582-10-16T00:00:00",

            // On 2000-10-29 03:00:00 Moscow went to regular time, thus local time became 02:00:00
            "2000-10-29T01:59:59", "2000-10-29T02:00:00", "2000-10-29T02:00:01", "2000-10-29T02:59:59",
            "2000-10-29T03:00:00", "2000-10-29T03:00:01", "2000-10-29T03:59:59", "2000-10-29T04:00:00",
            "2000-10-29T04:00:01", "2000-10-29T04:00:00.000001");
  }

  static List<String> getZoneIdsToTest() {
    List<String> zoneIdsToTest = new ArrayList<>();
    zoneIdsToTest.add("Africa/Casablanca"); // It is something like GMT+0..GMT+1
    zoneIdsToTest.add("America/Adak"); // It is something like GMT-10..GMT-9
    zoneIdsToTest.add("Atlantic/Azores"); // It is something like GMT-1..GMT+0
    zoneIdsToTest.add("Europe/Moscow"); // It is something like GMT+3..GMT+4 for 2000s
    zoneIdsToTest.add("Pacific/Apia"); // It is something like GMT+13..GMT+14
    zoneIdsToTest.add("Pacific/Niue"); // It is something like GMT-11..GMT-11
    for (int i = -12; i <= 13; i++) {
      zoneIdsToTest.add(String.format(Locale.ROOT, "GMT%+02d", i));
    }
    return zoneIdsToTest;
  }

  /**
   * Parses a PostgreSQL {@code timestamptz} text value into an {@link OffsetDateTime}.
   *
   * <p>PostgreSQL omits zero offset minutes ({@code 1950-07-20 16:20:00+03}) and includes seconds
   * for historical LMT offsets ({@code 1582-09-30 13:49:57+02:30:17}), so this method appends
   * {@code :00} when the offset has hours only.
   */
  static OffsetDateTime parseBackendTimestamp(String backendTimestamp) {
    String isoTimestamp = backendTimestamp.replace(' ', 'T');
    if (isoTimestamp.charAt(isoTimestamp.length() - 3) != ':') {
      isoTimestamp += ":00";
    }
    return OffsetDateTime.parse(isoTimestamp);
  }

  @Test
  public void testLocalDateTimeRounding() throws SQLException {
    LocalDateTime dateTime = LocalDateTime.parse("2018-12-31T23:59:59.999999500");
    assertLocalDateTimes(
        Collections.singletonList(dateTime),
        Collections.singletonList("2019-01-01 00:00:00"));
  }

  @Test
  public void testTimeStampRounding() throws SQLException {
    // TODO: fix for binary
    assumeBinaryModeRegular();
    LocalTime time = LocalTime.parse("23:59:59.999999500");
    Time actual = insertThenReadWithoutType(time, "time_without_time_zone_column", Time.class, false/*no roundtrip*/);
    assertEquals(Time.valueOf("24:00:00"), actual);
  }

  @Test
  public void testTimeStampRoundingWithType() throws SQLException {
    // TODO: fix for binary
    assumeBinaryModeRegular();
    LocalTime time = LocalTime.parse("23:59:59.999999500");
    Time actual =
        insertThenReadWithType(time, Types.TIME, "time_without_time_zone_column", Time.class, false/*no roundtrip*/);
    assertEquals(Time.valueOf("24:00:00"), actual);
  }

  @Test
  public void testSetLocalDateTimeBc() throws SQLException {
    assumeTrue(TestUtil.haveIntegerDateTimes(con));

    List<LocalDateTime> bcDates = Arrays.asList(
        LocalDateTime.parse("1997-06-30T23:59:59.999999").with(ChronoField.ERA, IsoEra.BCE.getValue()),
        LocalDateTime.parse("0997-06-30T23:59:59.999999").with(ChronoField.ERA, IsoEra.BCE.getValue())
    );
    List<String> expectedStrings = Arrays.asList(
        "1997-06-30 23:59:59.999999 BC",
        "0997-06-30 23:59:59.999999 BC"
    );
    assertLocalDateTimes(bcDates, expectedStrings);
  }

  /**
   * Test the behavior setObject for date columns.
   */
  @Test
  public void testSetLocalDateWithType() throws SQLException {
    LocalDate data = LocalDate.parse("1971-12-15");
    java.sql.Date actual = insertThenReadWithType(data, Types.DATE, "date_column", java.sql.Date.class);
    java.sql.Date expected = java.sql.Date.valueOf("1971-12-15");
    assertEquals(expected, actual);
  }

  /**
   * Test the behavior setObject for date columns.
   */
  @Test
  public void testSetLocalDateWithoutType() throws SQLException {
    LocalDate data = LocalDate.parse("1971-12-15");
    java.sql.Date actual = insertThenReadWithoutType(data, "date_column", java.sql.Date.class);
    java.sql.Date expected = java.sql.Date.valueOf("1971-12-15");
    assertEquals(expected, actual);
  }

  /**
   * Test the behavior setObject for time columns.
   */
  @Test
  public void testSetLocalTimeAndReadBack() throws SQLException {
    // TODO: fix for binary mode.
    //  Avoid micros truncation in org.postgresql.jdbc.PgResultSet#internalGetObject
    assumeBinaryModeRegular();
    LocalTime data = LocalTime.parse("16:21:51.123456");

    insertWithoutType(data, "time_without_time_zone_column");

    String readBack = readString("time_without_time_zone_column");
    assertEquals("16:21:51.123456", readBack);
  }

  /**
   * Test the behavior setObject for time columns.
   */
  @Test
  public void testSetLocalTimeWithType() throws SQLException {
    LocalTime data = LocalTime.parse("16:21:51");
    Time actual = insertThenReadWithType(data, Types.TIME, "time_without_time_zone_column", Time.class);
    Time expected = Time.valueOf("16:21:51");
    assertEquals(expected, actual);
  }

  /**
   * Test the behavior setObject for time columns.
   */
  @Test
  public void testSetLocalTimeWithoutType() throws SQLException {
    LocalTime data = LocalTime.parse("16:21:51");
    Time actual = insertThenReadWithoutType(data, "time_without_time_zone_column", Time.class);
    Time expected = Time.valueOf("16:21:51");
    assertEquals(expected, actual);
  }

  /**
   * Test the behavior setObject for time columns.
   */
  @Test
  public void testSetOffsetTimeWithType() throws SQLException {
    OffsetTime data = OffsetTime.parse("16:21:51+12:34");
    insertThenReadWithType(data, Types.TIME, "time_with_time_zone_column", Time.class);
  }

  /**
   * Test the behavior setObject for time columns.
   */
  @Test
  public void testSetOffsetTimeWithoutType() throws SQLException {
    OffsetTime data = OffsetTime.parse("16:21:51+12:34");
    insertThenReadWithoutType(data, "time_with_time_zone_column", Time.class);
  }

  private static final class OffsetDateTimeCase {
    final ZoneId dataZone;
    final OffsetDateTime value;

    OffsetDateTimeCase(ZoneId dataZone, OffsetDateTime value) {
      this.dataZone = dataZone;
      this.value = value;
    }
  }
}
