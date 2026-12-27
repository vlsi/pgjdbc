/*
 * Copyright (c) 2004, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.test.jdbc2;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.postgresql.util.internal.Nullness.castNonNull;

import org.postgresql.core.BaseConnection;
import org.postgresql.core.Oid;
import org.postgresql.core.ServerVersion;
import org.postgresql.core.TypeInfo;
import org.postgresql.test.TestUtil;

import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class TypeCacheDLLStressTest extends BaseTest4 {
  private static final String STRESS_TYPE_PREFIX = "type_cache_ddl_stress_";
  private static final String STRESS_ARRAY_TYPE_PREFIX = "_" + STRESS_TYPE_PREFIX;
  private static final int CONCURRENT_DEADLINE_SECONDS = 15;
  private static final int WORKER_TIMEOUT_SECONDS = 30;
  private static final int SHUTDOWN_TIMEOUT_SECONDS = 5;

  @Test
  void droppedTypeOidResolvesToFallbackTypeInfo() throws SQLException {
    Connection con = castNonNull(this.con);
    String liveType = "type_cache_live_oid_test";
    String droppedType = "type_cache_dropped_oid_test";
    try {
      TestUtil.createCompositeType(con, liveType, "a int");
      TestUtil.createCompositeType(con, droppedType, "a int");
      int liveOid = findTypeOid(con, liveType);
      int droppedOid = findTypeOid(con, droppedType);
      TestUtil.dropType(con, droppedType);

      // findTypeOid queries pg_type directly, so typeInfo starts without either OID cached.
      // Later assertions on the same TypeInfo may hit entries cached by earlier calls.
      TypeInfo typeInfo = con.unwrap(BaseConnection.class).getTypeInfo();
      assertAll(
          () -> assertEquals(Types.STRUCT, typeInfo.getSQLType(liveOid), "getSQLType(" + liveOid + ")"),
          () -> assertEquals(liveType, typeInfo.getPGType(liveOid), "getPGType(" + liveOid + ")"),
          () -> assertTrue(typeInfo.requiresQuoting(droppedOid), "requiresQuoting(" + droppedOid + ")"),
          () -> assertEquals(Types.OTHER, typeInfo.getSQLType(droppedOid), "getSQLType(" + droppedOid + ")"),
          () -> assertNull(typeInfo.getPGType(droppedOid), "getPGType(" + droppedOid + ")"),
          () -> assertEquals("java.lang.String", typeInfo.getJavaClass(droppedOid), "getJavaClass(" + droppedOid + ")")
      );
    } finally {
      TestUtil.dropType(con, liveType);
      TestUtil.dropType(con, droppedType);
    }
  }

  @Test
  void droppedTypeNameResolvesToFallbackTypeInfo() throws SQLException {
    Connection con = castNonNull(this.con);
    String liveType = "type_cache_live_name_test";
    String droppedType = "type_cache_dropped_name_test";
    try {
      TestUtil.createCompositeType(con, liveType, "a int");
      TestUtil.createCompositeType(con, droppedType, "a int");
      int liveOid = findTypeOid(con, liveType);
      TestUtil.dropType(con, droppedType);

      // findTypeOid queries pg_type directly, so typeInfo starts without either type name cached.
      // Later assertions on the same TypeInfo may hit entries cached by earlier calls.
      TypeInfo typeInfo = con.unwrap(BaseConnection.class).getTypeInfo();
      assertAll(
          () -> assertEquals(Types.STRUCT, typeInfo.getSQLType(liveType), "getSQLType(" + liveType + ")"),
          () -> assertEquals(liveOid, typeInfo.getPGType(liveType), "getPGType(" + liveType + ")"),
          () -> assertEquals(Types.OTHER, typeInfo.getSQLType(droppedType), "getSQLType(" + droppedType + ")"),
          () -> assertEquals(Oid.UNSPECIFIED, typeInfo.getPGType(droppedType), "getPGType(" + droppedType + ")")
      );
    } finally {
      TestUtil.dropType(con, liveType);
      TestUtil.dropType(con, droppedType);
    }
  }

  @Test
  void getTypeInfoSucceedsDuringConcurrentTypeDdl() throws Exception {
    Connection con = castNonNull(this.con);
    AtomicBoolean stop = new AtomicBoolean(false);
    AtomicInteger completedCycles = new AtomicInteger(0);
    CountDownLatch ddlStarted = new CountDownLatch(1);
    AtomicReference<@Nullable Connection> ddlConRef = new AtomicReference<>();
    ExecutorService executor = Executors.newSingleThreadExecutor();

    // DatabaseMetaData.getTypeInfo() queries pg_type in more than one step, so a type visible
    // to the first query can be dropped before TypeInfo resolves its SQL type. Unique composite
    // type names pass getTypeInfo()'s relkind = 'c' filter and stay uncached on each cycle.
    Future<Integer> ddlWorker = executor.submit(() -> {
      try (Connection ddlCon = TestUtil.openDB();
           Statement stmt = ddlCon.createStatement()) {
        ddlConRef.set(ddlCon);
        if (TestUtil.haveMinimumServerVersion(ddlCon, ServerVersion.v8_3)) {
          // Keep DROP TYPE commit rate independent of disk fsync latency.
          stmt.execute("SET synchronous_commit = off");
        }
        while (!stop.get()) {
          String typeName = STRESS_TYPE_PREFIX + completedCycles.get();
          stmt.execute("DROP TYPE IF EXISTS " + typeName);
          stmt.execute("CREATE TYPE " + typeName + " AS (id int, label text)");
          stmt.execute("DROP TYPE " + typeName);
          if (completedCycles.incrementAndGet() == 1) {
            ddlStarted.countDown();
          }
        }
      } finally {
        ddlConRef.set(null);
        ddlStarted.countDown();
      }
      return completedCycles.get();
    });

    Throwable primaryFailure = null;
    boolean workerJoined = false;
    boolean workerTimedOut = false;
    try {
      if (!ddlStarted.await(WORKER_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
        workerTimedOut = true;
        abortQuietly(ddlConRef.get());
        throw new AssertionError(
            "Timed out after " + WORKER_TIMEOUT_SECONDS
                + " s waiting for DDL worker to complete its first cycle; completed cycles: "
                + completedCycles.get());
      }
      if (completedCycles.get() == 0) {
        try {
          ddlWorker.get(WORKER_TIMEOUT_SECONDS, TimeUnit.SECONDS);
          workerJoined = true;
        } catch (ExecutionException e) {
          workerJoined = true;
          throw e;
        }
        throw new AssertionError("DDL worker exited before completing a cycle");
      }

      int cyclesBefore = completedCycles.get();
      long deadlineNanos =
          System.nanoTime() + TimeUnit.SECONDS.toNanos(CONCURRENT_DEADLINE_SECONDS);
      boolean observedDroppedType = false;
      int iterations = 0;
      while (!observedDroppedType && System.nanoTime() - deadlineNanos < 0 && !ddlWorker.isDone()) {
        Map<String, Integer> types = readTypeInfo(con);
        int iteration = iterations;
        iterations++;

        List<Executable> checks = new ArrayList<>();
        checks.add(() -> assertEquals(Types.INTEGER, types.get("int4"), "int4 DATA_TYPE on iteration " + iteration));
        checks.add(() -> assertEquals(Types.VARCHAR, types.get("text"), "text DATA_TYPE on iteration " + iteration));
        checks.add(() -> assertEquals(Types.BIT, types.get("bool"), "bool DATA_TYPE on iteration " + iteration));

        for (Map.Entry<String, Integer> entry : types.entrySet()) {
          String name = entry.getKey();
          int sqlType = entry.getValue();
          if (name.startsWith(STRESS_TYPE_PREFIX)) {
            if (sqlType == Types.OTHER) {
              observedDroppedType = true;
            } else {
              checks.add(() -> assertEquals(
                  Types.STRUCT,
                  sqlType,
                  name + " DATA_TYPE on iteration " + iteration + " (expected STRUCT or OTHER)"));
            }
          } else if (name.startsWith(STRESS_ARRAY_TYPE_PREFIX)) {
            if (sqlType == Types.OTHER) {
              observedDroppedType = true;
            } else {
              checks.add(() -> assertEquals(
                  Types.ARRAY,
                  sqlType,
                  name + " DATA_TYPE on iteration " + iteration + " (expected ARRAY or OTHER)"));
            }
          }
        }
        assertAll(checks);
      }

      int cyclesDuringReads = completedCycles.get() - cyclesBefore;
      stop.set(true);
      try {
        ddlWorker.get(WORKER_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        workerJoined = true;
      } catch (ExecutionException e) {
        workerJoined = true;
        throw e;
      } catch (TimeoutException e) {
        workerTimedOut = true;
        abortQuietly(ddlConRef.get());
        throw new AssertionError(
            "Timed out after " + WORKER_TIMEOUT_SECONDS
                + " s waiting for DDL worker to stop; completed cycles: " + completedCycles.get(),
            e);
      } catch (InterruptedException e) {
        workerTimedOut = true;
        abortQuietly(ddlConRef.get());
        Thread.currentThread().interrupt();
        throw e;
      }

      int totalIterations = iterations;
      assertTrue(
          observedDroppedType,
          () -> "getTypeInfo() did not observe a concurrently dropped stress type within "
              + CONCURRENT_DEADLINE_SECONDS + " s (" + totalIterations
              + " iterations, " + cyclesDuringReads + " DDL cycles)");
    } catch (Throwable t) {
      primaryFailure = t;
      throw t;
    } finally {
      shutdownDdlWorker(
          executor, ddlWorker, stop, ddlConRef, workerJoined, workerTimedOut, primaryFailure);
    }
  }

  private static void shutdownDdlWorker(
      ExecutorService executor,
      Future<?> ddlWorker,
      AtomicBoolean stop,
      AtomicReference<@Nullable Connection> ddlConRef,
      boolean workerJoined,
      boolean workerTimedOut,
      @Nullable Throwable primaryFailure) {
    stop.set(true);
    boolean timedOut = workerTimedOut;
    if (!workerJoined && !timedOut) {
      try {
        ddlWorker.get(WORKER_TIMEOUT_SECONDS, TimeUnit.SECONDS);
      } catch (ExecutionException e) {
        Throwable cause = e.getCause() != null ? e.getCause() : e;
        if (primaryFailure != null) {
          primaryFailure.addSuppressed(cause);
        }
      } catch (TimeoutException e) {
        timedOut = true;
        abortQuietly(ddlConRef.get());
        if (primaryFailure != null) {
          primaryFailure.addSuppressed(e);
        }
      } catch (InterruptedException e) {
        timedOut = true;
        abortQuietly(ddlConRef.get());
        Thread.currentThread().interrupt();
        if (primaryFailure != null) {
          primaryFailure.addSuppressed(e);
        }
      }
    }
    if (timedOut) {
      executor.shutdownNow();
    } else {
      executor.shutdown();
    }
    try {
      if (!executor.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
        abortQuietly(ddlConRef.get());
        executor.shutdownNow();
      }
    } catch (InterruptedException e) {
      abortQuietly(ddlConRef.get());
      executor.shutdownNow();
      Thread.currentThread().interrupt();
    }
  }

  private static void abortQuietly(@Nullable Connection con) {
    if (con != null) {
      try {
        con.abort(Runnable::run);
      } catch (SQLException ignore) {
        // Best-effort abort during teardown.
      }
    }
  }

  private static int findTypeOid(Connection con, String typeName) throws SQLException {
    try (PreparedStatement ps = con.prepareStatement(
        "SELECT oid FROM pg_catalog.pg_type WHERE typname = ? AND pg_catalog.pg_type_is_visible(oid)")) {
      ps.setString(1, typeName);
      try (ResultSet rs = ps.executeQuery()) {
        assertTrue(rs.next(), () -> "pg_type row for " + typeName);
        return con.unwrap(BaseConnection.class).getTypeInfo().longOidToInt(rs.getLong(1));
      }
    }
  }

  private static Map<String, Integer> readTypeInfo(Connection con) throws SQLException {
    Map<String, Integer> types = new HashMap<>();
    try (ResultSet rs = con.getMetaData().getTypeInfo()) {
      while (rs.next()) {
        String typeName = rs.getString("TYPE_NAME");
        assertNotNull(typeName, "TYPE_NAME from getTypeInfo()");
        types.put(typeName, rs.getInt("DATA_TYPE"));
      }
    }
    return types;
  }
}
