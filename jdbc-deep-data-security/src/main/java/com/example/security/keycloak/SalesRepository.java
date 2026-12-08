package com.example.security.keycloak;

import oracle.jdbc.EndUserSecurityContext;
import oracle.jdbc.OracleConnection;
import oracle.ucp.jdbc.ValidConnection;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.List;

@Repository
@Profile("!jpa") // For JdbcClient (non-JPA) data access
class SalesRepository implements SalesQueries {

    private final DataSource dataSource;
    private final OAuth2AuthorizedClientManager databaseTokenManager;

    SalesRepository(DataSource dataSource, OAuth2AuthorizedClientManager databaseTokenManager) {
        this.dataSource = dataSource;
        this.databaseTokenManager = databaseTokenManager;
    }

    @Override
    public List<Customer> findCustomers() {
        return query("""
                select id, name, email, city, country
                from sales.customers
                order by id
                """, Customer.class);
    }

    @Override
    public List<SalesOrder> findOrders() {
        return query("""
                select id, customer_id, status, order_total
                from sales.orders
                order by id
                """, SalesOrder.class);
    }

    private <T> List<T> query(String sql, Class<T> resultType) {
        var context = endUserContext();
        try (var connection = dataSource.getConnection()) {
            var oracle = connection.unwrap(OracleConnection.class);
            var pooled = (ValidConnection) connection;
            try {
                oracle.setEndUserSecurityContext(context);
                // Keep JdbcClient on the connection that holds the end-user context.
                return JdbcClient.create(new SingleConnectionDataSource(connection, true))
                        .sql(sql)
                        .query(resultType)
                        .list();
            } finally {
                try {
                    oracle.clearEndUserSecurityContext();
                } catch (SQLException e) {
                    // Closing an invalidated UCP connection removes it from the pool.
                    pooled.setInvalid();
                    throw e;
                }
            }
        } catch (SQLException e) {
            throw new UncategorizedSQLException("Read sales data", sql, e);
        }
    }

    private EndUserSecurityContext endUserContext() {
        var caller = (JwtAuthenticationToken) SecurityContextHolder.getContext().getAuthentication();
        var application = databaseTokenManager.authorize(OAuth2AuthorizeRequest
                .withClientRegistrationId("database")
                .principal("jdbc-deep-sec")
                .build());
        if (application == null) {
            throw new IllegalStateException("No database access token was issued");
        }
        return EndUserSecurityContext.createWithToken(
                application.getAccessToken().getTokenValue(), caller.getToken().getTokenValue());
    }
}
