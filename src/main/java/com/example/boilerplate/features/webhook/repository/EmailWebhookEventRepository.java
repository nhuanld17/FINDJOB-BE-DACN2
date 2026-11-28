package com.example.boilerplate.features.webhook.repository;

import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class EmailWebhookEventRepository {

    private final EntityManager entityManager;

    /**
     * insertIfAbsent = chỉ chèn khi cặp (message_id, event) CHƯA tồn tại -
     * đã có thì bỏ qua im lặng, trả 0. Tên hàm nói thẳng điều SQL làm:
     * "INSERT ... ON CONFLICT (message_id, event) DO NOTHING" của Postgres
     * (tương đương "INSERT IGNORE" của MySQL — cú pháp MySQL, không dùng ở đây).
     *
     * Idempotent = thao tác chạy 2 lần cho kết quả như chạy 1 lần; event trùng
     * (message_id, event) → DO NOTHING (bỏ qua, return 0).
     *
     * Vì sao MỘT câu lệnh mà không phải SELECT-check rồi INSERT?
     * Mỗi câu SQL đơn lẻ chạy trong đúng 1 transaction -> tự nó nguyên tử
     * (hoàn toàn hoặc không gì cả). Nhưng tách 2 câu = 2 transaction, giữa
     * chúng có khoảng trống: request B đọc thấy "chưa có" trong lúc request A
     * chưa kịp commit → cả 2 cùng insert -> một cái văng lỗi UNIQUE.
     * ON CONFLICT gộp KIỂM TRA + GHI vào cùng 1 transaction: B chỉ việc đợi
     * A (lock trên unique index) -> A xong → B thấy conflict → bỏ qua im lặng.
     * Không còn khoảng trống để chen → không còn race condition.
     */
    public int insertIfAbsent(String event, String email, String messageId,
                              Long tsEvent, String raw) {
        return entityManager.createNativeQuery("""
                        INSERT INTO email_webhook_event (event, email, message_id, ts_event, raw)
                        VALUES (:event, :email, :messageId, :tsEvent, CAST(:raw AS jsonb))
                        ON CONFLICT (message_id, event) DO NOTHING
                        """)
                .setParameter("event", event)
                .setParameter("email", email)
                .setParameter("messageId", messageId)
                .setParameter("tsEvent", tsEvent)
                .setParameter("raw", raw)
                .executeUpdate();
    }

    /**
     * Đã có event webhook nào mang giá trị X-Mailin-custom này chưa?
     *
     * Brevo echo X-Mailin-custom trong MỌI event (docs transactional-webhooks:
     * field xuất hiện trong Sent/Clicked/Deferred/Delivered/Bounce...), nên
     * chỉ cần query 1 field trong cột raw (JSONB payload gốc) — không cần biết
n     * message-id, không cần lọc loại event: event nào chứng minh mail đã vào
     * Brevo đều đủ để coi mail đã gửi thành công trước đó.
     *
     * Mục đích: chặn gửi trùng khi retry rơi ra ngoài TTL 30 phút của
     * idempotencyKey (app chết lâu rồi sống lại, reclaimer đẩy row về
     * PENDING → POST lại sẽ thành mail mới với Brevo). TTL của Brevo phủ
     * khoảng <30 phút; lớp này phủ từ 30 phút trở đi — hai lớp khít nhau.
     */
    public boolean existsByCustomHeader(String headerValue) {
        return !entityManager.createNativeQuery("""
                        SELECT 1 FROM email_webhook_event
                        WHERE raw->>'X-Mailin-custom' = :v
                        LIMIT 1
                        """)
                .setParameter("v", headerValue)
                .getResultList()
                .isEmpty();
    }
}
