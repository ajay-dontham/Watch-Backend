package com.watchparty.backend.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record LoginRequest(

        @NotBlank(message = "Email is required")
        @Email(message = "Please provide a valid email")
        String email,

        @NotBlank(message = "Password is required")
        @Size(min = 8, max = 72)
        String password
) {

    // Keep the password out of logs
    @Override
    public String toString() {
        return "LoginRequest[email=" + email + ", password=****]";
    }
}
