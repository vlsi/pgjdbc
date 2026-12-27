/*
 * Copyright (c) 2026, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.core;

import org.postgresql.PGProperty;

import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.Socket;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Hands out the sockets that a test registered under a key. The driver
 * creates the socket factory from its class name and calls its public
 * constructor that takes the socketFactoryArg string, so the test passes
 * the key as socketFactoryArg. ObjectFactory, in another package, finds
 * that constructor with Class.getConstructor and calls it through
 * reflection, so the class and the constructor must both be public.
 */
public class KeyedSocketFactory extends CannedSocketFactory {
  private static final Map<String, Supplier<Socket>> BY_KEY =
      new ConcurrentHashMap<>();
  private final Supplier<Socket> sockets;

  public KeyedSocketFactory(@Nullable String key) {
    super(new byte[0]);
    Supplier<Socket> supplier = key == null ? null : BY_KEY.get(key);
    if (supplier == null) {
      throw new IllegalArgumentException("No socket supplier registered for key: " + key);
    }
    this.sockets = supplier;
  }

  /**
   * Registers {@code sockets} under a new key and configures {@link PGProperty#SOCKET_FACTORY} and
   * {@link PGProperty#SOCKET_FACTORY_ARG} on {@code props}. Closing the returned handle removes the
   * registration.
   */
  public static Registration register(Properties props, Supplier<Socket> sockets) {
    String key = register(sockets);
    PGProperty.SOCKET_FACTORY.set(props, KeyedSocketFactory.class.getName());
    PGProperty.SOCKET_FACTORY_ARG.set(props, key);
    return () -> unregister(key);
  }

  public interface Registration extends AutoCloseable {
    @Override
    void close();
  }

  /** Registers the sockets under a new key and returns the key. */
  static String register(Supplier<Socket> sockets) {
    String key = UUID.randomUUID().toString();
    BY_KEY.put(key, sockets);
    return key;
  }

  static void unregister(String key) {
    BY_KEY.remove(key);
  }

  @Override
  public Socket createSocket() {
    return sockets.get();
  }
}
