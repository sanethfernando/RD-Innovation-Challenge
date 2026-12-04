package com.codenova.backend.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/** A one-time password reset token, stored as a SHA-256 hash. */
@Entity
@Table(name = "password_resets")
public class PasswordReset {

    @Id
    @Column(length = 64)
    private String tokenHash;

    @Column(nullable = false, length = 32)
    private String userId;

    @Column(nullable = false)
    private Instant expiresAt;

    private boolean used;

    protected PasswordReset() {
    }

    public PasswordReset(String tokenHash, String userId, Instant expiresAt) {
        this.tokenHash = tokenHash;
        this.userId = userId;
        this.expiresAt = expiresAt;
    }

    public String getTokenHash() { return tokenHash; }
    public String getUserId() { return userId; }
    public Instant getExpiresAt() { return expiresAt; }
    public boolean isUsed() { return used; }
    public void markUsed() { this.used = true; }
}
