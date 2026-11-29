package com.example.crudspring.models;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDateTime;

/**
 * Persists the latest ML + AI insight result for each job so that
 * GET /api/jobs/{name} can return instantly without calling the LLM.
 * Written by the background monitor (every 2 min); never written from
 * the HTTP request path.
 */
@Entity
@Table(name = "job_insight_cache")
public class JobInsightCache {

    @Id
    @Column(name = "job_name", nullable = false)
    private String jobName;

    @Column(name = "insight", length = 2000)
    private String insight;

    @Column(name = "anomaly")
    private Boolean anomaly = false;

    @Column(name = "risk_level", length = 20)
    private String riskLevel = "LOW";

    @Column(name = "failure_probability")
    private Double failureProbability = 0.0;

    @Column(name = "flakiness_score")
    private Double flakinessScore = 0.0;

    @Column(name = "flaky")
    private Boolean flaky = false;

    @Column(name = "health_score")
    private Integer healthScore = 50;

    @Column(name = "consecutive_failures")
    private Integer consecutiveFailures = 0;

    @Column(name = "sla_breach")
    private Boolean slaBreach = false;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    /** Non-null while the job is snoozed; null means not snoozed. */
    @Column(name = "snoozed_until")
    private LocalDateTime snoozedUntil;

    public JobInsightCache() {}

    public JobInsightCache(String jobName) {
        this.jobName = jobName;
        this.updatedAt = LocalDateTime.now();
    }

    // ── getters / setters ────────────────────────────────────────────────────

    public String getJobName()                    { return jobName; }
    public void   setJobName(String v)            { this.jobName = v; }

    public String getInsight()                    { return insight; }
    public void   setInsight(String v)            { this.insight = v; }

    public Boolean getAnomaly()                   { return anomaly; }
    public void    setAnomaly(Boolean v)          { this.anomaly = v; }

    public String getRiskLevel()                  { return riskLevel; }
    public void   setRiskLevel(String v)          { this.riskLevel = v; }

    public Double getFailureProbability()         { return failureProbability; }
    public void   setFailureProbability(Double v) { this.failureProbability = v; }

    public Double getFlakinessScore()             { return flakinessScore; }
    public void   setFlakinessScore(Double v)     { this.flakinessScore = v; }

    public Boolean getFlaky()                     { return flaky; }
    public void    setFlaky(Boolean v)            { this.flaky = v; }

    public Integer getHealthScore()               { return healthScore; }
    public void    setHealthScore(Integer v)      { this.healthScore = v; }

    public Integer getConsecutiveFailures()       { return consecutiveFailures; }
    public void    setConsecutiveFailures(Integer v) { this.consecutiveFailures = v; }

    public Boolean getSlaBreach()                 { return slaBreach; }
    public void    setSlaBreach(Boolean v)        { this.slaBreach = v; }

    public LocalDateTime getUpdatedAt()           { return updatedAt; }
    public void          setUpdatedAt(LocalDateTime v) { this.updatedAt = v; }

    public LocalDateTime getSnoozedUntil()        { return snoozedUntil; }
    public void          setSnoozedUntil(LocalDateTime v) { this.snoozedUntil = v; }

    public boolean isSnoozed() {
        return snoozedUntil != null && snoozedUntil.isAfter(LocalDateTime.now());
    }
}
