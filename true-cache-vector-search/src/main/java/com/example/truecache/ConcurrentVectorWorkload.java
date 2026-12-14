package com.example.truecache;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;
import java.util.Properties;
import java.util.SplittableRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.example.truecache.VectorSearchApp.SEARCH_SQL;
import static com.example.truecache.VectorSearchApp.TOP_K;
import static com.example.truecache.VectorSearchApp.VECTOR_TYPE;
import static com.example.truecache.VectorSearchApp.millis;
import static com.example.truecache.VectorSearchApp.percentileMillis;

final class ConcurrentVectorWorkload {
    private static final String SUMMARY_HEADER = "%-16s %7s %8s %7s %13s %16s %20s %20s %15s%n";
    private static final String SUMMARY_ROW = "%-16s %7d %8d %7d %13.2f %16.2f %20.2f %20.2f %15.2f%n";
    private static final int READERS = 4;
    private static final int SEARCHES_PER_READER = 320;
    private static final int WRITES = 160;
    private static final long SEARCH_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(15);
    private static final long WRITE_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(30);

    private ConcurrentVectorWorkload() {}

    static void run(Connection primary, String primaryUrl, String cacheUrl, Properties credentials,
                    VectorSearchApp.Workload workload)
            throws SQLException, InterruptedException, ExecutionException {
        var random = new SplittableRandom();
        var searches = new float[READERS][][];
        for (int reader = 0; reader < READERS; reader++) {
            searches[reader] = vectors(workload, SEARCHES_PER_READER, reader, random);
        }
        var writes = vectors(workload, WRITES, 0, random);
        long firstWriteId = workload.rowCount() + 1L;

        System.out.println("\nConcurrent vector search and primary writes");
        System.out.printf(SUMMARY_HEADER, "Search route", "Readers", "Searches", "Writes", "Elapsed (ms)", "Primary CPU (ms)",
                "primary-write-p50-ms", "primary-write-p95-ms", "Search p95 (ms)");
        try (var delete = primary.prepareStatement("DELETE FROM sample_vectors WHERE id BETWEEN ? AND ?")) {
            delete.setLong(1, firstWriteId);
            delete.setLong(2, firstWriteId + writes.length - 1L);
            for (String route : new String[]{VectorSearchApp.PRIMARY, VectorSearchApp.WARM_CACHE}) {
                String readUrl = route.equals(VectorSearchApp.PRIMARY) ? primaryUrl : cacheUrl;
                try {
                    trial(route, primary, primaryUrl, readUrl, credentials, searches, writes, firstWriteId);
                } finally {
                    delete.executeUpdate();
                }
            }
        }
    }

    private static float[][] vectors(VectorSearchApp.Workload workload, int count, int offset,
                                     SplittableRandom random) {
        var inputs = new float[count][];
        var evaluation = workload.evaluation();
        for (int i = 0; i < count; i++) {
            inputs[i] = VectorSearchApp.topicVector(evaluation.get((i + offset) % evaluation.size()).vector(), random);
        }
        return inputs;
    }

    private static void trial(String route, Connection primary, String primaryUrl, String readUrl,
                              Properties credentials, float[][][] searchVectors, float[][] writeVectors,
                              long firstWriteId) throws SQLException, InterruptedException, ExecutionException {
        var start = new CompletableFuture<Long>();
        var ready = new CountDownLatch(READERS + 1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var workers = new ArrayList<Future<long[]>>(READERS + 1);
                for (var vectors : searchVectors) {
                    workers.add(executor.submit(() -> search(readUrl, credentials, vectors, ready, start)));
                }
                workers.add(executor.submit(() -> insert(primaryUrl, credentials, writeVectors, firstWriteId, ready, start)));
                if (!ready.await(30, TimeUnit.SECONDS)) {
                    // Report a worker's setup error when available.
                    for (var worker : workers) {
                        if (worker.isDone()) {
                            worker.get();
                        }
                    }
                    throw new SQLException("Concurrent workload sessions did not become ready");
                }

                long cpuBefore = primaryCpuMicros(primary);
                long started = System.nanoTime();
                start.complete(started);
                var searchLatencies = new long[READERS * SEARCHES_PER_READER];
                for (int reader = 0; reader < READERS; reader++) {
                    long[] latencies = workers.get(reader).get();
                    System.arraycopy(latencies, 0, searchLatencies, reader * SEARCHES_PER_READER, latencies.length);
                }
                long[] writeLatencies = workers.getLast().get();
                long elapsed = System.nanoTime() - started;
                long cpuMicros = primaryCpuMicros(primary) - cpuBefore;
                Arrays.sort(searchLatencies);
                Arrays.sort(writeLatencies);
                System.out.printf(Locale.ROOT, SUMMARY_ROW, route, READERS, searchLatencies.length, writeLatencies.length,
                        millis(elapsed), cpuMicros / 1_000.0, percentileMillis(writeLatencies, 0.50),
                        percentileMillis(writeLatencies, 0.95), percentileMillis(searchLatencies, 0.95));
            } finally {
                // Release waiting workers and stop further writes before deleting the trial's rows.
                start.cancel(false);
                executor.shutdownNow();
            }
        }
    }

    private static long[] search(String url, Properties credentials, float[][] vectors, CountDownLatch ready,
                                 CompletableFuture<Long> start)
            throws SQLException, ExecutionException, InterruptedException {
        long[] elapsed = new long[vectors.length];
        try (var connection = DriverManager.getConnection(url, credentials); var statement = connection.prepareStatement(SEARCH_SQL)) {
            ready.countDown();
            long started = start.get();
            for (int i = 0; i < vectors.length; i++) {
                waitUntil(started + i * SEARCH_INTERVAL_NANOS);
                statement.setObject(1, vectors[i], VECTOR_TYPE);
                long before = System.nanoTime();
                int count = 0;
                try (var rows = statement.executeQuery()) {
                    while (rows.next()) {
                        rows.getInt(1);
                        count++;
                    }
                }
                elapsed[i] = System.nanoTime() - before;
                if (count != TOP_K) {
                    throw new SQLException("Expected " + TOP_K + " results during concurrent search, got " + count);
                }
            }
        }
        return elapsed;
    }

    private static long[] insert(String url, Properties credentials, float[][] vectors, long firstId,
                                 CountDownLatch ready, CompletableFuture<Long> start)
            throws SQLException, ExecutionException, InterruptedException {
        long[] elapsed = new long[vectors.length];
        try (var connection = DriverManager.getConnection(url, credentials);
             var statement = connection.prepareStatement("INSERT INTO sample_vectors (id, embedding) VALUES (?, ?)")) {
            ready.countDown();
            long started = start.get();
            for (int i = 0; i < vectors.length; i++) {
                waitUntil(started + i * WRITE_INTERVAL_NANOS);
                statement.setLong(1, firstId + i);
                statement.setObject(2, vectors[i], VECTOR_TYPE);
                long before = System.nanoTime();
                int inserted = statement.executeUpdate(); // JDBC auto-commit includes the commit in this measurement.
                elapsed[i] = System.nanoTime() - before;
                if (inserted != 1) {
                    throw new SQLException("Expected one inserted vector, got " + inserted);
                }
            }
        }
        return elapsed;
    }

    private static void waitUntil(long deadline) throws InterruptedException {
        long remaining = deadline - System.nanoTime();
        if (remaining > 0) {
            TimeUnit.NANOSECONDS.sleep(remaining);
        }
    }

    private static long primaryCpuMicros(Connection primary) throws SQLException {
        try (var statement = primary.createStatement();
             var rows = statement.executeQuery("SELECT value FROM v$sys_time_model WHERE stat_name = 'DB CPU'")) {
            if (!rows.next()) {
                throw new SQLException("DB CPU is unavailable on the primary");
            }
            return rows.getLong(1);
        }
    }
}
