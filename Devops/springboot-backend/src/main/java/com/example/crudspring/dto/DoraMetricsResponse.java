package com.example.crudspring.dto;

import java.util.List;

/**
 * DORA (DevOps Research and Assessment) metrics computed from build history.
 * All four key metrics are approximated from Jenkins build records:
 *   - Deployment Frequency: successful builds per day (30-day window)
 *   - Lead Time:            average duration of successful builds (build-time proxy)
 *   - MTTR:                 average time from first FAILURE to next SUCCESS
 *   - Change Failure Rate:  percentage of builds that resulted in FAILURE
 */
public record DoraMetricsResponse(
    List<JobDoraMetrics> perJobMetrics,
    double fleetDeployFreqPerDay,
    double fleetMttrHours,
    double fleetChangeFailureRate,
    double fleetLeadTimeMinutes,
    int    totalDeployments,
    int    totalFailures,
    String windowDays
) {
    public record JobDoraMetrics(
        String jobName,
        double deployFreqPerDay,
        double mttrHours,
        double changeFailureRate,
        double leadTimeMinutes,
        int    totalBuilds,
        int    successCount,
        int    failureCount,
        String deployPerf,    // Elite / High / Medium / Low
        String mttrPerf,
        String cfrPerf
    ) {}
}
