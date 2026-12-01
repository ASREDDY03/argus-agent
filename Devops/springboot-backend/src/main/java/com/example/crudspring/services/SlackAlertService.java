package com.example.crudspring.services;

import com.example.crudspring.models.AlertRecord;
import com.example.crudspring.repository.AlertRecordRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

/**
 * Sends rich Slack alerts via Incoming Webhook using Block Kit and persists
 * every alert to the DB for the in-app alert feed.
 *
 * <p>Failure and anomaly alerts include:
 * <ul>
 *   <li>Coloured sidebar attachment</li>
 *   <li>Header with emoji + job name</li>
 *   <li>Key metrics section: duration, failure streak, risk level</li>
 *   <li>AI insight quote block</li>
 *   <li>Optional action buttons: "Open in Argus" + "Generate Runbook" (when {@code appBaseUrl} set)</li>
 * </ul>
 *
 * <p>The webhook URL and app base URL are passed per call — they come from the
 * client's own {@code JenkinsConfig} row in the database.
 */
@Service
public class SlackAlertService {

    private static final Logger log = LoggerFactory.getLogger(SlackAlertService.class);
    private final RestTemplate restTemplate = new RestTemplate();
    private final AlertRecordRepository alertRecordRepository;
    private final ObjectMapper mapper = new ObjectMapper();

    public SlackAlertService(AlertRecordRepository alertRecordRepository) {
        this.alertRecordRepository = alertRecordRepository;
    }

    // ── Public API ────────────────────────────────────────────────────────────

    public void sendBuildFailureAlert(String webhookUrl, String jobName,
                                      long durationSeconds, String insight,
                                      int consecutiveFailures, String riskLevel,
                                      String appBaseUrl) {
        String text = String.format("Build Failed — %s | Duration: %ds | %s", jobName, durationSeconds, insight);
        persist(jobName, "FAILURE", text);
        if (!isConfigured(webhookUrl)) return;
        post(webhookUrl, buildFailurePayload(
            "#FF0000", ":red_circle:", "Build Failed",
            jobName, durationSeconds, insight, consecutiveFailures, riskLevel, appBaseUrl));
    }

    public void sendAnomalyAlert(String webhookUrl, String jobName,
                                  long durationSeconds, String insight,
                                  int consecutiveFailures, String riskLevel,
                                  String appBaseUrl) {
        String text = String.format("Anomaly Detected — %s | Duration: %ds | %s", jobName, durationSeconds, insight);
        persist(jobName, "ANOMALY", text);
        if (!isConfigured(webhookUrl)) return;
        post(webhookUrl, buildFailurePayload(
            "#FF9900", ":warning:", "Anomaly Detected",
            jobName, durationSeconds, insight, consecutiveFailures, riskLevel, appBaseUrl));
    }

    public void sendRecoveryAlert(String webhookUrl, String jobName,
                                   long durationSeconds, String appBaseUrl) {
        String text = String.format("Build Recovered — %s | Duration: %ds", jobName, durationSeconds);
        persist(jobName, "RECOVERY", text);
        if (!isConfigured(webhookUrl)) return;
        post(webhookUrl, buildRecoveryPayload(jobName, durationSeconds, appBaseUrl));
    }

    public void sendSlaBreachAlert(String webhookUrl, String jobName,
                                    long durationSeconds, long slaSeconds,
                                    String appBaseUrl) {
        String text = String.format("SLA Breach — %s | took %ds, threshold %ds", jobName, durationSeconds, slaSeconds);
        persist(jobName, "SLA_BREACH", text);
        if (!isConfigured(webhookUrl)) return;
        post(webhookUrl, buildSlaPayload(jobName, durationSeconds, slaSeconds, appBaseUrl));
    }

    // ── Block Kit payload builders ────────────────────────────────────────────

    /**
     * Builds a Block Kit attachment for failure and anomaly alerts.
     * Layout: header → metrics fields → AI insight → optional action buttons.
     */
    private String buildFailurePayload(String color, String emoji, String title,
                                        String jobName, long duration, String insight,
                                        int streak, String riskLevel, String appBaseUrl) {
        try {
            ObjectNode root        = mapper.createObjectNode();
            ArrayNode  attachments = root.putArray("attachments");
            ObjectNode att         = attachments.addObject();
            att.put("color", color);

            ArrayNode blocks = att.putArray("blocks");

            // Header
            addHeader(blocks, emoji + " " + title + " — " + jobName);

            // Metrics fields: duration + streak + risk
            ObjectNode section = blocks.addObject();
            section.put("type", "section");
            ArrayNode fields = section.putArray("fields");
            addField(fields, "*Duration*\n" + duration + "s");
            if (streak > 0) {
                addField(fields, "*Failure Streak*\n" + streak + (streak == 1 ? " build" : " builds"));
            }
            if (riskLevel != null && !riskLevel.isBlank() && !"UNKNOWN".equals(riskLevel)) {
                addField(fields, "*Risk Level*\n" + riskLevel);
            }

            // AI insight
            if (insight != null && !insight.isBlank()) {
                ObjectNode insightSection = blocks.addObject();
                insightSection.put("type", "section");
                ObjectNode insightText = insightSection.putObject("text");
                insightText.put("type", "mrkdwn");
                insightText.put("text", "*AI Insight*\n>" + insight.replace("\n", "\n>"));
            }

            // Action buttons (only when app URL is configured)
            if (hasUrl(appBaseUrl)) {
                addDivider(blocks);
                ObjectNode actions = blocks.addObject();
                actions.put("type", "actions");
                ArrayNode elements = actions.putArray("elements");
                addButton(elements, "Open in Argus", appBaseUrl, "primary");
                addButton(elements, "📋 Generate Runbook",
                    appBaseUrl + "?job=" + encode(jobName) + "&action=runbook", null);
            }

            addContext(blocks, "Argus Agent");
            return mapper.writeValueAsString(root);
        } catch (Exception e) {
            log.warn("[Slack] Failed to build failure payload: {}", e.getMessage());
            return fallbackPayload(color, title + " — " + jobName + "\n>" + insight);
        }
    }

    private String buildRecoveryPayload(String jobName, long duration, String appBaseUrl) {
        try {
            ObjectNode root        = mapper.createObjectNode();
            ArrayNode  attachments = root.putArray("attachments");
            ObjectNode att         = attachments.addObject();
            att.put("color", "#36A64F");

            ArrayNode blocks = att.putArray("blocks");
            addHeader(blocks, ":large_green_circle: Build Recovered — " + jobName);

            ObjectNode section = blocks.addObject();
            section.put("type", "section");
            ObjectNode text = section.putObject("text");
            text.put("type", "mrkdwn");
            text.put("text", "Build is back to *SUCCESS* after " + duration + "s. All clear.");

            if (hasUrl(appBaseUrl)) {
                addDivider(blocks);
                ObjectNode actions = blocks.addObject();
                actions.put("type", "actions");
                ArrayNode elements = actions.putArray("elements");
                addButton(elements, "Open in Argus", appBaseUrl, "primary");
            }

            addContext(blocks, "Argus Agent");
            return mapper.writeValueAsString(root);
        } catch (Exception e) {
            log.warn("[Slack] Failed to build recovery payload: {}", e.getMessage());
            return fallbackPayload("#36A64F", ":large_green_circle: Build Recovered — " + jobName + " (" + duration + "s)");
        }
    }

    private String buildSlaPayload(String jobName, long duration, long sla, String appBaseUrl) {
        try {
            ObjectNode root        = mapper.createObjectNode();
            ArrayNode  attachments = root.putArray("attachments");
            ObjectNode att         = attachments.addObject();
            att.put("color", "#9333ea");

            ArrayNode blocks = att.putArray("blocks");
            addHeader(blocks, ":stopwatch: SLA Breach — " + jobName);

            ObjectNode section = blocks.addObject();
            section.put("type", "section");
            ArrayNode fields = section.putArray("fields");
            addField(fields, "*Actual Duration*\n" + duration + "s");
            addField(fields, "*SLA Threshold*\n" + sla + "s");
            addField(fields, "*Over by*\n+" + (duration - sla) + "s");

            if (hasUrl(appBaseUrl)) {
                addDivider(blocks);
                ObjectNode actions = blocks.addObject();
                actions.put("type", "actions");
                ArrayNode elements = actions.putArray("elements");
                addButton(elements, "Open in Argus", appBaseUrl, "primary");
            }

            addContext(blocks, "Argus Agent");
            return mapper.writeValueAsString(root);
        } catch (Exception e) {
            log.warn("[Slack] Failed to build SLA payload: {}", e.getMessage());
            return fallbackPayload("#9333ea",
                ":stopwatch: SLA Breach — " + jobName + " | took " + duration + "s, threshold " + sla + "s");
        }
    }

    // ── Block Kit helpers ─────────────────────────────────────────────────────

    private void addHeader(ArrayNode blocks, String text) {
        ObjectNode header = blocks.addObject();
        header.put("type", "header");
        ObjectNode t = header.putObject("text");
        t.put("type", "plain_text");
        t.put("text", text);
        t.put("emoji", true);
    }

    private void addField(ArrayNode fields, String markdown) {
        ObjectNode f = fields.addObject();
        f.put("type", "mrkdwn");
        f.put("text", markdown);
    }

    private void addDivider(ArrayNode blocks) {
        blocks.addObject().put("type", "divider");
    }

    private void addButton(ArrayNode elements, String label, String url, String style) {
        ObjectNode btn = elements.addObject();
        btn.put("type", "button");
        ObjectNode btnText = btn.putObject("text");
        btnText.put("type", "plain_text");
        btnText.put("text", label);
        btnText.put("emoji", true);
        btn.put("url", url);
        if (style != null) btn.put("style", style);
    }

    private void addContext(ArrayNode blocks, String footer) {
        ObjectNode ctx = blocks.addObject();
        ctx.put("type", "context");
        ArrayNode elements = ctx.putArray("elements");
        ObjectNode el = elements.addObject();
        el.put("type", "mrkdwn");
        el.put("text", footer);
    }

    private String fallbackPayload(String color, String text) {
        String escaped = text
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n");
        return String.format(
            "{\"attachments\":[{\"color\":\"%s\",\"text\":\"%s\",\"footer\":\"Argus Agent\"}]}",
            color, escaped);
    }

    private static boolean hasUrl(String url) {
        return url != null && !url.isBlank();
    }

    private static String encode(String s) {
        return java.net.URLEncoder.encode(s, java.nio.charset.StandardCharsets.UTF_8);
    }

    // ── Infrastructure ────────────────────────────────────────────────────────

    private void persist(String jobName, String alertType, String message) {
        try {
            alertRecordRepository.save(new AlertRecord(jobName, alertType, message));
        } catch (Exception e) {
            log.warn("Failed to persist alert record: {}", e.getMessage());
        }
    }

    private boolean isConfigured(String webhookUrl) {
        if (webhookUrl == null || webhookUrl.isBlank()) {
            log.debug("Slack webhook not configured for this client — skipping alert");
            return false;
        }
        return true;
    }

    private void post(String webhookUrl, String payload) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            restTemplate.postForEntity(webhookUrl, new HttpEntity<>(payload, headers), String.class);
            log.info("Slack alert sent");
        } catch (Exception e) {
            log.warn("Failed to send Slack alert: {}", e.getMessage());
        }
    }
}
