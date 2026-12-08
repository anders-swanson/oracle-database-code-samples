package com.example.security.keycloak;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

import java.util.List;

// For JPA data access
public interface SalesQueries extends Repository<Customer, Integer> {

    @Query("select c from Customer c order by c.id")
    List<Customer> findCustomers();

    @Query("select o from SalesOrder o order by o.id")
    List<SalesOrder> findOrders();
}
