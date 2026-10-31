package com.example.boilerplate.infrastructure.mail;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.thymeleaf.context.Context;
import org.thymeleaf.spring6.SpringTemplateEngine;

@Service
@RequiredArgsConstructor
public class EmailService {

    private final MailSender mailSender;
    private final SpringTemplateEngine templateEngine;

    public void sendHtmlEmail(String to, String subject, String htmlContent) {
        mailSender.sendHtmlEmail(to, subject, htmlContent);
    }

    public void sendHtmlEmail(String to, String subject, String htmlContent, String idempotencyKey) {
        mailSender.sendHtmlEmail(to, subject, htmlContent, idempotencyKey);
    }

    // ==== OVERLOAD CŨ (không có idempotencyKey) — giữ lại cho caller gọi trực tiếp
    // ngoài đường outbox (AuthServiceImplement, ApplicationService): gửi sync trong
    // API request, không có key. null = HttpMailSender không thêm header idempotencyKey.

    public void sendOtpEmail(String to, String username, String otp) {                       // overload cũ
        sendOtpEmail(to, username, otp, null);
    }

    public void sendWelcomeEmail(String to, String username) {                               // overload cũ
        sendWelcomeEmail(to, username, null);
    }

    public void sendApplicationAcceptedEmail(String to, String fullName,
                                             String jobTitle, String companyName) {          // overload cũ
        sendApplicationAcceptedEmail(to, fullName, jobTitle, companyName, null);
    }

    public void sendApplicationRejectedEmail(String to, String fullName, String jobTitle,
                                             String companyName, String rejectedReason) {    // overload cũ
        sendApplicationRejectedEmail(to, fullName, jobTitle, companyName, rejectedReason, null);
    }

    // ==== OVERLOAD MỚI (có idempotencyKey) — đường outbox: EmailHandler đọc key từ payload truyền xuống

    public void sendOtpEmail(String to, String username, String otp, String idempotencyKey) {
        Context context = new Context();
        context.setVariable("username", username);
        context.setVariable("otp", otp);
        context.setVariable("expireMinutes", 5);

        String content = templateEngine.process("email/otp", context);
        sendHtmlEmail(to, "Your OTP Code", content, idempotencyKey);
    }

    public void sendWelcomeEmail(String to, String username, String idempotencyKey) {   // overload mới
        Context context = new Context();
        context.setVariable("username", username);
        context.setVariable("email", to);

        String content = templateEngine.process("email/welcome", context);
        sendHtmlEmail(to, "Welcome to Boilerplate!", content, idempotencyKey);
    }

    /**
     * Gửi email thông báo hồ sơ ĐƯỢC DUYỆT (ACCEPTED) cho ứng viên.
     *
     * @param to          Email ứng viên (luôn có — không phụ thuộc isPublic)
     * @param fullName    Tên ứng viên
     * @param jobTitle    Tên job đã ứng tuyển
     * @param companyName Tên công ty nhà tuyển dụng
     */
    public void sendApplicationAcceptedEmail(String to, String fullName,
                                             String jobTitle, String companyName, String idempotencyKey) {
        Context context = new Context();
        context.setVariable("fullName", fullName);
        context.setVariable("jobTitle", jobTitle);
        context.setVariable("companyName", companyName);

        String content = templateEngine.process("email/application-accepted", context);
        sendHtmlEmail(to, "Hồ sơ của bạn đã được duyệt - " + companyName, content, idempotencyKey);
    }

    /**
     * Gửi email thông báo hồ sơ BỊ TỪ CHỐI (REJECTED) cho ứng viên, kèm lý do từ chối.
     *
     * @param to             Email ứng viên (luôn có — không phụ thuộc isPublic)
     * @param fullName       Tên ứng viên
     * @param jobTitle       Tên job đã ứng tuyển
     * @param companyName    Tên công ty nhà tuyển dụng
     * @param rejectedReason Lý do từ chối (đã validate bắt buộc ở service)
     */
    public void sendApplicationRejectedEmail(String to, String fullName, String jobTitle,
                                             String companyName, String rejectedReason, String idempotencyKey) {
        Context context = new Context();
        context.setVariable("fullName", fullName);
        context.setVariable("jobTitle", jobTitle);
        context.setVariable("companyName", companyName);
        context.setVariable("rejectedReason", rejectedReason);

        String content = templateEngine.process("email/application-rejected", context);
        sendHtmlEmail(to, "Hồ sơ của bạn bị từ chối - " + companyName, content, idempotencyKey);
    }
}
