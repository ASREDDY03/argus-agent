package com.example.crudspring.models;

import jakarta.persistence.*;
import java.time.LocalDateTime;

/**
 * Persists a Claude-generated on-call runbook for a Jenkins job.
 * Generated on demand via POST /api/jobs/{name}/runbook/generate.
 * One entry per generation; latest is served by GET /api/jobs/{name}/runbook.
 */
@Entity
@Table(name = "runbook",
       indexes = { @Index(name = "idx_runbook_job_generated", columnList = "job_name, generated_at DESC") })
public class Runbook {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "job_name", nullable = false, length = 255)
    private String jobName;

    /** Full markdown runbook text as returned by Claude. */
    @Column(name = "content", nullable = false, length = 8000)
    private String content;

    /** Health score at the time of generation (for context). */
    @Column(name = "health_score")
    private Integer healthScore;

    /** Consecutive failure count at the time of generation. */
    @Column(name = "consecutive_failures")
    private Integer consecutiveFailures;

    @Column(name = "risk_level", length = 20)
    private String riskLevel;

    @Column(name = "generated_at", nullable = false)
    private LocalDateTime generatedAt;

    public Runbook() {}

    public Runbook(String jobName, String content, Integer healthScore,
                   Integer consecutiveFailures, String riskLevel, LocalDateTime generatedAt) {
        this.jobName             = jobName;
        this.content             = content;
        this.healthScore         = healthScore;
        this.consecutiveFailures = consecutiveFailures;
        this.riskLevel           = riskLevel;
        this.generatedAt         = generatedAt;
    }

    public Long          getId()                   { return id; }
    public String        getJobName()              { return jobName; }
    public String        getContent()              { return content; }
    public Integer       getHealthScore()          { return healthScore; }
    public Integer       getConsecutiveFailures()  { return consecutiveFailures; }
    public String        getRiskLevel()            { return riskLevel; }
    public LocalDateTime getGeneratedAt()          { return generatedAt; }
}
