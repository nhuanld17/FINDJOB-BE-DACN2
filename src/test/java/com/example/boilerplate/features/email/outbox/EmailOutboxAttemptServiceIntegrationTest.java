package com.example.boilerplate.features.email.outbox;

import com.example.boilerplate.features.email.outbox.config.EmailOutboxProperties;
import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import com.example.boilerplate.features.email.outbox.entity.EmailOutboxStatus;
import com.example.boilerplate.features.email.outbox.model.ClaimedEmailTask;
import com.example.boilerplate.features.email.outbox.model.CreateEmailOutboxCommand;
import com.example.boilerplate.features.email.outbox.repository.EmailOutboxRepository;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxAttemptService;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxService;
import com.example.boilerplate.infrastructure.mail.MailDeliveryException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Kiểm tra claim/completion thật trên PostgreSQL, không thay bằng mock. */
@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "app.email-outbox.processing-lease=10m",
        "app.email-outbox.retry-delays[0]=10ms"
})
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnableConfigurationProperties(EmailOutboxProperties.class)
@Import({
        EmailOutboxService.class,
        EmailOutboxAttemptService.class,
        EmailOutboxAttemptServiceIntegrationTest.JacksonTestConfiguration.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class EmailOutboxAttemptServiceIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("findjob_outbox_attempt_test")
                    .withUsername("test")
                    .withPassword("test")
                    // Native query FROM outbox phải dùng cùng schema với Flyway.
                    .withUrlParam("currentSchema", "find-job");

    @DynamicPropertySource
    static void configurePostgres(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private EmailOutboxAttemptService attemptService;

    @Autowired
    private EmailOutboxService outboxService;

    @Autowired
    private EmailOutboxRepository repository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void onlyCurrentProcessingTokenCanMarkEmailAsSent() {
        Long outboxId = createQueuedEmail(1);

        ClaimedEmailTask claimed = attemptService.claimEmail(outboxId).orElseThrow();
        assertThat(attemptService.claimEmail(outboxId)).isEmpty();

        ClaimedEmailTask staleWorker = new ClaimedEmailTask(
                claimed.outboxId(),
                claimed.eventType(),
                claimed.payload(),
                UUID.randomUUID(),
                claimed.retryCount(),
                claimed.maxRetries()
        );
        assertThat(attemptService.markEmailAsSent(staleWorker)).isFalse();
        assertThat(attemptService.markEmailAsSent(claimed)).isTrue();

        EmailOutbox persisted = repository.findById(outboxId).orElseThrow();
        assertThat(persisted.getStatus()).isEqualTo(EmailOutboxStatus.SENT);
        assertThat(persisted.getProcessingToken()).isNull();
        assertThat(persisted.getLeaseUntil()).isNull();
    }

    @Test
    void failureSchedulesOneRetryThenMarksEmailFailed() {
        Long outboxId = createQueuedEmail(1);

        ClaimedEmailTask firstAttempt = attemptService.claimEmail(outboxId).orElseThrow();
        assertThat(attemptService.recordEmailFailure(
                firstAttempt,
                MailDeliveryException.retryable(
                        "BREVO_HTTP_503",
                        "temporary Brevo failure",
                        null,
                        null
                )
        )).isTrue();

        EmailOutbox pending = repository.findById(outboxId).orElseThrow();
        assertThat(pending.getStatus()).isEqualTo(EmailOutboxStatus.PENDING);
        assertThat(pending.getRetryCount()).isEqualTo(1);
        assertThat(pending.getNextRetryAt()).isNotNull();
        assertThat(pending.getProcessingToken()).isNull();

        // Giả lập relay của Đợt 2 đã tới hạn và chuyển row retry sang QUEUED.
        inTransaction(() -> repository.findById(outboxId).orElseThrow().markQueued());

        ClaimedEmailTask secondAttempt = attemptService.claimEmail(outboxId).orElseThrow();
        assertThat(attemptService.recordEmailFailure(
                secondAttempt,
                MailDeliveryException.retryable(
                        "BREVO_HTTP_503",
                        "Brevo still unavailable",
                        null,
                        null
                )
        )).isTrue();

        EmailOutbox failed = repository.findById(outboxId).orElseThrow();
        assertThat(failed.getStatus()).isEqualTo(EmailOutboxStatus.FAILED);
        assertThat(failed.getRetryCount()).isEqualTo(2);
        assertThat(failed.getNextRetryAt()).isNull();
        assertThat(failed.getProcessingToken()).isNull();
    }

    @Test
    void permanentFailureMarksEmailFailedWithoutSchedulingRetry() {
        Long outboxId = createQueuedEmail(3);
        ClaimedEmailTask attempt = attemptService.claimEmail(outboxId).orElseThrow();

        assertThat(attemptService.recordEmailFailure(
                attempt,
                MailDeliveryException.permanent(
                        "BREVO_HTTP_400",
                        "invalid recipient",
                        null
                )
        )).isTrue();

        EmailOutbox failed = repository.findById(outboxId).orElseThrow();
        assertThat(failed.getStatus()).isEqualTo(EmailOutboxStatus.FAILED);
        assertThat(failed.getRetryCount()).isEqualTo(1);
        assertThat(failed.getNextRetryAt()).isNull();
        assertThat(failed.getLastError()).contains("BREVO_HTTP_400");
    }

    @Test
    void providerRetryAfterOverridesShorterConfiguredBackoff() {
        Long outboxId = createQueuedEmail(3);
        ClaimedEmailTask attempt = attemptService.claimEmail(outboxId).orElseThrow();
        Instant beforeFailure = Instant.now();

        assertThat(attemptService.recordEmailFailure(
                attempt,
                MailDeliveryException.retryable(
                        "BREVO_HTTP_429",
                        "rate limited",
                        Duration.ofSeconds(2),
                        null
                )
        )).isTrue();

        EmailOutbox pending = repository.findById(outboxId).orElseThrow();
        assertThat(pending.getStatus()).isEqualTo(EmailOutboxStatus.PENDING);
        assertThat(pending.getNextRetryAt())
                .isAfterOrEqualTo(beforeFailure.plusSeconds(2));
    }

    @Test
    void otpIsFailedWhenItWouldExpireBeforeNextRetry() {
        Long outboxId = createQueuedEmail(
                "otp",
                Map.of("username", "Alice", "otp", "123456"),
                Instant.now().plusSeconds(1),
                3
        );
        ClaimedEmailTask attempt = attemptService.claimEmail(outboxId).orElseThrow();

        assertThat(attemptService.recordEmailFailure(
                attempt,
                MailDeliveryException.retryable(
                        "BREVO_HTTP_429",
                        "rate limited",
                        Duration.ofSeconds(2),
                        null
                )
        )).isTrue();

        EmailOutbox failed = repository.findById(outboxId).orElseThrow();
        assertThat(failed.getStatus()).isEqualTo(EmailOutboxStatus.FAILED);
        assertThat(failed.getRetryCount()).isEqualTo(1);
        assertThat(failed.getNextRetryAt()).isNull();
        assertThat(failed.getLastError()).startsWith("OTP_EXPIRES_BEFORE_RETRY");
    }

    /** Tạo row QUEUED trong một transaction đã commit trước khi claim. */
    private Long createQueuedEmail(int maxRetries) {
        return createQueuedEmail(
                "welcome",
                Map.of("username", "Alice"),
                null,
                maxRetries
        );
    }

    /** Tạo row QUEUED với template và hạn sử dụng cụ thể. */
    private Long createQueuedEmail(
            String templateName,
            Map<String, Object> variables,
            Instant expiresAt,
            int maxRetries
    ) {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        return transaction.execute(ignored -> {
            EmailOutbox outbox = outboxService.enqueue(new CreateEmailOutboxCommand(
                    "EMAIL",
                    "USER",
                    42L,
                    "alice@example.com",
                    templateName,
                    variables,
                    expiresAt,
                    maxRetries
            ));
            outbox.markQueued();
            return outbox.getId();
        });
    }

    /** Chạy thay đổi entity trong một transaction riêng và commit ngay. */
    private void inTransaction(Runnable action) {
        new TransactionTemplate(transactionManager).executeWithoutResult(ignored -> action.run());
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class JacksonTestConfiguration {

        @Bean
        ObjectMapper testObjectMapper() {
            return JsonMapper.builder().findAndAddModules().build();
        }
    }
}
