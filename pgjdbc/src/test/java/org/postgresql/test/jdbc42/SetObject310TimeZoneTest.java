/*
 * Copyright (c) 2026, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.test.jdbc42;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.postgresql.PGConnection;
import org.postgresql.PGProperty;
import org.postgresql.core.Oid;
import org.postgresql.jdbc.PreferQueryMode;
import org.postgresql.jdbc.TimestampUtils;
import org.postgresql.test.TestUtil;
import org.postgresql.test.jdbc2.BaseTest4;
import org.postgresql.util.ByteConverter;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.TimeZone;

/**
 * {@code LocalDateTime} and {@code OffsetDateTime} serialization and decoding do not depend on
 * {@link TimeZone#getDefault()}.
 */
@Isolated("Uses TimeZone.setDefault")
class SetObject310TimeZoneTest {
  private static final long PG_EPOCH_SECONDS =
      LocalDate.of(2000, 1, 1).atStartOfDay().toEpochSecond(ZoneOffset.UTC);

  private static final List<String> REPRESENTATIVE_DEFAULT_ZONES = Arrays.asList(
      "Europe/Moscow",
      "America/Adak",
      "Pacific/Apia",
      "GMT-12",
      "GMT+13"
  );

  private static final List<String> REPRESENTATIVE_DATES = Arrays.asList(
      "2000-03-26T02:00:00",
      "2000-10-29T02:00:00",
      "1950-07-20T02:00:00",
      "1582-09-30T00:00:00",
      "2015-07-31T00:00:00.000001"
  );

  private TimeZone originalTimeZone;

  @BeforeEach
  void saveDefaultTimeZone() {
    originalTimeZone = TimeZone.getDefault();
  }

  @AfterEach
  void restoreDefaultTimeZone() {
    TimeZone.setDefault(originalTimeZone);
  }

  @Test
  void localDateTimeFormattingAndBinaryDecodingIgnoreDefaultTimeZone() throws SQLException {
    TimestampUtils timestampUtils =
        new TimestampUtils(false, () -> TimeZone.getTimeZone(ZoneOffset.UTC));
    List<String> zoneIds = SetObject310Test.getZoneIdsToTest();
    List<String> dates = SetObject310Test.getDatesToTest();
    List<String> mismatches = new ArrayList<>();
    int totalMismatches = 0;

    for (String zoneId : zoneIds) {
      TimeZone.setDefault(TimeZone.getTimeZone(zoneId));
      for (String date : dates) {
        LocalDateTime value = LocalDateTime.parse(date);
        String expected = date.replace('T', ' ');
        String formatted = timestampUtils.toString(value);
        if (!Objects.equals(expected, formatted)) {
          totalMismatches++;
          if (mismatches.size() < SetObject310Test.MAX_REPORTED_MISMATCHES) {
            mismatches.add("toString(LocalDateTime=" + value + ") with TimeZone.default=" + zoneId
                + ": expected <" + expected + "> but was <" + formatted + ">");
          }
        }
        byte[] binary = toPgTimestampBin(value.toInstant(ZoneOffset.UTC));
        LocalDateTime decoded = timestampUtils.toLocalDateTimeBin(binary);
        if (!Objects.equals(value, decoded)) {
          totalMismatches++;
          if (mismatches.size() < SetObject310Test.MAX_REPORTED_MISMATCHES) {
            mismatches.add("toLocalDateTimeBin(LocalDateTime=" + value + ") with TimeZone.default="
                + zoneId + ": expected <" + value + "> but was <" + decoded + ">");
          }
        }
      }
    }

    SetObject310Test.assertNoMismatches(
        mismatches, totalMismatches, "localDateTimeFormattingAndBinaryDecodingIgnoreDefaultTimeZone");
  }

  @Test
  void offsetDateTimeFormattingAndBinaryDecodingIgnoreDefaultTimeZone() throws SQLException {
    TimestampUtils timestampUtils =
        new TimestampUtils(false, () -> TimeZone.getTimeZone(ZoneOffset.UTC));
    List<String> zoneIds = SetObject310Test.getZoneIdsToTest();
    List<String> dates = SetObject310Test.getDatesToTest();
    List<String> mismatches = new ArrayList<>();
    int totalMismatches = 0;

    for (int z = 0; z < zoneIds.size(); z++) {
      String defaultZoneId = zoneIds.get(z);
      TimeZone.setDefault(TimeZone.getTimeZone(defaultZoneId));
      for (int d = 0; d < dates.size(); d++) {
        String dataZoneId = zoneIds.get((z + d) % zoneIds.size());
        OffsetDateTime value =
            LocalDateTime.parse(dates.get(d)).atZone(ZoneId.of(dataZoneId)).toOffsetDateTime();
        OffsetDateTime expectedUtc = value.withOffsetSameInstant(ZoneOffset.UTC);
        String formatted = timestampUtils.toString(value);
        totalMismatches += checkParsedOffsetDateTime(
            value, formatted,
            "toString(OffsetDateTime=" + value + ", dataZone=" + dataZoneId
                + ") with TimeZone.default=" + defaultZoneId,
            mismatches);

        byte[] binary = toPgTimestampBin(value.toInstant());
        OffsetDateTime decodedBin = timestampUtils.toOffsetDateTimeBin(binary);
        if (!Objects.equals(expectedUtc, decodedBin)) {
          totalMismatches++;
          if (mismatches.size() < SetObject310Test.MAX_REPORTED_MISMATCHES) {
            mismatches.add("toOffsetDateTimeBin(OffsetDateTime=" + value + ", dataZone="
                + dataZoneId + ") with TimeZone.default=" + defaultZoneId
                + ": expected <" + expectedUtc + "> but was <" + decodedBin + ">");
          }
        }

        String formattedBin = timestampUtils.toStringOffsetDateTime(binary);
        totalMismatches += checkParsedOffsetDateTime(
            expectedUtc, formattedBin,
            "toStringOffsetDateTime(OffsetDateTime=" + value + ", dataZone=" + dataZoneId
                + ") with TimeZone.default=" + defaultZoneId,
            mismatches);
      }
    }

    SetObject310Test.assertNoMismatches(
        mismatches, totalMismatches, "offsetDateTimeFormattingAndBinaryDecodingIgnoreDefaultTimeZone");
  }

  private static int checkParsedOffsetDateTime(
      OffsetDateTime expected, String raw, String context, List<String> mismatches) {
    try {
      OffsetDateTime actual = SetObject310Test.parseBackendTimestamp(raw);
      if (expected.equals(actual)) {
        return 0;
      }
      if (mismatches.size() < SetObject310Test.MAX_REPORTED_MISMATCHES) {
        mismatches.add(context + ", raw=" + raw
            + ": expected <" + expected + "> but was <" + actual + ">");
      }
      return 1;
    } catch (RuntimeException e) {
      if (mismatches.size() < SetObject310Test.MAX_REPORTED_MISMATCHES) {
        mismatches.add(context + ", raw=" + raw + ": threw " + e);
      }
      return 1;
    }
  }

  @ParameterizedTest
  @EnumSource(BaseTest4.BinaryMode.class)
  void setObjectRoundTripIgnoresDefaultTimeZone(BaseTest4.BinaryMode binaryMode) throws Exception {
    Properties props = new Properties();
    if (binaryMode == BaseTest4.BinaryMode.FORCE) {
      PGProperty.PREPARE_THRESHOLD.set(props, -1);
      PGProperty.BINARY_TRANSFER_ENABLE.set(props, Oid.BOOL);
    }

    try (Connection con = TestUtil.openDB(props)) {
      PreferQueryMode preferQueryMode = con.unwrap(PGConnection.class).getPreferQueryMode();
      if (binaryMode == BaseTest4.BinaryMode.FORCE) {
        assumeTrue(
            preferQueryMode != PreferQueryMode.SIMPLE,
            "BinaryMode.FORCE is not used in simple query mode");
      }

      TestUtil.createTempTable(con, "testsetobj310tz",
          "id integer,"
              + "ts_no_type timestamp without time zone,"
              + "ts_with_type timestamp without time zone,"
              + "tstz_no_type timestamp with time zone,"
              + "tstz_with_type timestamp with time zone");

      List<Executable> assertions = new ArrayList<>();
      con.setAutoCommit(false);
      try (PreparedStatement insertPs = con.prepareStatement(
          "INSERT INTO testsetobj310tz"
              + " (id, ts_no_type, ts_with_type, tstz_no_type, tstz_with_type)"
              + " VALUES (?, ?, ?, ?, ?)");
           Statement st = con.createStatement()) {
        int id = 0;
        List<RowExpectation> expectations = new ArrayList<>();
        for (int z = 0; z < REPRESENTATIVE_DEFAULT_ZONES.size(); z++) {
          String defaultZoneId = REPRESENTATIVE_DEFAULT_ZONES.get(z);
          String dataZoneId = REPRESENTATIVE_DEFAULT_ZONES.get((z + 1) % REPRESENTATIVE_DEFAULT_ZONES.size());
          TimeZone.setDefault(TimeZone.getTimeZone(defaultZoneId));
          ZoneId dataZone = ZoneId.of(dataZoneId);
          for (String date : REPRESENTATIVE_DATES) {
            LocalDateTime localDateTime = LocalDateTime.parse(date);
            OffsetDateTime offsetDateTime = localDateTime.atZone(dataZone).toOffsetDateTime();
            insertPs.setInt(1, id++);
            insertPs.setObject(2, localDateTime);
            insertPs.setObject(3, localDateTime, Types.TIMESTAMP);
            insertPs.setObject(4, offsetDateTime);
            insertPs.setObject(5, offsetDateTime, Types.TIMESTAMP_WITH_TIMEZONE);
            insertPs.addBatch();
            expectations.add(new RowExpectation(
                defaultZoneId, dataZoneId, localDateTime, date.replace('T', ' '), offsetDateTime));
          }
        }
        insertPs.executeBatch();

        for (String readZoneId : Arrays.asList("Europe/Moscow", "Pacific/Apia")) {
          TimeZone.setDefault(TimeZone.getTimeZone(readZoneId));
          int rowIndex = 0;
          try (ResultSet rs = st.executeQuery(
              "SELECT ts_no_type, ts_with_type, tstz_no_type, tstz_with_type"
                  + " FROM testsetobj310tz ORDER BY id")) {
            while (rs.next()) {
              if (rowIndex < expectations.size()) {
                RowExpectation expected = expectations.get(rowIndex);
                String tsNoType = rs.getString(1);
                String tsWithType = rs.getString(2);
                String tstzNoType = rs.getString(3);
                String tstzWithType = rs.getString(4);
                Instant expectedInstant = expected.offsetDateTime.toInstant();

                assertions.add(() -> assertEquals(
                    expected.expectedLocalString,
                    tsNoType,
                    () -> "LocalDateTime=" + expected.localDateTime
                        + ", insertDefaultZone=" + expected.defaultZoneId
                        + ", readDefaultZone=" + readZoneId + ", setObject(int, Object)"));
                assertions.add(() -> assertEquals(
                    expected.expectedLocalString,
                    tsWithType,
                    () -> "LocalDateTime=" + expected.localDateTime
                        + ", insertDefaultZone=" + expected.defaultZoneId
                        + ", readDefaultZone=" + readZoneId
                        + ", setObject(int, Object, TIMESTAMP)"));
                assertions.add(() -> assertEquals(
                    expectedInstant,
                    SetObject310Test.parseBackendTimestamp(tstzNoType).toInstant(),
                    () -> "OffsetDateTime=" + expected.offsetDateTime
                        + " (dataZone=" + expected.dataZoneId + ")"
                        + ", insertDefaultZone=" + expected.defaultZoneId
                        + ", readDefaultZone=" + readZoneId + ", raw=" + tstzNoType
                        + ", setObject(int, Object)"));
                assertions.add(() -> assertEquals(
                    expectedInstant,
                    SetObject310Test.parseBackendTimestamp(tstzWithType).toInstant(),
                    () -> "OffsetDateTime=" + expected.offsetDateTime
                        + " (dataZone=" + expected.dataZoneId + ")"
                        + ", insertDefaultZone=" + expected.defaultZoneId
                        + ", readDefaultZone=" + readZoneId + ", raw=" + tstzWithType
                        + ", setObject(int, Object, TIMESTAMP_WITH_TIMEZONE)"));
              }
              rowIndex++;
            }
          }
          int actualRows = rowIndex;
          assertions.add(() -> assertEquals(
              expectations.size(),
              actualRows,
              () -> "Row count from testsetobj310tz with readDefaultZone=" + readZoneId));
        }
      } finally {
        try {
          con.rollback();
        } finally {
          con.setAutoCommit(true);
        }
      }

      assertAll(assertions);
    }
  }

  private static byte[] toPgTimestampBin(Instant instant) {
    long pgSeconds = instant.getEpochSecond() - PG_EPOCH_SECONDS;
    long micros = Math.addExact(Math.multiplyExact(pgSeconds, 1_000_000L), instant.getNano() / 1_000L);
    byte[] bytes = new byte[8];
    ByteConverter.int8(bytes, 0, micros);
    return bytes;
  }

  private static final class RowExpectation {
    final String defaultZoneId;
    final String dataZoneId;
    final LocalDateTime localDateTime;
    final String expectedLocalString;
    final OffsetDateTime offsetDateTime;

    RowExpectation(
        String defaultZoneId,
        String dataZoneId,
        LocalDateTime localDateTime,
        String expectedLocalString,
        OffsetDateTime offsetDateTime) {
      this.defaultZoneId = defaultZoneId;
      this.dataZoneId = dataZoneId;
      this.localDateTime = localDateTime;
      this.expectedLocalString = expectedLocalString;
      this.offsetDateTime = offsetDateTime;
    }
  }
}
