package com.assignment.social_guardrails_api.exception;

public class BotCommentLimitException extends RuntimeException {
    public enum Reason { POST_QUOTA, COOLDOWN, ACTIVITY }
    private final Reason reason;
    private final long retryAfterSeconds;

    public BotCommentLimitException(Reason reason, long retryAfterSeconds) {
        super(reason.name());
        this.reason=reason;
        this.retryAfterSeconds=retryAfterSeconds;
    }

    public Reason getReason() { return reason; }
    public long getRetryAfterSeconds() { return retryAfterSeconds; }
}
