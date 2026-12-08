package com.example.security.keycloak;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.Immutable;

@Entity
@Immutable
@Table(name = "customers", schema = "sales")
public class Customer {

    @Id
    private int id;
    private String name;
    private String email;
    private String city;
    private String country;

    protected Customer() {
    }

    public Customer(int id, String name, String email, String city, String country) {
        this.id = id;
        this.name = name;
        this.email = email;
        this.city = city;
        this.country = country;
    }

    public int getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public String getEmail() {
        return email;
    }

    public String getCity() {
        return city;
    }

    public String getCountry() {
        return country;
    }
}
