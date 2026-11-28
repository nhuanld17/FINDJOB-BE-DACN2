package com.example.boilerplate.features.email.outbox;

import com.example.boilerplate.features.email.outbox.config.EmailOutboxProperties;
import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import com.example.boilerplate.features.email.outbox.entity.EmailOutboxStatus;
import com.example.boilerplate.features.email.outbox.producer.EmailOutboxStreamProducer;
import com.example.boilerplate.features.email.outbox.repository.EmailOutboxRepository;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxRelayService;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Kiểm tra transport failure không tiêu business retry. */
@ExtendWith(MockitoExtension.class)
class EmailOutboxRelayServiceTest {

    @Mock
    private EmailOutboxRepository repository;

    @Mock
    private EmailOutboxStreamProducer producer;

    @Test
    void redisFailureKeepsPendingWithoutIncreasingRetryCountAndStopsBatch() {
        EmailOutboxProperties properties = new EmailOutboxProperties();
        properties.setRelayBatchSize(10);
        properties.setRelayFailureDelay(Duration.ofSeconds(5));

        EmailOutboxRelayService relayService =
                new EmailOutboxRelayService(repository, producer, properties);

        Instant dueAt = Instant.now().minusSeconds(1);
        EmailOutbox first = pendingEvent(dueAt);
        EmailOutbox second = pendingEvent(dueAt);

        when(repository.findAndLockPendingEmailsReadyForRedis(any(Instant.class), eq(10)))
                .thenReturn(List.of(first, second));
        when(producer.pushEmailToRedis(first))
                .thenThrow(new RedisConnectionFailureException("redis unavailable"));

        Instant beforeRelay = Instant.now();
        int published = relayService.pushPendingEmailBatchToRedis();

        assertThat(published).isZero();
        assertThat(first.getStatus()).isEqualTo(EmailOutboxStatus.PENDING);
        assertThat(first.getRetryCount()).isZero();
        assertThat(first.getNextRetryAt()).isAfter(beforeRelay);
        assertThat(first.getLastError()).contains("redis unavailable");

        // Dừng ngay sau lỗi đầu tiên để không chờ timeout cho toàn bộ batch.
        verify(producer, times(1)).pushEmailToRedis(any(EmailOutbox.class));

        // Row chưa được thử vẫn giữ nguyên lịch cũ và không tiêu retry.
        assertThat(second.getStatus()).isEqualTo(EmailOutboxStatus.PENDING);
        assertThat(second.getRetryCount()).isZero();
        assertThat(second.getNextRetryAt()).isEqualTo(dueAt);
    }

    private static EmailOutbox pendingEvent(Instant dueAt) {
        return EmailOutbox.pending(
                "EMAIL",
                "USER",
                42L,
                JsonNodeFactory.instance.objectNode(),
                5,
                dueAt
        );
    }
}