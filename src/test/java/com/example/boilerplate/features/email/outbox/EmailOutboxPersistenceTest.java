package com.example.boilerplate.features.email.outbox;

import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import com.example.boilerplate.features.email.outbox.entity.EmailOutboxStatus;
import com.example.boilerplate.features.email.outbox.model.CreateEmailOutboxCommand;
import com.example.boilerplate.features.email.outbox.repository.EmailOutboxRepository;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Integration test persistence của Email Outbox trên PostgreSQL thật.
 *
 * <p>Không dùng H2 vì test cần xác nhận Flyway, JSONB và TIMESTAMPTZ hoạt động
 * giống môi trường chạy thật.</p>
 */
@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true"
})
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({
        EmailOutboxService.class,
        EmailOutboxPersistenceTest.JacksonTestConfiguration.class
})
class EmailOutboxPersistenceTest {

    /** Database cô lập; test không bao giờ chạm PostgreSQL dev của máy. */
    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("findjob_outbox_test")
                    .withUsername("test")
                    .withPassword("test");

    /** Ghi đè datasource của Spring bằng địa chỉ ngẫu nhiên do Testcontainers cấp. */
    @DynamicPropertySource
    static void configurePostgres(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private EmailOutboxService service;

    @Autowired
    private EmailOutboxRepository repository;

    @PersistenceContext
    private EntityManager entityManager;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void enqueueCreatesPendingRowWithExpectedInvariant() {
        EmailOutbox saved = service.enqueue(validCommand());
        repository.flush();
        // Xóa persistence context để findById buộc đọc lại row và JSONB từ PostgreSQL.
        entityManager.clear();

        EmailOutbox persisted = repository.findById(saved.getId()).orElseThrow();
        JsonNode payload = persisted.getPayload();

        assertThat(persisted.getId()).isNotNull();
        assertThat(persisted.getStatus()).isEqualTo(EmailOutboxStatus.PENDING);
        assertThat(persisted.getRetryCount()).isZero();
        assertThat(persisted.getMaxRetries()).isEqualTo(5);
        assertThat(persisted.getNextRetryAt()).isNotNull();
        assertThat(persisted.getProcessingToken()).isNull();
        assertThat(persisted.getLeaseUntil()).isNull();
        assertThat(persisted.getLastError()).isNull();

        assertThat(payload.path("to").asText()).isEqualTo("alice@example.com");
        assertThat(payload.path("templateName").asText()).isEqualTo("welcome");
        assertThat(payload.path("variables").path("username").asText()).isEqualTo("Alice");
        assertThatCodeIsUuid(payload.path("idempotencyKey").asText());
    }

    @Test
    void eachEventGetsDifferentIdempotencyKey() {
        EmailOutbox first = service.enqueue(validCommand());
        EmailOutbox second = service.enqueue(validCommand());

        String firstKey = first.getPayload().path("idempotencyKey").asText();
        String secondKey = second.getPayload().path("idempotencyKey").asText();

        assertThat(firstKey).isNotBlank();
        assertThat(secondKey).isNotBlank();
        assertThat(firstKey).isNotEqualTo(secondKey);
    }

    @Test
    void invalidInputDoesNotCreateRow() {
        long countBefore = repository.count();

        CreateEmailOutboxCommand invalid = new CreateEmailOutboxCommand(
                "EMAIL",
                "USER",
                42L,
                " ",
                "welcome",
                Map.of("username", "Alice"),
                null,
                5
        );

        assertThatThrownBy(() -> service.enqueue(invalid))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("to must not be blank");

        assertThat(repository.count()).isEqualTo(countBefore);
    }

    @Test
    void enqueueRequiresExistingTransaction() {
        // @DataJpaTest tự mở transaction; tạm suspend nó để kiểm tra MANDATORY thật sự.
        TransactionTemplate withoutTransaction = new TransactionTemplate(transactionManager);
        withoutTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);

        withoutTransaction.executeWithoutResult(ignored ->
                assertThatThrownBy(() -> service.enqueue(validCommand()))
                        .isInstanceOf(IllegalTransactionStateException.class)
        );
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

    private static void assertThatCodeIsUuid(String value) {
        assertThat(UUID.fromString(value)).isNotNull();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class JacksonTestConfiguration {

        /** ObjectMapper tối thiểu có Java Time module để serialize Instant trong payload. */
        @Bean
        ObjectMapper testObjectMapper() {
            return JsonMapper.builder()
                    .findAndAddModules()
                    .build();
        }
    }
}
