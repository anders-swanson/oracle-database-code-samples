package com.example.security.keycloak;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.Immutable;

import java.math.BigDecimal;

@Entity
@Immutable
@Table(name = "orders", schema = "sales")
public class SalesOrder {

    @Id
    private int id;
    private int customerId;
    private String status;
    private BigDecimal orderTotal;

    protected SalesOrder() {
    }

    public SalesOrder(int id, int customerId, String status, BigDecimal orderTotal) {
        this.id = id;
        this.customerId = customerId;
        this.status = status;
        this.orderTotal = orderTotal;
    }

    public int getId() {
        return id;
    }

    public int getCustomerId() {
        return customerId;
    }

    public String getStatus() {
        return status;
    }

    public BigDecimal getOrderTotal() {
        return orderTotal;
    }
}
