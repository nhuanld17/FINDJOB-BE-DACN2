package com.example.boilerplate.common.outbox.consumer;

import com.example.boilerplate.common.outbox.config.OutboxStreamProperties;
import com.example.boilerplate.common.outbox.handler.EventHandlerRegistry;
import com.example.boilerplate.common.outbox.service.OutboxService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;

/**
 * A1 — error boundary của pollLoop (plan/EMAIL_OUTBOX_WEBHOOK_FIX_PLAN.md).
 *
 * Redis ném lỗi ở lượt poll đầu KHÔNG được phép kết thúc vòng lặp: worker chỉ được nộp
 * một lần lúc app start, nên nếu exception thoát khỏi while thì worker đó ngừng poll
 * vĩnh viễn tới khi restart app. Test này fail (read chỉ được gọi 1 lần) nếu ai đó bỏ
 * try/catch trong thân while.
 */
class EventStreamConsumerTest {

    @Test
    void pollLoop_vanPollTiepSauKhiRedisNemLoi() {
        OutboxService outboxService = mock(OutboxService.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        StreamOperations<String, String, String> ops = mock();
        EventHandlerRegistry registry = mock(EventHandlerRegistry.class);

        OutboxStreamProperties props = new OutboxStreamProperties(
                "findjob:event-queue",   // streamKey
                "findjob:event-dlq",     // dlqStreamKey
                "findjob-workers",       // consumerGroup
                1,                       // workers
                10_000L,                 // pollIntervalMs
                1L,                      // pollTimeoutMs  → backoff = max(1000, 1) = 1s
                100,                     // batchSize
                50_000L,                 // maxlen
                15,                      // staleQueuedMinutes
                30_000L,                 // reclaimIntervalMs
                60_000L,                 // reclaimIdleMs
                100,                     // consumerBatchSize
                false,                   // parallelBatch
                1,                       // batchParallelism
                2);                      // staleProcessingMinutes

        EventStreamConsumer consumer = new EventStreamConsumer(outboxService, redis, props, registry);

        AtomicInteger readCalls = new AtomicInteger();
        Mockito.doReturn(ops).when(redis).opsForStream();
        Mockito.doAnswer(invocation -> {
            if (readCalls.incrementAndGet() == 1) {
                throw new RedisConnectionFailureException("redis down");   // transient
            }
            consumer.setRunning(false);   // lượt kế tiếp: tắt cờ để pollLoop thoát bình thường
            return List.of();
        }).when(ops).read(any(Consumer.class), any(StreamReadOptions.class), any(StreamOffset.class));

        consumer.setRunning(true);
        consumer.pollLoop("test-w0");

        assertThat(readCalls.get())
                .as("pollLoop phải tự thử lại sau lỗi Redis (không có error boundary thì = 1)")
                .isGreaterThanOrEqualTo(2);
    }
}
