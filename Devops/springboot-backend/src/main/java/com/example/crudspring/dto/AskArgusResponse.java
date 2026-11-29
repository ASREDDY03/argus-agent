package com.example.crudspring.dto;

public record AskArgusResponse(
    String answer,
    int    contextJobCount,
    String timestamp
) {}
