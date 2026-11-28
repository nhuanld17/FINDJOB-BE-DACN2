package com.example.boilerplate.features.email.outbox.model;

import java.util.UUID;

/**
 * Snapshot được trả ra sau khi worker claim email thành công.
 *
 * <p>Consumer dùng payload để gửi mail, token để hoàn tất đúng attempt và hai bộ
 * đếm retry để quyết định còn được phép tạo attempt tiếp theo hay không.</p>
 *
 * @param outboxId ID row đang được xử lý
 * @param eventType loại event đọc từ PostgreSQL
 * @param payload payload email đã deserialize từ JSONB
 * @param processingToken token sở hữu attempt hiện tại
 * @param retryCount số attempt trước đó đã kết thúc thất bại
 * @param maxRetries số lần retry tối đa sau lần gửi đầu tiên
 */
public record ClaimedEmailTask(
        Long outboxId,
        String eventType,
        EmailOutboxPayload payload,
        UUID processingToken,
        int retryCount,
        int maxRetries
) {}