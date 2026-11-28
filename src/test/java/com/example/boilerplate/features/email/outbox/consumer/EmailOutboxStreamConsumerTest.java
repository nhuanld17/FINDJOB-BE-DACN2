package com.example.boilerplate.features.email.outbox.consumer;

import com.example.boilerplate.features.email.outbox.config.EmailOutboxProperties;
import com.example.boilerplate.features.email.outbox.handler.EmailOutboxMailHandler;
import com.example.boilerplate.features.email.outbox.model.ClaimedEmailTask;
import com.example.boilerplate.features.email.outbox.model.EmailOutboxPayload;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxAttemptService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StringRecord;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Kiểm tra consumer chỉ ACK sau khi kết quả attempt đã được lưu vào DB. */
@ExtendWith(MockitoExtension.class)
class EmailOutboxStreamConsumerTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private StreamOperations<String, String, String> streamOperations;

    @Mock
    private EmailOutboxAttemptService attemptService;

    @Mock
    private EmailOutboxMailHandler mailHandler;

    private EmailOutboxProperties properties;
    private EmailOutboxStreamConsumer consumer;
    private ClaimedEmailTask attempt;
    private StringRecord record;

    @BeforeEach
    void setUp() {
        properties = new EmailOutboxProperties();
        properties.setStreamKey("test:email:outbox");
        properties.setConsumerGroup("test-email-workers");

        consumer = new EmailOutboxStreamConsumer(
                redisTemplate,
                properties,
                attemptService,
                mailHandler
        );

        EmailOutboxPayload payload = new EmailOutboxPayload(
                "alice@example.com",
                "welcome",
                Map.of("username", "Alice"),
                UUID.randomUUID(),
                null
        );
        attempt = new ClaimedEmailTask(
                42L,
                "EMAIL",
                payload,
                UUID.randomUUID(),
                0,
                2
        );
        record = StringRecord.of(Map.of(
                        "outboxId", "42",
                        "eventType", "EMAIL"
                ))
                .withStreamKey(properties.getStreamKey())
                .withId(RecordId.of("1-0"));
    }

    @AfterEach
    void tearDown() {
        consumer.stopWorkers();
    }

    @Test
    void successfulAttemptIsAckedAfterSentWasStored() {
        when(attemptService.claimEmail(42L)).thenReturn(Optional.of(attempt));
        when(attemptService.markEmailAsSent(attempt)).thenReturn(true);
        when(redisTemplate.<String, String>opsForStream()).thenReturn(streamOperations);

        consumer.processRecordSafely(record);

        verify(mailHandler).send(attempt);
        verify(attemptService).markEmailAsSent(attempt);
        verify(streamOperations).acknowledge(
                properties.getStreamKey(),
                properties.getConsumerGroup(),
                record.getId()
        );
    }

    @Test
    void sendFailureIsAckedOnlyAfterFailureWasStored() {
        RuntimeException sendFailure = new RuntimeException("Brevo unavailable");
        when(attemptService.claimEmail(42L)).thenReturn(Optional.of(attempt));
        doThrow(sendFailure).when(mailHandler).send(attempt);
        when(attemptService.recordEmailFailure(attempt, sendFailure)).thenReturn(true);
        when(redisTemplate.<String, String>opsForStream()).thenReturn(streamOperations);

        consumer.processRecordSafely(record);

        verify(attemptService).recordEmailFailure(attempt, sendFailure);
        verify(streamOperations).acknowledge(
                properties.getStreamKey(),
                properties.getConsumerGroup(),
                record.getId()
        );
    }

    @Test
    void databaseFailureLeavesRedisEntryUnacked() {
        when(attemptService.claimEmail(42L)).thenReturn(Optional.of(attempt));
        when(attemptService.markEmailAsSent(attempt))
                .thenThrow(new DataAccessResourceFailureException("database unavailable"));

        consumer.processRecordSafely(record);

        verify(mailHandler).send(attempt);
        verifyNoInteractions(streamOperations);
    }
}
