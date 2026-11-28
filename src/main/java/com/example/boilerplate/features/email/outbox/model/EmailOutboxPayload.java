package com.example.boilerplate.features.email.outbox.model;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Snapshot bất biến được serialize vào cột {@code outbox.payload} kiểu JSONB.
 *
 * <p>Mọi attempt của cùng một outbox row phải đọc lại payload này từ PostgreSQL.
 * Đặc biệt, {@code idempotencyKey} phải được giữ nguyên qua tất cả lần retry.</p>
 *
 * @param to địa chỉ email người nhận tại thời điểm tạo event
 * @param templateName template cần render
 * @param variables snapshot dữ liệu template
 * @param idempotencyKey key gửi sang Brevo để giảm gửi trùng
 * @param expiresAt thời điểm event hết giá trị; chủ yếu dùng cho OTP
 */
public record EmailOutboxPayload(
        String to,
        String templateName,
        Map<String, Object> variables,
        UUID idempotencyKey,
        Instant expiresAt
) {}
