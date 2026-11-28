package com.example.boilerplate.features.webhook.controller;

import com.example.boilerplate.features.webhook.dto.BrevoWebhookEvent;
import com.example.boilerplate.features.webhook.service.BrevoWebhookService;
import com.fasterxml.jackson.core.JsonProcessingException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Endpoint nhận webhook transactional email từ Brevo.
 *
 * Endpoint này PUBLIC (permitAll trong SecurityConfig) - bản chất của webhook:
 * bên thứ ba phải gọi VÀO được, nên không thể bắt JWT. Bảo mật = tự xác thực
 * token trong controller, mọi request được coi là không tin cậy cho đến khi
 * qua bước đó.
 */
@RestController
@RequestMapping("/api/v1/webhooks")
@RequiredArgsConstructor
@Slf4j
public class BrevoWebhookController {

    private final BrevoWebhookService service;

    @Value("${mail.webhook-token:}")
    private String webhookToken;

    @PostMapping("/brevo")
    public ResponseEntity<Void> receive(
            @RequestHeader(name = "Authorization", required = false) String authHeader,
            @RequestBody String rawBody
    ) {

        // (1) Xác thực nguồn gửi — sai/thiếu token: 401, không xử lý gì thêm.
        if (webhookToken.isBlank() || authHeader == null
                || !authHeader.equals("Bearer " + webhookToken)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }

        // (2) Parse — body sai định dạng là event không hợp lệ: 400
        //     (Brevo không retry 4xx — đúng chủ đích "hủy vĩnh viễn").
        BrevoWebhookEvent event;
        try {
            event = service.parse(rawBody);
        } catch (JsonProcessingException e) {
            log.warn("[BREVO-WEBHOOK] Payload không parse được → 400: {}", rawBody);
            return ResponseEntity.badRequest().build();
        }

        // (3) Lưu event. Lỗi nội bộ (DB chết, pool cạn...) → trả 429:
        //     theo docs Brevo (docs.brevo.com/docs/retry-mechanism), "4xx codes,
        //     except 429, and any 5xx stop all retry attempts and discard" — 5xx
        //     discard event ngay, còn 200 thì Brevo coi đã giao và không bao giờ
        //     gửi lại. 429 là mã DUY NHẤT được Brevo retry: 10 phút → 1 giờ →
        //     2 giờ → 8 giờ (4 lần), đủ đệm cho DB sống lại và event được lưu.
        try {
            service.storeEvent(event, rawBody);
        } catch (Exception e) {
            log.error("[BREVO-WEBHOOK] Lưu event thất bại, trả 429 cho Brevo retry — event={}, body={}",
                    event, rawBody, e);
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build();
        }

        // (4) 200 với event hợp lệ đã lưu (hoặc bỏ qua có chủ đích) — báo
        //     "đã nhận, đã chịu trách nhiệm", Brevo không gửi lại.
        return ResponseEntity.ok().build();
    }
}
