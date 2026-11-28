package com.example.boilerplate.infrastructure.mail;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/** Cấu hình kết nối HTTP tới Brevo. */
@Data
@ConfigurationProperties(prefix = "mail.http")
public class MailHttpProperties {

    private String apiUrl;
    private String apiKey;
    private String senderEmail;
    private String senderName;
    private Duration connectTimeout = Duration.ofSeconds(5);
    private Duration readTimeout = Duration.ofSeconds(30);

    /** Giới hạn delay lấy từ response header để header sai không hẹn retry quá xa. */
    private Duration maxProviderRetryAfter = Duration.ofMinutes(10);
}