package com.example.crudspring.dto;

import java.util.List;

/**
 * Cross-build stage analytics for one Jenkins pipeline job.
 * Aggregated from the stage_history table — no Jenkins calls needed.
 */
public record StageAnalyticsResponse(
    String          jobName,
    int             buildsAnalyzed,
    List<StageStats> stages,
    String          bottleneckStage,   // name of the slowest stage by avg duration
    String          failureHotspot     // name of the stage with highest failure rate
) {
    public record StageStats(
        String       stageName,
        double       avgDurationSeconds,
        long         maxDurationSeconds,
        int          totalRuns,
        int          failureCount,
        double       failureRate,        // 0.0–1.0
        double       pctOfPipeline,      // % of avg total pipeline time
        List<Long>   durationHistory     // last 20 durations (oldest→newest) for sparkline
    ) {}
}
