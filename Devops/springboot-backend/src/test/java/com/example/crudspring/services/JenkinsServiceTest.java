package com.example.crudspring.services;

import com.example.crudspring.dto.JenkinsConfigView;
import com.example.crudspring.dto.JobInsightsResponse;
import com.example.crudspring.dto.StatusResponse;
import com.example.crudspring.models.BuildRecord;
import com.example.crudspring.models.JenkinsConfig;
import com.example.crudspring.models.JenkinsJob;
import com.example.crudspring.models.StageRecord;
import com.example.crudspring.repository.BuildRecordRepository;
import com.example.crudspring.repository.FleetHealthSnapshotRepository;
import com.example.crudspring.repository.JenkinsConfigRepository;
import com.example.crudspring.repository.JobInsightCacheRepository;
import com.example.crudspring.repository.JobInsightHistoryRepository;
import com.example.crudspring.repository.StageRecordRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Unit tests for JenkinsService.
 * Uses Mockito — no Spring context, no database, no network.
 * Covers: computeFlakiness, computeHealthScore, config masking,
 *         URL validation, ML circuit breaker, alert cooldown, CSV export.
 */
@ExtendWith(MockitoExtension.class)
class JenkinsServiceTest {

    // SimpleMeterRegistry is Micrometer's in-memory impl — Mockito cannot mock MeterRegistry on Java 25
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

    @Mock SlackAlertService             slackAlertService;
    @Mock ClaudeInsightService          claudeInsightService;
    @Mock JenkinsConfigRepository       configRepository;
    @Mock BuildRecordRepository         buildRecordRepository;
    @Mock JobInsightCacheRepository     insightCacheRepository;
    @Mock JobInsightHistoryRepository   insightHistoryRepository;
    @Mock StageRecordRepository         stageRecordRepository;
    @Mock FleetHealthSnapshotRepository fleetHealthRepository;
    @Mock RestTemplate                  mockRestTemplate;

    // Constructed manually so we can inject the real SimpleMeterRegistry
    private JenkinsService service;

    @BeforeEach
    void setUp() {
        service = new JenkinsService(meterRegistry, slackAlertService, claudeInsightService,
                configRepository, buildRecordRepository, insightCacheRepository,
                insightHistoryRepository, stageRecordRepository, fleetHealthRepository);
        // Inject @Value fields — Spring doesn't wire these in a plain unit test
        ReflectionTestUtils.setField(service, "defaultJenkinsUrl",   "http://localhost:8080");
        ReflectionTestUtils.setField(service, "defaultJobName",      "test-job");
        ReflectionTestUtils.setField(service, "defaultJenkinsUser",  "admin");
        ReflectionTestUtils.setField(service, "defaultJenkinsToken", "token1234abcd");
        ReflectionTestUtils.setField(service, "mlServiceUrl",        "http://ml-service:8000/analyze");
        // No saved config in DB → falls back to env defaults
        when(configRepository.findTopByOrderByIdDesc()).thenReturn(Optional.empty());
        service.initializeDefaults();
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /** Build a JenkinsJob list from a vararg of status strings. */
    private List<JenkinsJob> history(String... statuses) {
        return Arrays.stream(statuses)
                .map(s -> new JenkinsJob("job", s, LocalDateTime.now(), 30L))
                .collect(Collectors.toList());
    }

    private double flakiness(List<JenkinsJob> h) {
        return (double) ReflectionTestUtils.invokeMethod(service, "computeFlakiness", h);
    }

    private int healthScore(List<JenkinsJob> h, int streak, String risk) {
        return (int) ReflectionTestUtils.invokeMethod(service, "computeHealthScore", h, streak, risk);
    }

    private boolean circuitOpen() {
        return (boolean) ReflectionTestUtils.invokeMethod(service, "mlCircuitOpen");
    }

    private boolean canAlert(String job) {
        return (boolean) ReflectionTestUtils.invokeMethod(service, "canAlert", job);
    }

    // ── computeFlakiness ──────────────────────────────────────────────────────

    @Test
    void computeFlakiness_emptyList_returnsZero() {
        assertThat(flakiness(List.of())).isEqualTo(0.0);
    }

    @Test
    void computeFlakiness_twoBuilds_returnsZero() {
        // Requires ≥ 3 builds; 2 builds is below the threshold
        assertThat(flakiness(history("SUCCESS", "FAILURE"))).isEqualTo(0.0);
    }

    @Test
    void computeFlakiness_allSameStatus_returnsZero() {
        assertThat(flakiness(history("SUCCESS", "SUCCESS", "SUCCESS", "SUCCESS"))).isEqualTo(0.0);
    }

    @Test
    void computeFlakiness_fullyAlternating_returnsOne() {
        // S F S F → 3 flips / 3 pairs = 1.0
        assertThat(flakiness(history("SUCCESS", "FAILURE", "SUCCESS", "FAILURE"))).isEqualTo(1.0);
    }

    @Test
    void computeFlakiness_partialFlips_returnsRoundedFraction() {
        // S S F F S → (S→S no, S→F yes, F→F no, F→S yes) = 2 flips / 4 pairs = 0.5
        assertThat(flakiness(history("SUCCESS", "SUCCESS", "FAILURE", "FAILURE", "SUCCESS")))
                .isEqualTo(0.5);
    }

    // ── computeHealthScore ────────────────────────────────────────────────────

    @Test
    void computeHealthScore_emptyHistory_returnsFifty() {
        assertThat(healthScore(List.of(), 0, "LOW")).isEqualTo(50);
    }

    @Test
    void computeHealthScore_allSuccess_noStreak_lowRisk_returnsNinety() {
        // srPts=40, trendPts=10 (default, <10 builds), streakPts=20, riskPts=20 → 90
        assertThat(healthScore(history("SUCCESS", "SUCCESS", "SUCCESS", "SUCCESS", "SUCCESS"), 0, "LOW"))
                .isEqualTo(90);
    }

    @Test
    void computeHealthScore_streakFour_reducesStreakPoints() {
        // streak=4 → streakPts = max(0, 20 - 4*5) = 0 → total = 40+10+0+20 = 70
        assertThat(healthScore(history("SUCCESS", "SUCCESS", "SUCCESS", "SUCCESS", "SUCCESS"), 4, "LOW"))
                .isEqualTo(70);
    }

    @Test
    void computeHealthScore_highRisk_reducesRiskPoints() {
        // HIGH riskPts=0 → total = 40+10+20+0 = 70
        assertThat(healthScore(history("SUCCESS", "SUCCESS", "SUCCESS", "SUCCESS", "SUCCESS"), 0, "HIGH"))
                .isEqualTo(70);
    }

    @Test
    void computeHealthScore_improvingTrend_boostsTrendPoints() {
        // 10 builds: first 5 FAILURE, last 5 SUCCESS → improving
        // srPts=20, trendPts=20, streakPts=20, riskPts=20 → 80
        List<JenkinsJob> h = new ArrayList<>(history(
                "FAILURE", "FAILURE", "FAILURE", "FAILURE", "FAILURE",
                "SUCCESS", "SUCCESS", "SUCCESS", "SUCCESS", "SUCCESS"
        ));
        assertThat(healthScore(h, 0, "LOW")).isEqualTo(80);
    }

    @Test
    void computeHealthScore_degradingTrend_zeroesTrendPoints() {
        // 10 builds: first 5 SUCCESS, last 5 FAILURE → degrading
        // srPts=20, trendPts=0, streakPts=20, riskPts=20 → 60
        List<JenkinsJob> h = new ArrayList<>(history(
                "SUCCESS", "SUCCESS", "SUCCESS", "SUCCESS", "SUCCESS",
                "FAILURE", "FAILURE", "FAILURE", "FAILURE", "FAILURE"
        ));
        assertThat(healthScore(h, 0, "LOW")).isEqualTo(60);
    }

    // ── getJenkinsConfig — token and Slack masking ────────────────────────────

    @Test
    void getJenkinsConfig_longToken_isMaskedWithLastFour() {
        ReflectionTestUtils.setField(service, "jenkinsToken", "abcdefgh5678");
        JenkinsConfigView cfg = service.getJenkinsConfig();
        assertThat(cfg.token()).startsWith("***");
        assertThat(cfg.token()).endsWith("5678");
    }

    @Test
    void getJenkinsConfig_shortToken_returnsEmpty() {
        ReflectionTestUtils.setField(service, "jenkinsToken", "abc"); // length ≤ 4
        assertThat(service.getJenkinsConfig().token()).isEmpty();
    }

    @Test
    void getJenkinsConfig_placeholderToken_returnsEmpty() {
        ReflectionTestUtils.setField(service, "jenkinsToken", "your-jenkins-token-here");
        assertThat(service.getJenkinsConfig().token()).isEmpty();
    }

    @Test
    void getJenkinsConfig_slackConfigured_isObfuscated() {
        ReflectionTestUtils.setField(service, "slackWebhookUrl", "https://hooks.slack.com/services/xxx");
        JenkinsConfigView cfg = service.getJenkinsConfig();
        assertThat(cfg.slackConfigured()).isTrue();
        assertThat(cfg.slackWebhookUrl()).isEqualTo("***configured***");
    }

    @Test
    void getJenkinsConfig_slackBlank_notConfigured() {
        ReflectionTestUtils.setField(service, "slackWebhookUrl", "");
        JenkinsConfigView cfg = service.getJenkinsConfig();
        assertThat(cfg.slackConfigured()).isFalse();
    }

    @Test
    void getJenkinsConfig_slaSet_returnsSlaAsString() {
        ReflectionTestUtils.setField(service, "slaDurationSeconds", 300L);
        assertThat(service.getJenkinsConfig().slaDurationSeconds()).isEqualTo("300");
    }

    @Test
    void getJenkinsConfig_slaNull_returnsEmpty() {
        ReflectionTestUtils.setField(service, "slaDurationSeconds", null);
        assertThat(service.getJenkinsConfig().slaDurationSeconds()).isEmpty();
    }

    // ── updateJenkinsConfig — URL validation ──────────────────────────────────

    @Test
    void updateJenkinsConfig_nullUrl_returnsError() {
        Map<String, String> config = new HashMap<>();
        config.put("url", null);
        StatusResponse result = service.updateJenkinsConfig(config);
        assertThat(result.status()).isEqualTo("error");
        assertThat(result.message()).contains("Invalid Jenkins URL");
    }

    @Test
    void updateJenkinsConfig_ftpProtocol_returnsError() {
        StatusResponse result = service.updateJenkinsConfig(Map.of("url", "ftp://example.com"));
        assertThat(result.status()).isEqualTo("error");
        assertThat(result.message()).contains("Invalid Jenkins URL");
    }

    @Test
    void updateJenkinsConfig_noProtocol_returnsError() {
        StatusResponse result = service.updateJenkinsConfig(Map.of("url", "example.com:8080"));
        assertThat(result.status()).isEqualTo("error");
    }

    // ── getMockJobs ───────────────────────────────────────────────────────────

    @Test
    void getMockJobs_returnsThreeNamedJobs() {
        List<JenkinsJob> jobs = service.getMockJobs();
        assertThat(jobs).hasSize(3);
        assertThat(jobs).extracting(JenkinsJob::getJobName)
                .containsExactlyInAnyOrder("frontend-deploy", "backend-api", "ml-pipeline");
    }

    @Test
    void getMockJobs_backendApi_isHighRiskAndFlaky() {
        JenkinsJob backend = service.getMockJobs().stream()
                .filter(j -> "backend-api".equals(j.getJobName()))
                .findFirst().orElseThrow();
        assertThat(backend.getStatus()).isEqualTo("FAILURE");
        assertThat(backend.getRiskLevel()).isEqualTo("HIGH");
        assertThat(backend.getFlaky()).isTrue();
        assertThat(backend.getConsecutiveFailures()).isEqualTo(2);
    }

    @Test
    void getMockJobs_mlPipeline_isHealthy() {
        JenkinsJob ml = service.getMockJobs().stream()
                .filter(j -> "ml-pipeline".equals(j.getJobName()))
                .findFirst().orElseThrow();
        assertThat(ml.getStatus()).isEqualTo("SUCCESS");
        assertThat(ml.getRiskLevel()).isEqualTo("LOW");
        assertThat(ml.getFlaky()).isFalse();
        assertThat(ml.getHealthScore()).isGreaterThan(80);
    }

    // ── getMockJobInsights ────────────────────────────────────────────────────

    @Test
    void getMockJobInsights_frontendDeploy_anomalyWithMediumRisk() {
        JobInsightsResponse r = service.getMockJobInsights("frontend-deploy");
        assertThat(r.anomaly()).isTrue();
        assertThat(r.riskLevel()).isEqualTo("MEDIUM");
        assertThat(r.consecutiveFailures()).isEqualTo(0);
        assertThat(r.flaky()).isFalse();
        assertThat(r.history()).hasSize(5);
    }

    @Test
    void getMockJobInsights_backendApi_highRiskFlaky() {
        JobInsightsResponse r = service.getMockJobInsights("backend-api");
        assertThat(r.riskLevel()).isEqualTo("HIGH");
        assertThat(r.flaky()).isTrue();
        assertThat(r.flakinessScore()).isEqualTo(0.5);
        assertThat(r.consecutiveFailures()).isEqualTo(2);
        assertThat(r.failureProbability()).isGreaterThan(0.8);
    }

    @Test
    void getMockJobInsights_mlPipeline_healthyLowRisk() {
        JobInsightsResponse r = service.getMockJobInsights("ml-pipeline");
        assertThat(r.anomaly()).isFalse();
        assertThat(r.riskLevel()).isEqualTo("LOW");
        assertThat(r.failureProbability()).isLessThan(0.1);
        assertThat(r.healthScore()).isGreaterThanOrEqualTo(80);
    }

    @Test
    void getMockJobInsights_unknownJob_returnsFallbackInsight() {
        JobInsightsResponse r = service.getMockJobInsights("not-a-real-job");
        assertThat(r.insight()).contains("No mock data");
        assertThat(r.riskLevel()).isEqualTo("LOW");
        assertThat(r.failureProbability()).isEqualTo(0.0);
    }

    // ── ML circuit breaker ────────────────────────────────────────────────────

    @Test
    void mlCircuit_initialState_isClosed() {
        assertThat(circuitOpen()).isFalse();
    }

    @Test
    void mlCircuit_twoFailures_remainsClosed() {
        ReflectionTestUtils.invokeMethod(service, "mlCallFailed");
        ReflectionTestUtils.invokeMethod(service, "mlCallFailed");
        assertThat(circuitOpen()).isFalse(); // threshold is 3
    }

    @Test
    void mlCircuit_threeFailures_opensCircuit() {
        ReflectionTestUtils.invokeMethod(service, "mlCallFailed");
        ReflectionTestUtils.invokeMethod(service, "mlCallFailed");
        ReflectionTestUtils.invokeMethod(service, "mlCallFailed");
        assertThat(circuitOpen()).isTrue();
    }

    @Test
    void mlCircuit_successResets_closesCircuit() {
        ReflectionTestUtils.invokeMethod(service, "mlCallFailed");
        ReflectionTestUtils.invokeMethod(service, "mlCallFailed");
        ReflectionTestUtils.invokeMethod(service, "mlCallSucceeded");
        AtomicInteger count = (AtomicInteger) ReflectionTestUtils.getField(service, "mlFailureCount");
        assertThat(count.get()).isEqualTo(0);
        assertThat(circuitOpen()).isFalse();
    }

    @Test
    void mlCircuit_afterResetWindow_allowsHalfOpenProbe() {
        // Drive the circuit open
        ReflectionTestUtils.invokeMethod(service, "mlCallFailed");
        ReflectionTestUtils.invokeMethod(service, "mlCallFailed");
        ReflectionTestUtils.invokeMethod(service, "mlCallFailed");
        assertThat(circuitOpen()).isTrue();
        // Backdate the open timestamp beyond the 30s reset window
        ReflectionTestUtils.setField(service, "mlCircuitOpenedAt", System.currentTimeMillis() - 31_000L);
        assertThat(circuitOpen()).isFalse(); // HALF-OPEN: one probe allowed
    }

    // ── Alert cooldown ────────────────────────────────────────────────────────

    @Test
    void canAlert_noHistory_returnsTrue() {
        assertThat(canAlert("new-job")).isTrue();
    }

    @Test
    void canAlert_withinCooldown_returnsFalse() {
        ReflectionTestUtils.invokeMethod(service, "markAlerted", "job-a");
        assertThat(canAlert("job-a")).isFalse();
    }

    @Test
    void canAlert_afterCooldownExpired_returnsTrue() {
        @SuppressWarnings("unchecked")
        Map<String, Long> lastAlertTime = (Map<String, Long>) ReflectionTestUtils.getField(service, "lastAlertTime");
        lastAlertTime.put("job-a", System.currentTimeMillis() - 11 * 60 * 1_000L); // 11 min ago
        assertThat(canAlert("job-a")).isTrue();
    }

    // ── exportBuildHistoryCsv ─────────────────────────────────────────────────

    @Test
    void exportBuildHistoryCsv_noRecords_returnsCsvHeaderOnly() {
        when(buildRecordRepository.findByJobNameOrderByTimestampAsc("job-z")).thenReturn(List.of());
        String csv = service.exportBuildHistoryCsv("job-z");
        assertThat(csv).isEqualTo("build_number,status,duration_seconds,timestamp\n");
    }

    @Test
    void exportBuildHistoryCsv_withRecord_includesAllFields() {
        LocalDateTime ts = LocalDateTime.of(2024, 6, 1, 12, 0);
        BuildRecord record = new BuildRecord("job-z", 42, "SUCCESS", 30L, ts);
        when(buildRecordRepository.findByJobNameOrderByTimestampAsc("job-z")).thenReturn(List.of(record));
        String csv = service.exportBuildHistoryCsv("job-z");
        assertThat(csv).contains("42,SUCCESS,30,");
        assertThat(csv).contains(ts.toString());
    }

    @Test
    void exportBuildHistoryCsv_multipleRecords_outputsOneRowEach() {
        LocalDateTime ts = LocalDateTime.of(2024, 6, 1, 12, 0);
        List<BuildRecord> records = List.of(
                new BuildRecord("job-z", 1, "SUCCESS", 20L, ts),
                new BuildRecord("job-z", 2, "FAILURE", 10L, ts.plusHours(1)),
                new BuildRecord("job-z", 3, "SUCCESS", 25L, ts.plusHours(2))
        );
        when(buildRecordRepository.findByJobNameOrderByTimestampAsc("job-z")).thenReturn(records);
        String csv = service.exportBuildHistoryCsv("job-z");
        long dataRows = csv.lines().filter(l -> !l.startsWith("build_number")).count();
        assertThat(dataRows).isEqualTo(3);
    }

    // ── DORA metrics — classification helpers ─────────────────────────────────

    @Test
    void computeDoraMetrics_noBuilds_returnsEmptyResponse() {
        when(buildRecordRepository.findAll()).thenReturn(List.of());
        var result = service.computeDoraMetrics();
        assertThat(result.perJobMetrics()).isEmpty();
        assertThat(result.totalDeployments()).isEqualTo(0);
        assertThat(result.totalFailures()).isEqualTo(0);
    }

    @Test
    void computeDoraMetrics_allSuccessBuilds_changeFailureRateIsZero() {
        LocalDateTime base = LocalDateTime.now().minusDays(7);
        List<BuildRecord> records = List.of(
                new BuildRecord("my-job", 1, "SUCCESS", 60L, base),
                new BuildRecord("my-job", 2, "SUCCESS", 60L, base.plusHours(24)),
                new BuildRecord("my-job", 3, "SUCCESS", 60L, base.plusHours(48))
        );
        when(buildRecordRepository.findAll()).thenReturn(records);
        when(buildRecordRepository.findByJobNameOrderByTimestampAsc("my-job")).thenReturn(records);
        var result = service.computeDoraMetrics();
        assertThat(result.perJobMetrics()).hasSize(1);
        assertThat(result.perJobMetrics().get(0).changeFailureRate()).isEqualTo(0.0);
        assertThat(result.perJobMetrics().get(0).successCount()).isEqualTo(3);
        assertThat(result.perJobMetrics().get(0).failureCount()).isEqualTo(0);
    }

    @Test
    void computeDoraMetrics_allFailureBuilds_changeFailureRateIsHundred() {
        LocalDateTime base = LocalDateTime.now().minusDays(5);
        List<BuildRecord> records = List.of(
                new BuildRecord("my-job", 1, "FAILURE", 30L, base),
                new BuildRecord("my-job", 2, "FAILURE", 30L, base.plusHours(24))
        );
        when(buildRecordRepository.findAll()).thenReturn(records);
        when(buildRecordRepository.findByJobNameOrderByTimestampAsc("my-job")).thenReturn(records);
        var result = service.computeDoraMetrics();
        assertThat(result.perJobMetrics().get(0).changeFailureRate()).isEqualTo(100.0);
        assertThat(result.perJobMetrics().get(0).deployPerf()).isEqualTo("Low"); // 0 successes → 0/day
        assertThat(result.totalDeployments()).isEqualTo(0);
        assertThat(result.totalFailures()).isEqualTo(2);
    }

    @Test
    void computeDoraMetrics_mixedBuilds_mttrComputedCorrectly() {
        // FAILURE then SUCCESS 2h later → MTTR = 2h
        LocalDateTime base = LocalDateTime.now().minusDays(3);
        List<BuildRecord> records = List.of(
                new BuildRecord("my-job", 1, "SUCCESS", 60L, base),
                new BuildRecord("my-job", 2, "FAILURE", 30L, base.plusHours(24)),
                new BuildRecord("my-job", 3, "SUCCESS", 60L, base.plusHours(26)) // 2h recovery
        );
        when(buildRecordRepository.findAll()).thenReturn(records);
        when(buildRecordRepository.findByJobNameOrderByTimestampAsc("my-job")).thenReturn(records);
        var result = service.computeDoraMetrics();
        double mttr = result.perJobMetrics().get(0).mttrHours();
        assertThat(mttr).isEqualTo(2.0);
    }

    @Test
    void computeDoraMetrics_deployPerf_eliteThreshold() {
        // ≥1 success/day over 1 day → Elite
        LocalDateTime base = LocalDateTime.now().minusHours(23);
        List<BuildRecord> records = List.of(
                new BuildRecord("my-job", 1, "SUCCESS", 60L, base),
                new BuildRecord("my-job", 2, "SUCCESS", 60L, base.plusHours(2))
        );
        when(buildRecordRepository.findAll()).thenReturn(records);
        when(buildRecordRepository.findByJobNameOrderByTimestampAsc("my-job")).thenReturn(records);
        var result = service.computeDoraMetrics();
        assertThat(result.perJobMetrics().get(0).deployPerf()).isEqualTo("Elite");
    }

    @Test
    void computeDoraMetrics_windowDays_isThirty() {
        when(buildRecordRepository.findAll()).thenReturn(List.of());
        assertThat(service.computeDoraMetrics().windowDays()).isEqualTo("30");
    }

    // ── getStageAnalytics ─────────────────────────────────────────────────────

    @Test
    void getStageAnalytics_noRecords_returnsEmptyResponse() {
        when(stageRecordRepository.findByJobNameOrderByBuildNumberAsc("empty-job")).thenReturn(List.of());
        var result = service.getStageAnalytics("empty-job");
        assertThat(result.stages()).isEmpty();
        assertThat(result.buildsAnalyzed()).isEqualTo(0);
        assertThat(result.bottleneckStage()).isNull();
        assertThat(result.failureHotspot()).isNull();
    }

    @Test
    void getStageAnalytics_singleStage_singleBuild_fullPipelinePercent() {
        LocalDateTime ts = LocalDateTime.now();
        List<StageRecord> records = List.of(
                new StageRecord("my-job", 1, "Build", 120L, "SUCCESS", ts)
        );
        when(stageRecordRepository.findByJobNameOrderByBuildNumberAsc("my-job")).thenReturn(records);
        var result = service.getStageAnalytics("my-job");
        assertThat(result.stages()).hasSize(1);
        assertThat(result.stages().get(0).pctOfPipeline()).isEqualTo(100.0);
        assertThat(result.stages().get(0).avgDurationSeconds()).isEqualTo(120.0);
        assertThat(result.bottleneckStage()).isEqualTo("Build");
        assertThat(result.failureHotspot()).isNull(); // no failures
    }

    @Test
    void getStageAnalytics_twoStages_sortedSlowestFirst() {
        LocalDateTime ts = LocalDateTime.now();
        List<StageRecord> records = List.of(
                new StageRecord("my-job", 1, "Test",  30L, "SUCCESS", ts),
                new StageRecord("my-job", 1, "Build", 90L, "SUCCESS", ts)
        );
        when(stageRecordRepository.findByJobNameOrderByBuildNumberAsc("my-job")).thenReturn(records);
        var result = service.getStageAnalytics("my-job");
        assertThat(result.stages().get(0).stageName()).isEqualTo("Build");   // slowest first
        assertThat(result.stages().get(1).stageName()).isEqualTo("Test");
        assertThat(result.bottleneckStage()).isEqualTo("Build");
    }

    @Test
    void getStageAnalytics_failedStage_identifiedAsHotspot() {
        LocalDateTime ts = LocalDateTime.now();
        List<StageRecord> records = List.of(
                new StageRecord("my-job", 1, "Build",  60L, "SUCCESS", ts),
                new StageRecord("my-job", 1, "Deploy", 30L, "FAILED",  ts),
                new StageRecord("my-job", 2, "Build",  60L, "SUCCESS", ts.plusHours(1)),
                new StageRecord("my-job", 2, "Deploy", 30L, "FAILED",  ts.plusHours(1))
        );
        when(stageRecordRepository.findByJobNameOrderByBuildNumberAsc("my-job")).thenReturn(records);
        var result = service.getStageAnalytics("my-job");
        assertThat(result.failureHotspot()).isEqualTo("Deploy");
        var deploy = result.stages().stream()
                .filter(s -> "Deploy".equals(s.stageName())).findFirst().orElseThrow();
        assertThat(deploy.failureRate()).isEqualTo(1.0);
        assertThat(deploy.failureCount()).isEqualTo(2);
    }

    @Test
    void getStageAnalytics_durationHistory_cappedAtTwenty() {
        LocalDateTime ts = LocalDateTime.now();
        // 25 builds for a single stage
        List<StageRecord> records = new ArrayList<>();
        for (int i = 1; i <= 25; i++) {
            records.add(new StageRecord("my-job", i, "Build", (long) i * 10, "SUCCESS", ts.plusMinutes(i)));
        }
        when(stageRecordRepository.findByJobNameOrderByBuildNumberAsc("my-job")).thenReturn(records);
        var result = service.getStageAnalytics("my-job");
        assertThat(result.stages().get(0).durationHistory()).hasSize(20);
        // Last 20 builds: build 6..25 → durations 60..250
        assertThat(result.stages().get(0).durationHistory().get(0)).isEqualTo(60L);
    }

    @Test
    void getStageAnalytics_buildsAnalyzed_countsDistinctBuilds() {
        LocalDateTime ts = LocalDateTime.now();
        List<StageRecord> records = List.of(
                new StageRecord("my-job", 1, "Build",  60L, "SUCCESS", ts),
                new StageRecord("my-job", 1, "Test",   30L, "SUCCESS", ts),
                new StageRecord("my-job", 2, "Build",  60L, "SUCCESS", ts.plusHours(1)),
                new StageRecord("my-job", 2, "Test",   30L, "SUCCESS", ts.plusHours(1))
        );
        when(stageRecordRepository.findByJobNameOrderByBuildNumberAsc("my-job")).thenReturn(records);
        var result = service.getStageAnalytics("my-job");
        assertThat(result.buildsAnalyzed()).isEqualTo(2); // 2 distinct build numbers
    }

    // ── recordFleetHealthSnapshot — rate-limiting ─────────────────────────────

    @Test
    void recordFleetHealthSnapshot_noInsights_skipsWrite() {
        when(fleetHealthRepository.findTopByOrderByRecordedAtDesc()).thenReturn(java.util.Optional.empty());
        when(insightCacheRepository.findAll()).thenReturn(List.of());
        // Should not throw and should NOT save anything
        ReflectionTestUtils.invokeMethod(service, "recordFleetHealthSnapshot");
        org.mockito.Mockito.verify(fleetHealthRepository, org.mockito.Mockito.never())
                .save(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void recordFleetHealthSnapshot_tooSoon_skipsWrite() {
        // Latest snapshot recorded 10 minutes ago — within the 30-minute window
        com.example.crudspring.models.FleetHealthSnapshot recent =
                new com.example.crudspring.models.FleetHealthSnapshot(
                        LocalDateTime.now().minusMinutes(10), 80.0, 3, 0);
        when(fleetHealthRepository.findTopByOrderByRecordedAtDesc()).thenReturn(java.util.Optional.of(recent));
        ReflectionTestUtils.invokeMethod(service, "recordFleetHealthSnapshot");
        org.mockito.Mockito.verify(fleetHealthRepository, org.mockito.Mockito.never())
                .save(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void recordFleetHealthSnapshot_oldEnough_savesSnapshot() {
        // Latest snapshot 35 minutes ago — outside the 30-minute window
        com.example.crudspring.models.FleetHealthSnapshot old =
                new com.example.crudspring.models.FleetHealthSnapshot(
                        LocalDateTime.now().minusMinutes(35), 75.0, 2, 1);
        when(fleetHealthRepository.findTopByOrderByRecordedAtDesc()).thenReturn(java.util.Optional.of(old));

        com.example.crudspring.models.JobInsightCache job = new com.example.crudspring.models.JobInsightCache("job-a");
        job.setHealthScore(90);
        job.setAnomaly(false);
        when(insightCacheRepository.findAll()).thenReturn(List.of(job));

        ReflectionTestUtils.invokeMethod(service, "recordFleetHealthSnapshot");
        org.mockito.Mockito.verify(fleetHealthRepository)
                .save(org.mockito.ArgumentMatchers.any(com.example.crudspring.models.FleetHealthSnapshot.class));
    }

    @Test
    void recordFleetHealthSnapshot_noHistory_savesFirstSnapshot() {
        when(fleetHealthRepository.findTopByOrderByRecordedAtDesc()).thenReturn(java.util.Optional.empty());
        com.example.crudspring.models.JobInsightCache job = new com.example.crudspring.models.JobInsightCache("job-b");
        job.setHealthScore(70);
        job.setAnomaly(true);
        when(insightCacheRepository.findAll()).thenReturn(List.of(job));
        ReflectionTestUtils.invokeMethod(service, "recordFleetHealthSnapshot");
        org.mockito.Mockito.verify(fleetHealthRepository)
                .save(org.mockito.ArgumentMatchers.any(com.example.crudspring.models.FleetHealthSnapshot.class));
    }

    // ── getAllJobs ─────────────────────────────────────────────────────────────
    // These tests inject a mock RestTemplate so we can control the HTTP layer.

    private void injectMockRestTemplate() {
        ReflectionTestUtils.setField(service, "restTemplate", mockRestTemplate);
    }

    private Map<String, Object> buildLastBuild(String status, long durationMs, long timestampMs) {
        Map<String, Object> b = new HashMap<>();
        b.put("result", status);
        b.put("duration", durationMs);
        b.put("timestamp", timestampMs);
        return b;
    }

    private Map<String, Object> jobsBody(Map<String, Object>... jobEntries) {
        Map<String, Object> body = new HashMap<>();
        body.put("jobs", Arrays.asList(jobEntries));
        return body;
    }

    @Test
    void getAllJobs_happyPath_returnsMappedList() {
        injectMockRestTemplate();
        long now = System.currentTimeMillis();
        Map<String, Object> entry = new HashMap<>();
        entry.put("name", "my-pipeline");
        entry.put("lastBuild", buildLastBuild("SUCCESS", 45_000L, now));
        when(mockRestTemplate.exchange(anyString(), eq(HttpMethod.GET), any(), eq(Map.class)))
            .thenReturn(ResponseEntity.ok(jobsBody(entry)));
        when(insightCacheRepository.findById("my-pipeline")).thenReturn(Optional.empty());

        List<JenkinsJob> jobs = service.getAllJobs();

        assertThat(jobs).hasSize(1);
        assertThat(jobs.get(0).getJobName()).isEqualTo("my-pipeline");
        assertThat(jobs.get(0).getStatus()).isEqualTo("SUCCESS");
        assertThat(jobs.get(0).getDuration()).isEqualTo(45L);
    }

    @Test
    void getAllJobs_noLastBuild_setsUnknownStatus() {
        injectMockRestTemplate();
        Map<String, Object> entry = new HashMap<>();
        entry.put("name", "no-builds-job");
        entry.put("lastBuild", null);
        when(mockRestTemplate.exchange(anyString(), eq(HttpMethod.GET), any(), eq(Map.class)))
            .thenReturn(ResponseEntity.ok(jobsBody(entry)));
        when(insightCacheRepository.findById("no-builds-job")).thenReturn(Optional.empty());

        List<JenkinsJob> jobs = service.getAllJobs();

        assertThat(jobs).hasSize(1);
        assertThat(jobs.get(0).getStatus()).isEqualTo("UNKNOWN");
    }

    @Test
    void getAllJobs_inProgressBuild_setsInProgressStatus() {
        injectMockRestTemplate();
        Map<String, Object> lastBuild = new HashMap<>();
        lastBuild.put("result", null);
        lastBuild.put("duration", null);   // still running — no duration yet
        lastBuild.put("timestamp", null);
        Map<String, Object> entry = new HashMap<>();
        entry.put("name", "running-job");
        entry.put("lastBuild", lastBuild);
        when(mockRestTemplate.exchange(anyString(), eq(HttpMethod.GET), any(), eq(Map.class)))
            .thenReturn(ResponseEntity.ok(jobsBody(entry)));
        when(insightCacheRepository.findById("running-job")).thenReturn(Optional.empty());

        List<JenkinsJob> jobs = service.getAllJobs();

        assertThat(jobs).hasSize(1);
        assertThat(jobs.get(0).getStatus()).isEqualTo("IN_PROGRESS");
    }

    @Test
    void getAllJobs_jenkinsUnreachable_returnsEmptyList() {
        injectMockRestTemplate();
        when(mockRestTemplate.exchange(anyString(), eq(HttpMethod.GET), any(), eq(Map.class)))
            .thenThrow(new ResourceAccessException("Connection refused"));

        List<JenkinsJob> jobs = service.getAllJobs();

        assertThat(jobs).isEmpty();
    }

    @Test
    void getAllJobs_nullJobsArray_returnsEmptyList() {
        injectMockRestTemplate();
        Map<String, Object> body = new HashMap<>();
        body.put("jobs", null);
        when(mockRestTemplate.exchange(anyString(), eq(HttpMethod.GET), any(), eq(Map.class)))
            .thenReturn(ResponseEntity.ok(body));

        List<JenkinsJob> jobs = service.getAllJobs();

        assertThat(jobs).isEmpty();
    }

    @Test
    void getAllJobs_multipleJobs_mapsAllCorrectly() {
        injectMockRestTemplate();
        long now = System.currentTimeMillis();
        Map<String, Object> entry1 = new HashMap<>();
        entry1.put("name", "job-a");
        entry1.put("lastBuild", buildLastBuild("SUCCESS", 30_000L, now));
        Map<String, Object> entry2 = new HashMap<>();
        entry2.put("name", "job-b");
        entry2.put("lastBuild", buildLastBuild("FAILURE", 10_000L, now));
        when(mockRestTemplate.exchange(anyString(), eq(HttpMethod.GET), any(), eq(Map.class)))
            .thenReturn(ResponseEntity.ok(jobsBody(entry1, entry2)));
        when(insightCacheRepository.findById(anyString())).thenReturn(Optional.empty());

        List<JenkinsJob> jobs = service.getAllJobs();

        assertThat(jobs).hasSize(2);
        assertThat(jobs).extracting(JenkinsJob::getJobName)
            .containsExactlyInAnyOrder("job-a", "job-b");
        assertThat(jobs).extracting(JenkinsJob::getStatus)
            .containsExactlyInAnyOrder("SUCCESS", "FAILURE");
    }

    // ── updateJenkinsConfig — success path ────────────────────────────────────

    @Test
    void updateJenkinsConfig_validUrl_savesAndReturnsSuccess() {
        injectMockRestTemplate();
        // getAllJobs() called internally as a connection test
        Map<String, Object> body = new HashMap<>();
        body.put("jobs", List.of());
        when(mockRestTemplate.exchange(anyString(), eq(HttpMethod.GET), any(), eq(Map.class)))
            .thenReturn(ResponseEntity.ok(body));
        when(configRepository.findTopByOrderByIdDesc()).thenReturn(Optional.of(new JenkinsConfig()));

        StatusResponse resp = service.updateJenkinsConfig(
            Map.of("url", "http://new-jenkins:9090", "user", "ci", "token", "abc123"));

        assertThat(resp.status()).isEqualTo("success");
        verify(configRepository).save(any(JenkinsConfig.class));
    }

    @Test
    void updateJenkinsConfig_slaDurationParsed_setsField() {
        injectMockRestTemplate();
        Map<String, Object> body = new HashMap<>();
        body.put("jobs", List.of());
        when(mockRestTemplate.exchange(anyString(), eq(HttpMethod.GET), any(), eq(Map.class)))
            .thenReturn(ResponseEntity.ok(body));
        when(configRepository.findTopByOrderByIdDesc()).thenReturn(Optional.empty());

        service.updateJenkinsConfig(Map.of("url", "http://jenkins:8080", "slaDurationSeconds", "120"));

        Long sla = (Long) ReflectionTestUtils.getField(service, "slaDurationSeconds");
        assertThat(sla).isEqualTo(120L);
    }

    @Test
    void updateJenkinsConfig_blankSla_disablesSla() {
        injectMockRestTemplate();
        ReflectionTestUtils.setField(service, "slaDurationSeconds", 60L);
        Map<String, Object> body = new HashMap<>();
        body.put("jobs", List.of());
        when(mockRestTemplate.exchange(anyString(), eq(HttpMethod.GET), any(), eq(Map.class)))
            .thenReturn(ResponseEntity.ok(body));
        when(configRepository.findTopByOrderByIdDesc()).thenReturn(Optional.empty());

        service.updateJenkinsConfig(Map.of("url", "http://jenkins:8080", "slaDurationSeconds", ""));

        Long sla = (Long) ReflectionTestUtils.getField(service, "slaDurationSeconds");
        assertThat(sla).isNull();
    }

    @Test
    void updateJenkinsConfig_invalidUrl_doesNotCallJenkins() {
        injectMockRestTemplate();

        service.updateJenkinsConfig(Map.of("url", "not-a-url"));

        verifyNoInteractions(mockRestTemplate);
    }

    @Test
    void updateJenkinsConfig_slackWebhookAndAppBaseUrl_persisted() {
        injectMockRestTemplate();
        Map<String, Object> body = new HashMap<>();
        body.put("jobs", List.of());
        when(mockRestTemplate.exchange(anyString(), eq(HttpMethod.GET), any(), eq(Map.class)))
            .thenReturn(ResponseEntity.ok(body));
        when(configRepository.findTopByOrderByIdDesc()).thenReturn(Optional.empty());

        service.updateJenkinsConfig(Map.of(
            "url",             "http://jenkins:8080",
            "slackWebhookUrl", "https://hooks.slack.com/T/B/X",
            "appBaseUrl",      "http://argus.example.com"
        ));

        assertThat(ReflectionTestUtils.getField(service, "slackWebhookUrl"))
            .isEqualTo("https://hooks.slack.com/T/B/X");
        assertThat(ReflectionTestUtils.getField(service, "appBaseUrl"))
            .isEqualTo("http://argus.example.com");
    }
}
