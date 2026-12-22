package com.assignment.social_guardrails_api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class UserRequest {
    
    @NotBlank(message="Username can't be blank")
    @Size(max=100)
    private String username;
    
    private boolean isPremium;

}
