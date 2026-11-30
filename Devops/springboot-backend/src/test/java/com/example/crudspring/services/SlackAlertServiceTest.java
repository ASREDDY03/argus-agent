package com.example.crudspring.services;

import com.example.crudspring.models.AlertRecord;
import com.example.crudspring.repository.AlertRecordRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Unit tests for SlackAlertService.
 * Uses Mockito — no Spring context, no network.
 * Covers: persistence (always fires), Slack HTTP skip on blank webhook,
 *         alert type strings, Block Kit payload structure, app URL inclusion,
 *         and repo-failure swallowing.
 */
@ExtendWith(MockitoExtension.class)
class SlackAlertServiceTest {

    @Mock AlertRecordRepository alertRecordRepository;
    @Mock RestTemplate          mockRestTemplate;

    private SlackAlertService service;

    static final String WEBHOOK = "https://hooks.slack.com/T/B/X";
    static final String APP_URL = "http://argus.example.com";

    @BeforeEach
    void setUp() {
        service = new SlackAlertService(alertRecordRepository);
        // Replace the internally constructed RestTemplate so we can verify HTTP calls
        ReflectionTestUtils.setField(service, "restTemplate", mockRestTemplate);
    }

    // ── Persistence — always fires regardless of webhook ─────────────────────

    @Test
    void sendBuildFailureAlert_persistsWithCorrectType() {
        service.sendBuildFailureAlert(null, "my-job", 30L, "OOM error", 2, "HIGH", null);

        ArgumentCaptor<AlertRecord> captor = ArgumentCaptor.forClass(AlertRecord.class);
        verify(alertRecordRepository).save(captor.capture());
        assertThat(captor.getValue().getAlertType()).isEqualTo("FAILURE");
        assertThat(captor.getValue().getJobName()).isEqualTo("my-job");
        assertThat(captor.getValue().getMessage()).contains("my-job");
    }

    @Test
    void sendAnomalyAlert_persistsWithCorrectType() {
        service.sendAnomalyAlert(null, "slow-job", 120L, "Duration spike", 0, "MEDIUM", null);

        ArgumentCaptor<AlertRecord> captor = ArgumentCaptor.forClass(AlertRecord.class);
        verify(alertRecordRepository).save(captor.capture());
        assertThat(captor.getValue().getAlertType()).isEqualTo("ANOMALY");
    }

    @Test
    void sendRecoveryAlert_persistsWithCorrectType() {
        service.sendRecoveryAlert(null, "my-job", 25L, null);

        ArgumentCaptor<AlertRecord> captor = ArgumentCaptor.forClass(AlertRecord.class);
        verify(alertRecordRepository).save(captor.capture());
        assertThat(captor.getValue().getAlertType()).isEqualTo("RECOVERY");
    }

    @Test
    void sendSlaBreachAlert_persistsWithCorrectType() {
        service.sendSlaBreachAlert(null, "my-job", 95L, 60L, null);

        ArgumentCaptor<AlertRecord> captor = ArgumentCaptor.forClass(AlertRecord.class);
        verify(alertRecordRepository).save(captor.capture());
        assertThat(captor.getValue().getAlertType()).isEqualTo("SLA_BREACH");
        assertThat(captor.getValue().getMessage()).contains("95");
        assertThat(captor.getValue().getMessage()).contains("60");
    }

    // ── Slack HTTP call skipped when webhook is null or blank ─────────────────

    @Test
    void sendBuildFailureAlert_skipsHttpWhenWebhookIsNull() {
        service.sendBuildFailureAlert(null, "my-job", 30L, "insight", 1, "HIGH", null);
        verifyNoInteractions(mockRestTemplate);
    }

    @Test
    void sendBuildFailureAlert_skipsHttpWhenWebhookIsBlank() {
        service.sendBuildFailureAlert("   ", "my-job", 30L, "insight", 0, "LOW", null);
        verifyNoInteractions(mockRestTemplate);
    }

    @Test
    void sendAnomalyAlert_skipsHttpWhenWebhookIsNull() {
        service.sendAnomalyAlert(null, "my-job", 30L, "insight", 0, "MEDIUM", null);
        verifyNoInteractions(mockRestTemplate);
    }

    @Test
    void sendRecoveryAlert_skipsHttpWhenWebhookIsNull() {
        service.sendRecoveryAlert(null, "my-job", 30L, null);
        verifyNoInteractions(mockRestTemplate);
    }

    @Test
    void sendSlaBreachAlert_skipsHttpWhenWebhookIsNull() {
        service.sendSlaBreachAlert(null, "my-job", 95L, 60L, null);
        verifyNoInteractions(mockRestTemplate);
    }

    // ── Slack HTTP call fires when webhook is configured ──────────────────────

    @Test
    void sendBuildFailureAlert_postsToSlackWhenWebhookConfigured() {
        when(mockRestTemplate.postForEntity(anyString(), any(), any()))
            .thenReturn(ResponseEntity.ok("ok"));

        service.sendBuildFailureAlert(WEBHOOK, "my-job", 30L, "insight", 2, "HIGH", null);

        verify(mockRestTemplate).postForEntity(eq(WEBHOOK), any(), eq(String.class));
    }

    @Test
    void sendSlaBreachAlert_postsToSlackWhenWebhookConfigured() {
        when(mockRestTemplate.postForEntity(anyString(), any(), any()))
            .thenReturn(ResponseEntity.ok("ok"));

        service.sendSlaBreachAlert(WEBHOOK, "my-job", 95L, 60L, null);

        verify(mockRestTemplate).postForEntity(anyString(), any(), eq(String.class));
    }

    // ── Block Kit payload structure ───────────────────────────────────────────

    @Test
    void sendBuildFailureAlert_payloadContainsJobNameAndInsight() {
        ArgumentCaptor<org.springframework.http.HttpEntity> bodyCaptor =
            ArgumentCaptor.forClass(org.springframework.http.HttpEntity.class);
        when(mockRestTemplate.postForEntity(anyString(), any(), any()))
            .thenReturn(ResponseEntity.ok("ok"));

        service.sendBuildFailureAlert(WEBHOOK, "pipeline-x", 45L, "OOM error", 3, "HIGH", null);

        verify(mockRestTemplate).postForEntity(anyString(), bodyCaptor.capture(), eq(String.class));
        String payload = bodyCaptor.getValue().getBody().toString();
        assertThat(payload).contains("pipeline-x");
        assertThat(payload).contains("OOM error");
        assertThat(payload).contains("45");
        assertThat(payload).contains("#FF0000");     // failure colour
    }

    @Test
    void sendBuildFailureAlert_payloadIncludesStreakWhenNonZero() {
        ArgumentCaptor<org.springframework.http.HttpEntity> bodyCaptor =
            ArgumentCaptor.forClass(org.springframework.http.HttpEntity.class);
        when(mockRestTemplate.postForEntity(anyString(), any(), any()))
            .thenReturn(ResponseEntity.ok("ok"));

        service.sendBuildFailureAlert(WEBHOOK, "my-job", 30L, "insight", 5, "HIGH", null);

        verify(mockRestTemplate).postForEntity(anyString(), bodyCaptor.capture(), eq(String.class));
        String payload = bodyCaptor.getValue().getBody().toString();
        assertThat(payload).contains("5");           // streak count
        assertThat(payload).contains("HIGH");
    }

    @Test
    void sendBuildFailureAlert_payloadIncludesAppUrlWhenConfigured() {
        ArgumentCaptor<org.springframework.http.HttpEntity> bodyCaptor =
            ArgumentCaptor.forClass(org.springframework.http.HttpEntity.class);
        when(mockRestTemplate.postForEntity(anyString(), any(), any()))
            .thenReturn(ResponseEntity.ok("ok"));

        service.sendBuildFailureAlert(WEBHOOK, "my-job", 30L, "insight", 1, "HIGH", APP_URL);

        verify(mockRestTemplate).postForEntity(anyString(), bodyCaptor.capture(), eq(String.class));
        String payload = bodyCaptor.getValue().getBody().toString();
        assertThat(payload).contains(APP_URL);       // deep-link present
        assertThat(payload).contains("actions");     // Block Kit actions block
    }

    @Test
    void sendBuildFailureAlert_payloadOmitsActionsWhenNoAppUrl() {
        ArgumentCaptor<org.springframework.http.HttpEntity> bodyCaptor =
            ArgumentCaptor.forClass(org.springframework.http.HttpEntity.class);
        when(mockRestTemplate.postForEntity(anyString(), any(), any()))
            .thenReturn(ResponseEntity.ok("ok"));

        service.sendBuildFailureAlert(WEBHOOK, "my-job", 30L, "insight", 1, "HIGH", null);

        verify(mockRestTemplate).postForEntity(anyString(), bodyCaptor.capture(), eq(String.class));
        String payload = bodyCaptor.getValue().getBody().toString();
        assertThat(payload).doesNotContain("\"actions\"");
    }

    @Test
    void sendAnomalyAlert_usesOrangeColour() {
        ArgumentCaptor<org.springframework.http.HttpEntity> bodyCaptor =
            ArgumentCaptor.forClass(org.springframework.http.HttpEntity.class);
        when(mockRestTemplate.postForEntity(anyString(), any(), any()))
            .thenReturn(ResponseEntity.ok("ok"));

        service.sendAnomalyAlert(WEBHOOK, "my-job", 120L, "Duration spike", 0, "MEDIUM", null);

        verify(mockRestTemplate).postForEntity(anyString(), bodyCaptor.capture(), eq(String.class));
        String payload = bodyCaptor.getValue().getBody().toString();
        assertThat(payload).contains("#FF9900");     // anomaly colour
    }

    @Test
    void sendRecoveryAlert_usesGreenColourAndIncludesDuration() {
        ArgumentCaptor<org.springframework.http.HttpEntity> bodyCaptor =
            ArgumentCaptor.forClass(org.springframework.http.HttpEntity.class);
        when(mockRestTemplate.postForEntity(anyString(), any(), any()))
            .thenReturn(ResponseEntity.ok("ok"));

        service.sendRecoveryAlert(WEBHOOK, "my-job", 25L, null);

        verify(mockRestTemplate).postForEntity(anyString(), bodyCaptor.capture(), eq(String.class));
        String payload = bodyCaptor.getValue().getBody().toString();
        assertThat(payload).contains("#36A64F");     // recovery colour
        assertThat(payload).contains("25");
    }

    @Test
    void sendSlaBreachAlert_includesActualAndThresholdDurations() {
        ArgumentCaptor<org.springframework.http.HttpEntity> bodyCaptor =
            ArgumentCaptor.forClass(org.springframework.http.HttpEntity.class);
        when(mockRestTemplate.postForEntity(anyString(), any(), any()))
            .thenReturn(ResponseEntity.ok("ok"));

        service.sendSlaBreachAlert(WEBHOOK, "my-job", 95L, 60L, null);

        verify(mockRestTemplate).postForEntity(anyString(), bodyCaptor.capture(), eq(String.class));
        String payload = bodyCaptor.getValue().getBody().toString();
        assertThat(payload).contains("#9333ea");     // SLA colour
        assertThat(payload).contains("95");
        assertThat(payload).contains("60");
    }

    // ── Repository failure is swallowed ───────────────────────────────────────

    @Test
    void sendBuildFailureAlert_swallowsRepositoryException() {
        doThrow(new RuntimeException("DB down")).when(alertRecordRepository).save(any());

        // Should not propagate the exception
        service.sendBuildFailureAlert(null, "my-job", 30L, "insight", 0, "LOW", null);
    }

    // ── Payload does not break on special characters ──────────────────────────

    @Test
    void sendBuildFailureAlert_persistsEvenWhenInsightContainsSpecialChars() {
        service.sendBuildFailureAlert(null, "my-job", 30L, "Error: \"file not found\"\nRetry step 2", 0, "LOW", null);
        verify(alertRecordRepository).save(any());
    }
}
