package com.example.crudspring.controllers;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import jakarta.validation.Valid;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import com.example.crudspring.dto.AskArgusRequest;
import com.example.crudspring.dto.AskArgusResponse;
import com.example.crudspring.dto.DebugConnectionResponse;
import com.example.crudspring.dto.DoraMetricsResponse;
import com.example.crudspring.dto.RunbookResponse;
import com.example.crudspring.dto.StageAnalyticsResponse;
import com.example.crudspring.dto.JenkinsConfigView;
import com.example.crudspring.dto.JobInsightsResponse;
import com.example.crudspring.dto.StatusResponse;
import com.example.crudspring.models.AlertRecord;
import com.example.crudspring.models.FleetHealthSnapshot;
import com.example.crudspring.models.JobInsightHistory;
import com.example.crudspring.repository.AlertRecordRepository;
import com.example.crudspring.services.AskArgusService;
import com.example.crudspring.services.JenkinsService;
import com.example.crudspring.services.RunbookService;
import com.example.crudspring.models.JenkinsJob;
import com.example.crudspring.models.JenkinsBuildSummary;
import com.example.crudspring.websocket.JenkinsPoller;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import com.example.crudspring.dto.JenkinsConfigRequest;

@Tag(name = "Jenkins", description = "Jenkins monitoring and configuration endpoints")
@RestController
public class JenkinsController {
    private final JenkinsService jenkinsService;
    private final JenkinsPoller jenkinsPoller;
    private final AlertRecordRepository alertRecordRepository;
    private final AskArgusService askArgusService;
    private final RunbookService runbookService;

    @Value("${demo.mode.enabled:false}")
    private boolean demoModeEnabled;

    public JenkinsController(JenkinsService jenkinsService, JenkinsPoller jenkinsPoller,
                             AlertRecordRepository alertRecordRepository,
                             AskArgusService askArgusService,
                             RunbookService runbookService) {
        this.jenkinsService        = jenkinsService;
        this.jenkinsPoller         = jenkinsPoller;
        this.alertRecordRepository = alertRecordRepository;
        this.askArgusService       = askArgusService;
        this.runbookService        = runbookService;
    }

    @Operation(summary = "List all monitored jobs with latest status and ML scores")
    @GetMapping("/api/jobs")
    public List<JenkinsJob> getAllJobs() {
        return jenkinsService.getAllJobs();
    }

    @Operation(summary = "Full ML insights for one job — served from DB cache (instant)")
    @GetMapping("/api/jobs/{jobName}")
    public JobInsightsResponse getJobDetails(@PathVariable String jobName) {
        return jenkinsService.getCachedJobInsights(jobName);
    }

    @Operation(summary = "Snooze alerts/badges for a job (default 4h)")
    @PostMapping("/api/jobs/{jobName}/snooze")
    public ResponseEntity<Map<String, String>> snoozeJob(
            @PathVariable String jobName,
            @RequestBody(required = false) Map<String, Object> body) {
        int hours = 4;
        if (body != null && body.get("hours") instanceof Number n) hours = n.intValue();
        jenkinsService.snoozeJob(jobName, hours);
        return ResponseEntity.ok(Map.of("status", "snoozed", "hours", String.valueOf(hours)));
    }

    @Operation(summary = "Remove snooze on a job")
    @DeleteMapping("/api/jobs/{jobName}/snooze")
    public ResponseEntity<Map<String, String>> unsnoozeJob(@PathVariable String jobName) {
        jenkinsService.unsnoozeJob(jobName);
        return ResponseEntity.ok(Map.of("status", "unsnoozed"));
    }

    @GetMapping("/api/jobs/{jobName}/summary")
    public JenkinsBuildSummary getJobSummary(@PathVariable String jobName) {
        return jenkinsService.getLatestBuildSummary(jobName);
    }

    @GetMapping("/api/jenkins/test")
    public StatusResponse testJenkinsConnection() {
        try {
            List<JenkinsJob> jobs = jenkinsService.getAllJobs();
            return StatusResponse.ok("Connected to Jenkins successfully", jobs.size(), jobs);
        } catch (Exception e) {
            return new StatusResponse("error", "Failed to connect to Jenkins: " + e.getMessage(),
                0, null, e.getClass().getSimpleName());
        }
    }

    @GetMapping("/api/jenkins/debug")
    public DebugConnectionResponse debugJenkinsConnection() {
        return jenkinsService.debugConnection();
    }

    @PostMapping("/api/jenkins/poll")
    public StatusResponse triggerPoll() {
        StatusResponse result = jenkinsService.triggerPoll();
        jenkinsPoller.pushNow(); // push update to all WebSocket clients immediately
        return result;
    }

    @Operation(summary = "Update Jenkins connection settings (URL, user, token, SLA)")
    @PostMapping("/api/jenkins/config")
    public StatusResponse updateJenkinsConfig(@Valid @RequestBody JenkinsConfigRequest config) {
        return jenkinsService.updateJenkinsConfig(config.toMap());
    }

    /** Translate Bean Validation failures into a 400 with readable field errors. */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleValidation(MethodArgumentNotValidException ex) {
        Map<String, String> errors = ex.getBindingResult().getFieldErrors().stream()
                .collect(Collectors.toMap(FieldError::getField, FieldError::getDefaultMessage,
                        (a, b) -> a));
        return ResponseEntity.badRequest().body(Map.of("status", "error", "errors", errors));
    }

    @GetMapping("/api/jenkins/config")
    public JenkinsConfigView getJenkinsConfig() {
        return jenkinsService.getJenkinsConfig();
    }

    @GetMapping("/api/jobs/{jobName}/stages")
    public List<Map<String, Object>> getJobStages(@PathVariable String jobName) {
        return jenkinsService.getJobStages(jobName);
    }

    @Operation(summary = "Cross-build stage analytics — avg/max duration, failure rate, bottleneck, % of pipeline")
    @GetMapping("/api/jobs/{jobName}/stages/analytics")
    public StageAnalyticsResponse getStageAnalytics(@PathVariable String jobName) {
        return jenkinsService.getStageAnalytics(jobName);
    }

    @GetMapping("/api/jobs/{jobName}/history/export")
    public ResponseEntity<String> exportBuildHistory(@PathVariable String jobName) {
        String csv = jenkinsService.exportBuildHistoryCsv(jobName);
        String filename = jobName.replaceAll("[^a-zA-Z0-9_-]", "_") + "_build_history.csv";
        return ResponseEntity.ok()
            .contentType(MediaType.parseMediaType("text/csv"))
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
            .body(csv);
    }

    @PostMapping("/api/jobs/{jobName}/trigger")
    public StatusResponse triggerBuild(@PathVariable String jobName) {
        return jenkinsService.triggerBuild(jobName);
    }

    @Operation(summary = "Last 10 AI insight snapshots for a job (history)")
    @GetMapping("/api/jobs/{jobName}/insights/history")
    public List<JobInsightHistory> getInsightHistory(@PathVariable String jobName) {
        return jenkinsService.getInsightHistory(jobName);
    }

    @Operation(summary = "All actively-anomalous non-snoozed jobs (fleet incidents)")
    @GetMapping("/api/fleet/incidents")
    public List<Map<String, Object>> getFleetIncidents() {
        return jenkinsService.getFleetIncidents();
    }

    @Operation(summary = "DORA metrics computed from 30-day build history (deploy freq, lead time, MTTR, change failure rate)")
    @GetMapping("/api/metrics/dora")
    public DoraMetricsResponse getDoraMetrics() {
        return jenkinsService.computeDoraMetrics();
    }

    @Operation(summary = "Mock DORA metrics for demo mode")
    @GetMapping("/api/jenkins/mock/dora")
    public ResponseEntity<DoraMetricsResponse> getMockDoraMetrics() {
        if (!demoModeEnabled) return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        return ResponseEntity.ok(jenkinsService.getMockDoraMetrics());
    }

    @Operation(summary = "Fleet health score history — last 30 snapshots (oldest→newest)")
    @GetMapping("/api/metrics/fleet-health")
    public List<FleetHealthSnapshot> getFleetHealthHistory() {
        return jenkinsService.getFleetHealthHistory();
    }

    @Operation(summary = "Ask Argus — conversational Q&A grounded in live fleet data via Claude")
    @PostMapping("/api/argus/ask")
    public AskArgusResponse askArgus(@Valid @RequestBody AskArgusRequest request) {
        return askArgusService.ask(request.question());
    }

    @Operation(summary = "Jenkins build webhook — triggers immediate analysis for the notified job")
    @PostMapping("/api/jenkins/webhook")
    public ResponseEntity<Map<String, String>> handleJenkinsWebhook(
            @RequestBody Map<String, Object> payload) {
        // Jenkins Notification Plugin format: {"name":"my-job","build":{"phase":"COMPLETED","status":"FAILURE"}}
        String jobName = (String) payload.get("name");
        if (jobName == null || jobName.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "missing 'name' field"));
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> build = payload.get("build") instanceof Map
            ? (Map<String, Object>) payload.get("build") : Map.of();
        String phase = (String) build.getOrDefault("phase", "");
        // Only process completed builds
        if (!"COMPLETED".equalsIgnoreCase(phase) && !"FINALIZED".equalsIgnoreCase(phase)) {
            return ResponseEntity.ok(Map.of("status", "ignored", "phase", phase));
        }
        // Run analysis in background thread so the webhook returns immediately
        new Thread(() -> {
            jenkinsService.refreshJobFromWebhook(jobName);
            jenkinsPoller.pushNow();
        }).start();
        return ResponseEntity.ok(Map.of("status", "accepted", "job", jobName));
    }

    @Operation(summary = "Generate a new on-call runbook for a job via Claude (synchronous, ~5–10s)")
    @PostMapping("/api/jobs/{jobName}/runbook/generate")
    public RunbookResponse generateRunbook(@PathVariable String jobName) {
        return runbookService.generate(jobName);
    }

    @Operation(summary = "Get the latest generated runbook for a job")
    @GetMapping("/api/jobs/{jobName}/runbook")
    public ResponseEntity<RunbookResponse> getLatestRunbook(@PathVariable String jobName) {
        return runbookService.getLatest(jobName)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.noContent().build());
    }

    @Operation(summary = "Get the last 5 runbooks for a job (newest first)")
    @GetMapping("/api/jobs/{jobName}/runbook/history")
    public List<RunbookResponse> getRunbookHistory(@PathVariable String jobName) {
        return runbookService.getHistory(jobName);
    }

    @GetMapping("/api/alerts")
    public List<AlertRecord> getAlerts() {
        return alertRecordRepository.findTop100ByOrderByTimestampDesc();
    }

    @GetMapping("/api/jenkins/mock")
    public ResponseEntity<?> getMockJobs() {
        if (!demoModeEnabled) return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        return ResponseEntity.ok(jenkinsService.getMockJobs());
    }

    @GetMapping("/api/jenkins/mock/{jobName}")
    public ResponseEntity<?> getMockJobInsights(@PathVariable String jobName) {
        if (!demoModeEnabled) return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        return ResponseEntity.ok(jenkinsService.getMockJobInsights(jobName));
    }
}
