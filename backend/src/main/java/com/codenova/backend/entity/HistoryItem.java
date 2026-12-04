package com.codenova.backend.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/** An analysis or evaluation created by a logged-in user. Guests have no history. */
@Entity
@Table(name = "history_items")
public class HistoryItem {

    @Id
    @Column(length = 32)
    private String id;

    @Column(nullable = false, length = 32)
    private String userId;

    /** "analysis" or "evaluation". */
    @Column(nullable = false, length = 16)
    private String kind;

    @Column(nullable = false, length = 32)
    private String itemId;

    @Column(nullable = false, length = 300)
    private String title;

    @Column(nullable = false, length = 300)
    private String detail;

    private int score;

    @Column(nullable = false)
    private Instant createdAt;

    protected HistoryItem() {
    }

    public HistoryItem(String id, String userId, String kind, String itemId, String title, String detail, int score,
                       Instant createdAt) {
        this.id = id;
        this.userId = userId;
        this.kind = kind;
        this.itemId = itemId;
        this.title = title;
        this.detail = detail;
        this.score = score;
        this.createdAt = createdAt;
    }

    public String getId() { return id; }
    public String getUserId() { return userId; }
    public String getKind() { return kind; }
    public String getItemId() { return itemId; }
    public String getTitle() { return title; }
    public String getDetail() { return detail; }
    public int getScore() { return score; }
    public Instant getCreatedAt() { return createdAt; }
}
