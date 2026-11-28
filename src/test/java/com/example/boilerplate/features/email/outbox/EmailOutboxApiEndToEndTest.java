package com.example.boilerplate.features.email.outbox;

import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import com.example.boilerplate.features.email.outbox.entity.EmailOutboxStatus;
import com.example.boilerplate.features.email.outbox.repository.EmailOutboxRepository;
import com.example.boilerplate.infrastructure.mail.MailDeliveryException;
import com.example.boilerplate.infrastructure.mail.MailSender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Kiểm tra đường đi thật từ HTTP API qua PostgreSQL, Redis Stream và consumer tới MailSender.
 * PostgreSQL/Redis dùng container; MailSender được mock để test không gọi Brevo thật.
 */
@SpringBootTest(properties = {
        "app.seed-jobs.enabled=false",
        "app.email-outbox.test-endpoint-enabled=true",
        "app.email-outbox.stream-key=test:email:outbox:api-e2e",
        "app.email-outbox.transport-dlq-stream-key=test:email:outbox:api-e2e:dlq",
        "app.email-outbox.consumer-group=test-email-api-workers",
        "app.email-outbox.consumer-name-prefix=test-email-api-worker",
        "app.email-outbox.consumer-worker-count=2",
        "app.email-outbox.consumer-block-timeout=100ms",
        "app.email-outbox.consumer-reconnect-delay=50ms",
        "app.email-outbox.processing-lease=5s",
        "app.email-outbox.retry-delays=100ms",
        "app.email-outbox.relay-interval-ms=100",
        "app.email-outbox.reclaimer-interval-ms=1000",
        "spring.jpa.show-sql=false"
})
@AutoConfigureMockMvc
@Testcontainers
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class EmailOutboxApiEndToEndTest {

    private static final Duration WAIT_TIMEOUT = Duration.ofSeconds(10);
    private static final String TEST_EMAIL = "outbox-test@example.com";

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("findjob_outbox_api_test")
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
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private EmailOutboxRepository repository;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @MockitoBean
    private MailSender mailSender;

    @BeforeEach
    void setUp() {
        reset(mailSender);
        repository.deleteAll();
        redisTemplate.delete("test:email:outbox:api-e2e:dlq");
    }

    @Test
    void apiCreatesThreeRowsAndPipelineSendsAllOfThem() throws Exception {
        List<Long> outboxIds = createEmailsThroughApi(3);

        awaitUntil(() -> allRowsHaveStatus(outboxIds, EmailOutboxStatus.SENT));

        assertThat(repository.findAllById(outboxIds))
                .hasSize(3)
                .allSatisfy(outbox -> assertThat(outbox.getRetryCount()).isZero());
        verify(mailSender, times(3)).sendHtmlEmail(
                eq(TEST_EMAIL),
                eq("Welcome to Boilerplate!"),
                anyString(),
                anyString()
        );
    }

    @Test
    void retryableMailFailureIsRetriedThenBecomesSent() throws Exception {
        doThrow(MailDeliveryException.retryable(
                "BREVO_UNAVAILABLE",
                "temporary provider failure",
                null,
                null
        )).doNothing().when(mailSender).sendHtmlEmail(
                eq(TEST_EMAIL),
                eq("Welcome to Boilerplate!"),
                anyString(),
                anyString()
        );

        Long outboxId = createEmailsThroughApi(1).getFirst();
        awaitUntil(() -> rowHasStatus(outboxId, EmailOutboxStatus.SENT));

        EmailOutbox persisted = repository.findById(outboxId).orElseThrow();
        assertThat(persisted.getRetryCount()).isEqualTo(1);
        assertThat(persisted.getLastError()).isNull();
        verify(mailSender, times(2)).sendHtmlEmail(
                eq(TEST_EMAIL),
                eq("Welcome to Boilerplate!"),
                anyString(),
                anyString()
        );
    }

    @Test
    void permanentMailFailureBecomesFailedWithoutRetry() throws Exception {
        doThrow(MailDeliveryException.permanent(
                "BREVO_BAD_REQUEST",
                "provider rejected payload",
                null
        )).when(mailSender).sendHtmlEmail(
                eq(TEST_EMAIL),
                eq("Welcome to Boilerplate!"),
                anyString(),
                anyString()
        );

        Long outboxId = createEmailsThroughApi(1).getFirst();
        awaitUntil(() -> rowHasStatus(outboxId, EmailOutboxStatus.FAILED));

        EmailOutbox persisted = repository.findById(outboxId).orElseThrow();
        assertThat(persisted.getRetryCount()).isEqualTo(1);
        assertThat(persisted.getLastError()).contains("BREVO_BAD_REQUEST");
        verify(mailSender, times(1)).sendHtmlEmail(
                eq(TEST_EMAIL),
                eq("Welcome to Boilerplate!"),
                anyString(),
                anyString()
        );
    }

    @Test
    void invalidCountIsRejectedBeforeCreatingOutboxRows() throws Exception {
        mockMvc.perform(post("/api/test/outbox/send")
                        .with(user("developer"))
                        .param("to", TEST_EMAIL)
                        .param("count", "101"))
                .andExpect(status().isBadRequest());

        assertThat(repository.count()).isZero();
    }

    @Test
    void endpointStillRequiresAuthentication() throws Exception {
        mockMvc.perform(post("/api/test/outbox/send")
                        .param("to", TEST_EMAIL)
                        .param("count", "1"))
                .andExpect(status().isUnauthorized());

        assertThat(repository.count()).isZero();
    }

    /** Gọi HTTP endpoint và đọc danh sách outbox ID từ JSON response. */
    private List<Long> createEmailsThroughApi(int count) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/test/outbox/send")
                        .with(user("developer"))
                        .param("to", TEST_EMAIL)
                        .param("count", Integer.toString(count)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.created").value(count))
                .andReturn();

        JsonNode outboxIds = objectMapper.readTree(
                result.getResponse().getContentAsByteArray()
        ).path("outboxIds");
        return objectMapper.convertValue(
                outboxIds,
                objectMapper.getTypeFactory().constructCollectionType(List.class, Long.class)
        );
    }

    private boolean allRowsHaveStatus(List<Long> ids, EmailOutboxStatus status) {
        List<EmailOutbox> rows = repository.findAllById(ids);
        return rows.size() == ids.size()
                && rows.stream().allMatch(outbox -> outbox.getStatus() == status);
    }

    private boolean rowHasStatus(Long id, EmailOutboxStatus status) {
        return repository.findById(id)
                .map(outbox -> outbox.getStatus() == status)
                .orElse(false);
    }

    /** Chờ pipeline bất đồng bộ nhưng không để test treo vô hạn. */
    private static void awaitUntil(BooleanSupplier condition) {
        long deadline = System.nanoTime() + WAIT_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while waiting for Email Outbox", exception);
            }
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
