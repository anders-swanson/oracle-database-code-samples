package com.example.security;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.oracle.OracleContainer;
import org.testcontainers.utility.MountableFile;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class DeepDataSecurityTest {
    private static final String PASSWORD = "testpwd";

    @Container
    static final OracleContainer oracle = new OracleContainer("gvenzl/oracle-free:23.26.4-full-faststart")
            .withStartupTimeout(Duration.ofMinutes(5))
            .withPassword(PASSWORD)
            .withCopyFileToContainer(MountableFile.forClasspathResource("init.sql"), "/tmp/init.sql");

    @BeforeAll
    static void installDataGrants() throws Exception {
        var result = oracle.execInContainer("sqlplus", "sys / as sysdba", "@/tmp/init.sql");
        assertThat(result.getExitCode())
                .withFailMessage("init.sql failed:%n%s%n%s", result.getStdout(), result.getStderr())
                .isZero();
    }

    @Test
    void dataGrantsFilterRowsAndLimitColumnAccess() throws SQLException {
        try (var marvin = connectAs("manderson");
             var emma = connectAs("ebaker")) {
            assertThat(employees(marvin)).containsExactly(
                    new Employee(200, "manderson", 10, "457-55-5462", true, true),
                    new Employee(400, "ebaker", 10, null, false, false),
                    new Employee(500, "tmills", 10, null, false, false));
            assertThat(employees(emma)).containsExactly(
                    new Employee(400, "ebaker", 10, "733-02-9821", true, true));
        }
    }

    @Test
    void changingSessionContextChangesWhichRowsAreVisible() throws SQLException {
        try (var marvin = connectAs("manderson");
             var statement = marvin.createStatement()) {
            try (var context = statement.executeQuery("""
                    select json_value(ORA_END_USER_CONTEXT, '$.USERNAME') as username,
                           json_value(t.context, '$.org_id' returning number) as org_id,
                           json_value(t.context, '$.scope') as scope
                    from sys.end_user_context t
                    where owner = 'HR' and name = 'HCM_CONTEXT'
                    """)) {
                assertThat(context.next()).isTrue();
                assertThat(context.getString("username")).isEqualTo("manderson");
                assertThat(context.getInt("org_id")).isEqualTo(10);
                assertThat(context.getString("scope")).isEqualTo("WORKFORCE");
            }

            statement.executeUpdate("""
                    update sys.end_user_context t
                    set t.context.org_id = 20
                    where owner = 'HR' and name = 'HCM_CONTEXT'
                    """);

            assertThat(employees(marvin)).containsExactly(
                    new Employee(600, "npatel", 20, null, false, false));
        }
    }

    private static Connection connectAs(String endUser) throws SQLException {
        return DriverManager.getConnection(oracle.getJdbcUrl(), "\"" + endUser + "\"", PASSWORD);
    }

    private static List<Employee> employees(Connection connection) throws SQLException {
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("""
                     select employee_id, email, org_id, ssn,
                            ORA_IS_COLUMN_AUTHORIZED(ssn) as ssn_authorized,
                            ORA_CHECK_DATA_PRIVILEGE(emp, 'UPDATE', phone) as can_update_phone
                     from hr.employees emp
                     order by employee_id
                     """)) {
            var employees = new ArrayList<Employee>();
            while (rows.next()) {
                employees.add(new Employee(
                        rows.getInt("employee_id"),
                        rows.getString("email"),
                        rows.getInt("org_id"),
                        rows.getString("ssn"),
                        rows.getBoolean("ssn_authorized"),
                        rows.getBoolean("can_update_phone")));
            }
            return employees;
        }
    }

    private record Employee(int id, String email, int orgId, String ssn, boolean ssnAuthorized,
                            boolean canUpdatePhone) {
    }
}
