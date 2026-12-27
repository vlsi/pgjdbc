/*
 * Copyright (c) 2004, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.test.jdbc2;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.postgresql.PGProperty;
import org.postgresql.core.KeyedSocketFactory;
import org.postgresql.test.TestUtil;
import org.postgresql.util.PSQLState;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

class ConnectTimeoutTest {
  // Differs from the 10 s default and leaves 50 s for CI scheduling without sleeping.
  private static final int CONNECT_TIMEOUT = 100;

  @BeforeEach
  void setUp() throws Exception {
    TestUtil.initDriver();
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "10.255.255.1:5432",
      "10.255.255.2:5432,10.255.255.3:5432,10.255.255.4:5432"
  })
  void connectTimeoutIsPassedToSocketForEachHost(String hostList) {
    final Properties props = new Properties();
    PGProperty.USER.set(props, TestUtil.getUser());
    PGProperty.PASSWORD.set(props, TestUtil.getPassword());
    PGProperty.CONNECT_TIMEOUT.set(props, CONNECT_TIMEOUT);
    PGProperty.HOST_RECHECK_SECONDS.set(props, 0);
    PGProperty.SSL_MODE.set(props, "disable");

    final Map<String, List<Integer>> recorded = new LinkedHashMap<>();
    try (KeyedSocketFactory.Registration ignored = KeyedSocketFactory.register(
        props, () -> new ImmediateTimeoutSocket(recorded))) {
      SQLException e = assertThrows(SQLException.class,
          () -> DriverManager.getConnection("jdbc:postgresql://" + hostList + "/test", props));

      final long connectTimeoutMillis = CONNECT_TIMEOUT * 1000L;
      final long minExpectedMillis = connectTimeoutMillis / 2;

      assertAll(
          () -> assertEquals(PSQLState.CONNECTION_UNABLE_TO_CONNECT.getState(), e.getSQLState(),
              () -> "connect failure SQLState for " + hostList + "; exception was: " + e),
          () -> assertInstanceOf(SocketTimeoutException.class, e.getCause(),
              () -> "connect failure cause for " + hostList + "; exception was: " + e),
          () -> assertAll(Arrays.stream(hostList.split(",")).map(host -> () -> {
            final List<Integer> timeouts = recorded.get(host);
            assertNotNull(timeouts,
                () -> "Socket.connect was not called for " + host + " in " + hostList);
            assertEquals(1, timeouts.size(),
                () -> "Socket.connect attempt count for " + host);
            final int actualTimeout = timeouts.get(0);
            assertTrue(
                actualTimeout > minExpectedMillis && actualTimeout <= connectTimeoutMillis,
                () -> "Socket.connect timeout for " + host + " must be in ("
                    + minExpectedMillis + ", " + connectTimeoutMillis
                    + "] ms (the driver subtracts the time already spent on the host), was "
                    + actualTimeout + " ms");
          }))
      );
    }
  }

  private static final class ImmediateTimeoutSocket extends Socket {
    private final Map<String, List<Integer>> recorded;

    ImmediateTimeoutSocket(Map<String, List<Integer>> recorded) {
      this.recorded = recorded;
    }

    @Override
    public void connect(SocketAddress endpoint, int timeout) throws IOException {
      if (!(endpoint instanceof InetSocketAddress)) {
        throw new IllegalArgumentException(
            "Unexpected endpoint type: " + endpoint.getClass().getName());
      }
      InetSocketAddress address = (InetSocketAddress) endpoint;
      recorded.computeIfAbsent(address.getHostString() + ":" + address.getPort(),
          k -> new ArrayList<>()).add(timeout);
      throw new SocketTimeoutException("connect timed out");
    }
  }
}
