package com.codenova.backend.error;

/** Error codes and HTTP statuses from docs/BACKEND.md §5. */
public enum ErrorCode {
    VALIDATION_ERROR(400),
    NOT_FOUND(404),
    UNAUTHORIZED(401),
    FORBIDDEN(403),
    DOCUMENT_IN_USE(409),
    EMAIL_TAKEN(409),
    FILE_TOO_LARGE(413),
    INVALID_FILE(415),
    EMPTY_TEXT(422),
    PARSE_FAILED(422),
    INTERNAL(500);

    private final int status;

    ErrorCode(int status) {
        this.status = status;
    }

    public int status() {
        return status;
    }
}
