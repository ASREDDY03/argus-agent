package com.example.crudspring.models;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.LocalDateTime;

/**
 * Persists per-stage duration and status for each pipeline build.
 * Populated as a side-effect of GET /api/jobs/{name}/stages so analytics
 * accumulate naturally over time without an extra poll cycle.
 */
@Entity
@Table(
    name = "stage_history",
    uniqueConstraints = @UniqueConstraint(columnNames = {"job_name", "build_number", "stage_name"})
)
public class StageRecord {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "job_name",     nullable = false)
    private String jobName;

    @Column(name = "build_number", nullable = false)
    private Integer buildNumber;

    @Column(name = "stage_name",   nullable = false)
    private String stageName;

    @Column(name = "duration_seconds", nullable = false)
    private Long durationSeconds;

    @Column(name = "status", nullable = false, length = 20)
    private String status;

    @Column(name = "recorded_at", nullable = false)
    private LocalDateTime recordedAt;

    public StageRecord() {}

    public StageRecord(String jobName, Integer buildNumber, String stageName,
                       Long durationSeconds, String status, LocalDateTime recordedAt) {
        this.jobName         = jobName;
        this.buildNumber     = buildNumber;
        this.stageName       = stageName;
        this.durationSeconds = durationSeconds;
        this.status          = status;
        this.recordedAt      = recordedAt;
    }

    public Long    getId()              { return id; }
    public String  getJobName()         { return jobName; }
    public Integer getBuildNumber()     { return buildNumber; }
    public String  getStageName()       { return stageName; }
    public Long    getDurationSeconds() { return durationSeconds; }
    public String  getStatus()          { return status; }
    public LocalDateTime getRecordedAt(){ return recordedAt; }
}
