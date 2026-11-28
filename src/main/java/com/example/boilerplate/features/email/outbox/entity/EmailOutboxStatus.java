package com.example.boilerplate.features.email.outbox.entity;

/**
 * Trạng thái nghiệp vụ của một yêu cầu gửi email trong PostgreSQL.
 *
 * <p>PostgreSQL là nguồn sự thật cho state machine này. Trạng thái Redis Stream
 * hoặc số lần Redis giao message không được dùng để thay thế các giá trị bên dưới.</p>
 */
public enum EmailOutboxStatus {
    /** Đã lưu vào DB và đang chờ relay đưa sang Redis Stream. */
    PENDING,

    /** Relay đã tạo Redis entry, đang chờ một consumer nhận. */
    QUEUED,

    /** Một consumer đang sở hữu row bằng processing token và lease. */
    PROCESSING,

    /** Brevo đã chấp nhận email; đây là trạng thái terminal thành công. */
    SENT,

    /** Email lỗi permanent hoặc đã hết business retry. */
    FAILED
}
