package com.example.boilerplate.features.email.outbox.recovery;

import com.example.boilerplate.features.email.outbox.config.EmailOutboxProperties;
import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import com.example.boilerplate.features.email.outbox.entity.EmailOutboxStatus;
import com.example.boilerplate.features.email.outbox.model.ClaimedEmailTask;
import com.example.boilerplate.features.email.outbox.model.CreateEmailOutboxCommand;
import com.example.boilerplate.features.email.outbox.model.EmailRecoveryAction;
import com.example.boilerplate.features.email.outbox.producer.EmailOutboxStreamProducer;
import com.example.boilerplate.features.email.outbox.repository.EmailOutboxRepository;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxAttemptService;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxRelayService;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessagesSummary;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.connection.stream.StringRecord;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/** Kiểm tra recovery thật từ Redis PEL sang PostgreSQL hoặc transport DLQ. */
@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "app.email-outbox.stream-key=test:email:outbox:recovery",
        "app.email-outbox.transport-dlq-stream-key=test:email:outbox:dlq",
        "app.email-outbox.consumer-group=test-email-workers",
        "app.email-outbox.reclaimer-consumer-name=test-email-reclaimer",
        "app.email-outbox.reclaimer-batch-size=10",
        "app.email-outbox.processing-lease=100ms",
        "app.email-outbox.retry-delays[0]=10ms"
})
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ImportAutoConfiguration(RedisAutoConfiguration.class)
@EnableConfigurationProperties(EmailOutboxProperties.class)
@Import({
        EmailOutboxService.class,
        EmailOutboxStreamProducer.class,
        EmailOutboxRelayService.class,
        EmailOutboxAttemptService.class,
        EmailOutboxRecoveryService.class,
        EmailOutboxRecoveryIntegrationTest.JacksonTestConfiguration.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class EmailOutboxRecoveryIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("findjob_outbox_recovery_test")
                    .withUsername("test")
                    .withPassword("test")
                    .withUrlParam("currentSchema", "find-job");

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
                    .withExposedPorts(6379);

    @DynamicPropertySource
    static void configureContainers(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", REDIS::getFirstMappedPort);
        registry.add("spring.data.redis.password", () -> "");
        registry.add("spring.data.redis.database", () -> 0);
    }

    @Autowired
    private EmailOutboxService outboxService;

    @Autowired
    private EmailOutboxRelayService relayService;

    @Autowired
    private EmailOutboxAttemptService attemptService;

    @Autowired
    private EmailOutboxRecoveryService recoveryService;

    @Autowired
    private EmailOutboxStreamProducer streamProducer;

    @Autowired
    private EmailOutboxRepository repository;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private EmailOutboxProperties properties;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private EmailOutboxPendingReclaimer reclaimer;

    @BeforeEach
    void setUp() {
        repository.deleteAll();
        redisTemplate.delete(List.of(
                properties.getStreamKey(),
                properties.getTransportDlqStreamKey()
        ));
        reclaimer = new EmailOutboxPendingReclaimer(
                redisTemplate,
                properties,
                recoveryService,
                streamProducer
        );
    }

    @Test
    void abandonedQueuedEntryReturnsToPendingAndIsAcked() {
        Long outboxId = createPendingEmail();
        assertThat(relayService.pushPendingEmailBatchToRedis()).isEqualTo(1);
        deliverOneEntryToDeadWorker();
        waitUntilRecoverable();

        assertThat(reclaimer.recoverOnePage()).isEqualTo(1);

        EmailOutbox recovered = repository.findById(outboxId).orElseThrow();
        assertThat(recovered.getStatus()).isEqualTo(EmailOutboxStatus.PENDING);
        assertThat(recovered.getRetryCount()).isZero();
        assertThat(recovered.getNextRetryAt()).isNotNull();
        assertThat(pendingCount()).isZero();
    }

    @Test
    void expiredProcessingLeaseReturnsToPendingAndClearsOwnership() {
        Long outboxId = createPendingEmail();
        assertThat(relayService.pushPendingEmailBatchToRedis()).isEqualTo(1);
        deliverOneEntryToDeadWorker();

        ClaimedEmailTask attempt = attemptService.claimEmail(outboxId).orElseThrow();
        assertThat(attempt.processingToken()).isNotNull();
        waitUntilRecoverable();

        assertThat(reclaimer.recoverOnePage()).isEqualTo(1);

        EmailOutbox recovered = repository.findById(outboxId).orElseThrow();
        assertThat(recovered.getStatus()).isEqualTo(EmailOutboxStatus.PENDING);
        assertThat(recovered.getProcessingToken()).isNull();
        assertThat(recovered.getLeaseUntil()).isNull();
        assertThat(recovered.getRetryCount()).isZero();
        assertThat(pendingCount()).isZero();
    }

    @Test
    void processingWithActiveLeaseStaysOwnedByCurrentWorker() {
        Long outboxId = createPendingEmail();
        assertThat(relayService.pushPendingEmailBatchToRedis()).isEqualTo(1);
        deliverOneEntryToDeadWorker();

        ClaimedEmailTask attempt = attemptService.claimEmail(outboxId).orElseThrow();

        assertThat(recoveryService.reconcile(outboxId))
                .isEqualTo(EmailRecoveryAction.KEEP_IN_PEL);

        EmailOutbox processing = repository.findById(outboxId).orElseThrow();
        assertThat(processing.getStatus()).isEqualTo(EmailOutboxStatus.PROCESSING);
        assertThat(processing.getProcessingToken())
                .isEqualTo(attempt.processingToken());
        assertThat(pendingCount()).isEqualTo(1);
    }

    @Test
    void terminalEmailOnlyAcksOldEntry() {
        Long outboxId = createPendingEmail();
        assertThat(relayService.pushPendingEmailBatchToRedis()).isEqualTo(1);
        deliverOneEntryToDeadWorker();

        ClaimedEmailTask attempt = attemptService.claimEmail(outboxId).orElseThrow();
        assertThat(attemptService.markEmailAsSent(attempt)).isTrue();
        waitUntilRecoverable();

        assertThat(reclaimer.recoverOnePage()).isEqualTo(1);

        assertThat(repository.findById(outboxId).orElseThrow().getStatus())
                .isEqualTo(EmailOutboxStatus.SENT);
        assertThat(pendingCount()).isZero();
        assertThat(dlqEntries()).isEmpty();
    }

    @Test
    void malformedEntryMovesToTransportDlqBeforeAck() {
        addRawEntry(Map.of("outboxId", "not-a-number", "eventType", "EMAIL"));
        deliverOneEntryToDeadWorker();
        waitUntilRecoverable();

        assertThat(reclaimer.recoverOnePage()).isEqualTo(1);

        assertThat(pendingCount()).isZero();
        assertThat(dlqEntries()).singleElement().satisfies(record -> {
            assertThat(record.getValue().get("reason"))
                    .isEqualTo("MALFORMED_OUTBOX_ID");
            assertThat(record.getValue().get("original.outboxId"))
                    .isEqualTo("not-a-number");
        });
    }

    @Test
    void missingDatabaseRowMovesToTransportDlqBeforeAck() {
        addRawEntry(Map.of("outboxId", "999999", "eventType", "EMAIL"));
        deliverOneEntryToDeadWorker();
        waitUntilRecoverable();

        assertThat(reclaimer.recoverOnePage()).isEqualTo(1);

        assertThat(pendingCount()).isZero();
        assertThat(dlqEntries()).singleElement().satisfies(record ->
                assertThat(record.getValue().get("reason"))
                        .isEqualTo("OUTBOX_ROW_NOT_FOUND")
        );
    }

    @Test
    void dlqWriteFailureLeavesOriginalEntryPending() {
        addRawEntry(Map.of("outboxId", "broken", "eventType", "EMAIL"));
        deliverOneEntryToDeadWorker();
        waitUntilRecoverable();

        EmailOutboxStreamProducer failingProducer = mock(EmailOutboxStreamProducer.class);
        doThrow(new IllegalStateException("DLQ unavailable"))
                .when(failingProducer)
                .pushToTransportDlq(any(), eq("MALFORMED_OUTBOX_ID"));
        EmailOutboxPendingReclaimer failingReclaimer = new EmailOutboxPendingReclaimer(
                redisTemplate,
                properties,
                recoveryService,
                failingProducer
        );

        assertThat(failingReclaimer.recoverOnePage()).isZero();

        assertThat(pendingCount()).isEqualTo(1);
        assertThat(dlqEntries()).isEmpty();
    }

    @Test
    void pendingCursorContinuesToTheNextPage() {
        int total = properties.getReclaimerBatchSize() + 3;
        for (int index = 1; index <= total; index++) {
            addRawEntry(Map.of(
                    "outboxId", "bad-" + index,
                    "eventType", "EMAIL"
            ));
        }

        streamOperations().createGroup(
                properties.getStreamKey(),
                ReadOffset.from("0-0"),
                properties.getConsumerGroup()
        );
        List<MapRecord<String, String, String>> delivered = streamOperations().read(
                Consumer.from(properties.getConsumerGroup(), "dead-worker"),
                StreamReadOptions.empty().count(total),
                StreamOffset.create(
                        properties.getStreamKey(),
                        ReadOffset.lastConsumed()
                )
        );
        assertThat(delivered).hasSize(total);
        waitUntilRecoverable();

        assertThat(reclaimer.recoverOnePage())
                .isEqualTo(properties.getReclaimerBatchSize());
        assertThat(reclaimer.recoverOnePage()).isEqualTo(3);

        assertThat(pendingCount()).isZero();
        assertThat(dlqEntries()).hasSize(total);
    }

    /** Insert PENDING trong transaction đã commit để relay có thể lấy row. */
    private Long createPendingEmail() {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        return transaction.execute(ignored -> outboxService.enqueue(
                new CreateEmailOutboxCommand(
                        "EMAIL",
                        "USER",
                        42L,
                        "alice@example.com",
                        "welcome",
                        Map.of("username", "Alice"),
                        null,
                        2
                )
        ).getId());
    }

    /** XADD entry tùy ý để tạo malformed hoặc missing-row scenario. */
    private void addRawEntry(Map<String, String> fields) {
        redisTemplate.opsForStream().add(
                StringRecord.of(fields).withStreamKey(properties.getStreamKey())
        );
    }

    /** Giao một entry cho worker không bao giờ ACK để đưa entry vào PEL. */
    private MapRecord<String, String, String> deliverOneEntryToDeadWorker() {
        streamOperations().createGroup(
                properties.getStreamKey(),
                ReadOffset.from("0-0"),
                properties.getConsumerGroup()
        );

        List<MapRecord<String, String, String>> records = streamOperations().read(
                Consumer.from(properties.getConsumerGroup(), "dead-worker"),
                StreamReadOptions.empty().count(1),
                StreamOffset.create(
                        properties.getStreamKey(),
                        ReadOffset.lastConsumed()
                )
        );
        assertThat(records).hasSize(1);
        assertThat(pendingCount()).isEqualTo(1);
        return records.getFirst();
    }

    /** Đợi quá processingLease để XPENDING/XCLAIM coi entry là bị bỏ rơi. */
    private void waitUntilRecoverable() {
        try {
            Thread.sleep(properties.getProcessingLease().plusMillis(100).toMillis());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting for PEL idle time", exception);
        }
    }

    private long pendingCount() {
        PendingMessagesSummary pending = streamOperations().pending(
                properties.getStreamKey(),
                properties.getConsumerGroup()
        );
        return pending.getTotalPendingMessages();
    }

    private List<MapRecord<String, String, String>> dlqEntries() {
        return streamOperations().range(
                properties.getTransportDlqStreamKey(),
                Range.unbounded()
        );
    }

    private StreamOperations<String, String, String> streamOperations() {
        return redisTemplate.opsForStream();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class JacksonTestConfiguration {

        @Bean
        ObjectMapper testObjectMapper() {
            return JsonMapper.builder().findAndAddModules().build();
        }
    }
}
