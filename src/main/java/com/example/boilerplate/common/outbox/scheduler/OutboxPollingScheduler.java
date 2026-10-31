package com.example.boilerplate.common.outbox.scheduler;

import com.example.boilerplate.common.outbox.config.OutboxStreamProperties;
import com.example.boilerplate.common.outbox.entity.Outbox;
import com.example.boilerplate.common.outbox.producer.EventStreamProducer;
import com.example.boilerplate.common.outbox.service.OutboxService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
public class OutboxPollingScheduler {

    private final OutboxService outboxService;
    private final OutboxStreamProperties outboxStreamProperties;
    private final EventStreamProducer eventStreamProducer;

    /**
     * Chạy nền định kỳ (mặc định 10 giây, cấu hình app.outbox.poll-interval-ms).
     * Lấy các event còn PENDING trong db và đẩy vào Redis Stream.
     *
     * Mục đích: OutboxEventListener chạy sau commit là cơ chế push chính, nhưng cơ chế
     * này có thể không hoàn thành trong các trường hợp:
     * - Push vào stream thất bại (redis lỗi): event chưa vào stream.
     * - Push thành công nhưng markQueued thất bại (lỗi db): event đã vào stream,
     *   status vẫn là PENDING.
     * - Ứng dụng tắt sau khi commit, trước khi listener chạy: listener không chạy lại
     *   cho event này.
     *
     * Ở 2 trường hợp sau, event có thể xuất hiện trong stream 2 lần. Khi consumer gặp
     * event trùng lặp, consumer kiểm tra status trong db: đã SENT thì bỏ qua và ACK
     * (idempotency), nên việc đẩy lại không gây xử lý lặp.
     *
     * Hàm cũng chuyển các event QUEUED quá staleQueuedMinutes (mặc định 15 phút) về
     * PENDING. Các event này đã vào stream nhưng message không còn (stream bị trim
     * theo MAXLEN, redis mất dữ liệu, ...), cần đẩy lại từ đầu.
     *
     * Chạy OK với nhiều instance: lockPendingBatch dùng SELECT ... FOR UPDATE SKIP LOCKED
     * để 2 instance KHÔNG SELECT trùng row TRONG CÙNG MỘT LƯỢT — nhưng lock chỉ giữ trong
     * TX của lockPendingBatch, đã nhả trước khi push (pollOutbox không bọc TX). Sau đó 2
     * instance vẫn có thể chọn trùng row ở 2 lượt khác nhau → đẩy trùng vào stream. Vô hại:
     * consumer claim atomic (PENDING/QUEUED → PROCESSING) + idempotencyKey của Brevo chặn
     * gửi 2 lần; bản sao thừa được ACK bỏ qua.
     */
    @Scheduled(fixedDelayString = "${app.outbox.poll-interval-ms:10000}")
    public void pollOutbox() {
        // Chuyển các event có trạng thái QUEUED nhưng ko được xử lí trong 15p
        // về PENDING
        outboxService.requeueStaleQueued(outboxStreamProperties.staleQueuedMinutes());

        // Batch Fetch - Lấy ra các event có status PENDING (100 event)
        List<Outbox> batch = outboxService.lockPendingBatch(outboxStreamProperties.batchSize());

        if (!batch.isEmpty()) {
            log.info("[POLLING] Fetched {} PENDING outbox(es) to push", batch.size());
        }

        // Lặp qua từng event trong batch, đẩy vào stream
        for(Outbox outbox : batch) {
            try {
                // Push thành công -> đổi status từ pending sang queued
                if (eventStreamProducer.push(outbox)) {
                    try {
                        outboxService.markQueued(outbox.getId());
                        log.info("[POLLING] Pushed outbox={} eventType={} → QUEUED", outbox.getId(), outbox.getEventType());
                    } catch (Exception ex) {
                        // Mail ĐÃ vào stream rồi — lỗi chỉ là ghi chú sổ sách (PENDING → QUEUED).
                        // KHÔNG đụng retry_count: đây không phải lỗi đẩy. Row còn PENDING nên
                        // chu kỳ sau polling push + markQueued lại; consumer có guard
                        // dispatched + claimProcessingBatch nên bản sao thừa không gửi 2 lần.
                        log.warn("[POLLING] markQueued FAILED outbox={} (push OK, mail đã trong stream): {}",
                                outbox.getId(), ex.getMessage());
                    }
                } else {
                    // XADD không ném lỗi nhưng trả null (không xác nhận được) — không phải exception
                    // nên không vào catch, nhưng cũng không biết message có vào stream hay không.
                    // Chỉ log để có dấu vết: nếu WARN này xuất hiện liên tục thì Redis client
                    // có vấn đề cần điều tra. Row giữ PENDING, chu kỳ sau đẩy lại.
                    log.warn("[POLLING] push() trả false (XADD không xác nhận) outbox={} — chờ chu kỳ sau",
                            outbox.getId());
                }
            } catch (Exception ex) {
                // Push thất bại -> ghi nhận lỗi + retry_count++ + backoff hẹn giờ retry xa dần)
                // nếu retry_count đạt max_retries -> chuyển FAILED (không thử nữa)
                outboxService.registerPushFailure(outbox.getId(), ex.getMessage());
                log.warn("[POLLING] Push FAILED outbox={}: {}", outbox.getId(), ex.getMessage());
            }
        }
    }
}
