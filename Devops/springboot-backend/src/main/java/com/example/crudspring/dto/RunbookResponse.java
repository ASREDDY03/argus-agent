package com.example.crudspring.dto;

import java.time.LocalDateTime;

public record RunbookResponse(
    Long          id,
    String        jobName,
    String        content,
    Integer       healthScore,
    Integer       consecutiveFailures,
    String        riskLevel,
    LocalDateTime generatedAt
) {
    public static RunbookResponse from(com.example.crudspring.models.Runbook r) {
        return new RunbookResponse(
            r.getId(), r.getJobName(), r.getContent(),
            r.getHealthScore(), r.getConsecutiveFailures(),
            r.getRiskLevel(), r.getGeneratedAt()
        );
    }
}
