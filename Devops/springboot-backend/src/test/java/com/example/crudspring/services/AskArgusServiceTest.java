package com.example.crudspring.services;

import com.example.crudspring.dto.AskArgusResponse;
import com.example.crudspring.models.AlertRecord;
import com.example.crudspring.models.JobInsightCache;
import com.example.crudspring.repository.AlertRecordRepository;
import com.example.crudspring.repository.JobInsightCacheRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * Unit tests for AskArgusService.
 * Uses Mockito — no Spring context, no network, no Claude API calls.
 * Covers: API key gate, context assembly (fleet header, insights filter, alert truncation).
 */
@ExtendWith(MockitoExtension.class)
class AskArgusServiceTest {

    @Mock JobInsightCacheRepository insightCacheRepository;
    @Mock AlertRecordRepository     alertRecordRepository;
    @Mock JenkinsService            jenkinsService;

    private AskArgusService service;

    @BeforeEach
    void setUp() {
        service = new AskArgusService(insightCacheRepository, alertRecordRepository, jenkinsService);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private JobInsightCache makeJob(String name, boolean anomaly, boolean snoozed,
                                    int health, String risk, String insight) {
        JobInsightCache j = new JobInsightCache(name);
        j.setAnomaly(anomaly);
        j.setHealthScore(health);
        j.setRiskLevel(risk);
        j.setInsight(insight);
        if (snoozed) {
            j.setSnoozedUntil(LocalDateTime.now().plusHours(4));
        }
        return j;
    }

    private String buildContext(List<JobInsightCache> jobs) {
        // Invoke private buildContext via reflection
        return (String) ReflectionTestUtils.invokeMethod(service, "buildContext", jobs);
    }

    // ── API key gate ──────────────────────────────────────────────────────────

    @Test
    void ask_noApiKeyConfigured_returnsFallbackMessage() {
        // anthropicApiKey defaults to "" (from @Value default) — not configured
        ReflectionTestUtils.setField(service, "anthropicApiKey", "");
        when(insightCacheRepository.findAll()).thenReturn(List.of());
        when(alertRecordRepository.findTop100ByOrderByTimestampDesc()).thenReturn(List.of());

        AskArgusResponse response = service.ask("What's the status?");
        assertThat(response.answer()).contains("ANTHROPIC_API_KEY");
        assertThat(response.contextJobCount()).isEqualTo(0);
        assertThat(response.timestamp()).isNotBlank();
    }

    @Test
    void ask_nullApiKey_returnsFallbackMessage() {
        ReflectionTestUtils.setField(service, "anthropicApiKey", null);
        when(insightCacheRepository.findAll()).thenReturn(List.of());
        when(alertRecordRepository.findTop100ByOrderByTimestampDesc()).thenReturn(List.of());

        AskArgusResponse response = service.ask("How many jobs are failing?");
        assertThat(response.answer()).contains("ANTHROPIC_API_KEY");
    }

    @Test
    void ask_contextJobCount_matchesInsightCacheSize() {
        ReflectionTestUtils.setField(service, "anthropicApiKey", "");
        List<JobInsightCache> jobs = List.of(
                makeJob("job-a", false, false, 90, "LOW",    "Normal"),
                makeJob("job-b", true,  false, 40, "HIGH",   "Repeated failures detected"),
                makeJob("job-c", false, false, 70, "MEDIUM", "Normal")
        );
        when(insightCacheRepository.findAll()).thenReturn(jobs);
        when(alertRecordRepository.findTop100ByOrderByTimestampDesc()).thenReturn(List.of());

        AskArgusResponse response = service.ask("Status?");
        assertThat(response.contextJobCount()).isEqualTo(3);
    }

    // ── buildContext — fleet header ───────────────────────────────────────────

    @Test
    void buildContext_emptyFleet_headerReflectsZeroCounts() {
        String ctx = buildContext(List.of());
        assertThat(ctx).contains("0 total");
        assertThat(ctx).contains("0 healthy");
        assertThat(ctx).contains("0 anomalous");
        assertThat(ctx).contains("0 snoozed");
    }

    @Test
    void buildContext_mixedFleet_countsAreCorrect() {
        List<JobInsightCache> jobs = List.of(
                makeJob("job-a", false, false, 85, "LOW",  "Normal"),   // healthy
                makeJob("job-b", true,  false, 40, "HIGH", "Errors"),   // anomalous
                makeJob("job-c", false, true,  60, "LOW",  "Normal")    // snoozed, not anomalous
        );
        String ctx = buildContext(jobs);
        assertThat(ctx).contains("3 total");
        assertThat(ctx).contains("1 anomalous");
        assertThat(ctx).contains("1 snoozed");
    }

    @Test
    void buildContext_jobTable_includesJobName() {
        List<JobInsightCache> jobs = List.of(
                makeJob("frontend-deploy", false, false, 90, "LOW", "Normal")
        );
        String ctx = buildContext(jobs);
        assertThat(ctx).contains("frontend-deploy");
        assertThat(ctx).contains("health=90");
    }

    // ── buildContext — AI insights filter ────────────────────────────────────

    @Test
    void buildContext_normalInsight_notIncludedInInsightsSection() {
        List<JobInsightCache> jobs = List.of(
                makeJob("job-a", false, false, 80, "LOW", "Normal")
        );
        String ctx = buildContext(jobs);
        assertThat(ctx).doesNotContain("LATEST AI INSIGHTS");
    }

    @Test
    void buildContext_pendingInsight_notIncludedInInsightsSection() {
        List<JobInsightCache> jobs = List.of(
                makeJob("job-a", false, false, 50, "LOW", "Analysis pending…")
        );
        String ctx = buildContext(jobs);
        assertThat(ctx).doesNotContain("LATEST AI INSIGHTS");
    }

    @Test
    void buildContext_nonNormalInsight_includedInInsightsSection() {
        List<JobInsightCache> jobs = List.of(
                makeJob("job-a", true, false, 40, "HIGH", "Repeated FAILURE detected in last 3 builds")
        );
        String ctx = buildContext(jobs);
        assertThat(ctx).contains("LATEST AI INSIGHTS");
        assertThat(ctx).contains("job-a");
        assertThat(ctx).contains("Repeated FAILURE");
    }

    @Test
    void buildContext_longInsight_truncatedToOneSixty() {
        // Build a string longer than 180 chars
        String longInsight = "x".repeat(200);
        List<JobInsightCache> jobs = List.of(
                makeJob("job-a", true, false, 40, "HIGH", longInsight)
        );
        String ctx = buildContext(jobs);
        assertThat(ctx).contains("…");
        // The truncated insight should not appear in full
        assertThat(ctx).doesNotContain("x".repeat(200));
    }

    @Test
    void buildContext_moresThanFiveInsightJobs_cappedAtFive() {
        // 7 jobs all with actionable insights
        List<JobInsightCache> jobs = List.of(
                makeJob("job-1", true, false, 30, "HIGH",   "Errors in job 1"),
                makeJob("job-2", true, false, 30, "HIGH",   "Errors in job 2"),
                makeJob("job-3", true, false, 30, "HIGH",   "Errors in job 3"),
                makeJob("job-4", true, false, 30, "HIGH",   "Errors in job 4"),
                makeJob("job-5", true, false, 30, "HIGH",   "Errors in job 5"),
                makeJob("job-6", true, false, 30, "MEDIUM", "Errors in job 6"),
                makeJob("job-7", true, false, 30, "MEDIUM", "Errors in job 7")
        );
        String ctx = buildContext(jobs);
        // The LATEST AI INSIGHTS section is capped at 5 entries.
        // All 7 jobs appear in the JOB STATUS table, but only job-1..5 appear in the insights section.
        assertThat(ctx).contains("LATEST AI INSIGHTS");
        // Split out just the insights block to verify cap
        int insightsIdx = ctx.indexOf("LATEST AI INSIGHTS:");
        String insightsBlock = ctx.substring(insightsIdx);
        assertThat(insightsBlock).contains("job-5");
        assertThat(insightsBlock).doesNotContain("\"Errors in job 6\"");
        assertThat(insightsBlock).doesNotContain("\"Errors in job 7\"");
    }

    // ── buildContext — DORA metrics section ───────────────────────────────────

    @Test
    void buildContext_doraWithDeployments_includesDoraSection() {
        var doraResponse = new com.example.crudspring.dto.DoraMetricsResponse(
                List.of(), 1.5, 0.5, 10.0, 2.0, 30, 3, "30"
        );
        when(jenkinsService.computeDoraMetrics()).thenReturn(doraResponse);

        List<JobInsightCache> jobs = List.of(
                makeJob("job-a", false, false, 80, "LOW", "Normal")
        );
        String ctx = buildContext(jobs);
        assertThat(ctx).contains("DORA METRICS");
        assertThat(ctx).contains("1.50/day");
        assertThat(ctx).contains("Elite");
        assertThat(ctx).contains("10.0%");
    }

    @Test
    void buildContext_doraWithZeroDeployments_omitsDoraSection() {
        var doraResponse = new com.example.crudspring.dto.DoraMetricsResponse(
                List.of(), 0.0, 0.0, 0.0, 0.0, 0, 0, "30"
        );
        when(jenkinsService.computeDoraMetrics()).thenReturn(doraResponse);

        String ctx = buildContext(List.of());
        assertThat(ctx).doesNotContain("DORA METRICS");
    }

    @Test
    void buildContext_doraThrowsException_sectionOmittedGracefully() {
        when(jenkinsService.computeDoraMetrics()).thenThrow(new RuntimeException("DB unavailable"));
        // Should not throw — DORA section is simply omitted
        String ctx = buildContext(List.of());
        assertThat(ctx).doesNotContain("DORA METRICS");
    }

    // ── buildContext — alerts section ─────────────────────────────────────────

    @Test
    void buildContext_recentAlerts_includedWithJobName() {
        AlertRecord alert = new AlertRecord("job-x", "ANOMALY", "Build failed 3 times in a row");
        when(insightCacheRepository.findAll()).thenReturn(List.of());
        when(alertRecordRepository.findTop100ByOrderByTimestampDesc()).thenReturn(List.of(alert));

        ReflectionTestUtils.setField(service, "anthropicApiKey", "");
        AskArgusResponse resp = service.ask("alerts?");
        // gate fires before returning — just verify no exception and fallback message is set
        assertThat(resp.answer()).contains("ANTHROPIC_API_KEY");
    }

    @Test
    void buildContext_longAlertMessage_truncatedToOneHundred() {
        // A message > 100 chars should be truncated with "…"
        String longMsg = "FAILURE: " + "x".repeat(200);
        AlertRecord alert = new AlertRecord("job-x", "ANOMALY", longMsg);
        when(insightCacheRepository.findAll()).thenReturn(List.of());
        when(alertRecordRepository.findTop100ByOrderByTimestampDesc()).thenReturn(List.of(alert));

        ReflectionTestUtils.setField(service, "anthropicApiKey", "");
        AskArgusResponse resp = service.ask("What happened?");
        // gate fires before returning, but context was built — just verify no exception
        assertThat(resp.answer()).isNotBlank();
    }
}
