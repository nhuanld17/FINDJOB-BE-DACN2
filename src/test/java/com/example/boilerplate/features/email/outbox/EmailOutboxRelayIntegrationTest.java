package com.example.boilerplate.features.email.outbox;

import com.example.boilerplate.features.email.outbox.config.EmailOutboxProperties;
import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import com.example.boilerplate.features.email.outbox.entity.EmailOutboxStatus;
import com.example.boilerplate.features.email.outbox.model.CreateEmailOutboxCommand;
import com.example.boilerplate.features.email.outbox.producer.EmailOutboxStreamProducer;
import com.example.boilerplate.features.email.outbox.repository.EmailOutboxRepository;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxRelayService;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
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
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Kiểm tra relay bằng PostgreSQL và Redis thật trong hai container cô lập. */
@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "app.email-outbox.stream-key=test:email:outbox",
        "app.email-outbox.relay-batch-size=10",
        "app.email-outbox.relay-failure-delay=5s",
        "app.email-outbox.relay-interval-ms=1000"
})
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ImportAutoConfiguration(RedisAutoConfiguration.class)
@EnableConfigurationProperties(EmailOutboxProperties.class)
@Import({
        EmailOutboxService.class,
        EmailOutboxStreamProducer.class,
        EmailOutboxRelayService.class,
        EmailOutboxRelayIntegrationTest.JacksonTestConfiguration.class
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class EmailOutboxRelayIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("findjob_outbox_relay_test")
                    .withUsername("test")
                    .withPassword("test")
                    // Native query dùng FROM outbox nên connection phải giữ cùng schema với Flyway.
                    .withUrlParam("currentSchema", "find-job");

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
                    .withExposedPorts(6379);

    /** Gắn cả datasource và Redis client vào container tương ứng. */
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
    private EmailOutboxRepository repository;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private EmailOutboxProperties properties;

    @PersistenceContext
    private EntityManager entityManager;

    @BeforeEach
    void clearStream() {
        redisTemplate.delete(properties.getStreamKey());
    }

    @Test
    void pendingRowReadyForPublishIsAddedToStreamAndMarkedQueued() {
        EmailOutbox saved = outboxService.enqueue(validCommand());
        repository.flush();

        int published = relayService.pushPendingEmailBatchToRedis();
        repository.flush();
        entityManager.clear();

        EmailOutbox persisted = repository.findById(saved.getId()).orElseThrow();
        assertThat(published).isEqualTo(1);
        assertThat(persisted.getStatus()).isEqualTo(EmailOutboxStatus.QUEUED);
        assertThat(persisted.getRetryCount()).isZero();
        assertThat(persisted.getNextRetryAt()).isNull();
        assertThat(persisted.getLastError()).isNull();

        StreamOperations<String, String, String> stream = redisTemplate.opsForStream();
        List<MapRecord<String, String, String>> records =
                stream.range(properties.getStreamKey(), Range.unbounded());

        assertThat(records).hasSize(1);
        Map<String, String> fields = records.getFirst().getValue();
        assertThat(fields).containsExactlyInAnyOrderEntriesOf(Map.of(
                "outboxId", saved.getId().toString(),
                "eventType", "EMAIL"
        ));
        assertThat(fields).doesNotContainKeys("payload", "maxRetries", "retryCount");
    }

    @Test
    void pendingRowBeforeNextRetryAtIsNotPublished() {
        EmailOutbox saved = outboxService.enqueue(validCommand());
        Instant future = Instant.now().plusSeconds(60);
        saved.markRedisPushFailed(future, "wait before next Redis publish");
        repository.flush();

        int published = relayService.pushPendingEmailBatchToRedis();

        assertThat(published).isZero();
        assertThat(saved.getStatus()).isEqualTo(EmailOutboxStatus.PENDING);
        assertThat(saved.getNextRetryAt()).isEqualTo(future);
        assertThat(redisTemplate.opsForStream().size(properties.getStreamKey())).isZero();
    }

    private static CreateEmailOutboxCommand validCommand() {
        return new CreateEmailOutboxCommand(
                "EMAIL",
                "USER",
                42L,
                "alice@example.com",
                "welcome",
                Map.of("username", "Alice"),
                null,
                5
        );
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class JacksonTestConfiguration {

        /** ObjectMapper có Java Time module để serialize Instant trong payload. */
        @Bean
        ObjectMapper testObjectMapper() {
            return JsonMapper.builder()
                    .findAndAddModules()
                    .build();
        }
    }
}
