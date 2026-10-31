package com.example.boilerplate.common.outbox.handler;

import com.example.boilerplate.features.webhook.repository.EmailWebhookEventRepository;
import com.example.boilerplate.infrastructure.mail.EmailService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * Xử lý sự kiện email từ outbox.
 *
 * Payload JSON được mong đợi có dạng:
 * {
 *   "to": "nguoi@example.com",
 *   "templateName": "email/otp",
 *   "variables": { "username": "...", "otp": "..." }
 * }
 *
 * Dựa vào templateName, chọn method tương ứng của EmailService.
 * Các method EmailService được gọi đồng bộ – vì consumer chạy trên thread nền,
 * không ảnh hưởng đến response của API.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class EmailHandler implements EventHandler {

    /**
     * Các loại event mà handler này hỗ trợ.
     * Đăng ký vào EventHandlerRegistry để consumer biết route.
     */
    private static final Set<String> TYPES = Set.of(
            "EMAIL_OTP",
            "EMAIL_WELCOME",
            "EMAIL_APPLICATION_ACCEPTED",
            "EMAIL_APPLICATION_REJECTED",
            "EMAIL_GENERIC"
    );

    private final ObjectMapper objectMapper;
    private final EmailService emailService;
    private final EmailWebhookEventRepository webhookEventRepository;

    @Override
    public Set<String> supportedTypes() {
        return TYPES;
    }

    @Override
    public void handle(String payloadJson) throws Exception {
        var root = objectMapper.readTree(payloadJson);
        String to = root.path("to").asText();
        String templateName = root.path("templateName").asText();
        var variables = root.path("variables");
        String idempotencyKey = root.path("idempotencyKey").asText(null);   // ← 1 dòng duy nhất

        // TTL 30 phút của idempotencyKey đã hết mà vẫn phải gửi lại (app chết lâu
        // rồi sống lại, reclaimer đẩy row về PENDING) thì Brevo coi là mail mới →
        // gửi trùng thật. Chặn bằng chính dữ liệu webhook của mình: đã có event
        // mang key này = mail đã tới Brevo → bỏ qua, return để consumer markSent
        // như gửi thành công. TTL của Brevo phủ <30 phút; lớp này phủ từ 30 phút
        // trở đi — hai lớp khít nhau.
        if (idempotencyKey != null && webhookEventRepository.existsByCustomHeader(idempotencyKey)) {
            log.info("[OUTBOX] Key {} đã có webhook event — bỏ qua gửi lại (mail đã tới Brevo)", idempotencyKey);
            return;
        }

        switch (templateName) {
            case "email/otp":
                emailService.sendOtpEmail(
                        to,
                        variables.path("username").asText(),
                        variables.path("otp").asText(),
                        idempotencyKey);
                break;

            case "email/welcome":
                emailService.sendWelcomeEmail(
                        to,
                        variables.path("username").asText(),
                        idempotencyKey);
                break;

            case "email/application-accepted":
                emailService.sendApplicationAcceptedEmail(
                        to,
                        variables.path("fullName").asText(),
                        variables.path("jobTitle").asText(),
                        variables.path("companyName").asText(),
                        idempotencyKey);
                break;

            case "email/application-rejected":
                emailService.sendApplicationRejectedEmail(
                        to,
                        variables.path("fullName").asText(),
                        variables.path("jobTitle").asText(),
                        variables.path("companyName").asText(),
                        variables.path("rejectedReason").asText(),
                        idempotencyKey);
                break;

            case "email/generic":
                // EMAIL_GENERIC – không có template định sẵn, lấy subject và html content từ payload
                emailService.sendHtmlEmail(
                        to,
                        root.path("subject").asText(),
                        root.path("htmlContent").asText(),
                        idempotencyKey);
                break;

            default:
                // TemplateName không nhận diện được — KHÔNG gửi gì. Ném để processRecord
                // revert PROCESSING -> PENDING + ghi last_error, entry vào DLQ khi hết lượt.
                // Trước khi fix: templateName lạ rơi vào generic và gửi mail RỖNG (subject/
                // htmlContent không có trong payload) rồi markSent — không retry, không vết.
                throw new IllegalStateException(
                        "Unknown templateName: '" + templateName + "' — check payload của event này");
        }
    }
}
