package com.example.truecache;

import com.oracle.spring.testcontainers.OracleContainer;
import com.oracle.spring.testcontainers.OracleContainerSecrets;
import com.oracle.spring.testcontainers.TrueCacheContainer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Properties;

import static com.example.truecache.VectorSearchApp.COLD_CACHE;
import static com.example.truecache.VectorSearchApp.PRIMARY;
import static com.example.truecache.VectorSearchApp.PRIMARY_RELATED;
import static com.example.truecache.VectorSearchApp.WARM_CACHE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Testcontainers(disabledWithoutDocker = true)
class TrueCacheVectorSearchTest {
    private static final String PRIMARY_ALIAS = "primary-db";
    private static final String PDB = OracleContainer.DEFAULT_DATABASE_NAME;
    private static final String CACHE_ALIAS = "cache-db";
    private static final String CACHE_NAME = "TRUECACHE";
    private static final String CACHE_SERVICE = PDB + "_TC";
    private static final String REGISTRATION_SCRIPT = "/home/oracle/configure-primary-truecache-service.sh";
    private static final String SQLPLUS = """
            sqlplus -L -s / as sysdba <<'SQL'
            WHENEVER SQLERROR EXIT FAILURE
            %s
            EXIT
            SQL
            """;
    private static final String USE_PDB = "ALTER SESSION SET CONTAINER = " + PDB + ";\n";
    private static final Duration STARTUP_TIMEOUT = Duration.ofMinutes(5);

    @Test
    void returnsMatchingNeighborsOnPrimaryAndBothTrueCachePasses(@TempDir Path topologyFiles) throws Exception {
        try (var network = Network.newNetwork();
             var secrets = OracleContainerSecrets.withOraclePassword(OracleContainer.DEFAULT_PASSWORD);
             var primary = new OracleContainer(OracleContainer.IMAGE_NAME + ":latest")
                     .withStartupTimeout(STARTUP_TIMEOUT)
                     .withNetwork(network).withNetworkAliases(PRIMARY_ALIAS)
                     .withOracleSecrets(secrets).withArchiveLog(true).withForceLogging(true)
                     .withInitScript("schema.sql");
             var cache = new TrueCacheContainer()
                     .withNetwork(network).withNetworkAliases(CACHE_ALIAS)
                     .withTrueDatabaseUniqueName(CACHE_NAME)
                     .withOracleSecrets(secrets)
                     .withPrimaryDatabase(PRIMARY_ALIAS, OracleContainer.ORACLE_PORT,
                             TrueCacheContainer.DEFAULT_PRIMARY_SERVICE)
                     .withEnv("ORACLE_HOSTNAME", CACHE_ALIAS)
                     .withPdbService(PDB, PDB, CACHE_SERVICE)
                     .withUsername(primary.getUsername())
                     .waitingFor(Wait.forSuccessfulCommand(SQLPLUS.formatted(USE_PDB + "SELECT 1 FROM DUAL;"))
                             .withStartupTimeout(STARTUP_TIMEOUT))) {
            primary.start();
            sql(primary, USE_PDB + """
                    GRANT SELECT ON SYS.V_$SESSION_EVENT TO %1$s;
                    GRANT SELECT ON SYS.V_$SYS_TIME_MODEL TO %1$s;
                    """.formatted(primary.getUsername()));
            var credentials = new Properties();
            credentials.setProperty("user", primary.getUsername());
            credentials.setProperty("password", primary.getPassword());
            try (var writeConnection = DriverManager.getConnection(primary.getJdbcUrl(), credentials)) {
                var workload = VectorSearchApp.loadVectors(writeConnection);
                assertRelatedQueries(workload);
                var baseline = VectorSearchApp.measure(writeConnection, PRIMARY, workload.evaluation());
                var relatedBaseline = VectorSearchApp.measure(writeConnection, PRIMARY_RELATED, workload.related());
                assertIvfPlan(primary, PRIMARY);
                startCache(primary, cache, secrets, topologyFiles);
                try (var connection = DriverManager.getConnection(cache.getJdbcUrl(), credentials)) {
                    var cold = VectorSearchApp.measure(connection, COLD_CACHE, workload.evaluation());
                    var warm = VectorSearchApp.measure(connection, WARM_CACHE, workload.related());
                    assertIvfPlan(cache, "True Cache");
                    VectorSearchApp.requireMatchingResults(baseline, cold);
                    VectorSearchApp.requireMatchingResults(relatedBaseline, warm);
                    VectorSearchApp.report(baseline, cold, relatedBaseline, warm);
                }
                ConcurrentVectorWorkload.run(writeConnection, primary.getJdbcUrl(), cache.getJdbcUrl(),
                        credentials, workload);

                assertEquals(VectorSearchApp.QUERY_COUNT, baseline.queries().size());
                for (var query : baseline.queries()) {
                    // IDs cycle through the fixture topics. The nearest row should belong to the query's topic.
                    assertEquals(query.topic(), (query.ids().getFirst() - 1) % VectorSearchApp.TOPIC_COUNT,
                            "query " + query.queryNumber());
                }
            }
        }
    }

    private static void assertRelatedQueries(VectorSearchApp.Workload workload) {
        assertEquals(VectorSearchApp.QUERY_COUNT, workload.evaluation().size());
        assertEquals(VectorSearchApp.QUERY_COUNT, workload.related().size());
        for (int i = 0; i < workload.evaluation().size(); i++) {
            var firstTouch = workload.evaluation().get(i);
            var related = workload.related().get(i);
            assertEquals(firstTouch.topic(), related.topic(), "topic for query " + (i + 1));
            assertFalse(Arrays.equals(firstTouch.vector(), related.vector()), "repeated vector for query " + (i + 1));
        }
    }

    private static void startCache(OracleContainer primary, TrueCacheContainer cache,
                                   OracleContainerSecrets secrets, Path topologyFiles) throws Exception {
        Path passwordFile = topologyFiles.resolve("primary.pw");
        primary.copyFileFromContainer(TrueCacheContainer.PRIMARY_SOURCE_PASSWORD_FILE, passwordFile.toString());
        cache.withPrimaryDatabasePasswordFile(passwordFile).start();

        Path registration = topologyFiles.resolve("register-service.sh");
        cache.copyFileFromContainer(REGISTRATION_SCRIPT, registration.toString());
        primary.copyFileToContainer(MountableFile.forHostPath(registration, 0555), REGISTRATION_SCRIPT);
        String cacheAddress = CACHE_ALIAS + ":" + OracleContainer.ORACLE_PORT + "/" + CACHE_NAME;
        String password = Base64.getEncoder().encodeToString(secrets.getOraclePassword().getBytes(UTF_8));
        var result = primary.execInContainer("bash", REGISTRATION_SCRIPT, PDB,
                CACHE_SERVICE, PDB, cacheAddress, OracleContainer.DEFAULT_SID, OracleContainer.DEFAULT_SID,
                "false", "B64:" + password);
        assertEquals(0, result.getExitCode(), result.getStdout() + result.getStderr());

        String role = sql(cache, "SELECT database_role || ' / ' || open_mode FROM v$database;");
        assertTrue(role.contains("TRUE CACHE / READ ONLY WITH APPLY"), role);
    }

    private static void assertIvfPlan(GenericContainer<?> database, String name) throws Exception {
        String plan = sql(database, """
                SET PAGESIZE 0 LINESIZE 220
                """ + USE_PDB + """

                SELECT plan_table_output
                FROM (
                    SELECT sql_id, child_number
                    FROM v$sql
                    WHERE sql_text LIKE 'SELECT /* true-cache-vector-search */ id%'
                      AND executions > 0
                    ORDER BY last_active_time DESC
                    FETCH FIRST 1 ROW ONLY
                ) cursor_info,
                TABLE(DBMS_XPLAN.DISPLAY_CURSOR(cursor_info.sql_id, cursor_info.child_number, 'BASIC'));
                """);
        if (VectorSearchApp.VERBOSE) {
            System.out.printf("%s executed plan:%n%s%n", name, plan);
        }
        assertTrue(plan.contains("VECTOR$SAMPLE_VECTORS_IVF_IDX$")
                && plan.contains("$IVF_FLAT_CENTROID_PARTITIONS"), name + " did not use IVF:\n" + plan);
        assertFalse(plan.lines().anyMatch(line -> line.matches(".*\\|\\s*SAMPLE_VECTORS\\s*\\|.*")),
                name + " accessed the base table:\n" + plan);
    }

    private static String sql(GenericContainer<?> database, String statement) throws Exception {
        var result = database.execInContainer("bash", "-c", SQLPLUS.formatted(statement));
        assertEquals(0, result.getExitCode(), result.getStdout() + result.getStderr());
        return result.getStdout();
    }
}
