package com.codenova.backend.dto.auth;

/** Returned by register and login. Send the token as {@code Authorization: Bearer <token>}. */
public record AuthResponse(String token, AuthUser user) {
}
