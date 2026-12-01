package com.example.crudspring.services;

import com.example.crudspring.dto.DebugConnectionResponse;
import com.example.crudspring.dto.DoraMetricsResponse;
import com.example.crudspring.dto.DoraMetricsResponse.JobDoraMetrics;
import com.example.crudspring.dto.StageAnalyticsResponse;
import com.example.crudspring.dto.StageAnalyticsResponse.StageStats;
import com.example.crudspring.dto.JenkinsConfigView;
import com.example.crudspring.dto.JobInsightsResponse;
import com.example.crudspring.dto.StatusResponse;
import com.example.crudspring.models.BuildRecord;
import com.example.crudspring.models.JenkinsConfig;
import com.example.crudspring.models.JenkinsJob;
import com.example.crudspring.models.JenkinsBuildSummary;
import com.example.crudspring.models.JobInsightCache;
import com.example.crudspring.models.JobInsightHistory;
import com.example.crudspring.repository.BuildRecordRepository;
import com.example.crudspring.repository.FleetHealthSnapshotRepository;
import com.example.crudspring.repository.JenkinsConfigRepository;
import com.example.crudspring.repository.JobInsightCacheRepository;
import com.example.crudspring.repository.JobInsightHistoryRepository;
import com.example.crudspring.repository.StageRecordRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import jakarta.annotation.PostConstruct;
import org.springframework.web.client.RestTemplate;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.HttpMethod;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.web.util.UriComponentsBuilder;

@Service
public class JenkinsService {

    private static final Logger log = LoggerFactory.getLogger(JenkinsService.class);
    @Value("${jenkins.url}")
    private String defaultJenkinsUrl;

    @Value("${jenkins.job}")
    private String defaultJobName;

    @Value("${jenkins.user}")
    private String defaultJenkinsUser;

    @Value("${jenkins.token}")
    private String defaultJenkinsToken;

    // Dynamic configuration - can be updated via API and persisted per client
    private String jenkinsUrl;
    private String jobName;
    private String jenkinsUser;
    private String jenkinsToken;
    private String slackWebhookUrl;     // per-client, stored in DB
    private String appBaseUrl;          // public UI URL for Slack deep-links
    private Long   slaDurationSeconds;  // 0 / null = disabled

    @Value("${ml.service.url}")
    private String mlServiceUrl;

    private final RestTemplate restTemplate = buildRestTemplate();

    private static RestTemplate buildRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5_000);  // 5s — fail fast if Jenkins/ML is unreachable
        factory.setReadTimeout(15_000);    // 15s — Jenkins can be slow on large log fetches
        return new RestTemplate(factory);
    }

    private final MeterRegistry meterRegistry;
    private final SlackAlertService slackAlertService;
    private final ClaudeInsightService claudeInsightService;
    private final JenkinsConfigRepository configRepository;
    private final BuildRecordRepository buildRecordRepository;
    private final JobInsightCacheRepository insightCacheRepository;
    private final JobInsightHistoryRepository insightHistoryRepository;
    private final StageRecordRepository stageRecordRepository;
    private final FleetHealthSnapshotRepository fleetHealthRepository;

    // Tracks last known status per job for recovery detection
    private final Map<String, String> lastKnownStatus = new ConcurrentHashMap<>();

    // Alert cooldown — suppress repeated Slack alerts for the same job (10 min)
    private static final long ALERT_COOLDOWN_MS = 10 * 60 * 1000L;
    private final Map<String, Long> lastAlertTime = new ConcurrentHashMap<>();

    // Latest insights per job — populated by background monitor, merged into WebSocket broadcasts
    private final Map<String, JobInsightsResponse> insightsCache = new ConcurrentHashMap<>();

    // ── ML service circuit breaker ────────────────────────────────────────────
    // Opens after ML_CB_THRESHOLD consecutive failures; resets after ML_CB_RESET_MS.
    private static final int  ML_CB_THRESHOLD = 3;
    private static final long ML_CB_RESET_MS  = 30_000L; // 30 s half-open probe window
    private final AtomicInteger mlFailureCount = new AtomicInteger(0);
    private volatile long mlCircuitOpenedAt = 0L;

    /** Returns true if the circuit is OPEN and calls should be skipped. */
    private boolean mlCircuitOpen() {
        if (mlFailureCount.get() < ML_CB_THRESHOLD) return false;
        if (System.currentTimeMillis() - mlCircuitOpenedAt > ML_CB_RESET_MS) {
            mlFailureCount.set(0); // enter HALF-OPEN: allow one probe
            return false;
        }
        return true;
    }

    private void mlCallSucceeded() {
        if (mlFailureCount.getAndSet(0) >= ML_CB_THRESHOLD) {
            log.info("[ML-CB] Circuit closed — ML service recovered");
        }
    }

    private void mlCallFailed() {
        if (mlFailureCount.incrementAndGet() == ML_CB_THRESHOLD) {
            mlCircuitOpenedAt = System.currentTimeMillis();
            log.warn("[ML-CB] Circuit opened — ML service unreachable, fast-failing for {}s", ML_CB_RESET_MS / 1000);
        }
    }

    /**
     * Flakiness = fraction of consecutive build pairs that flipped status (0.0–1.0).
     * Requires ≥3 builds; returns 0.0 otherwise.
     * Example: S F S F S → 4 flips / 4 pairs = 1.0 (maximally flaky)
     */
    private double computeFlakiness(List<JenkinsJob> history) {
        if (history.size() < 3) return 0.0;
        int flips = 0;
        for (int i = 1; i < history.size(); i++) {
            String prev = history.get(i - 1).getStatus();
            String curr = history.get(i).getStatus();
            if (prev != null && !prev.equalsIgnoreCase(curr)) flips++;
        }
        return Math.round((double) flips / (history.size() - 1) * 100.0) / 100.0;
    }

    /**
     * Composite health score 0–100.
     * Success rate (40 pts) + trend (20 pts) + streak penalty (20 pts) + risk (20 pts).
     */
    private int computeHealthScore(List<JenkinsJob> history, int streak, String riskLevel) {
        if (history.isEmpty()) return 50;
        int total     = history.size();
        int successes = (int) history.stream().filter(j -> "SUCCESS".equalsIgnoreCase(j.getStatus())).count();

        // 40 pts: success rate
        int srPts = (int) Math.round((double) successes / total * 40);

        // 20 pts: trend — compare last 5 vs previous 5
        int trendPts = 10; // stable default
        if (total >= 10) {
            long recentOk = history.subList(total - 5, total).stream().filter(j -> "SUCCESS".equalsIgnoreCase(j.getStatus())).count();
            long olderOk  = history.subList(total - 10, total - 5).stream().filter(j -> "SUCCESS".equalsIgnoreCase(j.getStatus())).count();
            if (recentOk > olderOk)      trendPts = 20;
            else if (recentOk < olderOk) trendPts = 0;
        }

        // 20 pts: streak (lose 5 per consecutive failure)
        int streakPts = Math.max(0, 20 - streak * 5);

        // 20 pts: ML risk level
        int riskPts = "HIGH".equals(riskLevel) ? 0 : "MEDIUM".equals(riskLevel) ? 10 : 20;

        return Math.min(100, srPts + trendPts + streakPts + riskPts);
    }

    private boolean canAlert(String jobName) {
        long now = System.currentTimeMillis();
        Long last = lastAlertTime.get(jobName);
        return last == null || (now - last) >= ALERT_COOLDOWN_MS;
    }

    private void markAlerted(String jobName) {
        lastAlertTime.put(jobName, System.currentTimeMillis());
    }

    /** Counts how many of the most recent builds are consecutive FAILURE, reading from DB. */
    private int computeConsecutiveFailures(String jobName) {
        List<com.example.crudspring.models.BuildRecord> recent =
            buildRecordRepository.findTop20ByJobNameOrderByTimestampDesc(jobName);
        int streak = 0;
        for (com.example.crudspring.models.BuildRecord r : recent) {
            if ("FAILURE".equalsIgnoreCase(r.getStatus())) streak++;
            else break;
        }
        return streak;
    }

    public JenkinsService(MeterRegistry meterRegistry, SlackAlertService slackAlertService,
                          ClaudeInsightService claudeInsightService,
                          JenkinsConfigRepository configRepository,
                          BuildRecordRepository buildRecordRepository,
                          JobInsightCacheRepository insightCacheRepository,
                          JobInsightHistoryRepository insightHistoryRepository,
                          StageRecordRepository stageRecordRepository,
                          FleetHealthSnapshotRepository fleetHealthRepository) {
        this.meterRegistry = meterRegistry;
        this.slackAlertService = slackAlertService;
        this.claudeInsightService = claudeInsightService;
        this.configRepository = configRepository;
        this.buildRecordRepository = buildRecordRepository;
        this.insightCacheRepository = insightCacheRepository;
        this.insightHistoryRepository = insightHistoryRepository;
        this.stageRecordRepository = stageRecordRepository;
        this.fleetHealthRepository = fleetHealthRepository;
    }

    @PostConstruct
    void initializeDefaults() {
        // Load persisted config from DB first; fall back to env/application.properties values
        configRepository.findTopByOrderByIdDesc().ifPresentOrElse(saved -> {
            this.jenkinsUrl      = saved.getUrl();
            this.jobName         = saved.getJob();
            this.jenkinsUser     = saved.getUser();
            this.jenkinsToken    = saved.getToken();
            this.slackWebhookUrl    = saved.getSlackWebhookUrl();
            this.appBaseUrl         = saved.getAppBaseUrl();
            this.slaDurationSeconds = saved.getSlaDurationSeconds();
            log.info("[CONFIG] Loaded Jenkins config from database");
        }, () -> {
            this.jenkinsUrl   = this.defaultJenkinsUrl;
            this.jobName      = this.defaultJobName;
            this.jenkinsUser  = this.defaultJenkinsUser;
            this.jenkinsToken = this.defaultJenkinsToken;
            log.info("[CONFIG] Using default Jenkins config from environment");
        });
    }

    public StatusResponse updateJenkinsConfig(Map<String, String> config) {
        try {
            if (config.containsKey("url")) {
                String url = config.get("url");
                if (url == null || !url.matches("https?://.+")) {
                    return StatusResponse.error("Invalid Jenkins URL — must start with http:// or https://");
                }
                this.jenkinsUrl = url;
            }
            if (config.containsKey("user"))             this.jenkinsUser     = config.get("user");
            if (config.containsKey("token"))            this.jenkinsToken    = config.get("token");
            if (config.containsKey("job"))              this.jobName         = config.get("job");
            if (config.containsKey("slackWebhookUrl"))  this.slackWebhookUrl = config.get("slackWebhookUrl");
            if (config.containsKey("appBaseUrl"))        this.appBaseUrl      = config.get("appBaseUrl");
            if (config.containsKey("slaDurationSeconds") && !config.get("slaDurationSeconds").isBlank()) {
                try { this.slaDurationSeconds = Long.parseLong(config.get("slaDurationSeconds")); }
                catch (NumberFormatException ignored) {}
            } else if (config.containsKey("slaDurationSeconds")) {
                this.slaDurationSeconds = null; // blank = disabled
            }

            // Test the connection with new credentials
            List<JenkinsJob> jobs = getAllJobs();

            // Persist to DB so config survives container restarts
            JenkinsConfig saved = configRepository.findTopByOrderByIdDesc()
                .orElseGet(JenkinsConfig::new);
            saved.setUrl(this.jenkinsUrl);
            saved.setJob(this.jobName);
            saved.setUser(this.jenkinsUser);
            saved.setToken(this.jenkinsToken);
            saved.setSlackWebhookUrl(this.slackWebhookUrl);
            saved.setAppBaseUrl(this.appBaseUrl);
            saved.setSlaDurationSeconds(this.slaDurationSeconds);
            configRepository.save(saved);
            log.info("[CONFIG] Jenkins config saved to database");

            return StatusResponse.ok("Jenkins configuration updated and saved", jobs.size(), jobs);
        } catch (Exception e) {
            log.warn("[CONFIG] Failed to update Jenkins configuration: {}", e.getMessage());
            return StatusResponse.error("Failed to update Jenkins configuration. Check server logs for details.", 0);
        }
    }

    public JenkinsConfigView getJenkinsConfig() {
        String url  = this.jenkinsUrl  != null ? this.jenkinsUrl  : this.defaultJenkinsUrl;
        String user = this.jenkinsUser != null ? this.jenkinsUser : this.defaultJenkinsUser;
        String job  = this.jobName     != null ? this.jobName     : this.defaultJobName;

        // Mask token for display
        String tokenToShow = this.jenkinsToken != null ? this.jenkinsToken : this.defaultJenkinsToken;
        String maskedToken = (tokenToShow != null && tokenToShow.length() > 4
                && !tokenToShow.equals("your-jenkins-token-here"))
            ? "***" + tokenToShow.substring(tokenToShow.length() - 4)
            : "";

        boolean slackConfigured = this.slackWebhookUrl != null && !this.slackWebhookUrl.isBlank();
        String maskedSlack = slackConfigured ? "***configured***" : "";

        String sla = this.slaDurationSeconds != null && this.slaDurationSeconds > 0
            ? String.valueOf(this.slaDurationSeconds) : "";

        return new JenkinsConfigView(url, user, job, maskedToken, slackConfigured, maskedSlack, sla, this.appBaseUrl);
    }

    public JenkinsBuildSummary getLatestBuildSummary(String jobName) {
        String apiUrl = buildJobApiUrl(jobName, "lastBuild", "api", "json");
        HttpEntity<String> entity = buildAuthEntity();
        ResponseEntity<Map> response = restTemplate.exchange(apiUrl, HttpMethod.GET, entity, Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> buildInfo = (Map<String, Object>) response.getBody();
        if (buildInfo == null) {
            return null;
        }

        JenkinsBuildSummary summary = new JenkinsBuildSummary();
        summary.setJobName(jobName);
        summary.setBuildNumber(toInteger(buildInfo.get("number")));
        summary.setResult((String) buildInfo.get("result"));
        summary.setBuilding(toBoolean(buildInfo.get("building")));
        summary.setUrl((String) buildInfo.get("url"));

        Long timestampMs = toLong(buildInfo.get("timestamp"));
        if (timestampMs != null) {
            summary.setTimestamp(LocalDateTime.ofInstant(Instant.ofEpochMilli(timestampMs), ZoneId.systemDefault()));
        }

        Long durationMs = toLong(buildInfo.get("duration"));
        summary.setDurationMs(durationMs);
        if (durationMs != null) {
            summary.setDurationSeconds(durationMs / 1000);
        }
        summary.setEstimatedDurationMs(toLong(buildInfo.get("estimatedDuration")));

        Long queueId = toLong(buildInfo.get("queueId"));
        summary.setQueueId(queueId);
        if (queueId != null && timestampMs != null) {
            Long queueWaitMs = fetchQueueWaitMs(queueId, timestampMs, entity);
            summary.setQueueWaitMs(queueWaitMs);
            if (durationMs != null) {
                summary.setTotalTimeMs(queueWaitMs != null ? durationMs + queueWaitMs : durationMs);
            }
        } else if (durationMs != null) {
            summary.setTotalTimeMs(durationMs);
        }

        extractCause(buildInfo, summary);
        return summary;
    }

    private HttpEntity<String> buildAuthEntity() {
        HttpHeaders headers = new HttpHeaders();
        String auth = jenkinsUser + ":" + jenkinsToken;
        byte[] encodedAuth = Base64.getEncoder().encode(auth.getBytes(StandardCharsets.UTF_8));
        String authHeader = "Basic " + new String(encodedAuth);
        headers.set("Authorization", authHeader);
        return new HttpEntity<>(headers);
    }

    private String buildJobApiUrl(String jobName, String... pathSegments) {
        UriComponentsBuilder builder = UriComponentsBuilder.fromHttpUrl(jenkinsUrl);
        builder.pathSegment("job", jobName);
        for (String segment : pathSegments) {
            builder.pathSegment(segment);
        }
        return builder.build().toUriString();
    }

    private Long fetchQueueWaitMs(Long queueId, Long buildTimestampMs, HttpEntity<String> entity) {
        try {
            String queueUrl = UriComponentsBuilder.fromHttpUrl(jenkinsUrl)
                .pathSegment("queue", "item", String.valueOf(queueId), "api", "json")
                .build()
                .toUriString();
            ResponseEntity<Map> queueResponse = restTemplate.exchange(queueUrl, HttpMethod.GET, entity, Map.class);
            @SuppressWarnings("unchecked")
            Map<String, Object> queueBody = (Map<String, Object>) queueResponse.getBody();
            Long inQueueSince = toLong(queueBody != null ? queueBody.get("inQueueSince") : null);
            if (inQueueSince != null) {
                long waitMs = buildTimestampMs - inQueueSince;
                return waitMs >= 0 ? waitMs : null;
            }
        } catch (Exception e) {
            log.warn("[JENKINS] Queue info unavailable: " + " {}", e.getMessage());
        }
        return null;
    }

    private void extractCause(Map<String, Object> buildInfo, JenkinsBuildSummary summary) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> actions = (List<Map<String, Object>>) buildInfo.get("actions");
        if (actions == null) {
            return;
        }
        for (Map<String, Object> action : actions) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> causes = (List<Map<String, Object>>) action.get("causes");
            if (causes == null || causes.isEmpty()) {
                continue;
            }
            Map<String, Object> cause = causes.get(0);
            String userName = (String) cause.get("userName");
            String userId = (String) cause.get("userId");
            String shortDescription = (String) cause.get("shortDescription");
            summary.setStartedBy(userName != null ? userName : shortDescription);
            summary.setStartedByUserId(userId);
            summary.setCause(shortDescription);
            break;
        }
    }

    private Long toLong(Object value) {
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        return null;
    }

    private Integer toInteger(Object value) {
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        return null;
    }

    private Boolean toBoolean(Object value) {
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        return null;
    }

    public void pollJenkinsJob() {
        try {
            log.info("[BACKEND] Polling Jenkins job at: {}", jenkinsUrl);
            String apiUrl = jenkinsUrl + "/job/" + jobName + "/lastBuild/api/json";
            HttpEntity<String> entity = buildAuthEntity();

            log.info("[BACKEND] Making request to: {}", apiUrl);
            ResponseEntity<Map> response = restTemplate.exchange(apiUrl, HttpMethod.GET, entity, Map.class);
            @SuppressWarnings("unchecked")
            Map<String, Object> buildInfo = (Map<String, Object>) response.getBody();
            if (buildInfo != null) {
                String status = (String) buildInfo.get("result");
                Long durationMs = toLong(buildInfo.get("duration"));
                Long timestampMs = toLong(buildInfo.get("timestamp"));
                if (durationMs == null || timestampMs == null) {
                    log.warn("[BACKEND] Build still in progress or missing fields, skipping");
                    return;
                }
                Long duration = durationMs / 1000;
                LocalDateTime timestamp = LocalDateTime.ofInstant(Instant.ofEpochMilli(timestampMs), ZoneId.systemDefault());

                // After saving, get all durations for this job
                List<JenkinsJob> jobs = getAllJobs();
                List<Long> durations = jobs.stream().map(JenkinsJob::getDuration).collect(Collectors.toList());

                // Call ML microservice
                List<String> statuses = jobs.stream()
                    .map(j -> j.getStatus() != null ? j.getStatus() : "UNKNOWN")
                    .collect(Collectors.toList());
                Map<String, Object> request = new HashMap<>();
                request.put("job_name", jobName);
                request.put("durations", durations);
                request.put("statuses", statuses);
                request.put("latest_status", status != null ? status : "UNKNOWN");
                request.put("latest_duration", duration);
                HttpHeaders mlHeaders = new HttpHeaders();
                mlHeaders.setContentType(MediaType.APPLICATION_JSON);
                HttpEntity<Map<String, Object>> mlEntity = new HttpEntity<>(request, mlHeaders);
                boolean anomalyDetected = false;
                if (mlCircuitOpen()) {
                    log.debug("[ML-CB] Circuit open — skipping /analyze for job={}", jobName);
                } else {
                    try {
                        log.info("[BACKEND] Calling ML service at: {}", mlServiceUrl);
                        ResponseEntity<Map> mlResponse = restTemplate.postForEntity(mlServiceUrl, mlEntity, Map.class);
                        @SuppressWarnings("unchecked")
                        Map<String, Object> mlBody = (Map<String, Object>) mlResponse.getBody();
                        Object anomalies = mlBody.get("anomalies");
                        log.info("[BACKEND] ML service response: {}", anomalies);
                        if (anomalies instanceof List && !((List<?>) anomalies).isEmpty()) {
                            anomalyDetected = true;
                            log.info("[BACKEND] Anomaly detected by ML service!");
                        }
                        mlCallSucceeded();
                    } catch (Exception e) {
                        mlCallFailed();
                        log.warn("[BACKEND] ML service call failed: {}", e.getMessage());
                    }
                }

                recordJobMetrics(jobName, status, duration, anomalyDetected);
            }
        } catch (Exception e) {
            log.warn("[BACKEND] Jenkins API call failed: " + " {}", e.getMessage());
        }
    }

    public List<JenkinsJob> getAllJobs() {
        try {
            log.info("[JENKINS] Fetching jobs from: {}", jenkinsUrl);

            HttpEntity<String> entity = buildAuthEntity();
            // Single tree query — embeds lastBuild in the job list, avoiding N+1 HTTP calls
            String apiUrl = jenkinsUrl + "/api/json?tree=jobs[name,color,lastBuild[result,duration,timestamp]]";
            ResponseEntity<Map> response = restTemplate.exchange(apiUrl, HttpMethod.GET, entity, Map.class);

            @SuppressWarnings("unchecked")
            Map<String, Object> body = (Map<String, Object>) response.getBody();
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> jobs = (List<Map<String, Object>>) body.get("jobs");

            log.info("[JENKINS] Found {} jobs", jobs != null ? jobs.size() : 0);

            List<JenkinsJob> result = new java.util.ArrayList<>();
            if (jobs != null) {
                for (Map<String, Object> job : jobs) {
                    String name = (String) job.get("name");
                    @SuppressWarnings("unchecked")
                    Map<String, Object> lastBuild = (Map<String, Object>) job.get("lastBuild");
                    if (lastBuild == null) {
                        log.warn("[JENKINS] No build history for job {}", name);
                        result.add(new JenkinsJob(name, "UNKNOWN", LocalDateTime.now(), 0L));
                        continue;
                    }
                    String status = (String) lastBuild.get("result");
                    Long durationMs = toLong(lastBuild.get("duration"));
                    Long timestampMs = toLong(lastBuild.get("timestamp"));
                    if (durationMs == null || timestampMs == null) {
                        log.warn("[JENKINS] In-progress or missing build fields for job {}", name);
                        result.add(new JenkinsJob(name, "IN_PROGRESS", LocalDateTime.now(), 0L));
                        continue;
                    }
                    Long duration = durationMs / 1000;
                    LocalDateTime timestamp = LocalDateTime.ofInstant(Instant.ofEpochMilli(timestampMs), ZoneId.systemDefault());
                    result.add(new JenkinsJob(name, status, timestamp, duration));
                    log.info("[JENKINS] Added job: {} status={}", name, status);
                }
            }
            // Merge cached anomaly/risk/streak/snooze data so every broadcast carries insights
            for (JenkinsJob job : result) {
                JobInsightsResponse cached = insightsCache.get(job.getJobName());
                if (cached != null) {
                    job.setAnomaly(cached.anomaly());
                    job.setRiskLevel(cached.riskLevel());
                    job.setFailureProbability(cached.failureProbability());
                    job.setFlakinessScore(cached.flakinessScore());
                    job.setFlaky(cached.flaky());
                    job.setConsecutiveFailures(cached.consecutiveFailures());
                    job.setSlaBreach(cached.slaBreach());
                    job.setHealthScore(cached.healthScore());
                }
                // Snooze state comes from DB (source of truth — not in memory cache)
                insightCacheRepository.findById(job.getJobName())
                    .ifPresent(c -> job.setSnoozed(c.isSnoozed()));
            }

            log.info("[JENKINS] Returning {} jobs", result.size());
            return result;
        } catch (Exception e) {
            log.warn("[JENKINS] Jenkins API call failed: {}", e.getMessage());
            return java.util.Collections.emptyList();
        }
    }

    /**
     * Builds a CSV string of the persisted build history for a given job.
     * Pulls straight from the DB so it works even when Jenkins is unreachable.
     */
    public String exportBuildHistoryCsv(String jobName) {
        List<BuildRecord> records = buildRecordRepository.findByJobNameOrderByTimestampAsc(jobName);
        StringBuilder sb = new StringBuilder();
        sb.append("build_number,status,duration_seconds,timestamp\n");
        for (BuildRecord r : records) {
            sb.append(r.getBuildNumber()).append(',')
              .append(r.getStatus()).append(',')
              .append(r.getDurationSeconds()).append(',')
              .append(r.getTimestamp()).append('\n');
        }
        return sb.toString();
    }

    /** Evicts the cached insights for one job so the next call re-runs the ML pipeline. */
    @CacheEvict(value = "jobInsights", key = "#jobName")
    public void evictInsightsCache(String jobName) { /* eviction side-effect only */ }

    /**
     * Called by the background monitor. Runs getJobInsights() for every known job
     * and caches the result so it's baked into the next WebSocket broadcast.
     */
    public void monitorAllJobs() {
        List<JenkinsJob> jobs;
        try {
            jobs = getAllJobs();
        } catch (Exception e) {
            log.warn("[MONITOR] Could not fetch job list: {}", e.getMessage());
            return;
        }
        for (JenkinsJob job : jobs) {
            try {
                evictInsightsCache(job.getJobName());          // force fresh ML call
                JobInsightsResponse insights = getJobInsights(job.getJobName());
                insightsCache.put(job.getJobName(), insights);
                persistInsight(job.getJobName(), insights);
                log.debug("[MONITOR] Cached insights for job={} anomaly={} risk={}",
                    job.getJobName(), insights.anomaly(), insights.riskLevel());
            } catch (Exception e) {
                log.warn("[MONITOR] Insight check failed for job={}: {}", job.getJobName(), e.getMessage());
            }
        }
        recordFleetHealthSnapshot();
    }

    /** Records a fleet health snapshot at most once per 30 minutes. */
    private void recordFleetHealthSnapshot() {
        try {
            // Rate-limit: skip if a snapshot was recorded within the last 30 minutes
            fleetHealthRepository.findTopByOrderByRecordedAtDesc().ifPresent(latest -> {
                if (ChronoUnit.MINUTES.between(latest.getRecordedAt(), java.time.LocalDateTime.now()) < 30) {
                    throw new RuntimeException("too_soon");
                }
            });
            List<com.example.crudspring.models.JobInsightCache> all = insightCacheRepository.findAll();
            if (all.isEmpty()) return;
            double avg = all.stream()
                .filter(c -> c.getHealthScore() != null)
                .mapToInt(com.example.crudspring.models.JobInsightCache::getHealthScore)
                .average().orElse(50.0);
            int anomalies = (int) all.stream().filter(c -> Boolean.TRUE.equals(c.getAnomaly()) && !c.isSnoozed()).count();
            fleetHealthRepository.save(new com.example.crudspring.models.FleetHealthSnapshot(
                java.time.LocalDateTime.now(), round2(avg), all.size(), anomalies));
            log.debug("[HEALTH] Recorded fleet snapshot: avg={} jobs={} anomalies={}", avg, all.size(), anomalies);
        } catch (RuntimeException e) {
            if (!"too_soon".equals(e.getMessage())) {
                log.warn("[HEALTH] Failed to record fleet snapshot: {}", e.getMessage());
            }
        }
    }

    /** Returns the last 30 fleet health snapshots (oldest→newest) for trend chart. */
    public List<com.example.crudspring.models.FleetHealthSnapshot> getFleetHealthHistory() {
        return fleetHealthRepository.findTop30ByOrderByRecordedAtAsc();
    }

    /** Persists the latest insight result to DB; preserves any existing snooze. Also appends to history. */
    private void persistInsight(String jobName, JobInsightsResponse insights) {
        try {
            java.time.LocalDateTime now = java.time.LocalDateTime.now();
            JobInsightCache cache = insightCacheRepository.findById(jobName)
                .orElseGet(() -> new JobInsightCache(jobName));
            cache.setInsight(insights.insight());
            cache.setAnomaly(insights.anomaly());
            cache.setRiskLevel(insights.riskLevel());
            cache.setFailureProbability(insights.failureProbability());
            cache.setFlakinessScore(insights.flakinessScore());
            cache.setFlaky(insights.flaky());
            cache.setHealthScore(insights.healthScore());
            cache.setConsecutiveFailures(insights.consecutiveFailures());
            cache.setSlaBreach(insights.slaBreach());
            cache.setUpdatedAt(now);
            insightCacheRepository.save(cache);

            // Append history snapshot; prune to keep last 10
            insightHistoryRepository.save(new JobInsightHistory(
                jobName, insights.insight(), insights.anomaly(), insights.riskLevel(),
                insights.failureProbability(), insights.healthScore(), now));
            insightHistoryRepository.pruneOldEntries(jobName);
        } catch (Exception e) {
            log.warn("[MONITOR] Failed to persist insight for job={}: {}", jobName, e.getMessage());
        }
    }

    /**
     * Reads the latest cached insight from DB (instant — no ML/AI call).
     * Falls back to a live call if no cache entry exists yet.
     */
    public JobInsightsResponse getCachedJobInsights(String jobName) {
        return insightCacheRepository.findById(jobName)
            .map(c -> {
                // Merge full build history from DB only (fast — no Jenkins call)
                List<JenkinsJob> history = buildRecordRepository
                    .findByJobNameOrderByTimestampAsc(jobName)
                    .stream()
                    .map(r -> new JenkinsJob(r.getJobName(), r.getStatus(), r.getTimestamp(), r.getDurationSeconds()))
                    .collect(Collectors.toList());
                return new JobInsightsResponse(
                    history,
                    c.getSlaBreach() != null && c.getSlaBreach(),
                    c.getConsecutiveFailures() != null ? c.getConsecutiveFailures() : 0,
                    c.getAnomaly() != null && c.getAnomaly(),
                    c.getInsight() != null ? c.getInsight() : "Analysis pending…",
                    c.getFailureProbability() != null ? c.getFailureProbability() : 0.0,
                    c.getRiskLevel() != null ? c.getRiskLevel() : "LOW",
                    c.getFlakinessScore() != null ? c.getFlakinessScore() : 0.0,
                    c.getFlaky() != null && c.getFlaky(),
                    c.getHealthScore() != null ? c.getHealthScore() : 50,
                    c.isSnoozed(),
                    c.getUpdatedAt()
                );
            })
            .orElseGet(() -> getJobInsights(jobName));  // cold start: run full pipeline once
    }

    /** Returns all actively-anomalous, non-snoozed jobs as fleet incidents. */
    public List<Map<String, Object>> getFleetIncidents() {
        return insightCacheRepository.findAll().stream()
            .filter(c -> Boolean.TRUE.equals(c.getAnomaly()) && !c.isSnoozed())
            .map(c -> {
                Map<String, Object> m = new HashMap<>();
                m.put("jobName",            c.getJobName());
                m.put("riskLevel",          c.getRiskLevel() != null ? c.getRiskLevel() : "LOW");
                m.put("consecutiveFailures", c.getConsecutiveFailures() != null ? c.getConsecutiveFailures() : 0);
                m.put("insight",            c.getInsight() != null ? c.getInsight() : "");
                m.put("updatedAt",          c.getUpdatedAt() != null ? c.getUpdatedAt().toString() : "");
                return m;
            })
            .collect(Collectors.toList());
    }

    /** Returns the last 10 insight snapshots for a job. */
    public List<JobInsightHistory> getInsightHistory(String jobName) {
        return insightHistoryRepository.findTop10ByJobNameOrderByRecordedAtDesc(jobName);
    }

    /**
     * Triggers a fresh analysis for one job and pushes via WebSocket.
     * Designed to be called from the Jenkins webhook handler (async-friendly).
     */
    public void refreshJobFromWebhook(String jobName) {
        try {
            evictInsightsCache(jobName);
            JobInsightsResponse insights = getJobInsights(jobName);
            insightsCache.put(jobName, insights);
            persistInsight(jobName, insights);
            log.info("[WEBHOOK] Refreshed insights for job={}", jobName);
        } catch (Exception e) {
            log.warn("[WEBHOOK] Failed to refresh insights for job={}: {}", jobName, e.getMessage());
        }
    }

    /** Snoozes a job for the given number of hours (suppresses alerts + badges). */
    public void snoozeJob(String jobName, int hours) {
        JobInsightCache cache = insightCacheRepository.findById(jobName)
            .orElseGet(() -> new JobInsightCache(jobName));
        cache.setSnoozedUntil(java.time.LocalDateTime.now().plusHours(hours));
        cache.setUpdatedAt(java.time.LocalDateTime.now());
        insightCacheRepository.save(cache);
        log.info("[SNOOZE] Snoozed job={} for {}h", jobName, hours);
    }

    /** Clears the snooze on a job. */
    public void unsnoozeJob(String jobName) {
        insightCacheRepository.findById(jobName).ifPresent(cache -> {
            cache.setSnoozedUntil(null);
            cache.setUpdatedAt(java.time.LocalDateTime.now());
            insightCacheRepository.save(cache);
            log.info("[SNOOZE] Unsnoozed job={}", jobName);
        });
    }

    public void recordJobMetrics(String jobName, String status, long durationSeconds, boolean anomalyDetected) {
        int statusValue = "SUCCESS".equalsIgnoreCase(status) ? 1 : 0;
        meterRegistry.gauge("jenkins_job_status", Tags.of("job", jobName), statusValue);
        meterRegistry.gauge("jenkins_job_duration_seconds", Tags.of("job", jobName), durationSeconds);
        meterRegistry.gauge("jenkins_job_anomaly", Tags.of("job", jobName), anomalyDetected ? 1 : 0);
        // Publish the configured SLA threshold so Prometheus can compare it against duration.
        // Value is 0 when SLA is disabled — the alert rule guards on sla > 0 so it won't fire.
        long slaThreshold = (slaDurationSeconds != null && slaDurationSeconds > 0) ? slaDurationSeconds : 0L;
        meterRegistry.gauge("jenkins_job_sla_seconds", Tags.of("job", jobName), slaThreshold);
    }
    
    // Method to manually trigger polling for frontend
    public StatusResponse triggerPoll() {
        try {
            pollJenkinsJob();
            List<JenkinsJob> jobs = getAllJobs();
            return StatusResponse.okWithJobs("Jenkins polling completed successfully", jobs);
        } catch (Exception e) {
            log.warn("[POLL] Jenkins polling failed: {}", e.getMessage());
            return StatusResponse.okWithJobs("Jenkins polling failed. Check server logs for details.",
                java.util.Collections.emptyList());
        }
    }

    public StatusResponse triggerBuild(String jobName) {
        try {
            HttpEntity<String> authEntity = buildAuthEntity();

            // 1. Fetch CSRF crumb
            String crumbUrl = jenkinsUrl + "/crumbIssuer/api/json";
            ResponseEntity<Map> crumbResponse = restTemplate.exchange(
                crumbUrl, HttpMethod.GET, authEntity, Map.class);
            Map crumbData = crumbResponse.getBody();

            // 2. Build trigger request with crumb header
            HttpHeaders headers = new HttpHeaders();
            String auth = jenkinsUser + ":" + jenkinsToken;
            headers.set("Authorization", "Basic " + Base64.getEncoder()
                .encodeToString(auth.getBytes(StandardCharsets.UTF_8)));
            if (crumbData != null && crumbData.get("crumb") != null) {
                String crumbField = (String) crumbData.get("crumbRequestField");
                String crumb = (String) crumbData.get("crumb");
                headers.set(crumbField != null ? crumbField : "Jenkins-Crumb", crumb);
            }
            HttpEntity<String> triggerEntity = new HttpEntity<>(headers);

            // 3. POST to /job/{name}/build
            String buildUrl = buildJobApiUrl(jobName, "build");
            restTemplate.exchange(buildUrl, HttpMethod.POST, triggerEntity, String.class);

            return StatusResponse.ok("Build triggered for job: " + jobName);
        } catch (Exception e) {
            log.warn("[BUILD] Failed to trigger build for job={}: {}", jobName, e.getMessage());
            return StatusResponse.error("Failed to trigger build. Check server logs for details.");
        }
    }

    public DebugConnectionResponse debugConnection() {
        int tokenLen = jenkinsToken != null ? jenkinsToken.length() : 0;
        try {
            String apiUrl = jenkinsUrl + "/api/json";
            HttpHeaders headers = new HttpHeaders();
            String auth = jenkinsUser + ":" + jenkinsToken;
            byte[] encodedAuth = Base64.getEncoder().encode(auth.getBytes(StandardCharsets.UTF_8));
            String authHeader = "Basic " + new String(encodedAuth);
            headers.set("Authorization", authHeader);
            HttpEntity<String> entity = new HttpEntity<>(headers);

            log.info("[DEBUG] Testing connection to: {}", apiUrl);
            log.info("[DEBUG] Auth header: {}...", authHeader.substring(0, 20));

            ResponseEntity<Map> response = restTemplate.exchange(apiUrl, HttpMethod.GET, entity, Map.class);
            @SuppressWarnings("unchecked")
            Map<String, Object> body = (Map<String, Object>) response.getBody();
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> jobs = body != null
                ? (List<Map<String, Object>>) body.get("jobs") : null;

            return new DebugConnectionResponse(jenkinsUrl, jenkinsUser, tokenLen,
                "SUCCESS", response.getStatusCode().value(),
                jobs != null ? jobs.size() : 0, jobs, null);
        } catch (Exception e) {
            log.warn("[DEBUG] Jenkins connection test failed: {}", e.getMessage());
            return new DebugConnectionResponse(jenkinsUrl, jenkinsUser, tokenLen,
                "FAILED", null, null, null, e.getClass().getSimpleName());
        }
    }

    private List<JenkinsJob> getJobBuildHistory(String jobName) {
        List<JenkinsJob> history = new java.util.ArrayList<>();
        try {
            String buildsUrl = jenkinsUrl + "/job/" + jobName + "/api/json?tree=builds[number,result,duration,timestamp]";
            ResponseEntity<Map> response = restTemplate.exchange(buildsUrl, HttpMethod.GET, buildAuthEntity(), Map.class);
            @SuppressWarnings("unchecked")
            Map<String, Object> body = (Map<String, Object>) response.getBody();
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> builds = (List<Map<String, Object>>) body.get("builds");

            if (builds != null) {
                for (Map<String, Object> build : builds) {
                    String status = (String) build.get("result");
                    if (status == null) continue; // skip in-progress
                    Integer buildNumber = toInteger(build.get("number"));
                    Long duration = ((Number) build.get("duration")).longValue() / 1000;
                    Long ts = ((Number) build.get("timestamp")).longValue();
                    LocalDateTime timestamp = LocalDateTime.ofInstant(Instant.ofEpochMilli(ts), ZoneId.systemDefault());

                    // Persist to DB if not already stored (idempotent)
                    if (buildNumber != null && !buildRecordRepository.existsByJobNameAndBuildNumber(jobName, buildNumber)) {
                        buildRecordRepository.save(new BuildRecord(jobName, buildNumber, status, duration, timestamp));
                    }
                }
            }

            // Return the full DB history (oldest first) — survives restarts
            buildRecordRepository.findByJobNameOrderByTimestampAsc(jobName)
                .forEach(r -> history.add(new JenkinsJob(r.getJobName(), r.getStatus(), r.getTimestamp(), r.getDurationSeconds())));

            log.info("[JENKINS] History for {}: {} builds (from DB)", jobName, history.size());
        } catch (Exception e) {
            log.info("[JENKINS] Failed to fetch build history for ", jobName + ": " + e.getMessage());
        }
        return history;
    }

    /**
     * Full ML + alert pipeline for one job. Results are cached for 30 s so that
     * rapid UI refreshes don't flood the ML service — background monitor calls
     * evict the cache entry when it finishes a fresh poll cycle.
     */
    @Cacheable(value = "jobInsights", key = "#jobName")
    public JobInsightsResponse getJobInsights(String jobName) {
        log.info("[JENKINS] Fetching job insights for: {}", jobName);
        List<JenkinsJob> jobs = getJobBuildHistory(jobName);
        boolean anomaly = false;
        boolean isFailure = false;
        String insight = "Normal";
        int streak = 0;
        boolean slaBreach = false;

        if (!jobs.isEmpty()) {
            JenkinsJob latest = jobs.get(jobs.size() - 1);
            String currentStatus = latest.getStatus();
            String previousStatus = lastKnownStatus.get(jobName);

            // Check for recovery: was failing, now success (no cooldown — recovery always fires once)
            boolean jobIsSnoozed = insightCacheRepository.findById(jobName)
                .map(JobInsightCache::isSnoozed).orElse(false);
            if ("SUCCESS".equalsIgnoreCase(currentStatus) && "FAILURE".equalsIgnoreCase(previousStatus)
                    && !jobIsSnoozed) {
                slackAlertService.sendRecoveryAlert(slackWebhookUrl, jobName, latest.getDuration(), appBaseUrl);
                lastAlertTime.remove(jobName); // reset cooldown so next failure alerts immediately
            }

            // ML anomaly detection
            if (mlCircuitOpen()) {
                log.debug("[ML-CB] Circuit open — skipping /analyze for job={}", jobName);
            } else {
                try {
                    Map<String, Object> request = new HashMap<>();
                    request.put("job_name", jobName);
                    request.put("durations", jobs.stream().map(JenkinsJob::getDuration).collect(Collectors.toList()));
                    request.put("statuses", jobs.stream().map(JenkinsJob::getStatus).collect(Collectors.toList()));
                    request.put("latest_status", currentStatus);
                    request.put("latest_duration", latest.getDuration());
                    HttpHeaders mlHeaders = new HttpHeaders();
                    mlHeaders.setContentType(MediaType.APPLICATION_JSON);
                    HttpEntity<Map<String, Object>> mlEntity = new HttpEntity<>(request, mlHeaders);
                    ResponseEntity<Map> mlResponse = restTemplate.postForEntity(mlServiceUrl, mlEntity, Map.class);
                    @SuppressWarnings("unchecked")
                    Map<String, Object> mlBody = (Map<String, Object>) mlResponse.getBody();
                    Object anomalies = mlBody.get("anomalies");
                    if (anomalies instanceof List && !((List<?>) anomalies).isEmpty()) {
                        anomaly = true;
                        log.info("[ANOMALY] ML detected anomaly in job: {}", jobName);
                    }
                    mlCallSucceeded();
                } catch (Exception e) {
                    mlCallFailed();
                    log.warn("ML service call failed: {}", e.getMessage());
                }
            }

            // SLA breach check
            slaBreach = slaDurationSeconds != null && slaDurationSeconds > 0
                && latest.getDuration() != null && latest.getDuration() > slaDurationSeconds;
            if (slaBreach) {
                log.info("[SLA] Breach for job={} duration={}s sla={}s", jobName, latest.getDuration(), slaDurationSeconds);
                if (!jobIsSnoozed && canAlert(jobName + "_sla")) {
                    slackAlertService.sendSlaBreachAlert(slackWebhookUrl, jobName, latest.getDuration(), slaDurationSeconds, appBaseUrl);
                    markAlerted(jobName + "_sla");
                }
            }

            // Failure always counts as anomaly
            if ("FAILURE".equalsIgnoreCase(currentStatus)) {
                anomaly = true;
                isFailure = true;
                log.info("[ANOMALY] Job failed: {}", jobName);
            }

            // Consecutive failure streak
            streak = computeConsecutiveFailures(jobName);

            // Call AI once if anomaly detected — fetch real build log first
            if (anomaly) {
                String buildLog = fetchBuildLog(jobName);
                insight = claudeInsightService.getInsight(jobName, latest.getDuration(), isFailure, buildLog);
                Optional<JobInsightCache> alertCache = insightCacheRepository.findById(jobName);
                boolean isSnoozed = alertCache.map(JobInsightCache::isSnoozed).orElse(false);
                if (isSnoozed) {
                    log.info("[ALERT] Suppressed — job={} is snoozed", jobName);
                } else if (canAlert(jobName)) {
                    String riskLevel = alertCache.map(c -> c.getRiskLevel() != null ? c.getRiskLevel() : "UNKNOWN").orElse("UNKNOWN");
                    String escalatedInsight = streak >= 3
                        ? String.format("🚨 %d consecutive failures — %s", streak, insight)
                        : insight;
                    if (isFailure) {
                        slackAlertService.sendBuildFailureAlert(slackWebhookUrl, jobName, latest.getDuration(), escalatedInsight, streak, riskLevel, appBaseUrl);
                    } else {
                        slackAlertService.sendAnomalyAlert(slackWebhookUrl, jobName, latest.getDuration(), escalatedInsight, streak, riskLevel, appBaseUrl);
                    }
                    markAlerted(jobName);
                    log.info("[ALERT] Slack alert sent for job={} streak={}", jobName, streak);
                } else {
                    log.info("[ALERT] Suppressed — cooldown active for job={}", jobName);
                }
            }

            lastKnownStatus.put(jobName, currentStatus);
        }

        // Failure prediction — requires ≥5 builds in history
        double failureProbability = 0.0;
        String riskLevel = "LOW";
        if (jobs.size() >= 5 && !mlCircuitOpen()) {
            try {
                String predictUrl = mlServiceUrl.replace("/analyze", "/predict-failure");
                List<Map<String, Object>> historyPayload = jobs.stream().map(j -> {
                    Map<String, Object> entry = new HashMap<>();
                    entry.put("duration", j.getDuration());
                    entry.put("status", "SUCCESS".equalsIgnoreCase(j.getStatus()) ? 1 : 0);
                    return entry;
                }).collect(Collectors.toList());
                Map<String, Object> predictRequest = new HashMap<>();
                predictRequest.put("job_name", jobName);
                predictRequest.put("history", historyPayload);
                HttpHeaders mlHeaders = new HttpHeaders();
                mlHeaders.setContentType(MediaType.APPLICATION_JSON);
                ResponseEntity<Map> predictResponse = restTemplate.postForEntity(
                    predictUrl, new HttpEntity<>(predictRequest, mlHeaders), Map.class);
                Map<String, Object> predictBody = (Map<String, Object>) predictResponse.getBody();
                if (predictBody != null && predictBody.get("prob_failure") instanceof Number) {
                    failureProbability = ((Number) predictBody.get("prob_failure")).doubleValue();
                    if (failureProbability >= 0.6) riskLevel = "HIGH";
                    else if (failureProbability >= 0.3) riskLevel = "MEDIUM";
                    log.info("[PREDICT] job={} prob_failure={} risk={}", jobName, failureProbability, riskLevel);
                }
                mlCallSucceeded();
            } catch (Exception e) {
                mlCallFailed();
                log.warn("[PREDICT] Failure prediction unavailable for {}: {}", jobName, e.getMessage());
            }
        } else if (mlCircuitOpen()) {
            log.debug("[ML-CB] Circuit open — skipping /predict-failure for job={}", jobName);
        }

        double flakinessScore = computeFlakiness(jobs);
        int healthScore = computeHealthScore(jobs, streak, riskLevel);
        log.info("[RESULT] job={} anomaly={} risk={} flakiness={} health={}", jobName, anomaly, riskLevel, flakinessScore, healthScore);
        return new JobInsightsResponse(jobs, slaBreach, streak, anomaly, insight,
            failureProbability, riskLevel, flakinessScore, flakinessScore > 0.4, healthScore, false,
            java.time.LocalDateTime.now());
    }

    public List<JenkinsJob> getMockJobs() {
        JenkinsJob frontend = new JenkinsJob("frontend-deploy", "SUCCESS", LocalDateTime.now().minusMinutes(5), 45L);
        frontend.setAnomaly(true);
        frontend.setRiskLevel("MEDIUM");
        frontend.setFailureProbability(0.38);
        frontend.setFlakinessScore(0.0);
        frontend.setFlaky(false);
        frontend.setConsecutiveFailures(0);
        frontend.setHealthScore(62);

        JenkinsJob backend = new JenkinsJob("backend-api", "FAILURE", LocalDateTime.now().minusMinutes(12), 30L);
        backend.setAnomaly(true);
        backend.setRiskLevel("HIGH");
        backend.setFailureProbability(0.81);
        backend.setFlakinessScore(0.5);
        backend.setFlaky(true);
        backend.setConsecutiveFailures(2);
        backend.setHealthScore(18);

        JenkinsJob ml = new JenkinsJob("ml-pipeline", "SUCCESS", LocalDateTime.now().minusMinutes(30), 90L);
        ml.setAnomaly(false);
        ml.setRiskLevel("LOW");
        ml.setFailureProbability(0.07);
        ml.setFlakinessScore(0.0);
        ml.setFlaky(false);
        ml.setConsecutiveFailures(0);
        ml.setHealthScore(94);

        return java.util.Arrays.asList(frontend, backend, ml);
    }

    /** Mock DORA metrics matching the three demo jobs — used by the demo mode tab. */
    public DoraMetricsResponse getMockDoraMetrics() {
        List<JobDoraMetrics> perJob = List.of(
            new JobDoraMetrics("frontend-deploy", 1.0,  0.0,  0.0,  0.73, 5, 5, 0, "Elite",  "N/A",    "Elite"),
            new JobDoraMetrics("backend-api",     0.5,  4.0, 40.0,  0.87, 5, 3, 2, "High",   "High",   "Medium"),
            new JobDoraMetrics("ml-pipeline",     0.9,  0.0,  0.0,  1.48, 5, 5, 0, "High",   "N/A",    "Elite")
        );
        return new DoraMetricsResponse(perJob, 0.80, 4.0, 13.3, 1.03, 13, 2, "30 (demo)");
    }

    public JobInsightsResponse getMockJobInsights(String jobName) {
        List<JenkinsJob> history = new java.util.ArrayList<>();
        boolean anomaly = false;
        String insight;
        double failureProbability;
        String riskLevel;
        int consecutiveFailures;

        switch (jobName) {
            case "frontend-deploy":
                history.add(new JenkinsJob(jobName, "SUCCESS", LocalDateTime.now().minusDays(5), 42L));
                history.add(new JenkinsJob(jobName, "SUCCESS", LocalDateTime.now().minusDays(4), 44L));
                history.add(new JenkinsJob(jobName, "SUCCESS", LocalDateTime.now().minusDays(3), 120L));
                history.add(new JenkinsJob(jobName, "SUCCESS", LocalDateTime.now().minusDays(2), 43L));
                history.add(new JenkinsJob(jobName, "SUCCESS", LocalDateTime.now().minusMinutes(5), 45L));
                anomaly = true;
                insight = "Anomaly detected: Build 3 days ago took 120s vs average of ~44s. Likely cause: npm dependency cache miss or slow registry response during install step.";
                failureProbability = 0.38; riskLevel = "MEDIUM"; consecutiveFailures = 0;
                break;
            case "backend-api":
                history.add(new JenkinsJob(jobName, "SUCCESS", LocalDateTime.now().minusDays(4), 55L));
                history.add(new JenkinsJob(jobName, "SUCCESS", LocalDateTime.now().minusDays(3), 58L));
                history.add(new JenkinsJob(jobName, "SUCCESS", LocalDateTime.now().minusDays(2), 52L));
                history.add(new JenkinsJob(jobName, "FAILURE", LocalDateTime.now().minusDays(1), 20L));
                history.add(new JenkinsJob(jobName, "FAILURE", LocalDateTime.now().minusMinutes(12), 30L));
                anomaly = true;
                insight = "FAILURE: 2 consecutive failures detected. Build exits early (30s vs normal 55s) suggesting startup crash. Likely cause: missing environment variable or database connection timeout on deploy. Check application logs for NullPointerException or connection refused errors.";
                failureProbability = 0.81; riskLevel = "HIGH"; consecutiveFailures = 2;
                break;
            case "ml-pipeline":
                history.add(new JenkinsJob(jobName, "SUCCESS", LocalDateTime.now().minusDays(5), 88L));
                history.add(new JenkinsJob(jobName, "SUCCESS", LocalDateTime.now().minusDays(4), 92L));
                history.add(new JenkinsJob(jobName, "SUCCESS", LocalDateTime.now().minusDays(3), 85L));
                history.add(new JenkinsJob(jobName, "SUCCESS", LocalDateTime.now().minusDays(2), 91L));
                history.add(new JenkinsJob(jobName, "SUCCESS", LocalDateTime.now().minusMinutes(30), 90L));
                anomaly = false;
                insight = "All builds healthy. Consistent duration ~90s across 5 builds. No anomalies detected.";
                failureProbability = 0.07; riskLevel = "LOW"; consecutiveFailures = 0;
                break;
            default:
                insight = "No mock data available for job: " + jobName;
                failureProbability = 0.0; riskLevel = "LOW"; consecutiveFailures = 0;
        }

        double mockFlakiness = "backend-api".equals(jobName) ? 0.5 : 0.0;
        int healthScore = computeHealthScore(history, consecutiveFailures, riskLevel);
        return new JobInsightsResponse(history, false, consecutiveFailures, anomaly, insight,
            failureProbability, riskLevel, mockFlakiness, mockFlakiness > 0.4, healthScore, false,
            java.time.LocalDateTime.now());
    }

    /**
     * Fetches pipeline stage breakdown for the latest build via the Pipeline API.
     * As a side-effect, persists each stage to the stage_history table so that
     * cross-build analytics accumulate over time.
     * Returns an empty list for freestyle jobs (they have no stages).
     */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> getJobStages(String jobName) {
        try {
            String url = jenkinsUrl + "/job/" + jobName + "/lastBuild/wfapi/describe";
            ResponseEntity<Map> response = restTemplate.exchange(url, HttpMethod.GET, buildAuthEntity(), Map.class);
            Map<String, Object> body = (Map<String, Object>) response.getBody();
            if (body == null) return java.util.Collections.emptyList();
            List<Map<String, Object>> raw = (List<Map<String, Object>>) body.get("stages");
            if (raw == null) return java.util.Collections.emptyList();

            // Extract build number from wfapi response ("id" field)
            Integer buildNumber = null;
            Object idObj = body.get("id");
            if (idObj != null) {
                try { buildNumber = Integer.parseInt(idObj.toString()); } catch (NumberFormatException ignored) {}
            }

            List<Map<String, Object>> stages = new java.util.ArrayList<>();
            for (Map<String, Object> s : raw) {
                String stageName   = (String) s.get("name");
                String stageStatus = (String) s.get("status");
                long   durSeconds  = s.get("durationMillis") instanceof Number
                    ? ((Number) s.get("durationMillis")).longValue() / 1000 : 0;

                Map<String, Object> stage = new HashMap<>();
                stage.put("name",            stageName);
                stage.put("status",          stageStatus);
                stage.put("durationMillis",  s.get("durationMillis"));
                stage.put("durationSeconds", durSeconds);
                stages.add(stage);

                // Persist to stage_history (idempotent — skip if already stored)
                if (buildNumber != null && stageName != null
                        && !stageRecordRepository.existsByJobNameAndBuildNumberAndStageName(
                                jobName, buildNumber, stageName)) {
                    stageRecordRepository.save(new com.example.crudspring.models.StageRecord(
                        jobName, buildNumber, stageName, durSeconds,
                        stageStatus != null ? stageStatus : "UNKNOWN",
                        java.time.LocalDateTime.now()
                    ));
                }
            }
            log.info("[STAGES] job={} stages={} build={}", jobName, stages.size(), buildNumber);
            return stages;
        } catch (Exception e) {
            log.debug("[STAGES] Not available for job={}: {}", jobName, e.getMessage());
            return java.util.Collections.emptyList();
        }
    }

    /**
     * Aggregates stage_history records for a job into cross-build analytics.
     * Returns per-stage avg/max duration, failure rate, % of pipeline, and
     * duration sparkline history. Sorted slowest-first.
     */
    public StageAnalyticsResponse getStageAnalytics(String jobName) {
        List<com.example.crudspring.models.StageRecord> records =
            stageRecordRepository.findByJobNameOrderByBuildNumberAsc(jobName);

        if (records.isEmpty()) {
            return new StageAnalyticsResponse(jobName, 0, java.util.Collections.emptyList(), null, null);
        }

        // Group by stage name (preserve insertion order for first-seen ordering)
        java.util.LinkedHashMap<String, List<com.example.crudspring.models.StageRecord>> byStage =
            new java.util.LinkedHashMap<>();
        for (com.example.crudspring.models.StageRecord r : records) {
            byStage.computeIfAbsent(r.getStageName(), k -> new ArrayList<>()).add(r);
        }

        // Distinct build count
        long buildsAnalyzed = records.stream()
            .map(com.example.crudspring.models.StageRecord::getBuildNumber)
            .distinct().count();

        // Compute per-stage stats
        List<StageStats> stats = new ArrayList<>();
        double totalAvgPipeline = 0;

        for (Map.Entry<String, List<com.example.crudspring.models.StageRecord>> entry : byStage.entrySet()) {
            List<com.example.crudspring.models.StageRecord> stageRecs = entry.getValue();
            double avg = stageRecs.stream().mapToLong(com.example.crudspring.models.StageRecord::getDurationSeconds).average().orElse(0);
            long   max = stageRecs.stream().mapToLong(com.example.crudspring.models.StageRecord::getDurationSeconds).max().orElse(0);
            long   failures = stageRecs.stream().filter(r -> "FAILED".equalsIgnoreCase(r.getStatus())).count();
            double failRate = stageRecs.isEmpty() ? 0 : (double) failures / stageRecs.size();

            List<Long> history = stageRecs.stream()
                .map(com.example.crudspring.models.StageRecord::getDurationSeconds)
                .collect(Collectors.toList());
            if (history.size() > 20) history = history.subList(history.size() - 20, history.size());

            stats.add(new StageStats(entry.getKey(), round2(avg), max,
                stageRecs.size(), (int) failures, round2(failRate), 0.0, history));
            totalAvgPipeline += avg;
        }

        // Fill in % of pipeline now that we have totals
        final double total = totalAvgPipeline > 0 ? totalAvgPipeline : 1;
        stats = stats.stream()
            .map(s -> new StageStats(s.stageName(), s.avgDurationSeconds(), s.maxDurationSeconds(),
                s.totalRuns(), s.failureCount(), s.failureRate(),
                round2(s.avgDurationSeconds() / total * 100), s.durationHistory()))
            .sorted((a, b) -> Double.compare(b.avgDurationSeconds(), a.avgDurationSeconds()))
            .collect(Collectors.toList());

        String bottleneck      = stats.isEmpty() ? null : stats.get(0).stageName();
        String failureHotspot  = stats.stream()
            .filter(s -> s.failureCount() > 0)
            .max(java.util.Comparator.comparingDouble(StageStats::failureRate))
            .map(StageStats::stageName).orElse(null);

        return new StageAnalyticsResponse(jobName, (int) buildsAnalyzed, stats, bottleneck, failureHotspot);
    }

    // ── DORA Metrics ─────────────────────────────────────────────────────────────

    /**
     * Computes the four DORA metrics from persisted build history (30-day window).
     * No Jenkins or ML calls — pure DB computation, always fast.
     */
    public DoraMetricsResponse computeDoraMetrics() {
        LocalDateTime windowStart = LocalDateTime.now().minusDays(30);

        // All distinct job names that have build records
        List<String> jobNames = buildRecordRepository.findAll().stream()
            .map(com.example.crudspring.models.BuildRecord::getJobName)
            .distinct()
            .sorted()
            .collect(Collectors.toList());

        List<JobDoraMetrics> perJob = new ArrayList<>();

        for (String job : jobNames) {
            List<com.example.crudspring.models.BuildRecord> records =
                buildRecordRepository.findByJobNameOrderByTimestampAsc(job).stream()
                    .filter(r -> r.getTimestamp() != null && r.getTimestamp().isAfter(windowStart))
                    .collect(Collectors.toList());

            if (records.isEmpty()) continue;

            int totalBuilds  = records.size();
            int successCount = (int) records.stream().filter(r -> "SUCCESS".equalsIgnoreCase(r.getStatus())).count();
            int failureCount = (int) records.stream().filter(r -> "FAILURE".equalsIgnoreCase(r.getStatus())).count();

            // Deploy frequency: successful builds / days in window (min 1 day)
            LocalDateTime firstBuild = records.get(0).getTimestamp();
            double daysInWindow = Math.max(1.0, ChronoUnit.HOURS.between(firstBuild, LocalDateTime.now()) / 24.0);
            double deployFreqPerDay = successCount / daysInWindow;

            // Lead time (proxy): avg duration of SUCCESS builds, in minutes
            double leadTimeMinutes = records.stream()
                .filter(r -> "SUCCESS".equalsIgnoreCase(r.getStatus()) && r.getDurationSeconds() != null)
                .mapToLong(com.example.crudspring.models.BuildRecord::getDurationSeconds)
                .average()
                .orElse(0.0) / 60.0;

            // MTTR: time from first FAILURE in a streak to next SUCCESS, in hours
            double mttrHours = computeMttr(records);

            // Change failure rate: % of builds that failed
            double changeFailureRate = totalBuilds > 0 ? (double) failureCount / totalBuilds * 100.0 : 0.0;

            perJob.add(new JobDoraMetrics(
                job, deployFreqPerDay, mttrHours, changeFailureRate, leadTimeMinutes,
                totalBuilds, successCount, failureCount,
                classifyDeployFreq(deployFreqPerDay),
                classifyMttr(mttrHours),
                classifyCfr(changeFailureRate)
            ));
        }

        if (perJob.isEmpty()) {
            return new DoraMetricsResponse(perJob, 0, 0, 0, 0, 0, 0, "30");
        }

        double fleetDeployFreq  = round2(perJob.stream().mapToDouble(JobDoraMetrics::deployFreqPerDay).average().orElse(0));
        double fleetMttr        = round2(perJob.stream().filter(j -> j.mttrHours() > 0).mapToDouble(JobDoraMetrics::mttrHours).average().orElse(0));
        double fleetCfr         = round2(perJob.stream().mapToDouble(JobDoraMetrics::changeFailureRate).average().orElse(0));
        double fleetLeadTime    = round2(perJob.stream().filter(j -> j.leadTimeMinutes() > 0).mapToDouble(JobDoraMetrics::leadTimeMinutes).average().orElse(0));
        int    totalDeployments = perJob.stream().mapToInt(JobDoraMetrics::successCount).sum();
        int    totalFailures    = perJob.stream().mapToInt(JobDoraMetrics::failureCount).sum();

        return new DoraMetricsResponse(perJob, fleetDeployFreq, fleetMttr, fleetCfr, fleetLeadTime,
            totalDeployments, totalFailures, "30");
    }

    /** Average time (hours) from first failure in a streak to the next success. */
    private double computeMttr(List<com.example.crudspring.models.BuildRecord> records) {
        List<Long> gaps = new ArrayList<>();
        LocalDateTime failureStart = null;
        for (com.example.crudspring.models.BuildRecord r : records) {
            if ("FAILURE".equalsIgnoreCase(r.getStatus())) {
                if (failureStart == null) failureStart = r.getTimestamp();
            } else if ("SUCCESS".equalsIgnoreCase(r.getStatus()) && failureStart != null) {
                long gapMs = ChronoUnit.MILLIS.between(failureStart, r.getTimestamp());
                if (gapMs > 0) gaps.add(gapMs);
                failureStart = null;
            }
        }
        return round2(gaps.stream().mapToLong(Long::longValue).average().orElse(0.0) / 3_600_000.0);
    }

    private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }

    // DORA performance classifications (State of DevOps 2023)
    private static String classifyDeployFreq(double perDay) {
        if (perDay >= 1.0)   return "Elite";
        if (perDay >= 0.14)  return "High";    // ~once/week
        if (perDay >= 0.033) return "Medium";  // ~once/month
        return "Low";
    }

    private static String classifyMttr(double hours) {
        if (hours == 0)   return "N/A";
        if (hours < 1.0)  return "Elite";
        if (hours < 24.0) return "High";
        if (hours < 168.0)return "Medium";     // 1 week
        return "Low";
    }

    private static String classifyCfr(double pct) {
        if (pct <= 5)  return "Elite";
        if (pct <= 15) return "High";
        if (pct <= 45) return "Medium";
        return "Low";
    }

    /**
     * Fetches the last build console log from Jenkins.
     * Returns empty string if unavailable (Jenkins down, no builds yet, etc.).
     */
    private String fetchBuildLog(String jobName) {
        try {
            String logUrl = jenkinsUrl + "/job/" + jobName + "/lastBuild/consoleText";
            ResponseEntity<String> response = restTemplate.exchange(
                logUrl, HttpMethod.GET, buildAuthEntity(), String.class
            );
            String log = response.getBody();
            return ClaudeInsightService.truncateLog(log);
        } catch (Exception e) {
            log.warn("[JENKINS] Could not fetch build log for {}: {}", jobName, e.getMessage());
            return "";
        }
    }
} 
