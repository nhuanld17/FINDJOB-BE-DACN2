package com.example.boilerplate.features.email.outbox.service;

import com.example.boilerplate.features.email.outbox.config.EmailOutboxProperties;
import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import com.example.boilerplate.features.email.outbox.producer.EmailOutboxStreamProducer;
import com.example.boilerplate.features.email.outbox.repository.EmailOutboxRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

/** Chuyển các outbox row đã tới giờ từ PostgreSQL sang Redis Stream. */
@Slf4j
@Service
@RequiredArgsConstructor
public class EmailOutboxRelayService {

    private final EmailOutboxRepository repository;
    private final EmailOutboxStreamProducer producer;
    private final EmailOutboxProperties properties;

    /**
     * Lock và publish tối đa một batch row PENDING.
     *
     * <p>Row lock được giữ trong suốt XADD và update trạng thái. Nếu Redis lỗi,
     * row vẫn PENDING, retryCount không đổi và lần publish tiếp theo được hẹn lại.</p>
     *
     * @return số row đã XADD thành công và được chuyển sang QUEUED
     */
    @Transactional
    public int pushPendingEmailBatchToRedis() {

        // Lấy 1 batch các outbox đang có trạng thái pending trong database
        List<EmailOutbox> batch = repository.findAndLockPendingEmailsReadyForRedis(
                Instant.now(),
                properties.getRelayBatchSize()
        );

        // đếm số lượng các outbox được đẩy vào redis stream
        int  published = 0;

        for (EmailOutbox outbox : batch) {
            try {
                // Đẩy outbox vào Redis Stream
                RecordId recordId = producer.pushEmailToRedis(outbox);

                // Đánh dấu outbox đã được publish thành công
                outbox.markQueued();

                // tăng số lượng các outbox đã được thêm vào redis thành công
                published++;

                log.debug("Publish outboxId={} as Redis RecordId={}",
                        outbox.getId(), recordId.getValue());
            } catch (DataAccessException exception) {
                // Thiết lập thời điểm sẽ được publish lại cho outbox khi thao tác update status
                // thành QUEUED thất bại
                Instant nextPublishAt = Instant.now().plus(properties.getRelayFailureDelay());

                // Lấy lí do fail từ exception
                String reason = summarize(exception);

                // Cập nhật outbox trong db với thời điểm sẽ được publish lại vào redis + lí do fail
                outbox.markRedisPushFailed(nextPublishAt, reason);

                log.warn("Cannot publish outboxId={} to Redis; nextPublishAt={}, reason={}",
                        outbox.getId(), nextPublishAt, reason);

                // Lỗi do SQL hoặc Redis -> dừng vòng lặp để không giữ DB Lock qua nhiều lần
                // timout liên tiếp
                break;
            }
        }

        return published;
    }

    /** Lấy thông báo nguyên nhân gần nhất nhưng không lưu toàn bộ stack trace vào DB. */
    private static String summarize(DataAccessException exception) {
        String message = exception.getMostSpecificCause().getMessage();
        return message == null || message.isBlank()
                ? exception.getClass().getSimpleName()
                : message;
    }
}
