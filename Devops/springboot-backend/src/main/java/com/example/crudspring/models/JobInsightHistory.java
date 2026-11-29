package com.example.crudspring.models;

import jakarta.persistence.*;
import java.time.LocalDateTime;

/**
 * Rolling history of AI insight snapshots per job (kept to last 10 entries).
 * Written by the background monitor each time it analyses a job.
 */
@Entity
@Table(name = "job_insight_history",
       indexes = { @Index(name = "idx_jih_job_recorded", columnList = "job_name, recorded_at DESC") })
public class JobInsightHistory {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "job_name", nullable = false, length = 255)
    private String jobName;

    @Column(name = "insight", length = 2000)
    private String insight;

    @Column(name = "anomaly")
    private Boolean anomaly = false;

    @Column(name = "risk_level", length = 20)
    private String riskLevel = "LOW";

    @Column(name = "failure_probability")
    private Double failureProbability = 0.0;

    @Column(name = "health_score")
    private Integer healthScore = 50;

    @Column(name = "recorded_at", nullable = false)
    private LocalDateTime recordedAt;

    public JobInsightHistory() {}

    public JobInsightHistory(String jobName, String insight, Boolean anomaly,
                              String riskLevel, Double failureProbability,
                              Integer healthScore, LocalDateTime recordedAt) {
        this.jobName          = jobName;
        this.insight          = insight;
        this.anomaly          = anomaly;
        this.riskLevel        = riskLevel;
        this.failureProbability = failureProbability;
        this.healthScore      = healthScore;
        this.recordedAt       = recordedAt;
    }

    public Long getId()                      { return id; }
    public String getJobName()               { return jobName; }
    public String getInsight()               { return insight; }
    public Boolean getAnomaly()              { return anomaly; }
    public String getRiskLevel()             { return riskLevel; }
    public Double getFailureProbability()    { return failureProbability; }
    public Integer getHealthScore()          { return healthScore; }
    public LocalDateTime getRecordedAt()     { return recordedAt; }
}
