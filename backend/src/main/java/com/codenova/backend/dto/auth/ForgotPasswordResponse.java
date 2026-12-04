package com.codenova.backend.dto.auth;

/**
 * The message is the same whether or not the email is registered. {@code resetToken} is filled only when
 * {@code auth.expose-reset-token} is on (local demo without an email server); otherwise it is null.
 */
public record ForgotPasswordResponse(String message, String resetToken) {
}
