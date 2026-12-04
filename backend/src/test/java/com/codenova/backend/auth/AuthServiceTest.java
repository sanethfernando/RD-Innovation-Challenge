package com.codenova.backend.auth;

import com.codenova.backend.entity.UserRole;
import com.codenova.backend.dto.auth.AuthResponse;
import com.codenova.backend.dto.auth.ForgotPasswordResponse;
import com.codenova.backend.dto.auth.LoginRequest;
import com.codenova.backend.dto.auth.RegisterRequest;
import com.codenova.backend.dto.auth.ResetPasswordRequest;
import com.codenova.backend.entity.AuthSession;
import com.codenova.backend.entity.PasswordReset;
import com.codenova.backend.entity.UserAccount;
import com.codenova.backend.error.ApiException;
import com.codenova.backend.error.ErrorCode;
import com.codenova.backend.repository.AuthSessionRepository;
import com.codenova.backend.repository.PasswordResetRepository;
import com.codenova.backend.repository.UserAccountRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AuthServiceTest {

    static final Instant NOW = Instant.parse("2026-12-04T10:00:00Z");

    UserAccountRepository users = mock(UserAccountRepository.class);
    AuthSessionRepository sessions = mock(AuthSessionRepository.class);
    PasswordResetRepository resets = mock(PasswordResetRepository.class);
    PasswordHasher hasher = new PasswordHasher();
    Map<String, UserAccount> byEmail = new HashMap<>();
    Map<String, AuthSession> sessionStore = new HashMap<>();
    AuthService service;

    @BeforeEach
    void setUp() {
        service = service(true, Clock.fixed(NOW, ZoneOffset.UTC));
        when(users.save(any())).thenAnswer(i -> {
            UserAccount u = i.getArgument(0);
            byEmail.put(u.getEmail(), u);
            return u;
        });
        when(users.existsByEmail(anyString())).thenAnswer(i -> byEmail.containsKey(i.<String>getArgument(0)));
        when(users.findByEmail(anyString())).thenAnswer(i -> Optional.ofNullable(byEmail.get(i.<String>getArgument(0))));
        when(users.findById(anyString())).thenAnswer(i -> byEmail.values().stream()
                .filter(u -> u.getId().equals(i.getArgument(0))).findFirst());
        when(sessions.save(any())).thenAnswer(i -> {
            AuthSession s = i.getArgument(0);
            sessionStore.put(s.getTokenHash(), s);
            return s;
        });
        when(sessions.findById(anyString())).thenAnswer(i -> Optional.ofNullable(sessionStore.get(i.<String>getArgument(0))));
    }

    AuthService service(boolean expose, Clock clock) {
        return new AuthService(users, sessions, resets, hasher, clock, expose);
    }

    AuthResponse register() {
        return service.register(new RegisterRequest(" Ada ", "Ada@Example.com", "correct-horse"));
    }

    @Test
    void registerStoresAHashNotThePassword() {
        AuthResponse r = register();

        assertThat(r.token()).isNotBlank();
        assertThat(r.user().email()).isEqualTo("ada@example.com");
        assertThat(r.user().name()).isEqualTo("Ada");
        UserAccount stored = byEmail.get("ada@example.com");
        assertThat(stored.getPasswordHash()).startsWith("pbkdf2$").doesNotContain("correct-horse");
        assertThat(sessionStore).doesNotContainKey(r.token());
    }

    @Test
    void duplicateEmailIsRejected() {
        register();

        assertThatThrownBy(() -> service.register(new RegisterRequest("B", "ada@example.com", "another-pass")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.EMAIL_TAKEN));
    }

    @Test
    void loginChecksThePassword() {
        register();

        assertThat(service.login(new LoginRequest("ADA@example.com", "correct-horse")).user().name()).isEqualTo("Ada");
        for (LoginRequest bad : new LoginRequest[]{new LoginRequest("ada@example.com", "wrong-pass"),
                new LoginRequest("nobody@example.com", "correct-horse")}) {
            assertThatThrownBy(() -> service.login(bad)).isInstanceOfSatisfying(ApiException.class,
                    e -> assertThat(e.code()).isEqualTo(ErrorCode.UNAUTHORIZED));
        }
    }

    @Test
    void tokenIdentifiesTheUserUntilItExpires() {
        String token = register().token();

        assertThat(service.currentUser("Bearer " + token)).map(u -> u.email()).contains("ada@example.com");
        assertThat(service.currentUser(null)).isEmpty();
        assertThat(service.currentUser("Bearer wrong")).isEmpty();
        assertThat(service.currentUser(token)).isEmpty();

        AuthService later = service(true, Clock.fixed(NOW.plus(AuthService.SESSION_LIFETIME), ZoneOffset.UTC));
        assertThat(later.currentUser("Bearer " + token)).isEmpty();
        assertThatThrownBy(() -> later.requireUser("Bearer " + token)).isInstanceOf(ApiException.class);
    }

    @Test
    void forgotPasswordDoesNotRevealWhetherTheEmailExists() {
        register();

        ForgotPasswordResponse known = service.forgotPassword("ada@example.com");
        ForgotPasswordResponse unknown = service.forgotPassword("nobody@example.com");

        assertThat(known.message()).isEqualTo(unknown.message());
        assertThat(known.resetToken()).isNotBlank();
        assertThat(unknown.resetToken()).isNull();
        assertThat(service(false, Clock.systemUTC()).forgotPassword("ada@example.com").resetToken()).isNull();
    }

    @Test
    void resetPasswordChangesItOnceAndSignsOutEverywhere() {
        register();
        ArgumentCaptor<PasswordReset> saved = ArgumentCaptor.forClass(PasswordReset.class);
        String token = service.forgotPassword("ada@example.com").resetToken();
        verify(resets).save(saved.capture());
        when(resets.findById(saved.getValue().getTokenHash())).thenReturn(Optional.of(saved.getValue()));

        service.resetPassword(new ResetPasswordRequest(token, "new-password-1"));

        assertThat(service.login(new LoginRequest("ada@example.com", "new-password-1"))).isNotNull();
        verify(sessions).deleteByUserId(byEmail.get("ada@example.com").getId());
        assertThatThrownBy(() -> service.resetPassword(new ResetPasswordRequest(token, "again-password")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_ERROR));
    }

    @Test
    void expiredResetTokenIsRejected() {
        register();
        ArgumentCaptor<PasswordReset> saved = ArgumentCaptor.forClass(PasswordReset.class);
        String token = service.forgotPassword("ada@example.com").resetToken();
        verify(resets).save(saved.capture());
        when(resets.findById(saved.getValue().getTokenHash())).thenReturn(Optional.of(saved.getValue()));

        AuthService later = service(true, Clock.fixed(NOW.plus(AuthService.RESET_LIFETIME), ZoneOffset.UTC));
        assertThatThrownBy(() -> later.resetPassword(new ResetPasswordRequest(token, "new-password-1")))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void passwordHasherRejectsWrongAndMalformedHashes() {
        String hash = hasher.hash("secret-pass");

        assertThat(hasher.verify("secret-pass", hash)).isTrue();
        assertThat(hasher.verify("secret-pasS", hash)).isFalse();
        assertThat(hasher.hash("secret-pass")).isNotEqualTo(hash);
        assertThat(hasher.verify("x", "garbage")).isFalse();
        assertThat(hasher.verify("x", null)).isFalse();
    }

    @Test
    void aLoggedInUserMayOnlyUseTheirOwnWorkspace() {
        String bearer = "Bearer " + service.register(
                new RegisterRequest("R", "r@example.com", "correct-horse", UserRole.RECRUITER)).token();

        service.requireRole(bearer, UserRole.RECRUITER);
        service.requireRole(null, UserRole.APPLICANT);
        assertThatThrownBy(() -> service.requireRole(bearer, UserRole.APPLICANT))
                .isInstanceOf(ApiException.class);
    }
}
