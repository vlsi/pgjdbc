/*
 * Copyright (c) 2026, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.core.v3;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.postgresql.PGProperty;
import org.postgresql.core.CannedSocketFactory;
import org.postgresql.core.KeyedSocketFactory;
import org.postgresql.util.HostSpec;
import org.postgresql.util.PSQLState;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

class ConnectionFactoryConnectTimeoutTest {
  /**
   * Starts near {@link Long#MAX_VALUE} so advancing the fake clock crosses overflow, matching
   * {@link System#nanoTime()} wrap-around behavior.
   */
  private static final long INITIAL_NANOS = Long.MAX_VALUE - TimeUnit.MILLISECONDS.toNanos(200);

  private static final byte[] AUTH_ERROR_28000 = buildAuthError28000(false);
  private static final byte[] SSL_REFUSED_THEN_AUTH_ERROR_28000 = buildAuthError28000(true);

  private static byte[] buildAuthError28000(boolean prefixSslRefused) {
    ByteArrayOutputStream script = new ByteArrayOutputStream();
    if (prefixSslRefused) {
      script.write('N');
    }
    // ErrorResponse: type 'E', length 22 = 4 (length) + "SFATAL\0" (7) + "C28000\0" (7)
    // + "Mx\0" (3) + terminating zero byte (1).
    script.write('E');
    script.write(0);
    script.write(0);
    script.write(0);
    script.write(22);
    byte[] fields = "SFATAL\0C28000\0Mx\0\0".getBytes(StandardCharsets.US_ASCII);
    script.write(fields, 0, fields.length);
    return script.toByteArray();
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "10.255.255.1:5432",
      "10.255.255.2:5432,10.255.255.3:5432,10.255.255.4:5432"
  })
  void eachHostGetsTheFullConnectTimeout(String hostList) {
    HostSpec[] hostSpecs = parseHosts(hostList);
    Properties props = baseProperties(1, "disable");
    AtomicLong clockNanos = new AtomicLong(INITIAL_NANOS);
    Map<String, List<Integer>> recorded = new LinkedHashMap<>();

    try (KeyedSocketFactory.Registration ignored = KeyedSocketFactory.register(
        props, () -> new ConnectTimeoutSocket(recorded, clockNanos))) {
      ConnectionFactoryImpl factory = new ConnectionFactoryImpl(clockNanos::get);
      SQLException e = assertThrows(SQLException.class,
          () -> factory.openConnectionImpl(hostSpecs, props));

      List<String> expectedHosts = Arrays.asList(hostList.split(","));
      assertAll(
          () -> assertEquals(PSQLState.CONNECTION_UNABLE_TO_CONNECT.getState(), e.getSQLState(),
              () -> "connect failure SQLState for " + hostList + "; exception was: " + e),
          () -> assertInstanceOf(SocketTimeoutException.class, e.getCause(),
              () -> "connect failure cause for " + hostList + "; exception was: " + e),
          () -> assertEquals(expectedHosts, new ArrayList<>(recorded.keySet()),
              "hosts attempted in order"),
          () -> assertAll(expectedHosts.stream().map(host -> () -> assertEquals(
              Collections.singletonList(1000),
              recorded.get(host),
              () -> "recorded Socket.connect timeouts (ms) for " + host)))
      );
    }
  }

  @ParameterizedTest
  @CsvSource({
      "2,  600, 2000, 1400",
      "1, 1000, 1000,    1",
      "1, 1500, 1000,    1",
      "0, 5000,    0,    0"
  })
  void sslFallbackGetsTheRemainingConnectTimeout(
      int connectTimeoutSeconds, long sslElapsedMs, int expectedFirstMs, int expectedFallbackMs) {
    HostSpec[] hostSpecs = parseHosts("10.255.255.5:5432");
    Properties props = baseProperties(connectTimeoutSeconds, "prefer");
    AtomicLong clockNanos = new AtomicLong(INITIAL_NANOS);
    Map<String, List<Integer>> recorded = new LinkedHashMap<>();

    try (KeyedSocketFactory.Registration ignored = KeyedSocketFactory.register(
        props,
        () -> new RetryThenConnectTimeoutSocket(
            recorded, clockNanos, sslElapsedMs, RetryTrigger.PREFER_SSL_TIMEOUT))) {
      ConnectionFactoryImpl factory = new ConnectionFactoryImpl(clockNanos::get);
      SQLException e = assertThrows(SQLException.class,
          () -> factory.openConnectionImpl(hostSpecs, props));

      assertAll(
          () -> assertEquals(PSQLState.CONNECTION_UNABLE_TO_CONNECT.getState(), e.getSQLState(),
              () -> "connect failure SQLState; exception was: " + e),
          () -> assertInstanceOf(SocketTimeoutException.class, e.getCause(),
              () -> "connect failure cause; exception was: " + e),
          () -> assertEquals(
              Arrays.asList(expectedFirstMs, expectedFallbackMs),
              recorded.get("10.255.255.5:5432"),
              () -> "recorded timeouts (ms) for connectTimeout=" + connectTimeoutSeconds
                  + "s after " + sslElapsedMs + " ms")
      );
    }
  }

  @Test
  void connectTimeoutRestartsOnTheNextHostAfterSslFallback() {
    HostSpec[] hostSpecs = parseHosts("10.255.255.2:5432,10.255.255.3:5432");
    Properties props = baseProperties(2, "prefer");
    AtomicLong clockNanos = new AtomicLong(INITIAL_NANOS);
    Map<String, List<Integer>> recorded = new LinkedHashMap<>();

    try (KeyedSocketFactory.Registration ignored = KeyedSocketFactory.register(
        props,
        () -> new RetryThenConnectTimeoutSocket(
            recorded, clockNanos, 600, RetryTrigger.PREFER_SSL_TIMEOUT))) {
      ConnectionFactoryImpl factory = new ConnectionFactoryImpl(clockNanos::get);
      SQLException e = assertThrows(SQLException.class,
          () -> factory.openConnectionImpl(hostSpecs, props));

      assertAll(
          () -> assertEquals(PSQLState.CONNECTION_UNABLE_TO_CONNECT.getState(), e.getSQLState(),
              () -> "connect failure SQLState; exception was: " + e),
          () -> assertInstanceOf(SocketTimeoutException.class, e.getCause(),
              () -> "connect failure cause; exception was: " + e),
          () -> assertEquals(Arrays.asList(2000, 1400), recorded.get("10.255.255.2:5432"),
              "host 1 SSL attempt then plaintext fallback after 600 ms"),
          () -> assertEquals(Arrays.asList(2000, 1400), recorded.get("10.255.255.3:5432"),
              "host 2 full connectTimeout again on SSL attempt then plaintext fallback after 600 ms")
      );
    }
  }

  @ParameterizedTest
  @EnumSource(RetryTrigger.class)
  void withinHostRetryDeductsElapsedConnectTimeout(RetryTrigger trigger) {
    HostSpec[] hostSpecs = parseHosts("10.255.255.6:5432");
    Properties props = baseProperties(2, trigger.sslMode);
    AtomicLong clockNanos = new AtomicLong(INITIAL_NANOS);
    Map<String, List<Integer>> recorded = new LinkedHashMap<>();

    try (KeyedSocketFactory.Registration ignored = KeyedSocketFactory.register(
        props, () -> new RetryThenConnectTimeoutSocket(recorded, clockNanos, 600, trigger))) {
      ConnectionFactoryImpl factory = new ConnectionFactoryImpl(clockNanos::get);
      SQLException e = assertThrows(SQLException.class,
          () -> factory.openConnectionImpl(hostSpecs, props));

      assertAll(
          () -> assertEquals(trigger.expectedSqlState, e.getSQLState(),
              () -> "SQLState for " + trigger + "; exception was: " + e),
          () -> assertEquals(Arrays.asList(2000, 1400), recorded.get("10.255.255.6:5432"),
              () -> "recorded timeouts (ms) for " + trigger)
      );
    }
  }

  enum RetryTrigger {
    PREFER_SSL_TIMEOUT("prefer", PSQLState.CONNECTION_UNABLE_TO_CONNECT.getState()) {
      @Override
      InputStream firstAttemptInput(AtomicLong clockNanos, long elapsedMs) {
        return new ClockAdvancingFailingInputStream(
            clockNanos, elapsedMs, new SocketTimeoutException("SSL negotiation timed out"));
      }
    },
    PREFER_AUTH_REJECTED("prefer", PSQLState.INVALID_AUTHORIZATION_SPECIFICATION.getState()) {
      @Override
      InputStream firstAttemptInput(AtomicLong clockNanos, long elapsedMs) {
        return new ClockAdvancingScriptInputStream(
            clockNanos, elapsedMs, SSL_REFUSED_THEN_AUTH_ERROR_28000);
      }
    },
    ALLOW_IO_FAILURE("allow", PSQLState.CONNECTION_UNABLE_TO_CONNECT.getState()) {
      @Override
      InputStream firstAttemptInput(AtomicLong clockNanos, long elapsedMs) {
        return new ClockAdvancingFailingInputStream(
            clockNanos, elapsedMs, new IOException("connection reset"));
      }
    },
    ALLOW_AUTH_REJECTED("allow", PSQLState.INVALID_AUTHORIZATION_SPECIFICATION.getState()) {
      @Override
      InputStream firstAttemptInput(AtomicLong clockNanos, long elapsedMs) {
        return new ClockAdvancingScriptInputStream(clockNanos, elapsedMs, AUTH_ERROR_28000);
      }
    };

    final String sslMode;
    final String expectedSqlState;

    RetryTrigger(String sslMode, String expectedSqlState) {
      this.sslMode = sslMode;
      this.expectedSqlState = expectedSqlState;
    }

    abstract InputStream firstAttemptInput(AtomicLong clockNanos, long elapsedMs);
  }

  private static Properties baseProperties(int connectTimeoutSeconds, String sslMode) {
    Properties props = new Properties();
    PGProperty.USER.set(props, "test");
    PGProperty.PG_DBNAME.set(props, "test");
    PGProperty.CONNECT_TIMEOUT.set(props, connectTimeoutSeconds);
    PGProperty.HOST_RECHECK_SECONDS.set(props, 0);
    PGProperty.SSL_MODE.set(props, sslMode);
    PGProperty.GSS_ENC_MODE.set(props, "disable");
    return props;
  }

  private static HostSpec[] parseHosts(String hostList) {
    String[] entries = hostList.split(",");
    HostSpec[] specs = new HostSpec[entries.length];
    for (int i = 0; i < entries.length; i++) {
      int colon = entries[i].lastIndexOf(':');
      specs[i] = new HostSpec(
          entries[i].substring(0, colon),
          Integer.parseInt(entries[i].substring(colon + 1)));
    }
    return specs;
  }

  private static String recordTimeout(
      Map<String, List<Integer>> recorded, SocketAddress endpoint, int timeout) {
    if (!(endpoint instanceof InetSocketAddress)) {
      throw new IllegalArgumentException(
          "Unexpected endpoint type: " + endpoint.getClass().getName());
    }
    InetSocketAddress address = (InetSocketAddress) endpoint;
    String hostKey = address.getHostString() + ":" + address.getPort();
    recorded.computeIfAbsent(hostKey, k -> new ArrayList<>()).add(timeout);
    return hostKey;
  }

  private static final class ConnectTimeoutSocket extends Socket {
    private final Map<String, List<Integer>> recorded;
    private final AtomicLong clockNanos;

    ConnectTimeoutSocket(Map<String, List<Integer>> recorded, AtomicLong clockNanos) {
      this.recorded = recorded;
      this.clockNanos = clockNanos;
    }

    @Override
    public void connect(SocketAddress endpoint, int timeout) throws IOException {
      recordTimeout(recorded, endpoint, timeout);
      clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(timeout));
      throw new SocketTimeoutException("connect timed out");
    }
  }

  private static final class RetryThenConnectTimeoutSocket extends CannedSocketFactory.CannedSocket {
    private final Map<String, List<Integer>> recorded;
    private final AtomicLong clockNanos;
    private final long elapsedMs;
    private final RetryTrigger trigger;
    private boolean connected;

    RetryThenConnectTimeoutSocket(
        Map<String, List<Integer>> recorded,
        AtomicLong clockNanos,
        long elapsedMs,
        RetryTrigger trigger) {
      super(new byte[0]);
      this.recorded = recorded;
      this.clockNanos = clockNanos;
      this.elapsedMs = elapsedMs;
      this.trigger = trigger;
    }

    @Override
    public void connect(SocketAddress endpoint, int timeout) throws IOException {
      String hostKey = recordTimeout(recorded, endpoint, timeout);
      if (recorded.get(hostKey).size() > 1) {
        clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(timeout));
        throw new SocketTimeoutException("connect timed out");
      }
      connected = true;
    }

    @Override
    public boolean isConnected() {
      return connected;
    }

    @Override
    public InputStream getInputStream() {
      return trigger.firstAttemptInput(clockNanos, elapsedMs);
    }
  }

  private static final class ClockAdvancingFailingInputStream extends InputStream {
    private final AtomicLong clockNanos;
    private final long elapsedMs;
    private final IOException failure;

    ClockAdvancingFailingInputStream(AtomicLong clockNanos, long elapsedMs, IOException failure) {
      this.clockNanos = clockNanos;
      this.elapsedMs = elapsedMs;
      this.failure = failure;
    }

    @Override
    public int read() throws IOException {
      clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(elapsedMs));
      throw failure;
    }
  }

  private static final class ClockAdvancingScriptInputStream extends InputStream {
    private final AtomicLong clockNanos;
    private final long elapsedMs;
    private final ByteArrayInputStream script;
    private final AtomicBoolean advanced = new AtomicBoolean();

    ClockAdvancingScriptInputStream(AtomicLong clockNanos, long elapsedMs, byte[] script) {
      this.clockNanos = clockNanos;
      this.elapsedMs = elapsedMs;
      this.script = new ByteArrayInputStream(script);
    }

    private void advanceOnce() {
      if (advanced.compareAndSet(false, true)) {
        clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(elapsedMs));
      }
    }

    @Override
    public int read() {
      advanceOnce();
      return script.read();
    }

    @Override
    public int read(byte[] b, int off, int len) {
      advanceOnce();
      return script.read(b, off, len);
    }
  }
}
