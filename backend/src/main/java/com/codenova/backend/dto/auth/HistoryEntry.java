package com.codenova.backend.dto.auth;

/** One past analysis or evaluation of the logged-in user. {@code kind} is "analysis" or "evaluation". */
public record HistoryEntry(String kind, String id, String title, String detail, int score, String createdAt) {
}
