package com.example.boilerplate.common.outbox.event;

import com.example.boilerplate.common.outbox.producer.EventStreamProducer;
import com.example.boilerplate.common.outbox.service.OutboxService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Slf4j
@Component
@RequiredArgsConstructor
public class OutboxEventListener {

    private final EventStreamProducer eventStreamProducer;
    private final OutboxService outboxService;

    /**
     * Đường push chính của outbox pattern: đẩy event vào Redis Stream ngay sau khi
     * transaction nghiệp vụ commit xong.
     *
     * AFTER_COMMIT: chỉ chạy khi transaction đã commit thành công. Nếu transaction
     * rollback (nghiệp vụ lỗi) thì event không được đẩy, tránh consumer xử lý một
     * event mà dữ liệu nghiệp vụ tương ứng không tồn tại trong db.
     *
     * @Async("emailTaskExecutor"): chạy trên thread pool riêng dùng virtual Thread,
     * không giữ thread của request trong lúc gọi XADD tới redis (network call, có thể chậm).
     *
     * Kết quả:
     * - Push thành công -> markQueuedWithRetry đổi status PENDING -> QUEUED. Từ điểm
     *   này việc xử lý event thuộc về consumer; polling scheduler không đụng đến row nữa.
     * - Push thất bại (redis lỗi, crash giữa chừng, markQueued hỏng cả 3 lần retry):
     *   không ném exception, giữ nguyên status PENDING. OutboxPollingScheduler.pollOutbox()
     *   sẽ lấy các row PENDING này và đẩy lại trong chu kỳ poll kế tiếp.
     *
     * Không ném exception vì code chạy sau commit, không còn transaction nào để rollback;
     * status PENDING chính là tín hiệu để polling scheduler xử lý tiếp.
     */
    @Async("emailTaskExecutor")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onSaved(OutboxSavedEvent event) {
        try {

            // đẩy message vào redis stream
            if (eventStreamProducer.push(event.outbox())) {

                // đánh dấu status của event trong db là QUEUED
                markQueuedWithRetry(event.outboxId());
            } else {
                // XADD không ném lỗi nhưng trả null (không xác nhận được) — không phải exception
                // nên không vào catch. Chỉ log để có dấu vết; row giữ PENDING,
                // polling scheduler sẽ đẩy lại ở chu kỳ sau.
                log.warn("push() trả false (XADD không xác nhận) outbox={} — polling sẽ xử lí",
                        event.outboxId());
            }
        } catch (Exception e) {
            // redis lỗi -> không ném exp, giữ status pending
            log.warn("Push event vào stream sau commit thất bại, polling sẽ xử lí: {}", event.outboxId());
        }
    }

    /**
     * Đánh dấu QUEUED cho row, thử tối đa 3 lần (cách nhau 200ms -> 400ms -> 600ms)
     *
     * Tại sao phải retry: lúc này XADD đã push event thành công - event chắc chắn đã nằm
     * trong redis stream. Lỗi db lúc này chỉ là tạm thời (timeout, pool đầy).
     * Thử 3 lần vẫn hỏng thì bỏ: row giữ PENDING, polling scheduler sẽ đẩy lại
     * (chấp nhận trùng event trong stream, consumer sẽ tự loại)
     */
    private void markQueuedWithRetry(Long id) {
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                // markQueued trả về true nếu đổi PENDING -> QUEUED thành công;
                // trả false nghĩa là người khác đã đổi trạng thái trước rồi - thôi can thiệp nữa
                if (outboxService.markQueued(id)) {
                    log.info("Outbox {} queued ngay sau commit", id);
                }
                return;
            } catch (Exception ex) {
                log.warn("Mark QUEUED fail (lần {}/3) outbox {}: {}", attempt, id, ex.getMessage());
                try {                          // backoff ngắn, không làm chậm request đáng kể
                    Thread.sleep(attempt * 200L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();   // khôi phục cờ interrupt rồi thoát
                    break;
                }
            }
        }
        log.error("Không mark QUEUED được outbox {} — polling sẽ đẩy lại (chấp nhận trùng)", id);
    }
}
