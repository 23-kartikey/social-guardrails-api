package com.assignment.social_guardrails_api.entity;

import java.time.Instant;
import java.util.UUID;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name="notification_outbox")
public class NotificationOutboxEvent {
    public enum Status { PENDING, PROCESSING, PUBLISHED, DEAD }
    @Id private UUID id;
    @Column(name="comment_id",nullable=false,unique=true) private Long commentId;
    @Column(name="user_id",nullable=false) private Long userId;
    @Column(nullable=false,columnDefinition="text") private String message;
    @Enumerated(EnumType.STRING) @Column(nullable=false) private Status status;
    @Column(nullable=false) private int attempts;
    @Column(name="next_attempt_at",nullable=false) private Instant nextAttemptAt;
    @Column(name="lock_token") private UUID lockToken;
    @Column(name="locked_until") private Instant lockedUntil;
    @Column(name="last_error") private String lastError;
    @Column(name="created_at",nullable=false) private Instant createdAt;
    @Column(name="processed_at") private Instant processedAt;

    protected NotificationOutboxEvent() { }
    public NotificationOutboxEvent(Long commentId,Long userId,String message) {
        this.id=UUID.randomUUID(); this.commentId=commentId; this.userId=userId;
        this.message=message; this.status=Status.PENDING; this.nextAttemptAt=Instant.now();
        this.createdAt=Instant.now();
    }
    public UUID getId() { return id; }
}
