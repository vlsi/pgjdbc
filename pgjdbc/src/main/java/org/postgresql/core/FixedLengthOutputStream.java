/*
 * Copyright (c) 2020, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.core;

import org.checkerframework.checker.mustcall.qual.MustCall;

import java.io.IOException;
import java.io.OutputStream;

/**
 * A stream that refuses to write more than a maximum number of bytes.
 */
public class FixedLengthOutputStream extends OutputStream {

  private final int size;
  private final OutputStream target;
  private int written;

  // close() is inherited from OutputStream as a no-op and does not close target.
  @SuppressWarnings({"mustcall:inconsistent.constructor.type", "mustcall:super.invocation"})
  public @MustCall({}) FixedLengthOutputStream(int size, OutputStream target) {
    this.size = size;
    this.target = target;
  }

  @Override
  public void write(int b) throws IOException {
    verifyAllowed(1);
    written++;
    target.write(b);
  }

  @Override
  public void write(byte[] buf, int offset, int len) throws IOException {
    if ((offset < 0) || (len < 0) || ((offset + len) > buf.length)) {
      throw new IndexOutOfBoundsException();
    } else if (len == 0) {
      return;
    }
    verifyAllowed(len);
    target.write(buf, offset, len);
    written += len;
  }

  public int remaining() {
    return size - written;
  }

  private void verifyAllowed(int wanted) throws IOException {
    if (remaining() < wanted) {
      throw new IOException("Attempt to write more than the specified " + size + " bytes");
    }
  }
}
