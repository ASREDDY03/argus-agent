package com.example.crudspring.services;

import com.example.crudspring.dto.RunbookResponse;
import com.example.crudspring.dto.StageAnalyticsResponse;
import com.example.crudspring.models.BuildRecord;
import com.example.crudspring.models.JobInsightCache;
import com.example.crudspring.models.Runbook;
import com.example.crudspring.repository.BuildRecordRepository;
import com.example.crudspring.repository.JobInsightCacheRepository;
import com.example.crudspring.repository.RunbookRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;

/**
 * Generates on-call runbooks for failing Jenkins jobs using Claude Sonnet.
 * Context fed to Claude: job status, failure streak, AI insight, last 10 build
 * statuses + durations, stage analytics (bottleneck / failure hotspot),
 * and recent alert types — giving it everything needed to produce actionable steps.
 */
@Service
public class RunbookService {

    private static final Logger log = LoggerFactory.getLogger(RunbookService.class);
    private static final String CLAUDE_API_URL = "https://api.anthropic.com/v1/messages";
    private static final String CLAUDE_MODEL   = "claude-sonnet-4-6";
    private static final int    MAX_TOKENS     = 1200;

    @Value("${anthropic.api.key:}")
    private String anthropicApiKey;

    private final RunbookRepository        runbookRepository;
    private final JobInsightCacheRepository insightCacheRepository;
    private final BuildRecordRepository    buildRecordRepository;
    private final JenkinsService           jenkinsService;
    private final ObjectMapper             mapper = new ObjectMapper();
    private final RestTemplate             restTemplate;

    public RunbookService(RunbookRepository runbookRepository,
                          JobInsightCacheRepository insightCacheRepository,
                          BuildRecordRepository buildRecordRepository,
                          JenkinsService jenkinsService) {
        this.runbookRepository      = runbookRepository;
        this.insightCacheRepository = insightCacheRepository;
        this.buildRecordRepository  = buildRecordRepository;
        this.jenkinsService         = jenkinsService;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5_000);
        factory.setReadTimeout(60_000);
        this.restTemplate = new RestTemplate(factory);
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Generates a new runbook for the given job and persists it.
     * Returns immediately with the saved runbook (generation is synchronous —
     * the client shows a loading state while waiting).
     */
    public RunbookResponse generate(String jobName) {
        Optional<JobInsightCache> cacheOpt = insightCacheRepository.findById(jobName);
        JobInsightCache cache = cacheOpt.orElseGet(() -> {
            JobInsightCache empty = new JobInsightCache(jobName);
            return empty;
        });

        List<BuildRecord> recentBuilds =
            buildRecordRepository.findTop20ByJobNameOrderByTimestampDesc(jobName);

        StageAnalyticsResponse stageAnalytics = null;
        try {
            stageAnalytics = jenkinsService.getStageAnalytics(jobName);
        } catch (Exception e) {
            log.debug("[Runbook] Stage analytics unavailable for {}: {}", jobName, e.getMessage());
        }

        String prompt  = buildPrompt(jobName, cache, recentBuilds, stageAnalytics);
        String content = callClaude(prompt);

        Runbook runbook = new Runbook(
            jobName, content,
            cache.getHealthScore(),
            cache.getConsecutiveFailures(),
            cache.getRiskLevel(),
            LocalDateTime.now()
        );
        runbookRepository.save(runbook);
        log.info("[Runbook] Generated runbook for job={}", jobName);
        return RunbookResponse.from(runbook);
    }

    /** Returns the most recently generated runbook for the job, or empty. */
    public Optional<RunbookResponse> getLatest(String jobName) {
        return runbookRepository.findTopByJobNameOrderByGeneratedAtDesc(jobName)
                .map(RunbookResponse::from);
    }

    /** Returns the last 5 runbooks for the job (newest first). */
    public List<RunbookResponse> getHistory(String jobName) {
        return runbookRepository.findTop5ByJobNameOrderByGeneratedAtDesc(jobName)
                .stream().map(RunbookResponse::from).toList();
    }

    // ── Prompt assembly ───────────────────────────────────────────────────────

    private String buildPrompt(String jobName, JobInsightCache cache,
                                List<BuildRecord> recentBuilds,
                                StageAnalyticsResponse stages) {
        StringBuilder sb = new StringBuilder();
        sb.append("JOB: ").append(jobName).append("\n");
        sb.append("Generated: ").append(LocalDateTime.now()
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))).append("\n\n");

        // Current status
        sb.append("CURRENT STATUS:\n");
        sb.append("  Health score:          ").append(cache.getHealthScore() != null ? cache.getHealthScore() : "N/A").append("/100\n");
        sb.append("  Risk level:            ").append(cache.getRiskLevel() != null ? cache.getRiskLevel() : "UNKNOWN").append("\n");
        sb.append("  Consecutive failures:  ").append(cache.getConsecutiveFailures() != null ? cache.getConsecutiveFailures() : 0).append("\n");
        sb.append("  Anomaly detected:      ").append(Boolean.TRUE.equals(cache.getAnomaly()) ? "YES" : "no").append("\n");
        sb.append("  Flaky:                 ").append(Boolean.TRUE.equals(cache.getFlaky()) ? "YES (score=" + cache.getFlakinessScore() + ")" : "no").append("\n");
        sb.append("  Failure probability:   ").append(cache.getFailureProbability() != null
                ? String.format("%.0f%%", cache.getFailureProbability() * 100) : "N/A").append("\n\n");

        // AI insight
        if (cache.getInsight() != null && !cache.getInsight().isBlank()
                && !cache.getInsight().equalsIgnoreCase("Normal")) {
            sb.append("LATEST AI INSIGHT:\n  \"").append(cache.getInsight()).append("\"\n\n");
        }

        // Recent build history (last 10)
        if (!recentBuilds.isEmpty()) {
            sb.append("RECENT BUILDS (newest first):\n");
            recentBuilds.stream().limit(10).forEach(r -> {
                sb.append(String.format("  #%-4s  %-8s  %ss  %s\n",
                    r.getBuildNumber() != null ? r.getBuildNumber() : "?",
                    r.getStatus(),
                    r.getDurationSeconds() != null ? r.getDurationSeconds() : "?",
                    r.getTimestamp() != null
                        ? r.getTimestamp().format(DateTimeFormatter.ofPattern("MMM dd HH:mm")) : ""));
            });
            sb.append("\n");
        }

        // Stage analytics
        if (stages != null && stages.buildsAnalyzed() > 0 && !stages.stages().isEmpty()) {
            sb.append("PIPELINE STAGE ANALYTICS (").append(stages.buildsAnalyzed()).append(" builds):\n");
            if (stages.bottleneckStage() != null) {
                sb.append("  Slowest stage:        ").append(stages.bottleneckStage()).append("\n");
            }
            if (stages.failureHotspot() != null) {
                sb.append("  Highest failure rate: ").append(stages.failureHotspot()).append("\n");
            }
            stages.stages().stream().limit(5).forEach(s ->
                sb.append(String.format("  %-28s  avg=%ss  fail=%.0f%%  pct=%.0f%%\n",
                    s.stageName(), (long) s.avgDurationSeconds(),
                    s.failureRate() * 100, s.pctOfPipeline()))
            );
            sb.append("\n");
        }

        return sb.toString();
    }

    // ── Claude call ───────────────────────────────────────────────────────────

    private String callClaude(String context) {
        if (!isConfigured()) {
            return fallbackRunbook();
        }
        try {
            String systemPrompt =
                "You are an expert DevOps engineer writing an on-call runbook. " +
                "Given Jenkins job diagnostics, produce a clear, structured runbook " +
                "that an on-call engineer can follow immediately. " +
                "Format the output in plain markdown with these sections:\n" +
                "## Summary\n" +
                "One paragraph describing what is failing and the likely root cause.\n\n" +
                "## Immediate Actions\n" +
                "Numbered steps the on-call engineer should take right now " +
                "(check logs, restart service, roll back, etc.).\n\n" +
                "## Root Cause Investigation\n" +
                "Specific things to look at to confirm the root cause " +
                "(log patterns, metrics, recent deployments).\n\n" +
                "## Prevention\n" +
                "2–3 concrete changes that would prevent this class of failure.\n\n" +
                "Be specific and actionable. Use the job name, stage names, and metrics " +
                "from the data provided. Keep each section concise.";

            String userMessage = "Here is the diagnostics data for this Jenkins job:\n\n" + context +
                "\nGenerate the on-call runbook now.";

            ObjectNode body = mapper.createObjectNode();
            body.put("model",      CLAUDE_MODEL);
            body.put("max_tokens", MAX_TOKENS);
            body.put("system",     systemPrompt);
            ArrayNode messages = body.putArray("messages");
            ObjectNode msg = messages.addObject();
            msg.put("role",    "user");
            msg.put("content", userMessage);

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.set("x-api-key",        anthropicApiKey);
            headers.set("anthropic-version", "2023-06-01");

            ResponseEntity<String> response = restTemplate.exchange(
                CLAUDE_API_URL, HttpMethod.POST,
                new HttpEntity<>(mapper.writeValueAsString(body), headers),
                String.class
            );

            JsonNode root = mapper.readTree(response.getBody());
            String content = root.path("content").path(0).path("text").asText("");
            if (content.isBlank()) return fallbackRunbook();
            return content;

        } catch (Exception e) {
            log.warn("[Runbook] Claude call failed: {}", e.getMessage());
            return "Could not generate runbook — Claude API error: " + e.getMessage()
                + "\n\nSet ANTHROPIC_API_KEY to enable AI-generated runbooks.";
        }
    }

    private boolean isConfigured() {
        return anthropicApiKey != null && !anthropicApiKey.isBlank();
    }

    private static String fallbackRunbook() {
        return "## Runbook generation requires ANTHROPIC_API_KEY\n\n" +
               "Set the `ANTHROPIC_API_KEY` environment variable and restart the backend " +
               "to enable AI-generated runbooks.\n\n" +
               "## Manual Troubleshooting Steps\n\n" +
               "1. Check the Jenkins build console log for the failing step.\n" +
               "2. Review the stage analytics to identify the bottleneck or failure hotspot.\n" +
               "3. Compare the failing build against the last successful build.\n" +
               "4. Check infrastructure health (disk, memory, network) on the build agent.\n" +
               "5. Look for recent code changes or dependency updates deployed before the failures started.\n\n" +
               "## Escalation\n\n" +
               "If the above steps do not resolve the issue, escalate to the team lead with " +
               "a link to the failing build and this job's insight history.";
    }
}
