package com.example.boilerplate.features.webhook.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Ánh xạ payload webhook transactional email của Brevo.
 *
 * Tên field giữ nguyên wire-format của Brevo: "message-id" (kebab-case),
 * "ts_event" (snake_case) - dùng @JsonProperty để map, không đổi tên biến.
 *
 * @JsonIgnoreProperties: Brevo trả nhiều field hơn (id, date, ts, subject,
 * tags, sending_ip...) — bỏ qua field lạ để Brevo thêm field mới không làm vỡ endpoint.
 *
 * Nguồn schema: developers.brevo.com/docs/transactional-webhooks (Delivered event).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record BrevoWebhookEvent (
        String event,                       // "delivered" | "hard_bounce" | "deferred" | ...
        String email,                       // người nhận
        @JsonProperty("message-id") String messageId,
        @JsonProperty("ts_event") Long tsEvent   // epoch GIÂY UTC
){

}
