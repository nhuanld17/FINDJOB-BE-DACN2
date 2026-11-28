package com.example.boilerplate.features.email.outbox.model;

import java.time.Instant;
import java.util.Map;

/**
 * Dữ liệu đầu vào để tạo một outbox event mới.
 *
 * <p>Command không nhận {@code idempotencyKey} từ caller. Service phải sinh key mới
 * cho từng event để caller không vô tình tái sử dụng key của một email khác.</p>
 *
 * @param eventType loại event để consumer chọn handler, ví dụ {@code EMAIL}
 * @param aggregateType loại business aggregate liên quan, có thể {@code null}
 * @param aggregateId ID business aggregate liên quan, có thể {@code null}
 * @param to địa chỉ email người nhận
 * @param templateName tên template email cần render
 * @param variables snapshot biến truyền vào template; có thể {@code null}
 * @param expiresAt thời điểm event hết giá trị, bắt buộc với OTP và có thể {@code null} với mail thường
 * @param maxRetries số lần business retry tối đa, không phải Redis delivery count
 */
public record CreateEmailOutboxCommand(
        String eventType,
        String aggregateType,
        Long aggregateId,
        String to,
        String templateName,
        Map<String, Object> variables,
        Instant expiresAt,
        int maxRetries
) {}
