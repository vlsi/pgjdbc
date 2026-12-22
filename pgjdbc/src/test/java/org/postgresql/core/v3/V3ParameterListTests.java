/*
 * Copyright (c) 2003, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.core.v3;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.sql.SQLException;

/**
 * Test cases to make sure the parameterlist implementation works as expected.
 *
 * @author Jeremy Whiting jwhiting@redhat.com
 *
 */
class V3ParameterListTests {
  private TypeTransferModeRegistry transferModeRegistry;

  @BeforeEach
  void setUp() throws Exception {
    transferModeRegistry = new TypeTransferModeRegistry() {
        @Override
        public boolean useBinaryForSend(int oid) {
          return false;
        }

        @Override
        public boolean useBinaryForReceive(int oid) {
          return false;
        }
    };
  }

  /**
   * Test to check the merging of two collections of parameters. All elements
   * are kept.
   *
   * @throws SQLException
   *           raised exception if setting parameter fails.
   */
  @Test
  void mergeOfParameterLists() throws SQLException {
    SimpleParameterList s1SPL = new SimpleParameterList(8, transferModeRegistry);
    s1SPL.setIntParameter(1, 1);
    s1SPL.setIntParameter(2, 2);
    s1SPL.setIntParameter(3, 3);
    s1SPL.setIntParameter(4, 4);

    SimpleParameterList s2SPL = new SimpleParameterList(4, transferModeRegistry);
    s2SPL.setIntParameter(1, 5);
    s2SPL.setIntParameter(2, 6);
    s2SPL.setIntParameter(3, 7);
    s2SPL.setIntParameter(4, 8);

    s1SPL.appendAll(s2SPL);
    assertEquals(
        "<[('1'::int4) ,('2'::int4) ,('3'::int4) ,('4'::int4) ,('5'::int4) ,('6'::int4) ,('7'::int4) ,('8'::int4)]>", s1SPL.toString(), "Expected string representation of values does not match outcome.");
  }

  @Test
  void byteaStreamBoundInRangeIsReadAtBindTime() throws SQLException {
    SimpleParameterList parameters = new SimpleParameterList(1, transferModeRegistry);
    ByteArrayInputStream stream = new ByteArrayInputStream(new byte[]{1, 2, 3, 4});

    parameters.setBytea(1, stream);

    assertEquals(0, stream.available(), "bytes left in the stream after setBytea(1, stream)");
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 2})
  void byteaStreamBoundOutOfRangeIsRejectedUnread(int index) {
    SimpleParameterList parameters = new SimpleParameterList(1, transferModeRegistry);
    ByteArrayInputStream stream = new ByteArrayInputStream(new byte[]{1, 2, 3, 4});

    PSQLException e = assertThrows(PSQLException.class, () -> parameters.setBytea(index, stream));

    assertAll(
        () -> assertEquals(PSQLState.INVALID_PARAMETER_VALUE.getState(), e.getSQLState(),
            "SQLState of setBytea(" + index + ", stream)"),
        () -> assertEquals(4, stream.available(),
            "bytes left in the stream after setBytea(" + index + ", stream)"));
  }

  @Test
  void textStreamBoundInRangeIsReadAtBindTime() throws SQLException {
    SimpleParameterList parameters = new SimpleParameterList(1, transferModeRegistry);
    ByteArrayInputStream stream = new ByteArrayInputStream(new byte[]{'a', 'b', 'c', 'd'});

    parameters.setText(1, stream);

    assertEquals(0, stream.available(), "bytes left in the stream after setText(1, stream)");
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 2})
  void textStreamBoundOutOfRangeIsRejectedUnread(int index) {
    SimpleParameterList parameters = new SimpleParameterList(1, transferModeRegistry);
    ByteArrayInputStream stream = new ByteArrayInputStream(new byte[]{'a', 'b', 'c', 'd'});

    PSQLException e = assertThrows(PSQLException.class, () -> parameters.setText(index, stream));

    assertAll(
        () -> assertEquals(PSQLState.INVALID_PARAMETER_VALUE.getState(), e.getSQLState(),
            "SQLState of setText(" + index + ", stream)"),
        () -> assertEquals(4, stream.available(),
            "bytes left in the stream after setText(" + index + ", stream)"));
  }
}
