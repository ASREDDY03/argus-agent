package com.example.crudspring.models;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDateTime;

/**
 * Records a point-in-time fleet health reading every ~30 minutes.
 * Written by the background monitor (JenkinsPoller → JenkinsService.monitorAllJobs).
 * Used to draw the fleet health trend chart in the DORA Metrics tab.
 */
@Entity
@Table(name = "fleet_health_snapshot")
public class FleetHealthSnapshot {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "recorded_at", nullable = false)
    private LocalDateTime recordedAt;

    @Column(name = "avg_health_score", nullable = false)
    private double avgHealthScore;

    @Column(name = "job_count", nullable = false)
    private int jobCount;

    @Column(name = "anomaly_count", nullable = false)
    private int anomalyCount;

    public FleetHealthSnapshot() {}

    public FleetHealthSnapshot(LocalDateTime recordedAt, double avgHealthScore,
                                int jobCount, int anomalyCount) {
        this.recordedAt      = recordedAt;
        this.avgHealthScore  = avgHealthScore;
        this.jobCount        = jobCount;
        this.anomalyCount    = anomalyCount;
    }

    public Long          getId()             { return id; }
    public LocalDateTime getRecordedAt()     { return recordedAt; }
    public double        getAvgHealthScore() { return avgHealthScore; }
    public int           getJobCount()       { return jobCount; }
    public int           getAnomalyCount()   { return anomalyCount; }
}
