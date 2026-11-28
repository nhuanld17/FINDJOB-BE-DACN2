package com.example.boilerplate.features.email.outbox.handler;

import com.example.boilerplate.features.email.outbox.model.ClaimedEmailTask;
import com.example.boilerplate.features.email.outbox.model.EmailOutboxPayload;
import com.example.boilerplate.infrastructure.mail.EmailService;
import com.example.boilerplate.infrastructure.mail.MailDeliveryException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/** Validate payload rồi chuyển Email Outbox thành lời gọi EmailService tương ứng. */
@Component
@RequiredArgsConstructor
public class EmailOutboxMailHandler {

    /** Ranh giới gọi provider: render template rồi gửi mail thật. */
    private final EmailService emailService;

    /**
     * Render template rồi gửi email với idempotency key ổn định của outbox row.
     *
     * <p>Method này là ranh giới tin cậy cuối cùng trước khi chạm provider: dữ liệu sai phải dừng
     * ở đây, không được đi tới Brevo.</p>
     *
     * @param attempt thông tin email đã được claim để xử lý
     * @throws IllegalArgumentException nếu event type hoặc template không được hỗ trợ
     * @throws NullPointerException nếu attempt hoặc dữ liệu bắt buộc bị null
     */
    public void send(ClaimedEmailTask attempt) {

        // Kiểm tra đầu vào trước mọi thao tác khác: attempt null hoặc sai event type là lỗi lập trình.
        Objects.requireNonNull(attempt, "attempt must not be null");
        if (!"EMAIL".equals(attempt.eventType())) {
            throw new IllegalArgumentException("Unsupported eventType: " + attempt.eventType());
        }

        // Payload được đọc lại từ JSONB của row, không dùng bản copy trên Redis entry.
        EmailOutboxPayload payload = Objects.requireNonNull(
                attempt.payload(),
                "attempt.payload must not be null"
        );

        // OTP hết hạn phải bị chặn trước lời gọi Brevo, không phải sau khi đã gửi.
        validateOtpExpiry(payload);

        // Key của row được dùng lại nguyên vẹn; tuyệt đối không sinh key mới theo attempt.
        String idempotencyKey = Objects.requireNonNull(
                payload.idempotencyKey(),
                "payload.idempotencyKey must not be null"
        ).toString();

        // Snapshot có thể lưu variables = null; quy về empty map để render không phải kiểm tra null.
        Map<String, Object> variables = payload.variables() == null
                ? Map.of()
                : payload.variables();

        // Template name trong payload quyết định overload nào của EmailService được gọi.
        switch (payload.templateName()) {
            case "otp" -> emailService.sendOtpEmail(
                    payload.to(),
                    requiredText(variables, "username"),
                    requiredText(variables, "otp"),
                    idempotencyKey
            );
            case "welcome" -> emailService.sendWelcomeEmail(
                    payload.to(),
                    requiredText(variables, "username"),
                    idempotencyKey
            );
            case "application-accepted" -> emailService.sendApplicationAcceptedEmail(
                    payload.to(),
                    requiredText(variables, "fullName"),
                    requiredText(variables, "jobTitle"),
                    requiredText(variables, "companyName"),
                    idempotencyKey
            );
            case "application-rejected" -> emailService.sendApplicationRejectedEmail(
                    payload.to(),
                    requiredText(variables, "fullName"),
                    requiredText(variables, "jobTitle"),
                    requiredText(variables, "companyName"),
                    requiredText(variables, "rejectedReason"),
                    idempotencyKey
            );
            default -> throw new IllegalArgumentException(
                    "Unsupported email template: " + payload.templateName()
            );
        }
    }

    /** OTP bắt buộc có expiresAt và phải còn hạn ngay trước lời gọi Brevo. */
    private static void validateOtpExpiry(EmailOutboxPayload payload) {
        if (!"otp".equals(payload.templateName())) {
            return;
        }
        if (payload.expiresAt() == null) {
            throw MailDeliveryException.permanent(
                    "OTP_EXPIRY_MISSING",
                    "OTP payload must contain expiresAt",
                    null
            );
        }
        if (!Instant.now().isBefore(payload.expiresAt())) {
            throw MailDeliveryException.permanent(
                    "OTP_EXPIRED",
                    "OTP expired before it could be sent",
                    null
            );
        }
    }

    /** Lấy một biến text bắt buộc từ payload snapshot. */
    private static String requiredText(Map<String, Object> variables, String name) {
        Object value = variables.get(name);
        if (value == null || value.toString().isBlank()) {
            throw new IllegalArgumentException("Missing email variable: " + name);
        }
        return value.toString();
    }
}