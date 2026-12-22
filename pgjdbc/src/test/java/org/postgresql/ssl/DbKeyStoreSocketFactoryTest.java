/*
 * Copyright (c) 2026, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.ssl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

class DbKeyStoreSocketFactoryTest {
  private static final char[] PASSWORD = "changeit".toCharArray();

  private static class CloseCountingStream extends ByteArrayInputStream {
    int closeCount;

    CloseCountingStream(byte[] bytes) {
      super(bytes);
    }

    @Override
    public void close() {
      closeCount++;
    }
  }

  private static DbKeyStoreSocketFactory factoryReading(InputStream keyStoreStream)
      throws DbKeyStoreSocketFactory.DbKeyStoreSocketException {
    return new DbKeyStoreSocketFactory() {
      @Override
      public char[] getKeyStorePassword() {
        return PASSWORD;
      }

      @Override
      public InputStream getKeyStoreStream() {
        return keyStoreStream;
      }
    };
  }

  private static byte[] emptyJksKeyStore() throws Exception {
    KeyStore keyStore = KeyStore.getInstance("JKS");
    keyStore.load(null, null);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    keyStore.store(out, PASSWORD);
    return out.toByteArray();
  }

  @Test
  void closesTheKeyStoreStreamAfterLoadingIt() throws Exception {
    CloseCountingStream stream = new CloseCountingStream(emptyJksKeyStore());

    factoryReading(stream);

    assertEquals(1, stream.closeCount, "close() calls on the keystore stream");
  }

  @Test
  void closesTheKeyStoreStreamWhenTheLoadFails() {
    CloseCountingStream stream =
        new CloseCountingStream("not a keystore".getBytes(StandardCharsets.UTF_8));

    assertThrows(DbKeyStoreSocketFactory.DbKeyStoreSocketException.class,
        () -> factoryReading(stream));

    assertEquals(1, stream.closeCount, "close() calls on the keystore stream");
  }
}
