whenever sqlerror exit failure
whenever oserror exit failure

alter system register;
alter session set container = freepdb1;

alter system set identity_provider_type = OAUTH2 scope = both;
alter system set identity_provider_config =
    '{"issuer":"https://localhost:8181/realms/jdbc","jwks_uri":"https://keycloak:8443/realms/jdbc/protocol/openid-connect/certs","audience":"jdbc-db","username_claim":"preferred_username","application_id_claim":"client_id"}'
    scope = both;

create user jdbc_deepsec_app identified by "LocalJdbc12345";
grant create session, create end user security context to jdbc_deepsec_app;
create application identity jdbc_deepsec_api mapped to 'CLIENT_ID=jdbc-deep-sec-api';

create user sales no authentication default tablespace users quota unlimited on users;
create table sales.customers (
    id number primary key,
    name varchar2(80) not null,
    email varchar2(128) not null,
    city varchar2(80) not null,
    country varchar2(2) not null
);

create table sales.orders (
    id number primary key,
    customer_id number not null references sales.customers (id),
    status varchar2(12) not null,
    order_total number(10, 2) not null
);

insert into sales.customers values (1, 'Avery', 'avery@example.com', 'Seattle', 'US');
insert into sales.customers values (2, 'Jordan', 'jordan@example.com', 'Portland', 'US');
insert into sales.customers values (3, 'Camille', 'camille@example.com', 'Montréal', 'CA');
insert into sales.customers values (4, 'Riley', 'riley@example.com', 'Toronto', 'CA');
insert into sales.orders values (101, 1, 'SHIPPED', 29.95);
insert into sales.orders values (102, 3, 'PENDING', 76.25);
insert into sales.orders values (103, 2, 'SHIPPED', 119.00);
insert into sales.orders values (104, 4, 'SHIPPED', 42.50);
insert into sales.orders values (105, 1, 'PENDING', 59.99);
insert into sales.orders values (106, 3, 'SHIPPED', 88.75);
commit;

create data role jdbc_sales_us mapped to 'ROLE=SALES_US';
create data role jdbc_sales_ca mapped to 'ROLE=SALES_CA';

create data grant sales.us_customers
    as select (id, name, city, country)
    on sales.customers
    where country = 'US'
    to jdbc_sales_us;

create data grant sales.ca_customers
    as select
    on sales.customers
    where country = 'CA'
    to jdbc_sales_ca;

-- Orders inherit access from the matching customer ID. Reading email is unnecessary.
create data grant sales.orders_by_customer
    as select
    on sales.orders
    when select (id) granted on sales.customers
    where sales.orders.customer_id = sales.customers.id;

set use data grants only on sales.customers enabled;
set use data grants only on sales.orders enabled;
