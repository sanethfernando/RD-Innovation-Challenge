package com.codenova.backend.auth;

import com.codenova.backend.common.Ids;
import com.codenova.backend.dto.auth.AuthResponse;
import com.codenova.backend.dto.auth.AuthUser;
import com.codenova.backend.dto.auth.ForgotPasswordResponse;
import com.codenova.backend.dto.auth.LoginRequest;
import com.codenova.backend.dto.auth.RegisterRequest;
import com.codenova.backend.dto.auth.ResetPasswordRequest;
import com.codenova.backend.entity.AuthSession;
import com.codenova.backend.entity.PasswordReset;
import com.codenova.backend.entity.UserAccount;
import com.codenova.backend.entity.UserRole;
import com.codenova.backend.error.ApiException;
import com.codenova.backend.error.ErrorCode;
import com.codenova.backend.repository.AuthSessionRepository;
import com.codenova.backend.repository.PasswordResetRepository;
import com.codenova.backend.repository.UserAccountRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;

/**
 * Registration, login with opaque bearer tokens, and password reset. Logging in is optional: every analysis and
 * evaluation endpoint also works for guests.
 */
@Service
public class AuthService {

    static final Duration SESSION_LIFETIME = Duration.ofDays(7);
    static final Duration RESET_LIFETIME = Duration.ofMinutes(30);
    private static final String BEARER = "Bearer ";
    private static final String FORGOT_MESSAGE = "If an account exists for that email, a reset link has been created.";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final UserAccountRepository users;
    private final AuthSessionRepository sessions;
    private final PasswordResetRepository resets;
    private final PasswordHasher hasher;
    private final Clock clock;
    private final boolean exposeResetToken;
    /** Checked when the email is unknown, so a wrong email takes as long as a wrong password. */
    private final String dummyHash;

    public AuthService(UserAccountRepository users, AuthSessionRepository sessions, PasswordResetRepository resets,
                       PasswordHasher hasher, Clock clock,
                       @Value("${auth.expose-reset-token:false}") boolean exposeResetToken) {
        this.users = users;
        this.sessions = sessions;
        this.resets = resets;
        this.hasher = hasher;
        this.clock = clock;
        this.exposeResetToken = exposeResetToken;
        this.dummyHash = hasher.hash("not-a-real-password");
    }

    public AuthResponse register(RegisterRequest request) {
        String email = normalize(request.email());
        if (users.existsByEmail(email)) {
            throw new ApiException(ErrorCode.EMAIL_TAKEN, "An account with this email already exists.");
        }
        UserAccount user = users.save(new UserAccount(Ids.newId("usr"), email, request.name().strip(),
                hasher.hash(request.password()), clock.instant(), request.role()));
        return startSession(user);
    }

    public AuthResponse login(LoginRequest request) {
        Optional<UserAccount> user = users.findByEmail(normalize(request.email()));
        boolean valid = hasher.verify(request.password(), user.map(UserAccount::getPasswordHash).orElse(dummyHash));
        if (user.isEmpty() || !valid) {
            throw unauthorized("Email or password is incorrect.");
        }
        return startSession(user.get());
    }

    public void logout(String authorization) {
        token(authorization).map(AuthService::sha256).ifPresent(sessions::deleteById);
    }

    /** The logged-in user, or empty for guests and for unknown or expired tokens. */
    public Optional<AuthUser> currentUser(String authorization) {
        Optional<AuthSession> session = token(authorization).map(AuthService::sha256).flatMap(sessions::findById);
        if (session.isEmpty()) {
            return Optional.empty();
        }
        if (!session.get().getExpiresAt().isAfter(clock.instant())) {
            sessions.delete(session.get());
            return Optional.empty();
        }
        return users.findById(session.get().getUserId()).map(AuthService::view);
    }

    public AuthUser requireUser(String authorization) {
        return currentUser(authorization).orElseThrow(() -> unauthorized("Please log in."));
    }

    /** Guests pass; a logged-in user may only use the workspace of their own role. */
    public void requireRole(String authorization, UserRole role) {
        if (currentUser(authorization).filter(user -> user.role() != role).isPresent()) {
            throw new ApiException(ErrorCode.FORBIDDEN, "Your account does not have access to this workspace.");
        }
    }

    public ForgotPasswordResponse forgotPassword(String email) {
        Optional<UserAccount> user = users.findByEmail(normalize(email));
        if (user.isEmpty()) {
            return new ForgotPasswordResponse(FORGOT_MESSAGE, null);
        }
        String token = newToken();
        resets.save(new PasswordReset(sha256(token), user.get().getId(), clock.instant().plus(RESET_LIFETIME)));
        return new ForgotPasswordResponse(FORGOT_MESSAGE, exposeResetToken ? token : null);
    }

    /** Sets the new password and signs the user out everywhere. */
    @Transactional
    public void resetPassword(ResetPasswordRequest request) {
        PasswordReset reset = resets.findById(sha256(request.token()))
                .filter(r -> !r.isUsed() && r.getExpiresAt().isAfter(clock.instant()))
                .orElseThrow(() -> ApiException.validation("This reset link is invalid or has expired."));
        UserAccount user = users.findById(reset.getUserId())
                .orElseThrow(() -> ApiException.validation("This reset link is invalid or has expired."));
        user.setPasswordHash(hasher.hash(request.password()));
        users.save(user);
        reset.markUsed();
        resets.save(reset);
        sessions.deleteByUserId(user.getId());
    }

    private AuthResponse startSession(UserAccount user) {
        String token = newToken();
        sessions.save(new AuthSession(sha256(token), user.getId(), clock.instant().plus(SESSION_LIFETIME)));
        return new AuthResponse(token, view(user));
    }

    private static AuthUser view(UserAccount user) {
        return new AuthUser(user.getId(), user.getEmail(), user.getName(), user.getRole());
    }

    private static Optional<String> token(String authorization) {
        if (authorization == null || !authorization.startsWith(BEARER)) {
            return Optional.empty();
        }
        String token = authorization.substring(BEARER.length()).strip();
        return token.isEmpty() ? Optional.empty() : Optional.of(token);
    }

    private static String normalize(String email) {
        return email.strip().toLowerCase(Locale.ROOT);
    }

    private static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ApiException unauthorized(String message) {
        return new ApiException(ErrorCode.UNAUTHORIZED, message);
    }
}
