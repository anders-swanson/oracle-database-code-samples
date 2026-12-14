package com.example.truecache;

import oracle.jdbc.OracleType;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;

public final class VectorSearchApp {
    static final int DEFAULT_ROW_COUNT = 20_000;
    static final int QUERY_COUNT = 80;
    static final int TOPIC_COUNT = 16;
    private static final int FREQUENT_TOPIC_COUNT = 4;
    static final int TOP_K = 5;
    static final String PRIMARY = "primary";
    static final String PRIMARY_RELATED = "primary-related";
    static final String COLD_CACHE = "true-cache-first-touch";
    static final String WARM_CACHE = "true-cache-warm";
    static final boolean VERBOSE = Boolean.getBoolean("truecache.verbose");

    private static final int DIMENSIONS = 512;
    private static final int INSERT_BATCH_SIZE = 500;
    static final int VECTOR_TYPE = OracleType.VECTOR.getVendorTypeNumber();
    static final String SEARCH_SQL = """
            SELECT /* true-cache-vector-search */ id
            FROM sample_vectors
            ORDER BY VECTOR_DISTANCE(embedding, ?, COSINE)
            FETCH APPROXIMATE FIRST %d ROWS ONLY WITH TARGET ACCURACY PARAMETERS (NEIGHBOR PARTITION PROBES 1)
            """.formatted(TOP_K);
    private static final String SUMMARY_HEADER = "%-22s %-9s %7s %11s %9s %9s %18s %12s%n";
    private static final String SUMMARY_ROW = "%-22s %-9s %7d %11.2f %9.2f %9.2f %18s %12s%n";
    private static final String FETCH_WAITS_SQL = """
            SELECT NVL(SUM(total_waits), 0)
            FROM v$session_event
            WHERE sid = SYS_CONTEXT('USERENV', 'SID')
              AND event IN ('True Cache: single block fetch',
                            'True Cache: multiblock fetch',
                            'True Cache: list of blocks fetch')
            """;

    private VectorSearchApp() {}

    static Pass measure(Connection connection, String route, List<Query> queries) throws SQLException {
        boolean cache = COLD_CACHE.equals(route) || WARM_CACHE.equals(route);
        var measurements = new ArrayList<QueryMeasurement>(queries.size());
        try (var search = connection.prepareStatement(SEARCH_SQL);
             var counter = cache ? connection.prepareStatement(FETCH_WAITS_SQL) : null) {
            for (var query : queries) {
                search.setObject(1, query.vector(), VECTOR_TYPE);
                var ids = new ArrayList<Integer>(TOP_K);
                long waitsBefore = counter == null ? 0 : fetchWaits(counter);
                long started = System.nanoTime();
                try (var rows = search.executeQuery()) {
                    while (rows.next()) {
                        ids.add(rows.getInt(1));
                    }
                }
                long elapsed = System.nanoTime() - started;
                if (ids.size() != TOP_K) {
                    throw new SQLException("Expected " + TOP_K + " result IDs on " + route + ", got " + ids.size());
                }
                Long waits = counter == null ? null : fetchWaits(counter) - waitsBefore;
                measurements.add(new QueryMeasurement(
                        measurements.size() + 1, query.topic(), elapsed, List.copyOf(ids), waits));
            }
        }
        return new Pass(route, List.copyOf(measurements));
    }

    static Workload loadVectors(Connection primary) throws SQLException {
        if (!primary.getAutoCommit()) {
            throw new IllegalArgumentException("Use a dedicated primary connection with auto-commit enabled");
        }

        var random = new SplittableRandom();
        var centers = new float[TOPIC_COUNT][];
        for (int topic = 0; topic < centers.length; topic++) {
            centers[topic] = topicVector(null, random);
        }
        primary.setAutoCommit(false);
        try (var insert = primary.prepareStatement("INSERT INTO sample_vectors (id, embedding) VALUES (?, ?)")) {
            for (int row = 0; row < VectorSearchApp.DEFAULT_ROW_COUNT; row++) {
                insert.setInt(1, row + 1);
                insert.setObject(2, topicVector(centers[row % TOPIC_COUNT], random), VECTOR_TYPE);
                insert.addBatch();
                if ((row + 1) % INSERT_BATCH_SIZE == 0 || row + 1 == VectorSearchApp.DEFAULT_ROW_COUNT) {
                    insert.executeBatch();
                }
            }
            primary.commit();
        } catch (SQLException | RuntimeException failure) {
            try {
                primary.rollback();
            } catch (SQLException rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
            }
            try {
                primary.setAutoCommit(true);
            } catch (SQLException restoreFailure) {
                failure.addSuppressed(restoreFailure);
            }
            throw failure;
        }
        primary.setAutoCommit(true);

        // Create IVF vector index. You could also use another vector index, like HNSW.
        try (var statement = primary.createStatement()) {
            statement.execute("""
                    CREATE VECTOR INDEX sample_vectors_ivf_idx ON sample_vectors (embedding)
                        INCLUDE (id)
                        ORGANIZATION NEIGHBOR PARTITIONS
                        DISTANCE COSINE
                        WITH TARGET ACCURACY 95
                        PARAMETERS (TYPE IVF, NEIGHBOR PARTITIONS 16)
                    """);
        }
        System.out.printf("Loaded %,d vectors (%d dimensions), %d queries per set, top %d%n",
                VectorSearchApp.DEFAULT_ROW_COUNT, DIMENSIONS, QUERY_COUNT, TOP_K);

        // Generate vectors for the test
        var evaluation = new ArrayList<Query>(QUERY_COUNT);
        var related = new ArrayList<Query>(QUERY_COUNT);
        for (int i = 0; i < QUERY_COUNT; i++) {
            // Four frequent-topic requests, followed by one request from the long tail.
            int topic = i % 5;
            if (topic == FREQUENT_TOPIC_COUNT) {
                topic += i / 5 % (TOPIC_COUNT - FREQUENT_TOPIC_COUNT);
            }
            evaluation.add(new Query(topic, topicVector(centers[topic], random)));
            related.add(new Query(topic, topicVector(centers[topic], random)));
        }
        return new Workload(VectorSearchApp.DEFAULT_ROW_COUNT, List.copyOf(evaluation), List.copyOf(related));
    }

    static float[] topicVector(float[] center, SplittableRandom random) {
        float[] vector = new float[DIMENSIONS];
        for (int dimension = 0; dimension < DIMENSIONS; dimension++) {
            vector[dimension] = center == null
                    ? (float) random.nextDouble(-1.0, 1.0)
                    : center[dimension] + (float) random.nextDouble(-0.35, 0.35);
        }
        return vector;
    }

    private static long fetchWaits(PreparedStatement statement) throws SQLException {
        try (var rows = statement.executeQuery()) {
            rows.next();
            return rows.getLong(1);
        }
    }

    static void report(Pass... passes) {
        System.out.println("\nSingle-session vector search");
        System.out.printf(SUMMARY_HEADER, "Search route", "Topics", "Queries", "First (ms)", "p50 (ms)", "p95 (ms)",
                "Queries with waits", "Fetch waits");
        for (var pass : passes) {
            reportLatency(pass.name(), "all", pass.queries());
            reportLatency(pass.name(), "frequent", pass.queries().stream()
                    .filter(query -> query.topic() < FREQUENT_TOPIC_COUNT).toList());
            reportLatency(pass.name(), "rare", pass.queries().stream()
                    .filter(query -> query.topic() >= FREQUENT_TOPIC_COUNT).toList());
        }
        if (!VERBOSE) {
            return;
        }
        for (var pass : passes) {
            for (var query : pass.queries()) {
                Long waits = query.primaryFetchWaits();
                System.out.printf(Locale.ROOT,
                        "pass=%s query=%d topic=%d query-ms=%.2f primary-fetch-wait=%s primary-fetch-waits=%s ids=%s%n",
                        pass.name(), query.queryNumber(), query.topic(), millis(query.elapsedNanos()),
                        waits == null ? "n/a" : waits > 0 ? "yes" : "no", waits == null ? "-" : waits, query.ids());
            }
        }
    }

    private static void reportLatency(String name, String topics, List<QueryMeasurement> measurements) {
        var latency = measurements.stream().mapToLong(QueryMeasurement::elapsedNanos).sorted().toArray();
        String queriesWithWaits = "-";
        String fetchWaits = "-";
        if (measurements.getFirst().primaryFetchWaits() != null) {
            queriesWithWaits = Long.toString(measurements.stream().filter(query -> query.primaryFetchWaits() > 0).count());
            fetchWaits = Long.toString(measurements.stream().mapToLong(QueryMeasurement::primaryFetchWaits).sum());
        }
        System.out.printf(Locale.ROOT, SUMMARY_ROW, name, topics, measurements.size(),
                millis(measurements.getFirst().elapsedNanos()), percentileMillis(latency, 0.50),
                percentileMillis(latency, 0.95), queriesWithWaits, fetchWaits);
    }

    static void requireMatchingResults(Pass expected, Pass actual) {
        for (var baseline : expected.queries()) {
            var result = actual.queries().get(baseline.queryNumber() - 1);
            if (!baseline.ids().equals(result.ids())) {
                throw new IllegalStateException("Ordered result IDs differ for query " + baseline.queryNumber()
                        + " on " + expected.name() + " and " + actual.name()
                        + ": " + baseline.ids() + " vs " + result.ids());
            }
        }
    }

    static double percentileMillis(long[] sorted, double percentile) {
        return millis(sorted[(int) Math.ceil(sorted.length * percentile) - 1]);
    }

    static double millis(long nanos) {
        return nanos / 1_000_000.0;
    }

    record Query(int topic, float[] vector) {}

    record Workload(int rowCount, List<Query> evaluation, List<Query> related) {}

    record QueryMeasurement(int queryNumber, int topic, long elapsedNanos, List<Integer> ids,
                            Long primaryFetchWaits) {}

    record Pass(String name, List<QueryMeasurement> queries) {}
}
