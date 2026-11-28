package com.example.boilerplate.infrastructure.mail;

import java.time.Duration;
import java.util.Objects;

/** Mô tả một lần gửi mail thất bại và cho biết Outbox có được retry hay không. */
public class MailDeliveryException extends RuntimeException {

    /** Mã ngắn, ví dụ {@code BREVO_HTTP_429}; đứng đầu chuỗi lưu vào cột {@code last_error}. */
    private final String code;

    /** Cho biết Outbox có được phép tạo attempt tiếp theo hay không. */
    private final boolean retryable;

    /** Delay provider yêu cầu; {@code null} khi provider không chỉ định. */
    private final Duration retryAfter;

    /** Chỉ tạo qua hai factory tĩnh bên dưới để mọi lỗi đều có mã và phân loại rõ ràng. */
    private MailDeliveryException(
            String code,
            String message,
            boolean retryable,
            Duration retryAfter,
            Throwable cause
    ) {
        super(message, cause);
        this.code = requireCode(code);
        this.retryable = retryable;
        this.retryAfter = retryAfter;
    }

    /** Tạo lỗi tạm thời mà Outbox có thể thử lại sau. */
    public static MailDeliveryException retryable(
            String code,
            String message,
            Duration retryAfter,
            Throwable cause
    ) {
        return new MailDeliveryException(code, message, true, retryAfter, cause);
    }

    /** Tạo lỗi vĩnh viễn mà retry cùng payload không thể sửa được. */
    public static MailDeliveryException permanent(
            String code,
            String message,
            Throwable cause
    ) {
        return new MailDeliveryException(code, message, false, null, cause);
    }

    /** Mã ngắn được lưu vào last_error để tìm kiếm và thống kê. */
    public String code() {
        return code;
    }

    /** Cho biết Outbox có được phép tạo attempt tiếp theo hay không. */
    public boolean isRetryable() {
        return retryable;
    }

    /** Delay tối thiểu provider yêu cầu; {@code null} nếu provider không chỉ định. */
    public Duration retryAfter() {
        return retryAfter;
    }

    /** Bảo đảm mọi lỗi đều có mã không rỗng để cột {@code last_error} luôn group được. */
    private String requireCode(String code) {
        Objects.requireNonNull(code, "code must not be null");

        if (code.isBlank()) {
            throw new IllegalArgumentException("code must not be blank");
        }

        return code;
    }
}
