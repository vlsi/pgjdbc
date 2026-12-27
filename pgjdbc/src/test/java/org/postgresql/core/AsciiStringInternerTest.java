/*
 * Copyright (c) 2020, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.core;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.postgresql.util.Await;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;

import java.io.IOException;
import java.lang.ref.SoftReference;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 *
 * @author Brett Okken
 */
class AsciiStringInternerTest {

  @Test
  void canonicalValue() throws Exception {
    AsciiStringInterner interner = new AsciiStringInterner();
    String s1 = "testCanonicalValue";
    byte[] bytes = s1.getBytes(StandardCharsets.US_ASCII);
    String interned = interner.getString(bytes, 0, bytes.length, null);

    //interned value should be equal
    assertEquals(s1, interned);
    //but should be different instance
    assertNotSame(s1, interned);
    //asking for it again, however should return same instance
    assertSame(interned, interner.getString(bytes, 0, bytes.length, null));

    //now show that we can get the value back from a different byte[]
    byte[] bytes2 = new byte[128];
    System.arraycopy(bytes, 0, bytes2, 73, bytes.length);
    assertSame(interned, interner.getString(bytes2, 73, bytes.length, null));

    //now we will mutate the original byte[] to show that does not affect the map
    Arrays.fill(bytes, (byte) 13);
    assertSame(interned, interner.getString(bytes2, 73, bytes.length, null));
  }

  @Test
  void stagedValue() throws Exception {
    AsciiStringInterner interner = new AsciiStringInterner();
    String s1 = "testStagedValue";
    interner.putString(s1);
    byte[] bytes = s1.getBytes(StandardCharsets.US_ASCII);
    String interned = interner.getString(bytes, 0, bytes.length, null);
    // should be same instance
    assertSame(s1, interned);
    //asking for it again should also return same instance
    assertSame(s1, interner.getString(bytes, 0, bytes.length, null));

    //now show that we can get the value back from a different byte[]
    byte[] bytes2 = new byte[128];
    System.arraycopy(bytes, 0, bytes2, 73, bytes.length);
    assertSame(s1, interner.getString(bytes2, 73, bytes.length, null));
  }

  @Test
  void nonAsciiValue() throws Exception {
    final Encoding encoding = Encoding.getJVMEncoding("UTF-8");
    AsciiStringInterner interner = new AsciiStringInterner();
    String s1 = "testNonAsciiValue" + '\u03C0'; // add multi-byte to string to make invalid for intern
    byte[] bytes = s1.getBytes(StandardCharsets.UTF_8);
    String interned = interner.getString(bytes, 0, bytes.length, encoding);

    //interned value should be equal
    assertEquals(s1, interned);
    //but should be different instance
    assertNotSame(s1, interned);
    //asking for it again should again return a different instance
    final String interned2 = interner.getString(bytes, 0, bytes.length, encoding);
    assertEquals(s1, interned2);
    assertNotSame(s1, interned2);
    assertNotSame(interned, interned2);
  }

  @Test
  void testToString() throws Exception {
    AsciiStringInterner interner = new AsciiStringInterner();
    assertEquals("AsciiStringInterner []", interner.toString(), "empty");
    interner.putString("s1");
    assertEquals("AsciiStringInterner ['s1']", interner.toString(), "empty");
    interner.getString("s2".getBytes(StandardCharsets.US_ASCII), 0, 2, null);
    assertEquals("AsciiStringInterner ['s1', 's2']", interner.toString(), "empty");
  }

  @Test
  void getStringPurgesEnqueuedClearedEntries() throws Exception {
    AsciiStringInterner interner = new AsciiStringInterner();
    byte[] firstBytes = ascii("first");
    byte[] secondBytes = ascii("second");
    byte[] keptBytes = ascii("kept");

    String first = interner.getString(firstBytes, 0, firstBytes.length, null);
    String second = interner.getString(secondBytes, 0, secondBytes.length, null);
    String kept = interner.getString(keptBytes, 0, keptBytes.length, null);

    clearAndEnqueue(findReference(interner, first), "first");
    clearAndEnqueue(findReference(interner, second), "second");

    String returned = interner.getString(keptBytes, 0, keptBytes.length, null);

    assertAll(
        () -> assertSame(kept, returned, "getString(\"kept\")"),
        () -> assertEquals("AsciiStringInterner ['kept']", interner.toString(),
            "cache after getString(\"kept\")"));
  }

  @Test
  void getStringIfPresentPurgesEnqueuedClearedEntries() throws Exception {
    AsciiStringInterner interner = new AsciiStringInterner();
    byte[] firstBytes = ascii("first");
    byte[] secondBytes = ascii("second");
    byte[] keptBytes = ascii("kept");
    byte[] uncachedBytes = ascii("uncached");

    String first = interner.getString(firstBytes, 0, firstBytes.length, null);
    String second = interner.getString(secondBytes, 0, secondBytes.length, null);
    String kept = interner.getString(keptBytes, 0, keptBytes.length, null);

    clearAndEnqueue(findReference(interner, first), "first");
    clearAndEnqueue(findReference(interner, second), "second");

    String returned = interner.getStringIfPresent(uncachedBytes, 0, uncachedBytes.length, null);

    assertAll(
        () -> assertEquals("uncached", returned, "getStringIfPresent(\"uncached\")"),
        () -> assertEquals("AsciiStringInterner ['kept']", interner.toString(),
            "cache after getStringIfPresent(\"uncached\")"),
        () -> assertSame(kept, interner.getStringIfPresent(keptBytes, 0, keptBytes.length, null),
            "getStringIfPresent(\"kept\")"));
  }

  @Test
  void staleDisposedReferenceDoesNotEvictReplacementEntry() throws Exception {
    AsciiStringInterner interner = new AsciiStringInterner();
    byte[] targetBytes = ascii("target");
    byte[] triggerBytes = ascii("trigger");

    String first = interner.getString(targetBytes, 0, targetBytes.length, null);
    SoftReference<String> staleRef = findReference(interner, first);

    staleRef.clear();
    String replacement = interner.getString(targetBytes, 0, targetBytes.length, null);
    assertTrue(staleRef.enqueue(), "staleRef.enqueue()");

    interner.getStringIfPresent(triggerBytes, 0, triggerBytes.length, null);

    assertAll(
        () -> assertEquals("target", replacement, "re-interned getString(\"target\")"),
        () -> assertNotSame(first, replacement, "re-interned getString(\"target\")"),
        () -> assertSame(
            replacement,
            interner.getStringIfPresent(targetBytes, 0, targetBytes.length, null),
            "getStringIfPresent(\"target\") after stale dispose"),
        () -> assertEquals("AsciiStringInterner ['target']", interner.toString(),
            "cache after stale dispose"));
  }

  @Test
  void clearedStagedEntryIsReplacedOnGetString() throws Exception {
    AsciiStringInterner interner = new AsciiStringInterner();
    String staged = "stagedValue";
    byte[] bytes = ascii(staged);

    assertTrue(interner.putString(staged), "putString(\"stagedValue\")");
    SoftReference<String> stagedRef = findReference(interner, staged);
    stagedRef.clear();

    String reloaded = interner.getString(bytes, 0, bytes.length, null);
    String second = interner.getString(bytes, 0, bytes.length, null);

    assertAll(
        () -> assertEquals(staged, reloaded, "getString(\"stagedValue\") after clear"),
        () -> assertNotSame(staged, reloaded, "getString(\"stagedValue\") after clear"),
        () -> assertSame(reloaded, second, "second getString(\"stagedValue\")"));
  }

  @Test
  void getStringIfPresentOnClearedEntryDecodesWithoutCaching() throws Exception {
    AsciiStringInterner interner = new AsciiStringInterner();
    byte[] bytes = ascii("transient");

    String interned = interner.getString(bytes, 0, bytes.length, null);
    findReference(interner, interned).clear();

    String first = interner.getStringIfPresent(bytes, 0, bytes.length, null);
    String second = interner.getStringIfPresent(bytes, 0, bytes.length, null);

    assertAll(
        () -> assertEquals("transient", first, "first getStringIfPresent(\"transient\")"),
        () -> assertEquals("transient", second, "second getStringIfPresent(\"transient\")"),
        () -> assertNotSame(first, second, "getStringIfPresent(\"transient\") calls"));
  }

  @Test
  void internedStringIsCollectibleAfterSoftReferenceClears() throws Exception {
    AsciiStringInterner interner = new AsciiStringInterner();
    byte[] bytes = ascii("collectibleValue");
    WeakReference<String> weakRef = internAsWeakReference(interner, bytes);

    SoftReference<String> cachedRef = findSingleReference(interner);
    cachedRef.clear();

    Await.until(
        "interned String should be garbage collected once its SoftReference is cleared",
        Duration.ofSeconds(10),
        () -> {
          System.gc();
          return weakRef.get() == null;
        });

    // Keep interner reachable across System.gc() without Java 9's Reference.reachabilityFence.
    assertEquals("AsciiStringInterner ['collectibleValue']", interner.toString(),
        "cache after the String is collected");
  }

  @Test
  void concurrentAccessPreservesSharedEntriesWhilePurgingClearedEntries() throws Exception {
    final int threads = 4;
    final int sharedCount = 64;
    final int ephemeralPerThread = 32;
    final int rounds = 4;

    final String[] sharedExpected = new String[sharedCount];
    final byte[][] sharedBytes = new byte[sharedCount][];
    for (int i = 0; i < sharedCount; i++) {
      sharedExpected[i] = "shared_" + i;
      sharedBytes[i] = ascii(sharedExpected[i]);
    }

    final AsciiStringInterner interner = new AsciiStringInterner();
    final AtomicReferenceArray<String> canonical = new AtomicReferenceArray<>(sharedCount);
    final CyclicBarrier startBarrier = new CyclicBarrier(threads);
    final ExecutorService exec = Executors.newFixedThreadPool(threads);
    try {
      List<Future<Void>> futures = new ArrayList<>(threads);
      for (int t = 0; t < threads; t++) {
        final int threadId = t;
        final String[] ephemeralExpected = new String[ephemeralPerThread];
        final byte[][] ephemeralBytes = new byte[ephemeralPerThread][];
        for (int i = 0; i < ephemeralPerThread; i++) {
          ephemeralExpected[i] = "ephemeral_" + threadId + "_" + i;
          ephemeralBytes[i] = ascii(ephemeralExpected[i]);
        }

        futures.add(exec.submit(() -> {
          startBarrier.await(10, TimeUnit.SECONDS);
          for (int round = 0; round < rounds; round++) {
            for (int i = 0; i < sharedCount; i++) {
              byte[] bytes = sharedBytes[i];
              String interned = interner.getString(bytes, 0, bytes.length, null);
              assertEquals(sharedExpected[i], interned, "getString(" + sharedExpected[i] + ")");
              canonical.compareAndSet(i, null, interned);
              String expectedInstance = canonical.get(i);
              assertSame(expectedInstance, interned, "getString(" + sharedExpected[i] + ")");
              assertSame(
                  expectedInstance,
                  interner.getStringIfPresent(bytes, 0, bytes.length, null),
                  "getStringIfPresent(" + sharedExpected[i] + ")");
            }
            for (int i = 0; i < ephemeralPerThread; i++) {
              byte[] bytes = ephemeralBytes[i];
              String ephemeral = interner.getString(bytes, 0, bytes.length, null);
              assertEquals(
                  ephemeralExpected[i], ephemeral, "getString(" + ephemeralExpected[i] + ")");
              clearAndEnqueue(findReference(interner, ephemeral), ephemeralExpected[i]);
            }
          }
          return null;
        }));
      }

      for (Future<Void> future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
    } finally {
      exec.shutdownNow();
    }
    assertTrue(exec.awaitTermination(10, TimeUnit.SECONDS), "executor termination");

    byte[] drainBytes = ascii("drain");
    assertEquals("drain", interner.getStringIfPresent(drainBytes, 0, drainBytes.length, null),
        "getStringIfPresent(\"drain\")");

    List<Executable> checks = new ArrayList<>(sharedCount + 2);
    checks.add(() -> assertEquals(sharedCount, interner.cache.size(),
        () -> "cache size after draining enqueued references: " + interner));
    checks.add(() -> assertNull(interner.refQueue.poll(), "refQueue.poll() after drain"));
    for (int i = 0; i < sharedCount; i++) {
      final int idx = i;
      checks.add(() -> assertSame(
          canonical.get(idx),
          interner.getStringIfPresent(sharedBytes[idx], 0, sharedBytes[idx].length, null),
          "getStringIfPresent(" + sharedExpected[idx] + ") after concurrent run"));
    }
    assertAll(checks);
  }

  private static byte[] ascii(String value) {
    return value.getBytes(StandardCharsets.US_ASCII);
  }

  private static SoftReference<String> findReference(AsciiStringInterner interner, String target) {
    for (SoftReference<String> ref : interner.cache.values()) {
      if (ref.get() == target) {
        return ref;
      }
    }
    throw new AssertionError("No cached reference found for: " + target);
  }

  private static SoftReference<String> findSingleReference(AsciiStringInterner interner) {
    assertEquals(1, interner.cache.size(), "cache size");
    return interner.cache.values().iterator().next();
  }

  private static void clearAndEnqueue(SoftReference<String> ref, String label) {
    // Call clear() before enqueue() because Java 8 Reference.enqueue() does not clear the referent.
    ref.clear();
    assertTrue(ref.enqueue(), "enqueue(" + label + ")");
  }

  private static WeakReference<String> internAsWeakReference(
      AsciiStringInterner interner, byte[] bytes) throws IOException {
    return new WeakReference<>(interner.getString(bytes, 0, bytes.length, null));
  }

  /**
   * "Aa" and "BB" have the same hash, so all 2^15 strings of 15 such blocks share one hash.
   */
  @Test
  @Timeout(value = 30, unit = TimeUnit.SECONDS)
  void collidingValues() throws Exception {
    AsciiStringInterner interner = new AsciiStringInterner();
    int blocks = 15;
    for (int round = 0; round < 2; round++) {
      for (int n = 0; n < 1 << blocks; n++) {
        byte[] bytes = new byte[2 * blocks];
        for (int i = 0; i < blocks; i++) {
          boolean aa = (n & (1 << i)) == 0;
          bytes[2 * i] = (byte) (aa ? 'A' : 'B');
          bytes[2 * i + 1] = (byte) (aa ? 'a' : 'B');
        }
        assertEquals(new String(bytes, StandardCharsets.US_ASCII),
            interner.getString(bytes, 0, bytes.length, null));
      }
    }
  }
}
