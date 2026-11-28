package com.example.boilerplate.features.email.outbox;

import com.example.boilerplate.features.email.outbox.config.EmailOutboxProperties;
import com.example.boilerplate.features.email.outbox.consumer.EmailOutboxStreamConsumer;
import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import com.example.boilerplate.features.email.outbox.entity.EmailOutboxStatus;
import com.example.boilerplate.features.email.outbox.handler.EmailOutboxMailHandler;
import com.example.boilerplate.features.email.outbox.model.ClaimedEmailTask;
import com.example.boilerplate.features.email.outbox.model.CreateEmailOutboxCommand;
import com.example.boilerplate.features.email.outbox.producer.EmailOutboxStreamProducer;
import com.example.boilerplate.features.email.outbox.repository.EmailOutboxRepository;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxAttemptService;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxRelayService;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.connection.stream.PendingMessagesSummary;
import org.springframework.data.redis.connection.stream.StreamInfo;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** Kiểm tra nhiều consumer worker bằng PostgreSQL và Redis thật. */
@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "app.email-outbox.stream-key=test:email:outbox:consumer",
        "app.email-outbox.relay-batch-size=20",
        "app.email-outbox.consumer-group=test-email-workers",
        "app.email-outbox.consumer-name-prefix=test-email-worker",
        "app.email-outbox.consumer-worker-count=4",
        "app.email-outbox.consumer-block-timeout=200ms",
        "app.email-outbox.consumer-reconnect-delay=100ms",
        "app.email-outbox.processing-lease=1m",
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
        EmailOutboxConsumerIntegrationTest.JacksonTestConfiguration.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class EmailOutboxConsumerIntegrationTest {

    private static final int EMAIL_COUNT = 8;
    private static final Duration WAIT_TIMEOUT = Duration.ofSeconds(10);

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("findjob_outbox_consumer_test")
                    .withUsername("test")
                    .withPassword("test")
                    .withUrlParam("currentSchema", "find-job");

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
                    .withExposedPorts(6379);

    /** Gắn datasource và Redis client vào hai container của test. */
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
    private EmailOutboxRepository repository;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private EmailOutboxProperties properties;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private EmailOutboxMailHandler mailHandler;
    private EmailOutboxStreamConsumer consumer;

    @BeforeEach
    void setUp() {
        redisTemplate.delete(properties.getStreamKey());
        mailHandler = mock(EmailOutboxMailHandler.class);
        consumer = new EmailOutboxStreamConsumer(
                redisTemplate,
                properties,
                attemptService,
                mailHandler
        );
    }

    @AfterEach
    void tearDown() {
        consumer.stopWorkers();
    }

    @Test
    void fourWorkersConsumeAllEntriesAndLeavePendingListEmpty() {
        List<Long> outboxIds = createPendingEmails(EMAIL_COUNT);

        assertThat(relayService.pushPendingEmailBatchToRedis()).isEqualTo(EMAIL_COUNT);

        consumer.startWorkers();

        awaitUntil(() -> allEmailsAreSent(outboxIds));
        awaitUntil(() -> registeredConsumerNames().size() == 4);
        awaitUntil(() -> pendingMessageCount() == 0);

        List<EmailOutbox> persisted = repository.findAllById(outboxIds);
        assertThat(persisted)
                .hasSize(EMAIL_COUNT)
                .allSatisfy(outbox -> {
                    assertThat(outbox.getStatus()).isEqualTo(EmailOutboxStatus.SENT);
                    assertThat(outbox.getRetryCount()).isZero();
                });

        assertThat(registeredConsumerNames()).containsExactlyInAnyOrder(
                "test-email-worker-1",
                "test-email-worker-2",
                "test-email-worker-3",
                "test-email-worker-4"
        );
        assertThat(pendingMessageCount()).isZero();

        ArgumentCaptor<ClaimedEmailTask> attempts =
                ArgumentCaptor.forClass(ClaimedEmailTask.class);
        verify(mailHandler, times(EMAIL_COUNT)).send(attempts.capture());
        assertThat(attempts.getAllValues())
                .extracting(ClaimedEmailTask::outboxId)
                .containsExactlyInAnyOrderElementsOf(outboxIds);
    }

    /** Tạo các row PENDING và commit trước khi relay/worker bắt đầu đọc. */
    private List<Long> createPendingEmails(int count) {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        return transaction.execute(ignored -> {
            List<Long> ids = new ArrayList<>();
            for (int index = 1; index <= count; index++) {
                EmailOutbox outbox = outboxService.enqueue(new CreateEmailOutboxCommand(
                        "EMAIL",
                        "USER",
                        (long) index,
                        "user" + index + "@example.com",
                        "welcome",
                        Map.of("username", "User " + index),
                        null,
                        2
                ));
                ids.add(outbox.getId());
            }
            return List.copyOf(ids);
        });
    }

    /** Kiểm tra tất cả row đã được consumer hoàn tất. */
    private boolean allEmailsAreSent(List<Long> outboxIds) {
        List<EmailOutbox> outboxes = repository.findAllById(outboxIds);
        return outboxes.size() == outboxIds.size()
                && outboxes.stream().allMatch(
                        outbox -> outbox.getStatus() == EmailOutboxStatus.SENT
                );
    }

    /** Lấy tên các consumer Redis đã đăng ký trong group của test. */
    private Set<String> registeredConsumerNames() {
        StreamInfo.XInfoConsumers consumers = streamOperations().consumers(
                properties.getStreamKey(),
                properties.getConsumerGroup()
        );
        return consumers.stream()
                .map(StreamInfo.XInfoConsumer::consumerName)
                .collect(Collectors.toSet());
    }

    /** Đọc tổng số entry còn nằm trong Pending Entries List của group. */
    private long pendingMessageCount() {
        PendingMessagesSummary pending = streamOperations().pending(
                properties.getStreamKey(),
                properties.getConsumerGroup()
        );
        return pending.getTotalPendingMessages();
    }

    /** Poll trạng thái bất đồng bộ với timeout ngắn để test không chờ vô hạn. */
    private static void awaitUntil(BooleanSupplier condition) {
        long deadline = System.nanoTime() + WAIT_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            try {
                if (condition.getAsBoolean()) {
                    return;
                }
            } catch (RuntimeException ignored) {
                // Group có thể chưa được worker đầu tiên tạo; vòng sau sẽ kiểm tra lại.
            }

            try {
                Thread.sleep(50);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while waiting for consumers", exception);
            }
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    /** Giữ generic của StreamOperations rõ ràng tại một chỗ. */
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
