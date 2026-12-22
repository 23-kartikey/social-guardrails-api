package com.assignment.social_guardrails_api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class BotRequest {
    
    @NotBlank(message="Name cannot be blank")
    @Size(max=100)
    private String name;

    @Size(max=255)
    private String personaDescription;

}
