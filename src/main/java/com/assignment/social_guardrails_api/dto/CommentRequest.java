package com.assignment.social_guardrails_api.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
public class CommentRequest {

    @NotBlank @Size(max=10000)
    private String content;

    @NotNull(message="AuthorId is required")
    @Positive
    private Long authorId;

    @Positive
    private Long parentCommentId;
}
