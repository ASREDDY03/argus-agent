package com.example.crudspring.services;

import com.example.crudspring.dto.AskArgusResponse;
import com.example.crudspring.models.AlertRecord;
import com.example.crudspring.models.JobInsightCache;
import com.example.crudspring.repository.AlertRecordRepository;
import com.example.crudspring.repository.JobInsightCacheRepository;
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

/**
 * Powers the "Ask Argus" chat feature.
 * Assembles a real-time fleet snapshot from the DB and sends it to Claude
 * along with the user's question. No local LLM — Claude Sonnet gives
 * much better conversational reasoning for a chat interface.
 */
@Service
public class AskArgusService {

    private static final Logger log = LoggerFactory.getLogger(AskArgusService.class);
    private static final String CLAUDE_API_URL = "https://api.anthropic.com/v1/messages";
    private static final String CLAUDE_MODEL   = "claude-sonnet-4-6";
    private static final int    MAX_TOKENS     = 600;

    @Value("${anthropic.api.key:}")
    private String anthropicApiKey;

    private final JobInsightCacheRepository insightCacheRepository;
    private final AlertRecordRepository     alertRecordRepository;
    private final JenkinsService            jenkinsService;
    private final ObjectMapper              mapper = new ObjectMapper();
    private final RestTemplate              restTemplate;

    public AskArgusService(JobInsightCacheRepository insightCacheRepository,
                           AlertRecordRepository alertRecordRepository,
                           JenkinsService jenkinsService) {
        this.insightCacheRepository = insightCacheRepository;
        this.alertRecordRepository  = alertRecordRepository;
        this.jenkinsService         = jenkinsService;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5_000);
        factory.setReadTimeout(45_000);   // Sonnet can be a bit slower
        this.restTemplate = new RestTemplate(factory);
    }

    public AskArgusResponse ask(String question) {
        List<JobInsightCache> jobs = insightCacheRepository.findAll();
        String context = buildContext(jobs);
        String answer  = callClaude(context, question, jobs.size());
        return new AskArgusResponse(answer, jobs.size(),
            LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")));
    }

    // ── Context assembly ──────────────────────────────────────────────────────

    private String buildContext(List<JobInsightCache> jobs) {
        StringBuilder sb = new StringBuilder();
        String now = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));

        // Fleet header
        long passing  = jobs.stream().filter(j -> j.getAnomaly() == null || !j.getAnomaly()).count();
        long anomalous = jobs.stream().filter(j -> Boolean.TRUE.equals(j.getAnomaly())).count();
        long snoozed  = jobs.stream().filter(JobInsightCache::isSnoozed).count();
        sb.append("FLEET SNAPSHOT [").append(now).append("]\n");
        sb.append("Jobs: ").append(jobs.size()).append(" total | ")
          .append(passing).append(" healthy | ")
          .append(anomalous).append(" anomalous | ")
          .append(snoozed).append(" snoozed\n\n");

        // Per-job status table
        if (!jobs.isEmpty()) {
            sb.append("JOB STATUS:\n");
            for (JobInsightCache j : jobs) {
                sb.append(String.format("  %-28s  health=%-3d  risk=%-6s  failures=%d%s%s%s\n",
                    j.getJobName(),
                    j.getHealthScore() != null ? j.getHealthScore() : 50,
                    j.getRiskLevel() != null ? j.getRiskLevel() : "LOW",
                    j.getConsecutiveFailures() != null ? j.getConsecutiveFailures() : 0,
                    Boolean.TRUE.equals(j.getAnomaly()) ? "  ⚠anomaly" : "",
                    Boolean.TRUE.equals(j.getFlaky())   ? "  flaky"    : "",
                    j.isSnoozed()                        ? "  snoozed"  : ""
                ));
            }
            sb.append("\n");
        }

        // Latest AI insights (non-normal only, capped to 5 to save tokens)
        List<JobInsightCache> withInsight = jobs.stream()
            .filter(j -> j.getInsight() != null
                && !j.getInsight().isBlank()
                && !j.getInsight().equalsIgnoreCase("Normal")
                && !j.getInsight().startsWith("Analysis pending"))
            .limit(5)
            .toList();
        if (!withInsight.isEmpty()) {
            sb.append("LATEST AI INSIGHTS:\n");
            for (JobInsightCache j : withInsight) {
                String insight = j.getInsight().length() > 180
                    ? j.getInsight().substring(0, 180) + "…"
                    : j.getInsight();
                sb.append("  ").append(j.getJobName()).append(": \"").append(insight).append("\"\n");
            }
            sb.append("\n");
        }

        // DORA summary (best-effort — may be empty if no build history yet)
        try {
            var dora = jenkinsService.computeDoraMetrics();
            if (dora.totalDeployments() > 0) {
                sb.append("DORA METRICS (30-day):\n");
                sb.append(String.format("  Deploy Frequency:    %.2f/day (%s)\n",
                    dora.fleetDeployFreqPerDay(),
                    classifyDeployFreq(dora.fleetDeployFreqPerDay())));
                sb.append(String.format("  MTTR:                %s\n",
                    dora.fleetMttrHours() == 0 ? "N/A" : String.format("%.1fh", dora.fleetMttrHours())));
                sb.append(String.format("  Change Failure Rate: %.1f%%\n", dora.fleetChangeFailureRate()));
                sb.append(String.format("  Lead Time (avg):     %.1f min\n", dora.fleetLeadTimeMinutes()));
                sb.append("\n");
            }
        } catch (Exception e) {
            log.debug("[AskArgus] DORA metrics unavailable: {}", e.getMessage());
        }

        // Recent alerts (last 8)
        List<AlertRecord> alerts = alertRecordRepository.findTop100ByOrderByTimestampDesc()
            .stream().limit(8).toList();
        if (!alerts.isEmpty()) {
            sb.append("RECENT ALERTS:\n");
            DateTimeFormatter fmt = DateTimeFormatter.ofPattern("MMM dd HH:mm");
            for (AlertRecord a : alerts) {
                String msg = a.getMessage().length() > 100
                    ? a.getMessage().substring(0, 100) + "…"
                    : a.getMessage();
                sb.append("  [").append(a.getTimestamp().format(fmt)).append("] ")
                  .append(a.getJobName()).append(" ").append(a.getAlertType())
                  .append(": ").append(msg).append("\n");
            }
        }

        return sb.toString();
    }

    // ── Claude call ───────────────────────────────────────────────────────────

    private String callClaude(String context, String question, int jobCount) {
        if (!isConfigured()) {
            return "ANTHROPIC_API_KEY is not configured. Set the environment variable and restart the backend to enable Ask Argus.";
        }
        try {
            String systemPrompt =
                "You are Argus, an intelligent DevOps assistant with real-time visibility into Jenkins CI/CD pipelines. " +
                "Answer questions concisely and accurately based on the provided fleet data. " +
                "Be direct and actionable. Use plain text — no markdown headers or bullet symbols unless it genuinely helps readability.";

            String userMessage = context + "\nQUESTION: " + question;

            // Build JSON request with Jackson (handles escaping correctly)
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
            headers.set("x-api-key",          anthropicApiKey);
            headers.set("anthropic-version",   "2023-06-01");

            ResponseEntity<String> response = restTemplate.exchange(
                CLAUDE_API_URL, HttpMethod.POST,
                new HttpEntity<>(mapper.writeValueAsString(body), headers),
                String.class
            );

            JsonNode root = mapper.readTree(response.getBody());
            String answer = root.path("content").path(0).path("text").asText("");
            if (answer.isBlank()) return "No answer returned — check API key and model availability.";

            log.info("[AskArgus] Answered question for fleet of {} jobs", jobCount);
            return answer;

        } catch (Exception e) {
            log.warn("[AskArgus] Claude call failed: {}", e.getMessage());
            return "Could not reach Claude API: " + e.getMessage();
        }
    }

    private boolean isConfigured() {
        return anthropicApiKey != null && !anthropicApiKey.isBlank();
    }

    private static String classifyDeployFreq(double perDay) {
        if (perDay >= 1.0)    return "Elite";
        if (perDay >= 0.14)   return "High";
        if (perDay >= 0.033)  return "Medium";
        return "Low";
    }
}
