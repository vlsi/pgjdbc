/*
 * Copyright (c) 2004, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.test.jdbc2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.postgresql.test.TestUtil;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Locale;

/**
 * Every Unicode code point that PostgreSQL accepts in text ({@code U+0001} through
 * {@code U+10FFFF}, excluding UTF-16 surrogates) round-trips unchanged through a {@code UTF8}
 * database.
 */
class DatabaseEncodingTest {
  private static final int STEP = 4096;
  private static final int BATCH_SIZE = 128;

  private static final int[][] UNICODE_RANGES = {
      {0x0001, 0xD800},
      {0xE000, 0x10000},
      {0x10000, 0x110000}
  };

  private Connection con;

  @BeforeEach
  void setUp() throws Exception {
    con = TestUtil.openDB();
    TestUtil.createTempTable(con, "testdbencoding",
        "unicode_ordinal integer primary key not null, unicode_string varchar(" + STEP + ")");
    con.setAutoCommit(false);
  }

  @AfterEach
  void tearDown() throws Exception {
    if (con != null) {
      try {
        con.setAutoCommit(true);
      } finally {
        TestUtil.closeDB(con);
      }
    }
  }

  private static String buildCodePointRange(int startCodePoint, int endExclusive) {
    int count = endExclusive - startCodePoint;
    StringBuilder sb = new StringBuilder(startCodePoint >= 0x10000 ? count * 2 : count);
    for (int cp = startCodePoint; cp < endExclusive; cp++) {
      sb.appendCodePoint(cp);
    }
    return sb.toString();
  }

  private static String formatMismatch(int ordinal, String expected, String actual) {
    if (actual == null) {
      return String.format(Locale.ROOT,
          "unicode_ordinal=U+%04X: expected non-null string of length %d, but was null",
          ordinal, expected.length());
    }
    int minLen = Math.min(expected.length(), actual.length());
    int diff = 0;
    while (diff < minLen && expected.charAt(diff) == actual.charAt(diff)) {
      diff++;
    }
    if (diff > 0 && diff < expected.length()
        && Character.isLowSurrogate(expected.charAt(diff))
        && Character.isHighSurrogate(expected.charAt(diff - 1))) {
      diff--;
    }
    return String.format(Locale.ROOT,
        "unicode_ordinal=U+%04X (lengths expected=%d, actual=%d), first diff at char index %d:"
            + " expected %s, actual %s",
        ordinal, expected.length(), actual.length(), diff,
        formatCodePointAt(expected, diff), formatCodePointAt(actual, diff));
  }

  private static String formatCodePointAt(String s, int index) {
    if (index >= s.length()) {
      return "<end>";
    }
    return String.format(Locale.ROOT, "U+%04X", s.codePointAt(index));
  }

  @Test
  void encoding() throws Exception {
    String databaseEncoding = TestUtil.queryForString(con, "SELECT getdatabaseencoding()");
    assumeTrue("UTF8".equals(databaseEncoding), "Database encoding must be UTF8");

    try (PreparedStatement insert = con.prepareStatement(
        "INSERT INTO testdbencoding(unicode_ordinal, unicode_string) VALUES (?,?)")) {
      int pending = 0;
      for (int[] range : UNICODE_RANGES) {
        for (int start = range[0]; start < range[1]; start += STEP) {
          int end = Math.min(start + STEP, range[1]);
          insert.setInt(1, start);
          insert.setString(2, buildCodePointRange(start, end));
          insert.addBatch();
          if (++pending == BATCH_SIZE) {
            insert.executeBatch();
            pending = 0;
          }
        }
      }
      if (pending > 0) {
        insert.executeBatch();
      }
    }

    con.commit();

    try (Statement stmt = con.createStatement();
        ResultSet rs = stmt.executeQuery(
            "SELECT unicode_ordinal, unicode_string FROM testdbencoding ORDER BY unicode_ordinal")) {
      for (int[] range : UNICODE_RANGES) {
        for (int start = range[0]; start < range[1]; start += STEP) {
          int end = Math.min(start + STEP, range[1]);
          int ordinal = start;
          assertTrue(rs.next(), () -> "missing row for unicode_ordinal=" + ordinal);
          assertEquals(ordinal, rs.getInt(1), "unicode_ordinal");

          String expected = buildCodePointRange(start, end);
          String actual = rs.getString(2);
          if (!expected.equals(actual)) {
            fail(formatMismatch(ordinal, expected, actual));
          }
        }
      }
      assertFalse(rs.next(), "unexpected extra row");
    }
  }
}
