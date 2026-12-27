/*
 * Copyright (c) 2021, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.test.jdbc4;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.postgresql.PGProperty;
import org.postgresql.test.TestUtil;
import org.postgresql.test.annotations.EnabledForServerVersionRange;
import org.postgresql.test.util.StrangeProxyServer;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.sql.Connection;
import java.util.Arrays;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

@EnabledForServerVersionRange(gte = "9.4")
public class ConnectionValidTimeoutTest {
  private static final long EARLY_WAKEUP_TOLERANCE_MILLIS = 100L;
  private static final long SCHEDULING_SLACK_MILLIS = 1000L;

  public static Iterable<Object[]> data() {
    return Arrays.asList(new Object[][]{
      {500, 3, 500},
      {3000, 1, 1000},
      {0, 1, 1000},
      {500, 0, 500},
    });
  }

  @MethodSource("data")
  @ParameterizedTest
  @Execution(ExecutionMode.CONCURRENT)
  @Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void isValidRespectsSmallerTimeout(int networkTimeoutMillis, int validationTimeoutSeconds, int expectedTimeoutMillis) throws Exception {
    try (StrangeProxyServer proxyServer = new StrangeProxyServer(TestUtil.getServer(), TestUtil.getPort())) {
      final Properties props = new Properties();
      TestUtil.setTestUrlProperty(props, PGProperty.PG_HOST, "localhost");
      TestUtil.setTestUrlProperty(props, PGProperty.PG_PORT, String.valueOf(proxyServer.getServerPort()));
      try (Connection conn = TestUtil.openDB(props)) {
        assertTrue(conn.isValid(validationTimeoutSeconds), "Connection through proxy should be valid");

        conn.setNetworkTimeout(null, networkTimeoutMillis);
        assertTrue(conn.isValid(validationTimeoutSeconds), "Connection through proxy should still be valid");
        assertEquals(networkTimeoutMillis, conn.getNetworkTimeout(),
            () -> "networkTimeout should be preserved after isValid(" + validationTimeoutSeconds + ")");

        proxyServer.stopForwardingAllClients();

        long start = System.nanoTime();
        boolean result = conn.isValid(validationTimeoutSeconds);
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertAll(
            () -> assertFalse(result, "Broken connection should not be valid"),
            () -> assertThat(
                "isValid(" + validationTimeoutSeconds + ") duration in ms (networkTimeout=" + networkTimeoutMillis + " ms)",
                elapsedMillis,
                allOf(
                    greaterThanOrEqualTo(expectedTimeoutMillis - EARLY_WAKEUP_TOLERANCE_MILLIS),
                    lessThanOrEqualTo(expectedTimeoutMillis + SCHEDULING_SLACK_MILLIS)))
        );
      }
    }
  }
}
