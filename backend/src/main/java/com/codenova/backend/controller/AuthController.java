package com.codenova.backend.controller;

import com.codenova.backend.auth.AuthService;
import com.codenova.backend.auth.HistoryService;
import com.codenova.backend.dto.auth.AuthResponse;
import com.codenova.backend.dto.auth.AuthUser;
import com.codenova.backend.dto.auth.ForgotPasswordRequest;
import com.codenova.backend.dto.auth.ForgotPasswordResponse;
import com.codenova.backend.dto.auth.HistoryEntry;
import com.codenova.backend.dto.auth.LoginRequest;
import com.codenova.backend.dto.auth.RegisterRequest;
import com.codenova.backend.dto.auth.ResetPasswordRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Optional accounts. Guests can use every other endpoint without logging in. */
@RestController
@RequestMapping("/api")
public class AuthController {

    private final AuthService auth;
    private final HistoryService history;

    public AuthController(AuthService auth, HistoryService history) {
        this.auth = auth;
        this.history = history;
    }

    @PostMapping("/auth/register")
    public ResponseEntity<AuthResponse> register(@Valid @RequestBody RegisterRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(auth.register(request));
    }

    @PostMapping("/auth/login")
    public AuthResponse login(@Valid @RequestBody LoginRequest request) {
        return auth.login(request);
    }

    @PostMapping("/auth/logout")
    public ResponseEntity<Void> logout(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        auth.logout(authorization);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/auth/me")
    public AuthUser me(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        return auth.requireUser(authorization);
    }

    @PostMapping("/auth/forgot-password")
    public ForgotPasswordResponse forgotPassword(@Valid @RequestBody ForgotPasswordRequest request) {
        return auth.forgotPassword(request.email());
    }

    @PostMapping("/auth/reset-password")
    public ResponseEntity<Void> resetPassword(@Valid @RequestBody ResetPasswordRequest request) {
        auth.resetPassword(request);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/me/history")
    public List<HistoryEntry> history(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        return history.list(auth.requireUser(authorization));
    }
}
