---
name: jdbc-deep-data-security
description: Deep Data Security with local JDBC end users or Keycloak JWTs in Spring JDBC and JPA APIs.
tags:
  - Java
  - Security
  - Testcontainers
  - Spring Boot
  - JPA
blog_post: "https://andersswanson.dev/2026/06/22/deep-data-security-row-and-column-level-rbac/"
---

# JDBC Deep Data Security

This lab explores three examples of row and column access with Deep Data Security in Oracle AI Database Free:

- JDBC testcontainers example with local end users.
- Spring JDBC (JdbcClient) with Keycloak realm and Spring security.
- A Spring Data JPA example using the same API and Keycloak realm. 
- 
## Direct JDBC with local end users

From the repository root, with Java 21 or later, Maven, and Docker running:

```bash
mvn -pl jdbc-deep-data-security test
```

Testcontainers starts Oracle AI Database Free. The setup creates `hr.employees`, two local end users, and the data grants, then enables `USE DATA GRANTS ONLY` on the table. Both end users run the same query. [Setup SQL](https://github.com/anders-swanson/oracle-database-code-samples/blob/main/jdbc-deep-data-security/src/test/resources/init.sql)

| End user | Rows in organization 10 | SSN | Phone updates |
| --- | --- | --- | --- |
| `manderson` | Marvin and his direct reports Emma and Taylor | Marvin's own SSN. His reports' SSNs are `NULL`. | Marvin's own row |
| `ebaker` | Emma | Emma's own SSN | Emma's own row |

The employee grant matches the signed-in user and the active organization.

```sql
create data grant hr.employees_own_record
    as select, update (phone)
    on hr.employees
    where email = ORA_END_USER_CONTEXT.username
      and org_id = ORA_END_USER_CONTEXT.hr.hcm_context.org_id
    to employee_role;
```

The manager grant adds the direct reports' rows with SSN omitted. The JUnit test checks SSN visibility with `ORA_IS_COLUMN_AUTHORIZED` and phone update permission with `ORA_CHECK_DATA_PRIVILEGE`. It also changes Marvin's `hr.hcm_context.org_id` from 10 to 20 and verifies that the same session sees only his report in organization 20. [JUnit test](https://github.com/anders-swanson/oracle-database-code-samples/blob/main/jdbc-deep-data-security/src/test/java/com/example/security/DeepDataSecurityTest.java) · [JDBC flow diagram](https://github.com/anders-swanson/oracle-database-code-samples/blob/main/jdbc-deep-data-security/deep-data-security-flow.svg)

## Spring JdbcClient with Keycloak roles

This example uses Spring JDBC with JdbcClient for row-and-column level access to Oracle AI Database using Keycloak users. 

Web requests to Spring MVC interact with Spring Security to provide the token security context to the JDBC driver, attaching to the physical database connection. 

This context is then passed to the database, where data grant restrictions can be applied. 

Start the Oracle AI Database Free and Keycloak containers, including TLS volume creation. The one-shot setup service prepares the Keycloak keystore, Oracle wallet, listener configuration, and trust bundle before either server starts.

```bash
docker compose -f keycloak/compose.yaml up -d --wait --wait-timeout 300
```

Then run the Spring Boot application:

```bash
mvn spring-boot:run
```

Note that Spring JDBC and Spring Data JPA app behavior will be identical from the API layer: the only difference is how Spring handles the end user security context. 

 [Compose configuration](https://github.com/anders-swanson/oracle-database-code-samples/blob/main/jdbc-deep-data-security/keycloak/compose.yaml) · [Setup script](https://github.com/anders-swanson/oracle-database-code-samples/blob/main/jdbc-deep-data-security/keycloak/setup.sh)

The Spring Boot's web API listens on `127.0.0.1:8180`, Keycloak on `localhost:8181` (HTTPS), and Oracle DB on `localhost:1528` (TCPS).

Spring Security validates the caller's Keycloak JWT, which has the `jdbc-deep-sec-api` audience. The application uses client credentials to get a second token with the `jdbc-db` audience. Oracle AI Database validates the application identity and uses the caller's identity and roles to apply the data grants.

The JDBC repository borrows a connection, sets both tokens, and runs the query with `JdbcClient`. It clears the context before returning the connection to UCP and marks the connection invalid if clearing fails. [JDBC repository](https://github.com/anders-swanson/oracle-database-code-samples/blob/main/jdbc-deep-data-security/src/main/java/com/example/security/keycloak/SalesRepository.java) · [UCP configuration](https://github.com/anders-swanson/oracle-database-code-samples/blob/main/jdbc-deep-data-security/src/main/resources/application.yaml)

### Verify access

The setup provisions three demo users, with different levels of access. 

| Keycloak user | Realm role | `GET /customers` | `GET /orders` |
| --- | --- | --- | --- |
| `sales-none` | `SALES_NONE` | HTTP 403 | HTTP 200, empty list |
| `sales-us` | `SALES_US` | US customers, `email` is `null` | Orders 101, 103, 105 |
| `sales-ca` | `SALES_CA` | Canadian customers with email | Orders 102, 104, 106 |

We can retrieve a token for each user from Keycloak, and verify their access levels.

#### 1. sales-none: No data access

The `sales-none` user can create a token, but has no access to data.

```bash
token=$(curl -fsS --cacert target/keycloak-tls/keycloak.crt \
  --data grant_type=password \
  --data client_id=jdbc-deep-sec-cli \
  --data username=sales-none \
  --data password=LocalSales12345 \
  https://localhost:8181/realms/jdbc/protocol/openid-connect/token |
  jq -er '.access_token')

curl -sS -w '\nHTTP %{http_code}\n' \
  -H "Authorization: Bearer $token" http://localhost:8180/customers

curl -sS -w '\nHTTP %{http_code}\n' \
  -H "Authorization: Bearer $token" http://localhost:8180/orders
```

#### 2. sales-ca: 

The `sales-ca` user can view customers 3 and 4, and orders are IDs 102, 104, and 106.

```bash
token=$(curl -fsS --cacert target/keycloak-tls/keycloak.crt \
  --data grant_type=password \
  --data client_id=jdbc-deep-sec-cli \
  --data username=sales-ca \
  --data password=LocalSales12345 \
  https://localhost:8181/realms/jdbc/protocol/openid-connect/token |
  jq -er '.access_token')

curl -fsS -H "Authorization: Bearer $token" http://localhost:8180/customers | jq .
curl -fsS -H "Authorization: Bearer $token" http://localhost:8180/orders | jq .
```

#### 3. sales-us

The `sales-us` user can view customers 1 and 2, but not their email, which is masked as `null`. The visible orders are IDs 101, 103, and 105.

```bash
token=$(curl -fsS --cacert target/keycloak-tls/keycloak.crt \
  --data grant_type=password \
  --data client_id=jdbc-deep-sec-cli \
  --data username=sales-us \
  --data password=LocalSales12345 \
  https://localhost:8181/realms/jdbc/protocol/openid-connect/token |
  jq -er '.access_token')

curl -fsS -H "Authorization: Bearer $token" http://localhost:8180/customers | jq .
curl -fsS -H "Authorization: Bearer $token" http://localhost:8180/orders | jq .
```


Oracle AI Database maps the realm roles to data roles. The cross-table grant allows each caller to read an order if they can read the matching customer ID. The US role can read the ID even when the email is hidden. [Realm import](https://github.com/anders-swanson/oracle-database-code-samples/blob/main/jdbc-deep-data-security/keycloak/realm/jdbc-realm.json) · [Database grants](https://github.com/anders-swanson/oracle-database-code-samples/blob/main/jdbc-deep-data-security/keycloak/oracle/02-grants.sql)

```sql
create data grant sales.orders_by_customer
    as select
    on sales.orders
    when select (id) granted on sales.customers
    where sales.orders.customer_id = sales.customers.id;
```

## Spring Data JPA

Stop the Java process with Ctrl+C. Keep the Compose stack running and start the same jar with the `jpa` profile.

```bash
mvn spring-boot:run -Dspring-boot.run.profiles=jpa
```

Repeat [Verify access](#verify-access) to observe access behavior using Spring Data JPA.

The JPA profile enables the Oracle JDBC Spring provider through UCP's connection properties. The provider takes the caller's JWT from Spring Security and gets the database-access token from the `database` OAuth2 client registration. Hibernate's shared caches are disabled so each request reads through the database grants. [JPA profile](https://github.com/anders-swanson/oracle-database-code-samples/blob/main/jdbc-deep-data-security/src/main/resources/application-jpa.yaml) · [Oracle JDBC provider configuration](https://docs.oracle.com/en/database/oracle/oracle-database/26/ddscg/configure-java-applications.html)

## Stop the Keycloak Demo

Stop the Java process with Ctrl+C. From `jdbc-deep-data-security/`, remove the containers, sample data, and TLS volumes:

```bash
docker compose -f keycloak/compose.yaml down -v
```

The client trust files in `target/keycloak-tls` are refreshed the next time you start the stack.
