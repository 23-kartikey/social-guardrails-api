package com.assignment.social_guardrails_api.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class PostRequest {
    
    @NotNull(message="AuthorId can't be empty")
    @Positive
    private Long authorId;
    @NotBlank @Size(max=10000)
    private String content;

}
