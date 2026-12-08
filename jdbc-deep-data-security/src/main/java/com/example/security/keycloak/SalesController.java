package com.example.security.keycloak;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
class SalesController {

    private final SalesQueries sales;

    SalesController(SalesQueries sales) {
        this.sales = sales;
    }

    @GetMapping("/customers")
    List<Customer> customers() {
        return sales.findCustomers();
    }

    @GetMapping("/orders")
    List<SalesOrder> orders() {
        return sales.findOrders();
    }
}
