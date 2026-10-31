package com.example.boilerplate.common.outbox.entity;

/**
 * Trạng thái của outbox event. Ràng buộc quyền chuyển trạng thái:
 *
 * PENDING  : initial state, do business service thiết lập lúc INSERT event vào db
 * QUEUED   : entry đã được XADD thành công vào Redis Stream. Do listener hoặc polling
 *            scheduler thiết lập, sau khi XADD trả về entry-id.
 * PROCESSING: trạng thái khi consumer dành được quyền xử lí event, event đang trong giai đoạn
 *             được xử lí.
 * SENT      : terminal state - handler đã thực thi thành công và đã ACK. Chỉ EventStreamConsumer
 *             mới được thiết lập trạng thái này. Đây là điều kiện cần cho idempotency check ở
 *             consumer (khi xử lí event bị duplicate -> kiểm tra db đã thấy trạng thái
 *             SENT -> bỏ qua và ACK).
 * FAILED    : terminal state - thử hỏng đủ max_retries lần. Đếm bởi retry_count, dùng chung
 *             cho lỗi đẩy (registerPushFailure) và lỗi gửi mail (recordHandlerFailure).
 *
 * Sơ đồ chuyển đổi (đủ 8 cạnh — khớp với các câu UPDATE trong OutboxRepository):
 * PENDING -> QUEUED        - markQueued(), sau khi XADD vào stream thành công
 * PENDING -> PROCESSING    - claimProcessing()/claimProcessingBatch(), atomic, chống trùng
 * PENDING -> FAILED        - registerPushFailure(), lỗi đẩy vào Redis chạm max_retries
 * QUEUED -> PENDING        - requeueStaleQueued() (janitor): row QUEUED kẹt quá staleQueuedMinutes
 * PROCESSING -> SENT       - markSent(), sau khi gửi mail OK
 * PROCESSING -> PENDING    - recordHandlerFailure(), gửi mail fail còn lượt; hoặc
 *                            requeueStaleProcessing() (reclaimer): row PROCESSING bị bỏ rơi quá stale
 * PROCESSING -> FAILED     - recordHandlerFailure(), gửi mail fail chạm max_retries
 * *        -> FAILED       - markFailed(), consumer chuyển entry sang DLQ (deliveryCount hết lượt)
 *
 * QUEUED -> PROCESSING đi qua claim như PENDING (cùng 1 câu UPDATE WHERE status IN
 * ('PENDING','QUEUED')), nên không liệt kê riêng.
 */
public enum OutboxStatus {
    PENDING,
    QUEUED,
    PROCESSING,
    SENT,
    FAILED
}
