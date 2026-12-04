package com.codenova.backend.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/** A registered user. Only a salted PBKDF2 hash of the password is stored. */
@Entity
@Table(name = "users")
public class UserAccount {

    @Id
    @Column(length = 32)
    private String id;

    @Column(nullable = false, unique = true, length = 254)
    private String email;

    @Column(nullable = false, length = 80)
    private String name;

    @Column(nullable = false, length = 200)
    private String passwordHash;

    @Column(nullable = false)
    private Instant createdAt;

    /** Nullable so accounts created before roles existed still load; they count as applicants. */
    @Enumerated(EnumType.STRING)
    @Column(length = 16)
    private UserRole role;

    protected UserAccount() {
    }

    public UserAccount(String id, String email, String name, String passwordHash, Instant createdAt,
                       UserRole role) {
        this.id = id;
        this.email = email;
        this.name = name;
        this.passwordHash = passwordHash;
        this.createdAt = createdAt;
        this.role = role;
    }

    public String getId() { return id; }
    public String getEmail() { return email; }
    public String getName() { return name; }
    public String getPasswordHash() { return passwordHash; }
    public void setPasswordHash(String passwordHash) { this.passwordHash = passwordHash; }
    public Instant getCreatedAt() { return createdAt; }
    public UserRole getRole() { return role == null ? UserRole.APPLICANT : role; }
}
