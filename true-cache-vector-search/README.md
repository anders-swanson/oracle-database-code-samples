---
name: true-cache-vector-search
description: Compare approximate JDBC vector search on Oracle AI Database and Oracle True Cache, and report primary foreground CPU during concurrent reads and writes.
tags:
  - Java
  - True Cache
  - Vector Search
  - Testcontainers
---

# True Cache vector search

This sample compares vector search query performance on an Oracle AI Database 26ai primary database and a True Cache replica. True Cache is used to offload vector search overhead from the primary database: a warmed True Cache replica can fully handle vector queries without touching the primary. 

The test suite loads 20,000 randomly generated 512-dimensional vectors into the primary database

True Cache is tested by running one set of queries after startup (cold cache), and then a new set (warm cache). runs one set of The workload reports primary foreground CPU, write latency, and search latency for each search route.

## Run with Testcontainers

From the repository root, with Java 21 or later, Maven, and a running Docker-compatible container engine:

```bash
mvn -pl true-cache-vector-search verify
```

This creates two container databases, one primary and one secondary, loading the schema onto the primary and populating vectors. Then, vector search is run on the primary, cold, and then warmed cache to measure usage.

Output looks a bit like this (timings vary between runs, and depend on the system you run on):

```
Single-session vector search
Search route           Topics    Queries  First (ms)  p50 (ms)  p95 (ms) Queries with waits  Fetch waits
primary                all            80       25.39      2.37      4.64                  -            -
primary                frequent       64       25.39      2.28      4.26                  -            -
primary                rare           16        3.51      3.51      5.21                  -            -
true-cache-first-touch all            80       82.39      2.35      9.98                 13          397
true-cache-first-touch frequent       64       82.39      2.23      8.93                  4          220
true-cache-first-touch rare           16        8.36      7.93     13.47                  9          177
primary-related        all            80        3.01      2.31      3.64                  -            -
primary-related        frequent       64        3.01      2.30      3.64                  -            -
primary-related        rare           16        2.05      2.61      3.89                  -            -
true-cache-warm        all            80        1.99      2.14      3.46                  0            0
true-cache-warm        frequent       64        1.99      2.09      3.40                  0            0
true-cache-warm        rare           16        1.95      2.30      3.94                  0            0

Concurrent vector search and primary writes
Search route     Readers Searches  Writes  Elapsed (ms) Primary CPU (ms) primary-write-p50-ms primary-write-p95-ms Search p95 (ms)
primary                4     1280     160       4793.75          2801.20                 2.77                 4.57            5.48
true-cache-warm        4     1280     160       4793.77           142.17                 3.59                 6.66            7.39
```

## Sample reporting

The test loads 20,000 generated vectors on the primary, then builds a cosine IVF index with 16 neighbor partitions. Each search requests one partition probe and returns five IDs directly from the index.

### Single-session searches

The test generates two batches of 80 queries. Both follow the same topic order, with four frequent-topic queries for every rare-topic query. The second batch uses new vectors from the same topic centers.

| Query batch | Primary pass | True Cache pass |
| --- | --- | --- |
| First batch | `primary` | `true-cache-first-touch` |
| New queries on the same topics | `primary-related` | `true-cache-warm` |

True Cache starts fresh for the first batch and uses the same JDBC connection for the second. For each batch, both endpoints receive identical query vectors and must return the same five IDs in the same order.

The summary reports first-query latency, p50, and p95 for each pass and topic group. The timer covers JDBC execution and reading the results.

On True Cache, the test samples `V$SESSION_EVENT` before and after each query, outside the timed interval. **Queries with waits** counts searches that recorded at least one block-fetch wait. **Fetch waits** counts the wait events. A search can record several waits, and one wait can cover several blocks. The primary rows show a dash for both counters. [True Cache wait events](https://docs.oracle.com/en/database/oracle/oracle-database/26/odbtc/true-cache-wait-events.html)

Add `-Dtruecache.verbose=true` to the Maven command for per-query timings, result IDs, block-fetch waits, and execution plans. A failed plan check also prints the plan.

### Concurrent reads and writes

The test runs two trials in order: Searches go to the primary first and then to the True Cache used in the earlier passes. Both trials use the same inputs and target pacing. Four readers run **1,280 searches** in total while one writer inserts and commits **160 vectors** on the primary. The test deletes those rows after each trial, outside the timed interval.

Each concurrent search must return five rows. The ordered ID comparison covers the original fixture in the single-session passes, before concurrent writes begin.

The concurrent summary reports operation counts, elapsed time, search p95, and insert-and-commit p50 and p95. It also reports the change in foreground `DB CPU` from `V$SYS_TIME_MODEL`, sampled through the primary PDB connection. That counter covers foreground calls over the whole trial, including the writer in both trials and searches routed to the primary. Each route contributes one observation per run. [Oracle AI Database time model statistics](https://docs.oracle.com/en/database/oracle/oracle-database/26/refrn/V-SYS_TIME_MODEL.html)

## Source

- [JDBC workload](https://github.com/anders-swanson/oracle-database-code-samples/blob/main/true-cache-vector-search/src/main/java/com/example/truecache/VectorSearchApp.java)
- [Concurrent workload](https://github.com/anders-swanson/oracle-database-code-samples/blob/main/true-cache-vector-search/src/main/java/com/example/truecache/ConcurrentVectorWorkload.java)
- [Integration test](https://github.com/anders-swanson/oracle-database-code-samples/blob/main/true-cache-vector-search/src/test/java/com/example/truecache/TrueCacheVectorSearchTest.java)
- [Oracle True Cache configuration verification](https://docs.oracle.com/en/database/oracle/oracle-database/26/odbtc/verifying-true-cache-configuration.html)
