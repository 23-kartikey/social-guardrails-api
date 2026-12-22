package com.assignment.social_guardrails_api.dto;

public class CommentResponse {
    private final Long id;
    private final Long authorId;
    private final String content;
    public CommentResponse(Long id,Long authorId,String content) {
        this.id=id; this.authorId=authorId; this.content=content;
    }
    public Long getId() { return id; }
    public Long getAuthorId() { return authorId; }
    // Keep the original misspelled response field for existing clients.
    public Long getAuhtorId() { return authorId; }
    public String getContent() { return content; }
}
