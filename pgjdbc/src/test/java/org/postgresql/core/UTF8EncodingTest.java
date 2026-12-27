/*
 * Copyright (c) 2019, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.core;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.argumentSet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

public class UTF8EncodingTest {

  private static final int STEP = 8 * 1024;
  private static final String REPLACEMENT = "\uFFFD"; // U+FFFD replacement character

  public static Iterable<Object[]> data() {
    final StringBuilder reallyLongString = new StringBuilder(1024 * 1024);
    for (int i = 0; i < 185000; i++) {
      reallyLongString.append(i);
    }

    final List<String> strings = new ArrayList<>(150);
    strings.add("short simple");
    strings.add("longer but still not really all that long");
    strings.add(reallyLongString.toString());
    strings.add(reallyLongString.append('\u03C0').toString()); // add multi-byte to end of a long string
    strings.add(reallyLongString.delete((32 * 1024) + 5, reallyLongString.capacity() - 1).toString());
    strings.add(reallyLongString.append('\u00DC').toString()); // add high order char to end of mid length string
    strings.add(reallyLongString.delete((16 * 1024) + 5, reallyLongString.capacity() - 1).toString());
    strings.add(reallyLongString.append('\u00DD').toString()); // add high order char to end of mid length string
    strings.add("e\u00E4t \u03A3 \u03C0 \u798F, it is good"); // need to test some multi-byte characters

    for (int i = 1; i < 0xd800; i += STEP) {
      int count = (i + STEP) > 0xd800 ? 0xd800 - i : STEP;
      char[] testChars = new char[count];
      for (int j = 0; j < count; j++) {
        testChars[j] = (char) (i + j);
      }

      strings.add(new String(testChars));
    }

    for (int i = 0xe000; i < 0x10000; i += STEP) {
      int count = (i + STEP) > 0x10000 ? 0x10000 - i : STEP;
      char[] testChars = new char[count];
      for (int j = 0; j < count; j++) {
        testChars[j] = (char) (i + j);
      }

      strings.add(new String(testChars));
    }

    for (int i = 0x10000; i < 0x110000; i += STEP) {
      int count = (i + STEP) > 0x110000 ? 0x110000 - i : STEP;
      char[] testChars = new char[count * 2];
      for (int j = 0; j < count; j++) {
        testChars[j * 2] = (char) (0xd800 + ((i + j - 0x10000) >> 10));
        testChars[j * 2 + 1] = (char) (0xdc00 + ((i + j - 0x10000) & 0x3ff));
      }

      strings.add(new String(testChars));
    }

    final List<Object[]> data = new ArrayList<>(strings.size() * 2);
    for (String string : strings) {
      String shortString = string;
      if (shortString != null && shortString.length() > 1000) {
        shortString = shortString.substring(0, 100) + "...(" + string.length() + " chars)";
      }
      data.add(new Object[]{Encoding.getDatabaseEncoding("UNICODE"), string, shortString});
    }
    return data;
  }

  @MethodSource("data")
  @ParameterizedTest(name = "string={2}, encoding={0}")
  void test(Encoding encoding, String string, String shortString) throws Exception {
    final byte[] encoded = encoding.encode(string);
    assertEquals(string, encoding.decode(encoded));
  }

  static Stream<Arguments> utf8Encodings() {
    return Stream.of(
        argumentSet("getJVMEncoding(UTF-8)", Encoding.getJVMEncoding("UTF-8")),
        argumentSet("getDatabaseEncoding(UTF8)", Encoding.getDatabaseEncoding("UTF8")),
        argumentSet("getDatabaseEncoding(UNICODE)", Encoding.getDatabaseEncoding("UNICODE"))
    );
  }

  @ParameterizedTest
  @MethodSource("utf8Encodings")
  void utf8EncodingUsesUtf8CharsetAndAsciiNumbers(Encoding encoding) {
    assertAll(
        () -> assertEquals("UTF-8", encoding.name(), "name()"),
        () -> assertTrue(encoding.hasAsciiNumbers(), "hasAsciiNumbers()")
    );
  }

  static Stream<Arguments> validUtf8Boundaries() {
    return Stream.of(
        argumentSet("empty", "", new byte[0]),
        argumentSet("U+0000 NUL (1-byte min)", "\u0000", new byte[]{0x00}),
        argumentSet("U+0041 ASCII", "A", new byte[]{0x41}),
        argumentSet("U+007F (1-byte max)", "\u007F", new byte[]{0x7F}),
        argumentSet("U+0080 (2-byte min)", new String(Character.toChars(0x0080)),
            new byte[]{(byte) 0xC2, (byte) 0x80}),
        argumentSet("U+07FF (2-byte max)", new String(Character.toChars(0x07FF)),
            new byte[]{(byte) 0xDF, (byte) 0xBF}),
        argumentSet("U+0800 (3-byte min)", new String(Character.toChars(0x0800)),
            new byte[]{(byte) 0xE0, (byte) 0xA0, (byte) 0x80}),
        argumentSet("U+D7FF (before surrogates)", new String(Character.toChars(0xD7FF)),
            new byte[]{(byte) 0xED, (byte) 0x9F, (byte) 0xBF}),
        argumentSet("U+E000 (after surrogates)", new String(Character.toChars(0xE000)),
            new byte[]{(byte) 0xEE, (byte) 0x80, (byte) 0x80}),
        argumentSet("U+FFFF (3-byte max)", new String(Character.toChars(0xFFFF)),
            new byte[]{(byte) 0xEF, (byte) 0xBF, (byte) 0xBF}),
        argumentSet("U+10000 (4-byte min)", new String(Character.toChars(0x10000)),
            new byte[]{(byte) 0xF0, (byte) 0x90, (byte) 0x80, (byte) 0x80}),
        argumentSet("U+10FFFF (4-byte max)", new String(Character.toChars(0x10FFFF)),
            new byte[]{(byte) 0xF4, (byte) 0x8F, (byte) 0xBF, (byte) 0xBF})
    );
  }

  @ParameterizedTest
  @MethodSource("validUtf8Boundaries")
  void decodesValidUtf8ByteSequences(String expected, byte[] utf8Bytes) throws Exception {
    Encoding encoding = Encoding.getJVMEncoding("UTF-8");
    byte[] padded = pad(utf8Bytes, 3, 5, (byte) 'X');
    assertAll(
        () -> assertEquals(expected, encoding.decode(utf8Bytes, 0, utf8Bytes.length),
            "decode(bytes, 0, length)"),
        () -> assertEquals(expected, encoding.decode(padded, 3, utf8Bytes.length),
            "decode(padded, 3, length)")
    );
  }

  @ParameterizedTest
  @MethodSource("validUtf8Boundaries")
  void encodesValidUtf8ByteSequences(String text, byte[] expectedUtf8Bytes) throws Exception {
    Encoding encoding = Encoding.getJVMEncoding("UTF-8");
    assertArrayEquals(expectedUtf8Bytes, encoding.encode(text));
  }

  static Stream<Arguments> invalidUtf8Sequences() {
    return Stream.of(
        argumentSet("overlong 2-byte lead 0xC0", new byte[]{(byte) 0xC0}, REPLACEMENT),
        argumentSet("truncated 3-byte lead 0xE0", new byte[]{(byte) 0xE0}, REPLACEMENT),
        argumentSet("truncated overlong 3-byte 0xE0 0x80",
            new byte[]{(byte) 0xE0, (byte) 0x80}, REPLACEMENT + REPLACEMENT),
        argumentSet("truncated 4-byte lead 0xF0", new byte[]{(byte) 0xF0}, REPLACEMENT),
        argumentSet("truncated overlong 4-byte 0xF0 0x80",
            new byte[]{(byte) 0xF0, (byte) 0x80}, REPLACEMENT + REPLACEMENT),
        argumentSet("truncated overlong 4-byte 0xF0 0x80 0x80",
            new byte[]{(byte) 0xF0, (byte) 0x80, (byte) 0x80},
            REPLACEMENT + REPLACEMENT + REPLACEMENT),
        argumentSet("truncated 2-byte prefix 0xC2", new byte[]{(byte) 0xC2}, REPLACEMENT),
        argumentSet("truncated 3-byte prefix 0xE1 0x80",
            new byte[]{(byte) 0xE1, (byte) 0x80}, REPLACEMENT),
        argumentSet("truncated 4-byte prefix 0xF0 0x90 0x80",
            new byte[]{(byte) 0xF0, (byte) 0x90, (byte) 0x80}, REPLACEMENT),
        argumentSet("lone continuation byte 0x80", new byte[]{(byte) 0x80}, REPLACEMENT),
        argumentSet("overlong 2-byte NUL 0xC0 0x80",
            new byte[]{(byte) 0xC0, (byte) 0x80}, REPLACEMENT + REPLACEMENT),
        argumentSet("overlong 3-byte NUL 0xE0 0x80 0x80",
            new byte[]{(byte) 0xE0, (byte) 0x80, (byte) 0x80},
            REPLACEMENT + REPLACEMENT + REPLACEMENT),
        argumentSet("code point above U+10FFFF 0xF4 0x90 0x80 0x80",
            new byte[]{(byte) 0xF4, (byte) 0x90, (byte) 0x80, (byte) 0x80},
            REPLACEMENT + REPLACEMENT + REPLACEMENT + REPLACEMENT),
        argumentSet("invalid lead byte 0xFF", new byte[]{(byte) 0xFF}, REPLACEMENT)
    );
  }

  @ParameterizedTest
  @MethodSource("invalidUtf8Sequences")
  void replacesTruncatedAndInvalidUtf8WithReplacementCharacter(byte[] sequence, String expected)
      throws Exception {
    Encoding encoding = Encoding.getJVMEncoding("UTF-8");
    byte[] paddedWithContinuations = pad(sequence, 4, 24, (byte) 0x80);
    assertAll(
        () -> assertEquals(expected, encoding.decode(sequence, 0, sequence.length),
            "decode(sequence, 0, length)"),
        () -> assertEquals(expected, encoding.decode(paddedWithContinuations, 4, sequence.length),
            "decode(padded, 4, length)")
    );
  }

  @Test
  void replacesEncodedUtf16SurrogateWithSingleReplacementCharacter() throws Exception {
    Encoding encoding = Encoding.getJVMEncoding("UTF-8");
    byte[] surrogate = new byte[]{(byte) 0xED, (byte) 0xA0, (byte) 0x80};
    byte[] padded = pad(surrogate, 4, 24, (byte) 0x80);
    String reason = "JDK StandardCharsets.UTF_8 replaces an encoded UTF-16 surrogate with one"
        + " U+FFFD, where Unicode maximal-subpart decoding emits three";
    assertAll(
        () -> assertEquals(REPLACEMENT, encoding.decode(surrogate, 0, surrogate.length),
            "decode(surrogate, 0, length); " + reason),
        () -> assertEquals(REPLACEMENT, encoding.decode(padded, 4, surrogate.length),
            "decode(padded, 4, length); " + reason)
    );
  }

  static Stream<Arguments> canonicalizedSlices() {
    return Stream.of(
        argumentSet("empty", "", new byte[0]),
        argumentSet("ASCII", "pgjdbc", new byte[]{'p', 'g', 'j', 'd', 'b', 'c'}),
        argumentSet("non-ASCII",
            new String(Character.toChars(0x03C0)) + new String(Character.toChars(0x1F600)),
            new byte[]{(byte) 0xCF, (byte) 0x80, (byte) 0xF0, (byte) 0x9F, (byte) 0x98,
                (byte) 0x80})
    );
  }

  @ParameterizedTest
  @MethodSource("canonicalizedSlices")
  void decodeCanonicalizedDecodesByteSlices(String expected, byte[] utf8Bytes) throws Exception {
    Encoding encoding = Encoding.getJVMEncoding("UTF-8");
    byte[] padded = pad(utf8Bytes, 2, 2, (byte) 'X');
    assertAll(
        () -> assertEquals(expected, encoding.decodeCanonicalized(padded, 2, utf8Bytes.length),
            "decodeCanonicalized(padded, 2, length)"),
        () -> assertEquals(expected,
            encoding.decodeCanonicalizedIfPresent(padded, 2, utf8Bytes.length),
            "decodeCanonicalizedIfPresent(padded, 2, length)")
    );
  }

  private static byte[] pad(byte[] bytes, int prefixLength, int suffixLength, byte fill) {
    byte[] padded = new byte[prefixLength + bytes.length + suffixLength];
    Arrays.fill(padded, fill);
    System.arraycopy(bytes, 0, padded, prefixLength, bytes.length);
    return padded;
  }
}
