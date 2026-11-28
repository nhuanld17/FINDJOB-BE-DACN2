package com.example.boilerplate.features.webhook.service;

import com.example.boilerplate.features.webhook.dto.BrevoWebhookEvent;
import com.example.boilerplate.features.webhook.repository.EmailWebhookEventRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Slf4j
public class BrevoWebhookService {

    private final ObjectMapper objectMapper;
    private final EmailWebhookEventRepository repository;

    public BrevoWebhookEvent parse(String rawBody) throws JsonProcessingException {
        return objectMapper.readValue(rawBody, BrevoWebhookEvent.class);
    }

    /**
     * storeEvent = lưu event vào DB (động từ + danh từ, nói thẳng việc làm).
     * Bản trước đặt "record" — trùng keyword record của Java và danh từ
     * "bản ghi" — tên tệ, đã đổi.
     *
     * Chống trùng lặp theo cặp (message_id, event): Brevo gửi lặp (do retry
     * tự động, do bấm resend tay) chỉ ghi 1 row. Bắt buộc vì Brevo cam kết
     * at-least-once — "gửi ÍT NHẤT 1 LẦN": hứa không mất event, nhưng chấp nhận
     * gửi lại → phía nhận phải tự lọc trùng. Xem learn/80. Webhook.md mục 5.1.
     */
    @Transactional
    public void storeEvent(BrevoWebhookEvent event, String rawBody) {
        if (event.messageId() == null || event.event() == null) {
            // Payload parse được nhưng thiếu định danh -> không thể lọc trùng (dedupe) → bỏ qua,
            // vẫn để controller trả 200 (không cho Brevo retry một event rác).
            log.warn("[BREVO-WEBHOOK] Thiếu message-id/event — bỏ qua: {}", rawBody);
            return;
        }

        int inserted = repository.insertIfAbsent(
                event.event(), event.email(), event.messageId(), event.tsEvent(), rawBody);
        if (inserted == 0) {
            log.info("[BREVO-WEBHOOK] Trùng lặp — bỏ qua: {} {}",
                    event.messageId(), event.event());
        }
    }
}
