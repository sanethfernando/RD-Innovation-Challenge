package com.codenova.backend.dto.auth;

import com.codenova.backend.entity.UserRole;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record RegisterRequest(@NotBlank @Size(max = 80) String name,
                              @NotBlank @Email @Size(max = 254) String email,
                              @NotBlank @Size(min = 8, max = 100, message = "must be 8 to 100 characters") String password,
                              UserRole role) {

    public RegisterRequest {
        role = role == null ? UserRole.APPLICANT : role;
    }

    public RegisterRequest(String name, String email, String password) {
        this(name, email, password, null);
    }
}
