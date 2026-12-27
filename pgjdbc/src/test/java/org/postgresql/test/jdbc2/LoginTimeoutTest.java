/*
 * Copyright (c) 2005, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.test.jdbc2;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.postgresql.Driver;
import org.postgresql.PGProperty;
import org.postgresql.test.TestUtil;
import org.postgresql.test.annotations.DisableLogger;
import org.postgresql.util.PSQLState;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

class LoginTimeoutTest {
  @Test
  void intTimeout() throws Exception {
    testWithLoginTimeout("10");
  }

  @Test
  void floatTimeout() throws Exception {
    testWithLoginTimeout("10.0");
  }

  @Test
  void zeroTimeout() throws Exception {
    testWithLoginTimeout("0");
  }

  @Test
  void negativeTimeout() throws Exception {
    testWithLoginTimeout("-1");
  }

  @Test
  @DisableLogger(Driver.class)
  void badTimeout() throws Exception {
    testWithLoginTimeout("zzzz");
  }

  private static void testWithLoginTimeout(String value) throws SQLException {
    Properties props = new Properties();
    PGProperty.LOGIN_TIMEOUT.set(props, value);

    try (Connection conn = TestUtil.openDB(props); ) {
      assertTrue(conn.isValid(1), () -> "Connection should be valid when connecting with "
          + PGProperty.LOGIN_TIMEOUT.name() + " = " + value);
    }
  }

  @Test
  void timeoutOccurs() throws Exception {
    // A listening socket completes the TCP handshake in the kernel without accept(), leaving the
    // driver blocked waiting for a backend reply until loginTimeout fires.
    try (ServerSocket server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
      String host = server.getInetAddress().getHostAddress();
      String urlHost = host.contains(":") ? "[" + host + "]" : host;
      String url = "jdbc:postgresql://" + urlHost + ":" + server.getLocalPort() + "/dummy";
      Properties props = new Properties();
      PGProperty.USER.set(props, "dummy");
      PGProperty.LOGIN_TIMEOUT.set(props, "0.1");

      long startNanos = System.nanoTime();
      SQLException e = assertTimeoutPreemptively(Duration.ofSeconds(30),
          () -> assertThrows(SQLException.class, () -> DriverManager.getConnection(url, props)),
          "getConnection with loginTimeout=0.1 against a server that never replies");
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

      assertAll(
          () -> assertEquals(PSQLState.CONNECTION_UNABLE_TO_CONNECT.getState(), e.getSQLState(),
              () -> "loginTimeout failure SQLState; exception was: " + e),
          () -> assertNull(e.getCause(),
              () -> "loginTimeout failure has no transport cause; exception was: " + e),
          () -> assertTrue(elapsedMs >= 100,
              () -> "loginTimeout=0.1 must not expire before 100 ms, expired after "
                  + elapsedMs + " ms")
      );
    }
  }
}
