/*
 * Copyright (c) 2026, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.largeobject;

import org.postgresql.core.BaseConnection;
import org.postgresql.fastpath.Fastpath;
import org.postgresql.fastpath.FastpathArg;
import org.postgresql.util.ByteStreamWriter;
import org.postgresql.util.GT;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * In-memory {@link LargeObject} fake for exercising {@link BlobOutputStream} and
 * {@link BlobInputStream} without a PostgreSQL server.
 *
 * <p>Records the byte length of every {@code write} call and the requested length of every
 * {@code read} call so tests can verify chunk alignment and read-buffer sizing alongside the
 * stored bytes.</p>
 */
@SuppressWarnings("deprecation")
final class InMemoryLargeObject extends LargeObject {
  private static final int DEFAULT_SERVER_VERSION = 180000;

  private byte[] data;
  private int length;
  private long position;
  private boolean closed;
  private final List<Integer> writeSizes = new ArrayList<>();
  private final List<Integer> readRequestSizes = new ArrayList<>();
  private int seek32CallCount;
  private int seek64CallCount;
  private int tell32CallCount;
  private int tell64CallCount;

  SQLException nextWriteFailure;
  SQLException nextReadFailure;
  SQLException nextSeekFailure;
  SQLException nextTellFailure;
  SQLException nextCloseFailure;

  InMemoryLargeObject() throws SQLException {
    this(new byte[0], DEFAULT_SERVER_VERSION);
  }

  InMemoryLargeObject(byte[] initialData) throws SQLException {
    this(initialData, DEFAULT_SERVER_VERSION);
  }

  InMemoryLargeObject(byte[] initialData, int serverVersionNum) throws SQLException {
    super(new StubFastpath(serverVersionNum), 1L, LargeObjectManager.READWRITE);
    this.data = Arrays.copyOf(initialData, initialData.length);
    this.length = initialData.length;
  }

  private void ensureOpen() throws SQLException {
    if (closed) {
      throw new PSQLException(
          GT.tr("This large object has been closed."),
          PSQLState.OBJECT_NOT_IN_STATE);
    }
  }

  private void ensureCapacity(int minCapacity) {
    if (minCapacity <= data.length) {
      return;
    }
    int newCapacity = Math.max(minCapacity, Math.max(64, data.length * 2));
    data = Arrays.copyOf(data, newCapacity);
  }

  private void writeBytes(byte[] src, int off, int len) throws SQLException {
    ensureOpen();
    if (nextWriteFailure != null) {
      SQLException failure = nextWriteFailure;
      nextWriteFailure = null;
      throw failure;
    }
    writeSizes.add(len);
    if (len == 0) {
      return;
    }
    long end = position + len;
    if (end > Integer.MAX_VALUE) {
      throw new SQLException("In-memory large object overflow at position " + end);
    }
    int intEnd = (int) end;
    ensureCapacity(intEnd);
    System.arraycopy(src, off, data, (int) position, len);
    position = end;
    if (intEnd > length) {
      length = intEnd;
    }
  }

  @Override
  public void write(byte[] buf) throws SQLException {
    writeBytes(buf, 0, buf.length);
  }

  @Override
  public void write(byte[] buf, int off, int len) throws SQLException {
    writeBytes(buf, off, len);
  }

  @Override
  public void write(ByteStreamWriter writer) throws SQLException {
    ensureOpen();
    if (nextWriteFailure != null) {
      SQLException failure = nextWriteFailure;
      nextWriteFailure = null;
      throw failure;
    }
    int declaredLength = writer.getLength();
    ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(0, declaredLength));
    try {
      writer.writeTo(() -> out);
    } catch (IOException e) {
      throw new SQLException("ByteStreamWriter failed", e);
    }
    byte[] written = out.toByteArray();
    if (written.length != declaredLength) {
      throw new SQLException(
          "ByteStreamWriter declared " + declaredLength + " bytes but wrote " + written.length);
    }
    writeBytes(written, 0, written.length);
  }

  @Override
  public byte[] read(int len) throws SQLException {
    ensureOpen();
    if (nextReadFailure != null) {
      SQLException failure = nextReadFailure;
      nextReadFailure = null;
      throw failure;
    }
    readRequestSizes.add(len);
    if (len <= 0 || position >= length) {
      return new byte[0];
    }
    int available = length - (int) position;
    int count = Math.min(len, available);
    byte[] result = Arrays.copyOfRange(data, (int) position, (int) position + count);
    position += count;
    return result;
  }

  @Override
  public void seek(int pos, int ref) throws SQLException {
    seek32CallCount++;
    seekTo(pos, ref);
  }

  @Override
  public void seek64(long pos, int ref) throws SQLException {
    seek64CallCount++;
    seekTo(pos, ref);
  }

  private void seekTo(long pos, int ref) throws SQLException {
    ensureOpen();
    if (nextSeekFailure != null) {
      SQLException failure = nextSeekFailure;
      nextSeekFailure = null;
      throw failure;
    }
    long target;
    switch (ref) {
      case SEEK_SET:
        target = pos;
        break;
      case SEEK_CUR:
        target = position + pos;
        break;
      case SEEK_END:
        target = length + pos;
        break;
      default:
        throw new SQLException("Unknown seek reference: " + ref);
    }
    if (target < 0) {
      throw new SQLException("Invalid negative seek position: " + target);
    }
    position = target;
  }

  @Override
  public int tell() throws SQLException {
    ensureOpen();
    if (nextTellFailure != null) {
      SQLException failure = nextTellFailure;
      nextTellFailure = null;
      throw failure;
    }
    tell32CallCount++;
    return (int) position;
  }

  @Override
  public long tell64() throws SQLException {
    ensureOpen();
    if (nextTellFailure != null) {
      SQLException failure = nextTellFailure;
      nextTellFailure = null;
      throw failure;
    }
    tell64CallCount++;
    return position;
  }

  @Override
  public void close() throws SQLException {
    if (closed) {
      return;
    }
    closed = true;
    if (nextCloseFailure != null) {
      SQLException failure = nextCloseFailure;
      nextCloseFailure = null;
      throw failure;
    }
  }

  byte[] toByteArray() {
    return Arrays.copyOf(data, length);
  }

  List<Integer> getWriteSizes() {
    return Collections.unmodifiableList(writeSizes);
  }

  List<Integer> getReadRequestSizes() {
    return Collections.unmodifiableList(readRequestSizes);
  }

  int getSeekCallCount() {
    return seek32CallCount + seek64CallCount;
  }

  int getSeek32CallCount() {
    return seek32CallCount;
  }

  int getSeek64CallCount() {
    return seek64CallCount;
  }

  long getPosition() {
    return position;
  }

  int getTell32CallCount() {
    return tell32CallCount;
  }

  int getTell64CallCount() {
    return tell64CallCount;
  }

  boolean isClosed() {
    return closed;
  }

  private static final class StubFastpath extends Fastpath {
    private final int serverVersionNum;

    StubFastpath(int serverVersionNum) {
      super((BaseConnection) Proxy.newProxyInstance(
          InMemoryLargeObject.class.getClassLoader(),
          new Class<?>[]{BaseConnection.class},
          (proxy, method, args) -> null));
      this.serverVersionNum = serverVersionNum;
    }

    @Override
    public int getInteger(String name, FastpathArg[] args) {
      if ("lo_open".equals(name)) {
        return 1;
      }
      throw new UnsupportedOperationException("Unexpected fastpath call: " + name);
    }

    @Override
    public int getServerVersionNum() {
      return serverVersionNum;
    }
  }
}
