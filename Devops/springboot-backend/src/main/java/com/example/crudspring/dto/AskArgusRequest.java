package com.example.crudspring.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record AskArgusRequest(
    @NotBlank(message = "question must not be blank")
    @Size(max = 500, message = "question must be under 500 characters")
    String question
) {}
