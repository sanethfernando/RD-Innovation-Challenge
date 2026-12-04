package com.codenova.backend.dto.auth;

import com.codenova.backend.entity.UserRole;

public record AuthUser(String id, String email, String name, UserRole role) {
}
