---
title: Hệ thống Email FINDJOB-BE — Outbox (gửi ra) + Webhook Brevo (nhận về)
date: 2026-09-19
tags:
  - email
  - outbox
  - webhook
  - brevo
  - redis-stream
aliases:
  - Email System
  - He thong email
status: sơ đồ kiến trúc tổng thể + giải thích luồng · phần mô tả chi tiết từng thành phần chưa viết
---

# Hệ thống Email FINDJOB-BE

## Sơ đồ kiến trúc tổng thể

```mermaid
graph TD
    subgraph OUTBOUND["GỬI RA — hệ thống tự khởi tạo"]
        A["Nghiệp vụ<br/>(cần gửi mail)"] -->|"1. Ghi row PENDING vào outbox<br/>trong cùng TX với nghiệp vụ"| B[("outbox (Postgres)<br/>row PENDING")]
        B -->|"2. Listener đẩy message vào stream<br/>ngay sau khi TX commit"| C["Redis Stream<br/>findjob:event-queue"]
        B -->|"3. Scheduler đẩy lại row PENDING<br/>mỗi 10 giây (dự phòng)"| C
        C -->|"4. 8 worker XREADGROUP<br/>đọc message về"| D["EventStreamConsumer<br/>claim → dispatch"]
        D -->|"5. Route theo eventType,<br/>render template"| E["EmailHandler<br/>→ EmailService"]
        E -->|"6. POST sang Brevo<br/>kèm Idempotency-Key"| F["Brevo API<br/>POST /v3/smtp/email"]
        D -->|"7. Ghi kết quả<br/>SENT hoặc FAILED"| G[("outbox<br/>SENT / FAILED")]
        C -.->|"8. Message xử lý lỗi<br/>không ACK, nằm lại PEL"| H2["PendingReclaimer<br/>30 giây/lần"]
        H2 -->|"8a. Worker chết thật<br/>(idle quá 60s + DB xác nhận row đứng yên)<br/>→ giành lại và xử lý tiếp"| D
        H2 -->|"8b. Hết lượt giao (5 lần)<br/>→ DLQ, row FAILED"| DLQ[("findjob:event-dlq")]
        H2 -.->|"8c. Row đã SENT/FAILED<br/>→ chỉ XACK dọn PEL"| G
        H2 -.->|"8d. requeueStaleProcessing:<br/>row PROCESSING bỏ rơi quá 2 phút → PENDING"| B
    end

    F -.->|"9. Brevo nhận mail,<br/>giữ trạng thái để báo về sau"| H((Brevo))

    subgraph INBOUND["NHẬN VỀ — Brevo gọi vào"]
        H ==>|"10. Brevo POST sự kiện về webhook<br/>kèm token: delivered / hard_bounce"| I["BrevoWebhookController<br/>verify token → parse"]
        I -->|"11. Verify token,<br/>parse body thành event"| J["BrevoWebhookService<br/>storeEvent"]
        J -->|"12. INSERT ON CONFLICT<br/>(message_id, event) DO NOTHING"| K[("email_webhook_event<br/>(Postgres)")]
    end
```

## Giải thích luồng của sơ đồ

Các mũi tên trong sơ đồ được đánh số theo thứ tự dòng dữ liệu chảy: **1–7** là đường chính của luồng gửi ra, **8** là lưới cứu của luồng gửi ra, **9** là bước bàn giao sang Brevo, **10–12** là luồng nhận về. Mọi mũi tên trong sơ đồ đều là một bước chạy thật — hai luồng độc lập, chỉ gặp nhau ở Brevo, nên không có mũi tên nào nối chúng.

### 1. Luồng gửi ra

1. **Nhánh 1** — Nghiệp vụ ghi một row `PENDING` vào bảng `outbox` trong **cùng transaction** với dữ liệu nghiệp vụ. Payload JSON chứa đủ dữ liệu để gửi (`to`, `templateName`, `variables`) và một `idempotencyKey` sinh ngay tại đây. Commit thì row và dữ liệu nghiệp vụ cùng có, rollback thì cùng mất.
2. **Nhánh 2 (listener đẩy message vào stream ngay sau khi commit) và nhánh 3 (scheduler đẩy lại row `PENDING` mỗi 10 giây)** — hai đường đưa row vào Redis Stream `findjob:event-queue`. Đường chính (nhánh 2 — listener đẩy message vào stream ngay sau khi commit) có độ trễ mili giây; đường dự phòng (nhánh 3 — scheduler đẩy lại row `PENDING` mỗi 10 giây) trễ tối đa 10 giây và chỉ có việc khi đường chính không đẩy được. Vì có hai đường nên một row có thể vào stream hai lần — đây là chủ ý, không phải lỗi.
3. **Nhánh 4** — consumer group `findjob-workers` có 8 worker đọc message bằng `XREADGROUP`; mỗi message chỉ được giao cho một worker.
4. *(trong worker, không phải một nhánh)* — worker **giành quyền xử lý** row bằng một câu UPDATE có guard trạng thái. Không giành được (row đã `SENT`, hoặc worker khác cầm trước) thì ACK message và bỏ qua.
5. **Nhánh 5** — giành được thì route theo `eventType` tới handler; handler render template.
6. **Nhánh 6 (POST sang Brevo kèm `Idempotency-Key`)** — khoá được sinh từ nhánh 1 (ghi row `PENDING` vào outbox trong cùng TX). Brevo nhớ khoá này 30 phút, nên lần gửi lại của cùng row không tạo thêm mail.
7. **Nhánh 7** — chốt kết quả vào DB: `SENT` nếu gửi thành công, về `PENDING` nếu thất bại để thử lại. Sau khi chốt trạng thái mới ACK message; message xử lý lỗi không được ACK.
8. **Nhánh 8** — message nằm lại PEL được `PendingReclaimer` (30 giây một lần) giành lại, đối chiếu DB rồi rẽ làm bốn đường ra: **8a** row `QUEUED`/`PROCESSING` đứng yên quá 2 phút (worker chết thật) → giành lại và xử lý tiếp (quay về `EventStreamConsumer`, tức nhánh 4); **8b** hết lượt giao (5 lần vẫn lỗi) → đẩy vào DLQ `findjob:event-dlq` và row thành `FAILED`; **8c** row đã `SENT`/`FAILED` (crash giữa lúc chốt trạng thái và `XACK`) → chỉ `XACK` dọn PEL, không xử lý lại; **8d** lưới riêng cho row `PROCESSING` bị bỏ rơi (`requeueStaleProcessing`) → đưa về `PENDING` để polling scheduler đẩy lại. `SENT` và `FAILED` là hai trạng thái kết thúc.
9. **Nhánh 9** — Brevo nhận mail và giữ trạng thái của nó. Đây là điểm bàn giao sang luồng thứ hai.

### 2. Luồng nhận về

1. **Nhánh 10** — Brevo POST sự kiện trạng thái về `/api/v1/webhooks/brevo`. Endpoint này public, tự kiểm tra tham số `token`; sai thì trả 401.
2. **Nhánh 11** — parse body; body sai định dạng thì trả 400.
3. **Nhánh 12** — ghi vào bảng `email_webhook_event` bằng `INSERT … ON CONFLICT (message_id, event) DO NOTHING`. Chống trùng theo **cặp**, vì cùng một mail có nhiều loại event, và Brevo có thể gửi lặp cùng một event.
4. *(trong controller)* — luôn trả 200, kể cả khi ghi DB thất bại: Brevo coi 5xx là lỗi vĩnh viễn và huỷ event, nên hệ thống chọn giữ event lại phía Brevo thay vì để mất.

### 3. Ba vòng chạy nền (nhánh 3 — scheduler đẩy lại row `PENDING` mỗi 10 giây; nhánh 8 — message xử lý lỗi không ACK, nằm lại PEL)

- Nhánh 3 — scheduler 10 giây: đẩy nốt row `PENDING` còn sót, và kéo row `QUEUED` kẹt quá 15 phút về `PENDING` để đẩy lại.
- Nhánh 8 — `PendingReclaimer` 30 giây: cứu message trong PEL và row `PROCESSING` bị bỏ rơi.
- Cả hai chạy trên mọi instance, tự chống tranh nhau: `FOR UPDATE SKIP LOCKED` khi lấy batch, `XCLAIM` theo thời gian idle, UPDATE có guard trạng thái khi claim.

### 4. Ba chỗ dòng chảy chưa khép kín

- Chiều gửi ra không lưu `message-id` do Brevo cấp (nhánh 6 — POST sang Brevo kèm `Idempotency-Key` — chỉ gửi đi, không đọc phản hồi), nên **không nối được theo `message-id`**.
- Ghi DB thất bại ở nhánh 12 (INSERT `ON CONFLICT (message_id, event) DO NOTHING`) thì event đó không có bản ghi nào, và Brevo cũng không gửi lại.
- Row `FAILED` (nhánh 7 — ghi kết quả `SENT` hoặc `FAILED`) và message trong DLQ không có bước tự động tiếp theo, cần người vận hành xử lý.

## Chi tiết nhánh 1 (ghi row `PENDING` vào outbox, trong cùng TX với nghiệp vụ)

**Vấn đề tiếp nhận.** Đầu vào là một sự kiện nghiệp vụ cần gửi mail; đầu ra là row `PENDING` trong DB cùng `OutboxSavedEvent` đã phát. Không có lỗi nào truyền từ thành phần trước vào; lỗi phát sinh tại đây chỉ gồm hai chỗ — serialize payload thành JSON và INSERT row vào bảng `outbox`.

**Nhánh này làm gì.** Nghiệp vụ gọi `OutboxService.savePending(...)` để INSERT một row vào bảng `outbox` với status `PENDING`. Lệnh INSERT này chạy trong **cùng transaction** với nghiệp vụ — nhờ mặc định `Propagation.REQUIRED` của `@Transactional`, service outbox join vào transaction đang mở. Sau khi INSERT xong, caller phát `OutboxSavedEvent`; event này chỉ được listener nhận **sau khi transaction commit** (nhánh 2 — listener đẩy message vào stream ngay sau khi commit).

Kết quả cuối của nhánh: một row trong DB, và — nếu transaction commit — một event đã được phát. Chưa có gì đi ra Redis ở nhánh này.

### Code

#### 1. `Outbox` entity — ánh xạ row

**File:** `src/main/java/com/example/boilerplate/common/outbox/entity/Outbox.java` — trọn file.

```java
package com.example.boilerplate.common.outbox.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.UpdateTimestamp;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * 1 outbox = 1 event cần xử lí
 *
 * Row này được ghi CÙNG TRANSACTION với nghiệp vụ — ví dụ hàm register()
 * vừa lưu user vừa ghi row EMAIL_OTP. Commit thì cả hai cùng vào DB,
 * rollback thì cả hai cùng biến mất. Nhờ vậy không bao giờ có trường hợp
 * "tạo user xong mà quên gửi mail".
 *
 * 5 trạng thái của row:
 * PENDING    — mới ghi, chưa đưa vào Redis
 * QUEUED     — đã nằm trong Redis, chờ consumer gửi
 * PROCESSING — consumer đang giành quyền gửi mail (atomic claim)
 * SENT       — mail đã gửi thành công
 * FAILED     — thử quá nhiều lần vẫn hỏng, bỏ cuộc
 */
@Entity
@Table(name = "outbox")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class Outbox {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * Loại event - EMAIL_OTP, EMAIL_WELCOME, consumer sẽ dựa vào đây để chọn cách
     * xử lí
     */
    @Column(name = "event_type", nullable = false, length = 100)
    private String eventType;

    /**
     * Loại đối tượng nghiệp vụ liên quan đến event này - VD: USER, JOB, APPLICATION
     * Kết hợp với aggregateId để truy vết khi debug, KHÔNG dùng trong xử lí logic
     */
    @Column(name = "aggregate_type", length = 50)
    private String aggregateType;

    /**
     * ID của đối tượng nghiệp vụ - VD: 42 (tức là USER 42)
     * Chỉ để debug, ko dùng trong logic xử lí
     */
    @Column(name = "aggregate_id")
    private Long aggregateId;

    /**
     * Toàn bộ dữ liệu cần để gửi mail, đóng gói thành JSON:
     * {"to": "nam@gmail.com", "templateName": "email/otp", "variables": {...}}
     *
     * Consumer chỉ đọc payload này, KHÔNG quay lại bảng users lấy thêm —
     * vì giữa lúc ghi và lúc gửi có thể cách nhau lâu (Redis chết...),
     * dữ liệu users có thể đã đổi. Payload là "bản chụp" tại thời điểm ghi.
     *
     * @JdbcTypeCode: bắt buộc để Hibernate ghi chuỗi String vào cột jsonb
     * của PostgreSQL — thiếu là lỗi kiểu dữ liệu lúc INSERT.
     */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb", nullable = false)
    private String payload;

    /**
     * Trạng thái hiện tại của event
     */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private OutboxStatus status;

    /**
     * Đếm số lần đẩy event vào redis stream lỗi (redis chết, mất kết nối)
     *
     * Lưu ý: Không đếm lỗi xử lí event. Xử lí event lỗi là thuộc về redis -
     * redis tự đếm số lần giao lại message (deliveryCount) trong PEL và
     * PendingReclaimer dựa vào số đó:
     * - deliveryCount < maxRetries -> còn lượt -> XCLAIM claim lại -> xử lí lại
     * - deliveryCount >= maxRetries -> hết lượt -> chuyển qua DLQ + markFailed
     *
     * Field này chỉ dành cho lỗi ở phía đẩy.
     */
    @Column(name = "retry_count", nullable = false)
    @Builder.Default
    private int retryCount = 0;

    /**
     * Số lần thử tối đa = 5. Thử hỏng đủ 5 lần thì bỏ cuộc (FAILED)
     * Dùng cho 2 việc:
     * - Đẩy message vào redis hỏng -> row FAILED
     * - Gửi mail hỏng 5 lần (Redis giao lại 5 lần) -> chuyển vào DLQ
     */
    @Column(name = "max_retries", nullable = false)
    @Builder.Default
    private int maxRetries = 5;

    /**
     * Hẹn giờ thử lại: đẩy hỏng thì không đẩy lại ngay mà hẹn xa dần
     * (30 giây -> 1 phút -> 2 phút ...). Chưa đến giờ thì polling bỏ qua row.
     * NULL -> được thử đẩy lại vào stream ngay lập tức
     */
    @Column(name = "next_retry_at")
    private Instant nextRetryAt;

    /**
     * Lỗi gần nhất - VD: "Redis Connection Timeout". Để debug
     */
    @Column(name = "last_error")
    private String lastError;

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at")
    private Instant updatedAt;
}
```

- `payload` — `@JdbcTypeCode(SqlTypes.JSON)` là **bắt buộc**: cột trong DB là `jsonb` còn kiểu Java là `String`; thiếu annotation này Hibernate báo lỗi kiểu dữ liệu ngay lúc INSERT.
- `status` — `@Enumerated(EnumType.STRING)` lưu **tên** enum (`PENDING`, `QUEUED`…) chứ không lưu số thứ tự, nhờ vậy câu SQL guard ở các nhánh sau so sánh chuỗi được (`WHERE status = 'PENDING'`), và thứ tự khai báo enum có thể đổi mà không làm hỏng dữ liệu cũ.
- `retryCount` và `maxRetries` — `maxRetries` được dùng ở **hai chặng khác nhau**, và hai chặng đếm bằng hai bộ đếm khác nhau: chặng đẩy vào Redis đếm bằng `retry_count` trong DB (nhánh 3 — scheduler đẩy lại row `PENDING` mỗi 10 giây), chặng xử lý mail đếm bằng `deliveryCount` do Redis quản lý trong PEL (nhánh 4 — 8 worker đọc message từ stream). Cùng một con số `5` nhưng không chia sẻ ngân sách.
- `nextRetryAt` và `lastError` — hai field phục vụ chặng **đẩy**: hẹn giờ thử lại xa dần và lưu lý do lần hỏng gần nhất. `nextRetryAt` để `NULL` nghĩa là được thử đẩy lại ngay ở lượt polling kế tiếp (guard của `lockPendingBatch`, nhánh 3 — scheduler đẩy lại row `PENDING` mỗi 10 giây).
- `createdAt` và `updatedAt` — `created_at` do Hibernate set một lần và không bao giờ đổi; `updated_at` được set lại ở **mọi** UPDATE sau này. Cột `updated_at` trở thành mốc thời gian dùng chung cho các guard dạng "row đứng yên quá N phút" ở nhánh 3 (scheduler đẩy lại row `PENDING` mỗi 10 giây), nhánh 7 (ghi kết quả `SENT` hoặc `FAILED`) và nhánh 8 (message xử lý lỗi không ACK, nằm lại PEL) — vì vậy nhánh 1 không chỉ ghi dữ liệu, nó còn khởi tạo cái đồng hồ mà các lưới cứu dựa vào.
- `eventType`, `aggregateType`, `aggregateId` — `eventType` là thứ nhánh 5 (route theo `eventType` rồi render template) dùng để chọn handler; hai field `aggregate*` chỉ để truy vết khi debug và không tham gia xử lý logic.
- Javadoc của class lấy ví dụ "hàm `register()` vừa lưu user vừa ghi row `EMAIL_OTP`". Đây là **mô tả ý định thiết kế**, chưa phải mã đang chạy: `register()` hiện gọi `EmailService` trực tiếp và không ghi outbox (xem 1.5 ở bảng nhánh lỗi dưới).
- Năm annotation Lombok (`@Getter`, `@Setter`, `@Builder`, `@NoArgsConstructor`, `@AllArgsConstructor`) sinh ra constructor builder mà `savePending` dùng, và sinh setter mà các câu UPDATE qua JPA ở nhánh sau cần.

#### 2. `OutboxStatus` — trạng thái khởi tạo

**File:** `src/main/java/com/example/boilerplate/common/outbox/entity/OutboxStatus.java` — phần khai báo hằng số.

```java
public enum OutboxStatus {
    PENDING,
    QUEUED,
    PROCESSING,
    SENT,
    FAILED
}
```

Nhánh 1 chỉ ghi được `PENDING`. Các trạng thái còn lại thuộc nhánh sau: `QUEUED` do nhánh 2 (listener đẩy message vào stream ngay sau khi commit) hoặc nhánh 3 (scheduler đẩy lại row `PENDING` mỗi 10 giây) ghi; `PROCESSING` do nhánh 4 (8 worker đọc message từ stream) ghi; `SENT` và `FAILED` là hai trạng thái kết thúc, do nhánh 7 (ghi kết quả `SENT` hoặc `FAILED`) thiết lập.

#### 3. Tầng dữ liệu — migration `V16`

**File:** `src/main/resources/db/migration/V16__create_outbox_table.sql` — trọn file.

```sql
CREATE TABLE outbox (
    id            BIGSERIAL PRIMARY KEY,
    event_type    VARCHAR(100) NOT NULL,
    aggregate_type VARCHAR(50),
    aggregate_id  BIGINT,
    payload       JSONB NOT NULL,                 -- {to, templateName, variables{...}}
    status        VARCHAR(20) NOT NULL DEFAULT 'PENDING', -- PENDING|QUEUED|PROCESSING|SENT|FAILED
    retry_count   INT NOT NULL DEFAULT 0,
    max_retries   INT NOT NULL DEFAULT 5,
    next_retry_at TIMESTAMPTZ,
    last_error    TEXT,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_outbox_pending ON outbox (next_retry_at, created_at) WHERE status = 'PENDING';
CREATE INDEX idx_outbox_status_queued ON outbox (created_at) WHERE status = 'QUEUED';
CREATE INDEX idx_outbox_status_sent_created ON outbox (status, created_at);
```

- `payload JSONB NOT NULL`: Postgres kiểm tra JSON hợp lệ ngay ở tầng dữ liệu, nên row không hợp lệ không thể tồn tại kể cả khi có ai đó INSERT bằng tay.
- `DEFAULT 'PENDING'`, `DEFAULT 0`, `DEFAULT 5`: lớp bảo hiểm thứ hai, trùng với giá trị service truyền vào.
- Ba index phục vụ đúng ba đường quét của các nhánh sau: `idx_outbox_pending` cho `lockPendingBatch` của nhánh 3 (scheduler đẩy lại row `PENDING` mỗi 10 giây; điều kiện quét là `retry_count < max_retries` và `next_retry_at`), `idx_outbox_status_queued` cũng cho nhánh 3 (tìm row `QUEUED` kẹt quá 15 phút), `idx_outbox_status_sent_created` cho truy vấn theo trạng thái khi vận hành.

#### 4. Caller — `OutboxTestService.send`

**File:** `src/main/java/com/example/boilerplate/features/test/outbox/OutboxTestService.java` — method `send(int count)`.

```java
    @Transactional
    public Map<String, Object> send(int count) {
        log.info("[TEST] Sending {} test emails...", count);
        List<Long> ids = new ArrayList<>();
        // Xoay vòng qua danh sách email test có sẵn (21 địa chỉ),
        // để tạo được số lượng lớn hơn danh sách (vd 200 mail từ 21 địa chỉ).
        for (int i = 0; i < count; i++) {

            Map<String, Object> payload = new HashMap<>();
            payload.put("to", TEST_EMAILS.get(i % TEST_EMAILS.size()));
            payload.put("templateName", "email/generic");
            payload.put("subject", "Test outbox #" + (i + 1));
            payload.put("htmlContent", "<h1>Test outbox " + (i + 1) + "</h1>");

            Outbox saved = outboxService.savePending(
                    "EMAIL_GENERIC", "TEST", null, payload);
            ids.add(saved.getId());
            if (i < 25 || i % 25 == 0) {   // log 25 mail đầu + mỗi 25 mail để đỡ spam log
                log.info("[TEST] Created outbox={} to={}", saved.getId(),
                        TEST_EMAILS.get(i % TEST_EMAILS.size()));
            }
            eventPublisher.publishEvent(new OutboxSavedEvent(saved.getId(), saved));
        }
        log.info("[TEST] Done! Created {} outbox(es): {}", ids.size(), ids);
        return Map.of("created", ids.size(), "outboxIds", ids);
    }
```

Đây là **caller duy nhất gọi `savePending` trong toàn bộ mã nguồn**: một endpoint test (`/api/test/outbox/send`, khai báo public trong `SecurityConfig`), không phải luồng nghiệp vụ thật.

Trong mỗi vòng lặp có hai lệnh và chúng chạy trong cùng một transaction của method:

- `outboxService.savePending(...)` — INSERT row.
- `eventPublisher.publishEvent(new OutboxSavedEvent(...))` — phát event. Lệnh này **không** gọi listener ngay: `OutboxEventListener` khai báo `@TransactionalEventListener(phase = AFTER_COMMIT)` nên Spring giữ event lại, chỉ giao cho listener sau khi transaction commit. Vì vậy thứ tự hai lệnh trong code không quan trọng; điều quan trọng là cả hai cùng nằm trong một transaction.

#### 5. `OutboxService.savePending` — chỗ INSERT thật sự

**File:** `src/main/java/com/example/boilerplate/common/outbox/service/OutboxService.java` — method `savePending(...)`.

```java
    @Transactional
    public Outbox savePending(String eventType, String aggregateType,
                                   Long aggregateId, Map<String, Object> payload) {
        try {

            payload.put("idempotencyKey", UUID.randomUUID().toString());

            return outboxRepository.save(Outbox.builder()
                            .eventType(eventType)
                            .aggregateType(aggregateType)
                            .aggregateId(aggregateId)
                            .payload(objectMapper.writeValueAsString(payload))
                            .status(OutboxStatus.PENDING)
                            .retryCount(0)
                            .maxRetries(5)
                    .build());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Serial payload failed: " + eventType, e);
        }
    }
```

- **`idempotencyKey` được gắn vào payload trước khi serialize.** Đây là hành vi quan trọng nhất của nhánh 1 (ghi row `PENDING` vào outbox trong cùng TX với nghiệp vụ). Khoá được sinh **một lần cho mỗi row**, nằm trong JSON lưu ở cột `payload`, nên nó đi theo row qua Redis, qua worker, tới tận header gửi Brevo (nhánh 6 — POST sang Brevo kèm `Idempotency-Key`). Mọi lần thử lại của cùng row dùng lại đúng khoá này; chỉ row mới mới có khoá mới.
- **`objectMapper.writeValueAsString(payload)` là điểm duy nhất có thể ném lỗi nghiệp vụ** (payload chứa kiểu Jackson không serialize được). Lỗi được bọc thành `IllegalStateException` và ném ra ngoài, để transaction rollback thay vì ghi một row có payload hỏng.
- **Ba giá trị khởi tạo được ghi tường minh trong builder**: `status = PENDING`, `retryCount = 0`, `maxRetries = 5`. Hai trường sau trùng với `@Builder.Default` của entity, nhưng ghi tường minh ở đây để người đọc service biết ngay row mới có ngân sách 5 lần thất bại.
- **`nextRetryAt` không được set → NULL.** Theo guard của `lockPendingBatch` (nhánh 3 — scheduler đẩy lại row `PENDING` mỗi 10 giây), `NULL` nghĩa là row đủ điều kiện được đẩy đi ngay ở lượt polling kế tiếp.
- **Annotation `@Transactional` trên method** cần cho chính method này, và vì propagation mặc định là `REQUIRED`, khi caller đang có transaction thì method **join** vào đó. Đó là cơ chế tạo ra "1 TX duy nhất" ở nhãn nhánh 1 (ghi row `PENDING` vào outbox trong cùng TX với nghiệp vụ) — không có transaction thứ hai nào được mở.
- `outboxRepository.save(...)` trả về entity đã có `id` do DB sinh (`GenerationType.IDENTITY`), nên caller đọc được `saved.getId()` để phát event.

#### 6. `OutboxSavedEvent` — tín hiệu bàn giao cho nhánh 2 (listener đẩy message vào stream ngay sau khi commit)

**File:** `src/main/java/com/example/boilerplate/common/outbox/event/OutboxSavedEvent.java` — trọn record.

```java
public record OutboxSavedEvent(
        Long outboxId,
        Outbox outbox
) {
}
```

Record mang **cả `outboxId` và cả entity `Outbox`**. Listener của nhánh 2 (đẩy message vào stream ngay sau khi commit) dùng `event.outbox()` để dựng message cho Redis mà **không cần query lại DB** — cùng lý do với việc payload được đóng gói sẵn: sau commit, dữ liệu có thể đã đổi.

### Nhánh lỗi của nhánh 1 (ghi row `PENDING` vào outbox trong cùng TX với nghiệp vụ)

| # | Kịch bản | Hậu quả | Ai xử lý | Kết cục |
|---|---|---|---|---|
| 1.1 | `objectMapper.writeValueAsString` ném lỗi (payload chứa kiểu không serialize được) | `IllegalStateException` ném ra giữa transaction | Nghiệp vụ (transaction rollback) | An toàn: không có row, không có mail |
| 1.2 | INSERT lỗi (DB chết, vi phạm constraint) | Exception ném ra giữa transaction | Nghiệp vụ (transaction rollback) | An toàn: nghiệp vụ cũng không commit |
| 1.3 | Transaction nghiệp vụ rollback **sau** khi `savePending` đã chạy | Row biến mất theo transaction; listener `AFTER_COMMIT` không được gọi nên không có message nào được đẩy | Không cần ai | An toàn: đúng thiết kế — không gửi mail cho dữ liệu nghiệp vụ không tồn tại |
| 1.4 | Transaction commit nhưng ứng dụng tắt trước khi listener chạy | Row nằm ở `PENDING`, chưa có message trong Redis | Nhánh 3 (polling sau khi app khởi động lại) | Tự khỏi |
| 1.5 | Nghiệp vụ gọi `EmailService` trực tiếp thay vì ghi outbox (`AuthServiceImplement.register`, `.verifyOtp`, `.resendOtp`, `.login`; `ApplicationService` trong hai nhánh duyệt/từ chối hồ sơ) | Mail gửi **ngay trong transaction**, trước khi commit. Nếu transaction rollback sau đó thì mail đã rời hệ thống trong khi dữ liệu nghiệp vụ không tồn tại. Không có row outbox, nên không có thử lại, không có `Idempotency-Key`, không có vết trong DB | **Chưa có thành phần nào xử lý** | Rủi ro đã biết: mail "mồ côi" không thể phát hiện hay thu hồi |
| 1.6 | Nghiệp vụ tạo hai row cho cùng một sự kiện (gọi `savePending` hai lần, hoặc nghiệp vụ được retry ở tầng API) | Hai row, hai `idempotencyKey` khác nhau, hai mail tới cùng hộp thư | **Chưa có thành phần nào xử lý** | Rủi ro đã biết: `Idempotency-Key` ở nhánh 6 (POST sang Brevo kèm `Idempotency-Key`) không chặn được vì khoá sinh theo row, không theo sự kiện nghiệp vụ |

### Bàn giao

- **Sang nhánh 2 (listener đẩy message vào stream ngay sau khi commit)**: `OutboxSavedEvent` đã được phát cùng transaction. Listener chỉ nhận được event này nếu transaction commit.
- **Sang nhánh 3 (scheduler đẩy lại row `PENDING` mỗi 10 giây)**: row `PENDING` trong bảng `outbox`. Đây là trạng thái nền tảng — mọi nhánh cứu hộ phía sau đều bắt đầu từ việc row còn `PENDING`.
- **Hai trường hợp 1.5 và 1.6 không đi qua đường outbox**: mail đã được gọi gửi trực tiếp, hoặc đã có hai row cho hai lần gửi — không nhánh nào phía sau nhìn thấy chúng để mà xử lý.

## Chi tiết nhánh 2 (listener đẩy message vào stream ngay sau khi commit)

**Vấn đề tiếp nhận.** Việc đẩy chỉ có nghĩa khi transaction nghiệp vụ đã commit: lúc đó `OutboxSavedEvent` mới phát, và row `PENDING` đã nằm trong bảng `outbox`. Nhiệm vụ là đưa message của row đó vào Redis Stream và chuyển row sang `QUEUED` ngay, để row không phải chờ tới lượt quét của nhánh 3 (scheduler đẩy lại row `PENDING` mỗi 10 giây).

Hai trường hợp không có gì để đẩy: nghiệp vụ gọi `EmailService` trực tiếp — mail rời hệ thống ngay trong transaction, không có row outbox và không sinh `OutboxSavedEvent`; và nghiệp vụ tạo hai row cho cùng một sự kiện — hai row, hai `idempotencyKey`, nên đường đẩy sẽ gửi hai mail như hai sự kiện riêng biệt.

**Nhánh này làm gì.** Ngay sau khi transaction nghiệp vụ commit, Spring gọi `OutboxEventListener.onSaved` với `OutboxSavedEvent` đã phát ở nhánh 1. Listener đẩy message vào Redis Stream bằng `EventStreamProducer.push`, rồi đổi row `PENDING` → `QUEUED` bằng `OutboxService.markQueued`. Cả hai việc chạy trên một virtual thread riêng, không nằm trên thread của request.

Đây là đường **chính** đưa message vào stream: độ trễ chỉ là thời gian một lệnh `XADD` cộng một lệnh `UPDATE`. Nhánh 3 (scheduler đẩy lại row `PENDING` mỗi 10 giây) làm cùng việc nhưng chậm hơn, và chỉ có việc khi nhánh này không hoàn thành.

### Code

#### 1. `OutboxEventListener` — trọn file

**File:** `src/main/java/com/example/boilerplate/common/outbox/event/OutboxEventListener.java` — trọn file.

```java
package com.example.boilerplate.common.outbox.event;

import com.example.boilerplate.common.outbox.producer.EventStreamProducer;
import com.example.boilerplate.common.outbox.service.OutboxService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Slf4j
@Component
@RequiredArgsConstructor
public class OutboxEventListener {

    private final EventStreamProducer eventStreamProducer;
    private final OutboxService outboxService;

    /**
     * Đường push chính của outbox pattern: đẩy event vào Redis Stream ngay sau khi
     * transaction nghiệp vụ commit xong.
     *
     * AFTER_COMMIT: chỉ chạy khi transaction đã commit thành công. Nếu transaction
     * rollback (nghiệp vụ lỗi) thì event không được đẩy, tránh consumer xử lý một
     * event mà dữ liệu nghiệp vụ tương ứng không tồn tại trong db.
     *
     * @Async("emailTaskExecutor"): chạy trên thread pool riêng dùng virtual Thread,
     * không giữ thread của request trong lúc gọi XADD tới redis (network call, có thể chậm).
     *
     * Kết quả:
     * - Push thành công -> markQueuedWithRetry đổi status PENDING -> QUEUED. Từ điểm
     *   này việc xử lý event thuộc về consumer; polling scheduler không đụng đến row nữa.
     * - Push thất bại (redis lỗi, crash giữa chừng, markQueued hỏng cả 3 lần retry):
     *   không ném exception, giữ nguyên status PENDING. OutboxPollingScheduler.pollOutbox()
     *   sẽ lấy các row PENDING này và đẩy lại trong chu kỳ poll kế tiếp.
     *
     * Không ném exception vì code chạy sau commit, không còn transaction nào để rollback;
     * status PENDING chính là tín hiệu để polling scheduler xử lý tiếp.
     */
    @Async("emailTaskExecutor")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onSaved(OutboxSavedEvent event) {
        try {

            // đẩy message vào redis stream
            if (eventStreamProducer.push(event.outbox())) {

                // đánh dấu status của event trong db là QUEUED
                markQueuedWithRetry(event.outboxId());
            }
        } catch (Exception e) {
            // redis lỗi -> không ném exp, giữ status pending
            log.warn("Push event vào stream sau commit thất bại, polling sẽ xử lí: {}", event.outboxId());
        }
    }

    /**
     * Đánh dấu QUEUED cho row, thử tối đa 3 lần (cách nhau 200ms -> 400ms -> 600ms)
     *
     * Tại sao phải retry: lúc này XADD đã push event thành công - event chắc chắn đã nằm
     * trong redis stream. Lỗi db lúc này chỉ là tạm thời (timeout, pool đầy).
     * Thử 3 lần vẫn hỏng thì bỏ: row giữ PENDING, polling scheduler sẽ đẩy lại
     * (chấp nhận trùng event trong stream, consumer sẽ tự loại)
     */
    private void markQueuedWithRetry(Long id) {
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                // markQueued trả về true nếu đổi PENDING -> QUEUED thành công;
                // trả false nghĩa là người khác đã đổi trạng thái trước rồi - thôi can thiệp nữa
                if (outboxService.markQueued(id)) {
                    log.info("Outbox {} queued ngay sau commit", id);
                }
                return;
            } catch (Exception ex) {
                log.warn("Mark QUEUED fail (lần {}/3) outbox {}: {}", attempt, id, ex.getMessage());
                try {                          // backoff ngắn, không làm chậm request đáng kể
                    Thread.sleep(attempt * 200L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();   // khôi phục cờ interrupt rồi thoát
                    break;
                }
            }
        }
        log.error("Không mark QUEUED được outbox {} — polling sẽ đẩy lại (chấp nhận trùng)", id);
    }
}
```

- **`@TransactionalEventListener(phase = AFTER_COMMIT)`** là điều kiện để nhánh này chạy: Spring giữ event lại từ lúc `publishEvent` (nhánh 1) tới lúc transaction commit. Transaction rollback thì listener **không được gọi**, nên không có message nào vào stream cho dữ liệu nghiệp vụ không tồn tại. Mặt khác, nếu `publishEvent` được gọi khi **không có transaction nào đang mở**, event bị bỏ luôn (mặc định `fallbackExecution = false`) — xem 2.6 trong bảng nhánh lỗi.
- **`@Async("emailTaskExecutor")`** đưa hai lời gọi mạng/DB ra khỏi thread của request. Từ thời điểm này, không còn ai chờ listener: lỗi của nhánh này không thể báo về cho nghiệp vụ, cũng không thể rollback gì.
- **`if (eventStreamProducer.push(...))`** — chỉ khi XADD thành công mới `markQueued`. `push` ném exception khi Redis mất kết nối; khi đó `catch` ở ngoài bắt và chỉ ghi log `warn`, row giữ `PENDING`.
- **`markQueuedWithRetry` chỉ thử lại khi gặp exception.** Đường thoát bình thường là `return` ngay sau lần gọi đầu tiên, bất kể `markQueued` trả `true` hay `false` — vì `false` không phải lỗi: nó nghĩa là người khác (thường là nhánh 3) đã đổi row sang `QUEUED` trước rồi.
- Backoff 200ms → 400ms → 600ms là `Thread.sleep` trên chính virtual thread của listener, không phải thread của request, nên không làm chậm API.
- Sau 3 lần hỏng, dòng `log.error` là **dấu vết duy nhất** còn lại trong log; trạng thái thật thì nằm ở row `PENDING` trong DB.

#### 2. `AsyncConfig` — nơi listener chạy

**File:** `src/main/java/com/example/boilerplate/common/config/AsyncConfig.java` — trọn file.

```java
package com.example.boilerplate.common.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

@Configuration
@EnableAsync
public class AsyncConfig {
    /**
     * Virtual Thread Pool cho các tác vụ gửi email bất đồng bộ (@Async).
     *
     * Dùng Virtual Thread (Java 21+ Project Loom) thay cho platform thread pool
     * vì gửi email là I/O-bound (chờ SMTP network), Virtual Thread xử lý I/O
     * hiệu quả hơn:
     * - Không cần corePoolSize / maxPoolSize / queueCapacity
     * - Mỗi task tạo 1 Virtual Thread riêng, xong tự giải phóng
     * - Không block OS thread khi chờ SMTP — JVM tự mount/unmount VT
     * - Chịu tải spike tốt hơn: không bị reject dù 1000 request đồng thời
     *
     * Lưu ý:
     * - Chỉ áp dụng cho emailTaskExecutor (I/O-bound), KHÔNG bật global
     * - Không dùng cho CPU-bound tasks (tính toán, mã hoá, sort...)
     * - Project an toàn: không có synchronized, không ThreadLocal phức tạp
     *
     * Cách dùng trong EmailService:
     * @Async("emailTaskExecutor")
     * public void sendOtpEmail(...) { ... }
     */
    @Bean(name = "emailTaskExecutor")
    public Executor emailTaskExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }
}
```

`Executors.newVirtualThreadPerTaskExecutor()` nghĩa là **không có hàng đợi và không có giới hạn số tác vụ**: mỗi lần listener được gọi là một virtual thread mới, và không bao giờ có task bị từ chối. Vì vậy nhánh này không có nhánh lỗi "hàng đợi đầy" — mọi event đã tới listener đều được thử XADD.

#### 3. `OutboxService.markQueued`

**File:** `src/main/java/com/example/boilerplate/common/outbox/service/OutboxService.java` — method `markQueued(...)`.

```java
    /**
     *  Đổi status PENDING -> QUEUED. Gọi ngay sau khi đẩy event vào Redis thành công
     * (listener sau commit hoặc polling mỗi 10 giây).
     *
     * @return false = thằng khác đã chuyển QUEUED trước rồi (2 đường cùng
     *         đẩy 1 event) — bình thường, bỏ qua.
     *
     * Cần @Transactional riêng: method được gọi từ listener AFTER_COMMIT,
     * lúc đó TX cũ đã đóng - thiếu annotation thì @Modifying UPDATE lỗi
     * TransactionRequiredException.
     */
    @Transactional
    public boolean markQueued(Long id) {
        return outboxRepository.markQueued(id) > 0;
    }
```

`@Transactional` ở đây **không phải** cùng transaction với nghiệp vụ: listener chạy trên thread khác và sau khi transaction cũ đã commit, nên method mở một transaction mới. Đây cũng là lý do có hai lệnh rời (XADD rồi UPDATE) thay vì một khối nguyên tử — nhánh lỗi 2.3 chính là hệ quả của việc đó.

#### 4. `OutboxRepository.markQueued` — câu SQL có guard

**File:** `src/main/java/com/example/boilerplate/common/outbox/repository/OutboxRepository.java` — khai báo `markQueued`.

```java
    /**
     * Đổi status từ PENDING -> QUEUED. Chỉ đổi khi status đang là PENDING
     */
    @Modifying
    @Query(value = """
        UPDATE outbox SET status = 'QUEUED', next_retry_at = NULL, last_error = NULL
        WHERE id = :id AND status = 'PENDING'
    """, nativeQuery = true)
    int markQueued(@Param("id") Long id);
```

- Guard `status = 'PENDING'` làm cho câu UPDATE **không ghi đè** khi nhánh 3 đã đẩy row đi trước và đã đặt `QUEUED`. Trả về 0 là chuyện bình thường, không phải lỗi.
- `next_retry_at = NULL, last_error = NULL` dọn dấu vết của những lần đẩy hỏng trước đó: row vừa vào được stream thì không còn cần hẹn giờ thử lại, và lý do lỗi cũ không còn nghĩa lý gì.

#### 5. `EventStreamProducer` — lệnh `XADD`

**File:** `src/main/java/com/example/boilerplate/common/outbox/producer/EventStreamProducer.java` — trọn file.

```java
package com.example.boilerplate.common.outbox.producer;

import com.example.boilerplate.common.outbox.config.OutboxStreamProperties;
import com.example.boilerplate.common.outbox.entity.Outbox;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.connection.RedisStreamCommands;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

@Component
@RequiredArgsConstructor
public class EventStreamProducer {

    private final StringRedisTemplate stringRedisTemplate;
    private final OutboxStreamProperties outboxStreamProperties;

    /**
     * Đẩy 1 event vào stream, thành công -> true.
     * Redis chết / mất kết nối -> ném exception cho caller bắt
     */
    public boolean push(Outbox outbox) {
        Map<String, String> fields = new HashMap<>();
        fields.put("outboxId", outbox.getId().toString());
        fields.put("eventType", outbox.getEventType());
        fields.put("maxRetries", String.valueOf(outbox.getMaxRetries()));

        if (outbox.getAggregateType() != null) {
            fields.put("aggregateType", outbox.getAggregateType());
        }

        if (outbox.getAggregateId() != null) {
            fields.put("aggregateId", outbox.getAggregateId().toString());
        }

        fields.put("payload", outbox.getPayload());

        // MAXLEN = 50000: stream chỉ giữ tối đa 50k message, cũ hơn thì redis tự
        // cắt để không làm phình bộ nhớ. nếu message nào bị bắt mất trong khi chưa
        // được xử lí thì polling scheduler sẽ quét event và thêm vào stream lại
        return stringRedisTemplate.opsForStream().add(
                StreamRecords.string(fields).withStreamKey(outboxStreamProperties.streamKey()),
                RedisStreamCommands.XAddOptions.maxlen(outboxStreamProperties.maxlen())
                        .approximateTrimming(true)) != null;
    }
}
```

- Message chứa `outboxId`, `eventType`, `maxRetries`, `payload`, và tuỳ chọn `aggregateType`/`aggregateId`. Vì `payload` đi kèm message, worker ở nhánh 4 không phải đọc lại bảng nghiệp vụ để lấy nội dung mail.
- Giá trị trả về là `add(...) != null`. API của Spring trả `RecordId` khi XADD thành công, `null` khi không. Redis mất kết nối thì **ném exception** thay vì trả `null`, nên nhánh `false` gần như chỉ xảy ra với lỗi bất thường ở tầng client — và không có dòng log nào cho trường hợp đó (xem 2.2).
- `maxlen(50000)` với `approximateTrimming(true)`: Redis cắt xấp xỉ, tức là stream có thể tạm vượt 50 000 entry rồi mới về mức đó. Entry bị cắt khi chưa xử lý không làm mất event: row vẫn ở `QUEUED` trong DB và nhánh 3 đưa nó về `PENDING` sau 15 phút.

### Sơ đồ nhánh

```mermaid
graph TD
    START["onSaved nhận OutboxSavedEvent<br/>sau khi transaction commit"] --> PUSH{"push(): XADD vào stream"}
    PUSH -->|"true"| MARK{"markQueued(): PENDING → QUEUED"}
    PUSH -->|"false — trường hợp 2.2"| STAY1["Row giữ PENDING,<br/>không có dòng log nào"]
    PUSH -->|"ném exception — 2.1"| CATCH["catch → log warn"]
    MARK -->|"true"| DONE["Row QUEUED<br/>+ message trong stream"]
    MARK -->|"false — 2.4"| SKIP["Row đã QUEUED<br/>do nhánh 3 đổi trước"]
    MARK -->|"exception cả 3 lần — 2.3"| STAY2["Row giữ PENDING<br/>nhưng message ĐÃ trong stream"]
    STAY1 --> N3["Nhánh 3 — scheduler đẩy lại row PENDING mỗi 10 giây"]
    CATCH --> N3
    STAY2 --> N3
    N3 --> DUP["Nhánh 3 đẩy lần hai<br/>→ message trùng trong stream"]
    DUP --> N4
    SKIP --> N4
    DONE --> N4["Nhánh 4 — 8 worker đọc message từ stream"]
    N4 --> N6["Nhánh 6 — POST sang Brevo kèm Idempotency-Key<br/>chặn gửi trùng"]
```

### Nhánh lỗi của nhánh 2 (listener đẩy message vào stream ngay sau khi commit)

| # | Kịch bản | Hậu quả | Ai xử lý | Kết cục |
|---|---|---|---|---|
| 2.1 | Redis mất kết nối → `push` ném exception | `catch` ghi log `warn`, row giữ `PENDING`, chưa có message | Nhánh 3 (scheduler đẩy lại row `PENDING` mỗi 10 giây) | Tự khỏi; nếu Redis chết lâu thì `retry_count` tăng dần và row có thể thành `FAILED` |
| 2.2 | `push` trả `false` (XADD trả `null` mà không ném) | Không gọi `markQueued`, row giữ `PENDING`, chưa có message; **không có log nào ghi nhận** | Nhánh 3 | Tự khỏi, nhưng sự kiện không được ghi lại ở đâu — **chưa có thành phần nào xử lý việc này** |
| 2.3 | `XADD` thành công nhưng `markQueued` hỏng cả 3 lần, hoặc app chết ngay sau `XADD` | Row `PENDING` trong khi message **đã** nằm trong stream → trạng thái DB và trạng thái Redis lệch nhau | Nhánh 3 đẩy lại lần hai (sinh message trùng); nhánh 4 loại trùng khi claim; nhánh 6 chặn gửi trùng bằng `Idempotency-Key` | Tự khỏi, đổi lấy một message thừa trong stream |
| 2.4 | `markQueued` trả `false` | Row đã được luồng khác (nhánh 3) đổi sang `QUEUED` | Không cần ai | Bình thường, không phải lỗi |
| 2.5 | App tắt sau commit nhưng trước khi virtual thread kịp chạy | Row `PENDING`, chưa có message; listener không được gọi lại sau khi app khởi động | Nhánh 3 sau khi app khởi động lại | Tự khỏi |
| 2.6 | `publishEvent` được gọi khi **không có** transaction nào đang mở | `@TransactionalEventListener` không có transaction để bám vào nên **không gọi listener** (mặc định `fallbackExecution = false`); không có message, không có log | Nhánh 3 nhặt row `PENDING` sau tối đa 10 giây | Tự khỏi, nhưng đánh đổi 10 giây độ trễ và mất tính "đẩy ngay sau commit" mà không có cảnh báo nào |
| 2.7 | Thread bị interrupt trong lúc backoff giữa 2 lần thử `markQueued` | Vòng lặp `break`, cờ interrupt được khôi phục, row giữ `PENDING` | Nhánh 3 | Tự khỏi |

Ba dòng 2.2, 2.3 và 2.6 là hệ quả trực tiếp của việc nhánh này **cố tình không ném exception**: sau commit thì không còn gì để rollback, nên `PENDING` được dùng làm tín hiệu bàn giao cho nhánh 3 thay vì báo lỗi ra ngoài.

### Bàn giao

- **Sang nhánh 4 (8 worker đọc message từ stream)**: message đã nằm trong Redis Stream, ở trạng thái chưa `XACK`.
- **Sang nhánh 3 (scheduler đẩy lại row `PENDING` mỗi 10 giây)**: mọi row còn `PENDING` sau khi nhánh này kết thúc — gồm cả những row mà message **đã** vào stream (2.3).
- **Sang nhánh 6 (POST sang Brevo kèm `Idempotency-Key`)**: hệ quả trùng message. Chính vì nhánh này có thể tạo hai message cho một row, khâu chống gửi trùng ở phía sau mới bắt buộc phải có.

## Chi tiết nhánh 3 (scheduler đẩy lại row `PENDING` mỗi 10 giây)

**Vấn đề tiếp nhận.**

- **2.1 — XADD ném exception vì Redis mất kết nối.** Nhánh gây ra: **nhánh 2 (listener đẩy message vào stream ngay sau khi commit)**, tại `EventStreamProducer.push`.
  1. Transaction nghiệp vụ commit xong, Spring phát `OutboxSavedEvent` ở pha `AFTER_COMMIT`.
  2. `OutboxEventListener.onSaved` được chạy trên thread của pool `emailTaskExecutor` (khai báo trong `AsyncConfig`).
  3. `onSaved` gọi `EventStreamProducer.push(event.outbox())`.
  4. `push` gọi `stringRedisTemplate.opsForStream().add(...)`; Redis chết, timeout hoặc mất mạng nên `add(...)` ném exception.
  5. `catch (Exception e)` trong `onSaved` bắt exception, ghi `log.warn` rồi kết thúc — không ném tiếp ra ngoài.
  **Hậu quả:** không entry nào vào stream và row vẫn `PENDING`; đường đẩy sau commit đã kết thúc nên row không được đẩy ngay.
  **Ai xử lý:** nhánh 3 (scheduler đẩy lại row `PENDING` mỗi 10 giây) nhặt row ở lượt quét kế tiếp; nếu Redis chết lâu thì `registerPushFailure` tăng `retry_count`, đủ 5 lần row thành `FAILED`. Row `FAILED` không có bước tự động tiếp theo — **chưa có thành phần nào xử lý**.
- **2.2 — XADD trả `null` mà không ném exception.** Nhánh gây ra: **nhánh 2 (listener đẩy message vào stream ngay sau khi commit)**, tại biểu thức trả về của `EventStreamProducer.push`.
  1. `push` gọi `add(...)` và nhận `null` thay vì `RecordId` — lỗi bất thường ở tầng client, không phải mất kết nối.
  2. `push` trả về `false` từ biểu thức `... add(...) != null`.
  3. `onSaved` thấy `false` nên bỏ qua `markQueuedWithRetry` và thoát khỏi `try` ngay lập tức.
  4. Không nhánh code nào ghi log cho trường hợp này.
  **Hậu quả:** row vẫn `PENDING`, chưa có message, và hành vi bất thường không để lại dấu vết nào trong log để truy vết.
  **Ai xử lý:** nhánh 3 nhặt lại row ở lượt quét kế tiếp như mọi row `PENDING` khác. Việc tầng client trả `null` mà không có dòng log nào — **chưa có thành phần nào xử lý**.
- **2.3 — `markQueued` hỏng cả 3 lần sau khi XADD thành công.** Nhánh gây ra: **nhánh 2 (listener đẩy message vào stream ngay sau khi commit)**, tại `OutboxEventListener.markQueuedWithRetry`.
  1. `push` thành công — message đã nằm trong stream.
  2. `onSaved` gọi `markQueuedWithRetry(event.outboxId())`.
  3. Lượt 1: `OutboxService.markQueued` → `OutboxRepository.markQueued` (UPDATE `PENDING` → `QUEUED`) lỗi DB (timeout, connection pool đầy) → `catch` ghi `log.warn`, `Thread.sleep(200)`.
  4. Lượt 2 lỗi tiếp → `sleep(400)`; lượt 3 lỗi tiếp → `sleep(600)`; hết vòng `for` thì bỏ.
  5. Dòng `log.error` ở cuối method ghi nhận đã bỏ cuộc.
  **Hậu quả:** row vẫn `PENDING` trong khi message đã ở trong stream — DB và Redis lệch trạng thái; cả nhánh 2 lẫn nhánh 3 đều có thể XADD lần nữa và sinh message trùng cho cùng một row.
  **Ai xử lý:** message trùng → nhánh 4 (8 worker đọc message từ stream) loại trùng bằng claim nguyên tử `claimProcessingBatch`: câu UPDATE có guard trạng thái nên chỉ một worker đổi được row sang `PROCESSING`, worker còn lại nhận 0 dòng bị ảnh hưởng rồi ACK và bỏ qua. Khi claim không chặn được — cùng một row bị xử lý lại sau khi worker chết giữa chừng, row đi `PROCESSING` → `PENDING` rồi được xử lý tiếp — thì nhánh 6 (POST sang Brevo kèm `Idempotency-Key`) chặn mail thứ hai, vì khoá sinh theo row nên lần gửi lại dùng đúng khoá cũ. Bản thân message thừa nằm lại trong stream — **chưa có thành phần nào xử lý**: không có bộ lọc trùng ở phía ghi stream, nên worker vẫn phải đọc rồi ACK nó vô ích.
- **2.5 — app tắt sau khi commit, trước khi virtual thread của listener kịp chạy.** Nhánh gây ra: **nhánh 2 (listener đẩy message vào stream ngay sau khi commit)**, tại ranh giới `@TransactionalEventListener(phase = AFTER_COMMIT)` cộng `@Async("emailTaskExecutor")` trên `OutboxEventListener.onSaved`.
  1. Transaction nghiệp vụ commit → event được phát.
  2. `onSaved` chưa chạy vì `@Async` chỉ đưa task vào pool `emailTaskExecutor`.
  3. Tiến trình bị tắt (deploy, kill) trước khi task được lấy khỏi pool.
  4. Khi app khởi động lại, không có cơ chế nào chạy lại task này — event chỉ phát một lần, bên trong transaction đã đóng.
  **Hậu quả:** row vẫn `PENDING`, chưa có message; toàn bộ độ trễ chuyển về lượt quét của nhánh 3.
  **Ai xử lý:** nhánh 3 nhặt row ở lượt quét đầu tiên sau khi app khởi động lại — row được đẩy muộn nhưng không mất.
- **2.6 — event phát khi không có transaction đang mở.** Nhánh gây ra: **nhánh 2 (listener đẩy message vào stream ngay sau khi commit)**, nhưng điểm kích hoạt nằm ở phía gọi `publishEvent`.
  1. Caller gọi `publishEvent(new OutboxSavedEvent(...))` từ một method không có `@Transactional`.
  2. Spring đọc `@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)` trên `onSaved`; thuộc tính `fallbackExecution` để mặc định `false`.
  3. Không có transaction đang mở để neo listener vào → Spring không gọi `onSaved`, và không ghi cảnh báo nào.
  **Hậu quả:** row vẫn `PENDING`, chưa có message, không có log; đường đẩy sau commit bị bỏ qua hoàn toàn cho row này, độ trễ tăng thêm tối đa 10 giây.
  **Ai xử lý:** nhánh 3 nhặt row ở lượt quét kế tiếp. Việc listener bị bỏ qua mà không có cảnh báo — **chưa có thành phần nào xử lý**.
- **Message biến mất khỏi stream sau khi row đã `QUEUED`.** Nhánh gây ra: **nhánh 2 (listener đẩy message vào stream ngay sau khi commit)**, tại tuỳ chọn `RedisStreamCommands.XAddOptions.maxlen(...).approximateTrimming(true)` trong `EventStreamProducer.push`; nguồn thứ hai là Redis mất dữ liệu ngoài tầm kiểm soát của code.
  1. `push` ghi entry vào stream kèm `maxlen(50000)` và `approximateTrimming(true)`.
  2. Stream vượt 50000 entry → Redis tự cắt bớt entry cũ (xấp xỉ); hoặc Redis restart mà không bật persistence → mất entry.
  3. `markQueued` đã chạy trước đó nên row đang ở `QUEUED` — không đường nào coi row này là cần đẩy lại.
  4. Worker không bao giờ nhận được message; row đứng yên ở `QUEUED`.
  5. Điểm phát hiện duy nhất: `OutboxRepository.requeueStaleQueued` — guard `status = 'QUEUED'` cộng `updated_at` cũ hơn 15 phút — chạy ở đầu mỗi lượt `OutboxPollingScheduler.pollOutbox`.
  **Hậu quả:** row `QUEUED` không còn message; mail bị kẹt tối thiểu 15 phút rồi mới được đẩy lại từ đầu.
  **Ai xử lý:** nhánh 3 qua `requeueStaleQueued` — row về `PENDING` rồi được đẩy lại. Khoảng kẹt tối thiểu 15 phút và việc không có cảnh báo khi phát hiện row kẹt — **chưa có thành phần nào xử lý**.

Năm trường hợp đầu kết thúc ở cùng một trạng thái: **row `PENDING` không có message tương ứng trong stream**, và trong chính nhánh 2 không còn luồng nào chịu trách nhiệm cho row đó — toàn bộ phần việc còn lại thuộc nhánh 3. Trường hợp thứ sáu kết thúc ở trạng thái **row `QUEUED` không còn message**: row đã rời khỏi tầm quét của đường đẩy, không đường nào tự nhận ra.

**Nhánh này làm gì.** `OutboxPollingScheduler.pollOutbox` chạy mỗi 10 giây với ba lệnh theo thứ tự: `requeueStaleQueued(15)` — chuyển row `QUEUED` không có cập nhật quá 15 phút về `PENDING`; `lockPendingBatch(100)` — khoá tối đa 100 row `PENDING` đủ điều kiện đẩy; rồi lặp qua batch, XADD từng row và `markQueued` khi XADD thành công. XADD hỏng thì `registerPushFailure` tăng `retry_count` và đặt `next_retry_at` xa dần (backoff).

Đây là đường **dự phòng**: thực hiện cùng công việc của nhánh 2 nhưng độ trễ tối đa 10 giây và mỗi lượt giới hạn 100 row. Hai đường không loại trừ nhau — một row có thể được đẩy hai lần, một lần mỗi đường; việc đó là thiết kế chủ ý, phần loại trùng thuộc về nhánh 4 và nhánh 6.

### Code

#### 1. `OutboxPollingScheduler` — trọn file

**File:** `src/main/java/com/example/boilerplate/common/outbox/scheduler/OutboxPollingScheduler.java` — trọn file.

```java
package com.example.boilerplate.common.outbox.scheduler;

import com.example.boilerplate.common.outbox.config.OutboxStreamProperties;
import com.example.boilerplate.common.outbox.entity.Outbox;
import com.example.boilerplate.common.outbox.producer.EventStreamProducer;
import com.example.boilerplate.common.outbox.service.OutboxService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
public class OutboxPollingScheduler {

    private final OutboxService outboxService;
    private final OutboxStreamProperties outboxStreamProperties;
    private final EventStreamProducer eventStreamProducer;

    /**
     * Chạy nền định kỳ (mặc định 10 giây, cấu hình app.outbox.poll-interval-ms).
     * Lấy các event còn PENDING trong db và đẩy vào Redis Stream.
     *
     * Mục đích: OutboxEventListener chạy sau commit là cơ chế push chính, nhưng cơ chế
     * này có thể không hoàn thành trong các trường hợp:
     * - Push vào stream thất bại (redis lỗi): event chưa vào stream.
     * - Push thành công nhưng markQueued thất bại (lỗi db): event đã vào stream,
     *   status vẫn là PENDING.
     * - Ứng dụng tắt sau khi commit, trước khi listener chạy: listener không chạy lại
     *   cho event này.
     *
     * Ở 2 trường hợp sau, event có thể xuất hiện trong stream 2 lần. Khi consumer gặp
     * event trùng lặp, consumer kiểm tra status trong db: đã SENT thì bỏ qua và ACK
     * (idempotency), nên việc đẩy lại không gây xử lý lặp.
     *
     * Hàm cũng chuyển các event QUEUED quá staleQueuedMinutes (mặc định 15 phút) về
     * PENDING. Các event này đã vào stream nhưng message không còn (stream bị trim
     * theo MAXLEN, redis mất dữ liệu, ...), cần đẩy lại từ đầu.
     *
     * Chạy được với nhiều instance: lockPendingBatch dùng SELECT ... FOR UPDATE SKIP
     * LOCKED, mỗi instance nhận các event khác nhau, không push trùng.
     */
    @Scheduled(fixedDelayString = "${app.outbox.poll-interval-ms:10000}")
    public void pollOutbox() {
        // Chuyển các event có trạng thái QUEUED nhưng ko được xử lí trong 15p
        // về PENDING
        outboxService.requeueStaleQueued(outboxStreamProperties.staleQueuedMinutes());

        // Batch Fetch - Lấy ra các event có status PENDING (100 event)
        List<Outbox> batch = outboxService.lockPendingBatch(outboxStreamProperties.batchSize());

        if (!batch.isEmpty()) {
            log.info("[POLLING] Fetched {} PENDING outbox(es) to push", batch.size());
        }

        // Lặp qua từng event trong batch, đẩy vào stream
        for(Outbox outbox : batch) {
            try {
                // Push thành công -> đổi status từ pending sang queued
                if (eventStreamProducer.push(outbox)) {
                    outboxService.markQueued(outbox.getId());
                    log.info("[POLLING] Pushed outbox={} eventType={} → QUEUED", outbox.getId(), outbox.getEventType());
                }
            } catch (Exception ex) {
                // Push thất bại -> ghi nhận lỗi + retry_count++ + backoff hẹn giờ retry xa dần)
                // nếu retry_count đạt max_retries -> chuyển FAILED (không thử nữa)
                outboxService.registerPushFailure(outbox.getId(), ex.getMessage());
                log.warn("[POLLING] Push FAILED outbox={}: {}", outbox.getId(), ex.getMessage());
            }
        }
    }
}
```

- **`@Scheduled(fixedDelayString = "${app.outbox.poll-interval-ms:10000}")`** — `fixedDelay` đếm từ **lần chạy trước kết thúc** chứ không phải từ lúc bắt đầu, nên hai lượt không chồng lên nhau trong cùng một instance. Thread chạy là `scheduling-1` của Spring; các lượt không chạy song song.
- **Thứ tự ba lệnh trong `pollOutbox`**: `requeueStaleQueued` chạy **trước** `lockPendingBatch` để row vừa được chuyển về `PENDING` có thể được đưa vào batch **cùng** lượt này, thay vì chờ thêm 10 giây.
- **`if (eventStreamProducer.push(outbox))`** — cùng mẫu với nhánh 2: chỉ khi XADD thành công mới `markQueued`. Khác nhánh 2: ở đây nhánh `false` (XADD trả `null` mà không ném) cũng không có log — giống 2.2, row giữ `PENDING` và sẽ được nhặt lại lượt sau, không gây hại nhưng không để lại dấu vết (3.3 trong bảng nhánh lỗi).
- **`catch (Exception ex)`** bắt mọi exception trong vòng lặp: XADD hỏng là trường hợp chính. Lỗi của `markQueued` (DB) nằm **trong** khối `try` của lệnh `push` nên cũng bị bắt ở đây và được phân loại là lỗi **đẩy** — đây là điểm lệch thật của code, ghi thành 3.4 dưới.
- **Không có cơ chế dừng**: scheduler chạy suốt vòng đời app, kể cả khi Redis lỗi liên tục. Điểm dừng duy nhất là `retry_count` chạm `max_retries`: row chuyển `FAILED` và không còn xuất hiện trong batch.

#### 2. `OutboxService` — ba method scheduler gọi

**File:** `src/main/java/com/example/boilerplate/common/outbox/service/OutboxService.java` — `registerPushFailure`, `lockPendingBatch`, `requeueStaleQueued`.

```java
    /**
     * Ghi nhận 1 lần ĐẨY VÀO REDIS hỏng - polling scheduler gọi khi push lỗi.
     * Chi tiết nằm trong 1 câu UPDATE ở repository: retry_count + 1,
     * lưu lỗi, hẹn giờ thử lại xa dần (30s → 1p → 2p → 4p).
     * Hỏng đủ 5 lần → row FAILED, thôi thử.
     *
     * @Transactional riêng: polling scheduler gọi từ thread scheduling-1,
     * không có transaction context sẵn — cần TX cho @Modifying UPDATE query.
     */
    @Transactional
    public void registerPushFailure(Long id, String error) {
        outboxRepository.registerPushFailure(id, error);
    }

    /**
     * Lấy tối đa limit row PENDING (mail cũ trước) đem đi đẩy vào Redis.
     * Polling scheduler gọi mỗi 10 giây.
     */
    @Transactional
    public List<Outbox> lockPendingBatch(int limit) {
        return outboxRepository.lockPendingBatch(limit);
    }

    /**
     * Chuyển row QUEUED bị kẹt quá N phút về PENDING.
     * Phải có transaction vì là @Modifying @Query (UPDATE).
     */
    @Transactional
    public int requeueStaleQueued(int minutes) {
        return outboxRepository.requeueStaleQueued(minutes);
    }
```

Cả ba đều là lớp mỏng mở transaction quanh một câu SQL; nội dung thật nằm ở repository bên dưới. `@Transactional` cần vì scheduler chạy trên thread `scheduling-1` không có transaction sẵn, mà các câu `@Modifying` bắt buộc phải có transaction.

#### 3. `OutboxRepository` — ba câu SQL của nhánh 3

**File:** `src/main/java/com/example/boilerplate/common/outbox/repository/OutboxRepository.java` — `lockPendingBatch`, `requeueStaleQueued`, `registerPushFailure`.

```java
    /**
     * Polling batch: SELECT các row PENDING để push vào stream
     * Chỉ lấy các event có status PENDING, số lần retry chưa đạt ngưỡng
     * và đã đến hạn retry
     */
    @Query(value = """
    SELECT * FROM outbox
    WHERE status = 'PENDING'
        AND retry_count < max_retries
        AND (next_retry_at IS NULL OR next_retry_at <= NOW())
    ORDER BY created_at
    LIMIT :limit
    FOR UPDATE SKIP LOCKED
    """, nativeQuery = true)
    List<Outbox> lockPendingBatch(@Param("limit") int limit);
```

- `retry_count < max_retries` — row hết ngân sách thì không được nhặt nữa.
- `next_retry_at IS NULL OR next_retry_at <= NOW()` — backoff của `registerPushFailure` là hẹn giờ, không phải đếm lượt quét; chưa đến giờ thì row bị bỏ qua nhưng vẫn giữ nguyên trạng thái.
- `FOR UPDATE SKIP LOCKED` — cơ chế chống tranh duy nhất của đường này: instance nào quét trước giữ khoá trên các row nó thấy; instance khác **bỏ qua** các row đó và lấy tiếp row sau, thay vì chờ. Hai instance chạy cùng lúc nhận hai tập row rời nhau. Khoá mở khi transaction kết thúc.
- `ORDER BY created_at` — row cũ được xử lý trước, một row cũ không bị đứng mãi ngoài batch khi liên tục có row mới.

```java
    /**
     * Event QUEUED quá N phút chưa được xử lí -> khả năng message đã bị mất trong redis
     * -> Đưa về PENDING để polling đẩy vào Stream lại.
     */
    @Modifying
    @Query(value = """
        UPDATE outbox SET status = 'PENDING', next_retry_at = NOW()
        WHERE status = 'QUEUED' and updated_at < NOW() - (:minutes * interval '1 minutes')
    """, nativeQuery = true)
    int requeueStaleQueued(@Param("minutes")int minutes);
```

- Guard kép `status = 'QUEUED'` + `updated_at` quá 15 phút: row đang được worker xử lý bình thường không bị đụng; chỉ row kẹt mới về `PENDING`.
- `next_retry_at = NOW()` — đặt ngay hạn chót thay vì để `NULL`: row được nhặt ở **lượt sau** của chính scheduler (lượt hiện tại đã qua bước lấy batch).
- `updated_at` là mốc đo chung (đã giải thích ở nhánh 1): mọi UPDATE của module đều chạm cột này, nên "đứng yên quá 15 phút" nghĩa là không còn ai giữ row.

```java
    /**
     * Push vào Redis thất bại → đếm 1 lần hỏng (retry_count + 1), lưu lỗi,
     * hẹn giờ thử lại xa dần (30s → 1p → 2p → 4p...). Hỏng đủ max_retries
     * lần (mặc định 5) → chuyển FAILED, thôi thử.
     *
     * Chỉ đếm khi row còn PENDING: row đã QUEUED nghĩa là thằng khác đẩy
     * thành công rồi — không tính hỏng oan.
     */
    @Modifying
    @Query(value = """
        UPDATE outbox
        SET retry_count = retry_count + 1,
            last_error = :error,
            next_retry_at = CASE WHEN retry_count + 1 >= max_retries THEN NULL
                            ELSE now() + least(power(2, retry_count) * interval '30 seconds',
                                                interval '10 minutes') END,
            status = CASE WHEN retry_count + 1 >= max_retries THEN 'FAILED' ELSE status END
        WHERE id = :id AND status = 'PENDING'
    """, nativeQuery = true)
    int registerPushFailure(@Param("id") Long id, @Param("error") String error);
```

- Guard `status = 'PENDING'`: nếu nhánh 2 đã đẩy thành công giữa lúc Redis lỗi ở đường này, row đã `QUEUED` và không bị đếm thêm lần hỏng.
- `power(2, retry_count) * 30s` — backoff nhân đôi 30s → 1p → 2p → 4p → 8p, trần 10 phút do `least(...)`. Ở lần thứ 5, `retry_count + 1 = 5 = max_retries`: cột `next_retry_at` đặt `NULL` và `status` nhảy thẳng `FAILED` trong **cùng một** câu UPDATE — tức là "hết ngân sách" và "không còn hẹn giờ" là một hành động.
- Chi tiết dễ nhầm ở nhánh `FAILED`: `next_retry_at = NULL` khi row **đã** `FAILED` đọc như "được thử lại ngay", nhưng guard `status = 'PENDING'` của `lockPendingBatch` loại row `FAILED` khỏi mọi lượt quét — `NULL` ở đây là giá trị đi kèm nhánh CASE của `FAILED`, không phải một hẹn thử lại.

### Sơ đồ nhánh

```mermaid
flowchart TD
    T["@Scheduled mỗi 10 giây — pollOutbox"] --> R["requeueStaleQueued(15):<br/>row QUEUED đứng yên quá 15 phút → PENDING"]
    R --> B["lockPendingBatch(100):<br/>row PENDING đủ điều kiện,<br/>FOR UPDATE SKIP LOCKED"]
    B -->|"batch rỗng"| END1["Kết thúc lượt"]
    B -->|"có row"| LOOP["XADD từng row"]
    LOOP -->|"thành công"| MQ["markQueued → QUEUED"]
    LOOP -->|"ném exception"| FAIL["registerPushFailure:<br/>retry_count + 1,<br/>backoff 30s→10p"]
    LOOP -->|"false — không log"| STAY["Row giữ PENDING<br/>(trường hợp 3.3)"]
    FAIL -->|"retry_count < 5"| STAY
    FAIL -->|"retry_count = 5"| DEAD["Row FAILED — không đẩy nữa"]
    MQ --> N4["Nhánh 4 — 8 worker đọc message từ stream"]
    STAY --> AGAIN["Lượt polling kế<br/>(tối đa 10 giây sau)"]
```

### Nhánh lỗi của nhánh 3 (scheduler đẩy lại row `PENDING` mỗi 10 giây)

| # | Kịch bản | Hậu quả | Ai xử lý (kèm vấn đề được xử lý) | Kết cục |
|---|---|---|---|---|
| 3.1 | `requeueStaleQueued` ném exception (DB lỗi) | Cả lượt poll hỏng ngay từ lệnh đầu; batch không được lấy | Vấn đề: một lượt poll bị bỏ qua. Xử lý: lượt poll kế (10 giây sau) của chính scheduler này — lượt kế lấy lại toàn bộ row chưa đẩy | Tự khỏi |
| 3.2 | `lockPendingBatch` trả row nhưng XADD hỏng (Redis chết) | `registerPushFailure`: `retry_count` + 1, backoff xa dần | Vấn đề: row `PENDING` chưa có message, và Redis chưa hoạt động lại. Xử lý: lượt poll kế của chính scheduler này quét lại row khi `next_retry_at` đã đến (backoff 30s → 10p); row đủ 5 lần hỏng được chuyển `FAILED` trong cùng câu UPDATE của `registerPushFailure` | Redis hoạt động lại thì đẩy được; hỏng đủ 5 lần → `FAILED` |
| 3.3 | `push` trả `false` (XADD trả `null` mà không ném) | Không `markQueued`, không log, row giữ `PENDING` | Vấn đề: row `PENDING` chưa có message. Xử lý: lượt poll kế nhặt lại như 3.2. Vấn đề chưa ai xử lý: hành vi bất thường của client không được ghi log nào | Tự khỏi; không để lại dấu vết — **chưa có thành phần nào xử lý phần không có log** |
| 3.4 | `markQueued` ném exception (DB lỗi) **sau khi** XADD thành công | Lỗi DB bị `catch` chung với lỗi Redis → `registerPushFailure` tính là lỗi **đẩy**: `retry_count` + 1 dù message **đã** trong stream | Vấn đề 1: message đã trong stream mà row vẫn `PENDING`. Xử lý: lượt poll kế của scheduler đẩy lại lần hai → sinh message trùng. Vấn đề 2 (sinh ra): hai message cùng `outboxId` trong stream. Xử lý: nhánh 4 (8 worker đọc message từ stream) loại trùng bằng claim nguyên tử `claimProcessingBatch`. Vấn đề 3 (sinh ra): mail có thể được gửi hai lần. Xử lý: nhánh 6 (POST sang Brevo kèm `Idempotency-Key`) chặn ở tầng Brevo. Vấn đề chưa ai xử lý: `retry_count` đã tăng dù push thành công | Row đủ 5 lần như vậy → `FAILED` dù **cả 5 lần XADD đều thành công** — mail không bao giờ được gửi, chỉ có message trùng trong stream |
| 3.5 | Hai instance quét cùng lúc | Không trùng: `FOR UPDATE SKIP LOCKED` chia batch cho mỗi instance một phần | Không cần xử lý | Bình thường |
| 3.6 | Row `QUEUED` bị chuyển về `PENDING` trong khi worker vẫn đang xử lý message của nó (xử lý kéo dài quá 15 phút) | Row về `PENDING` → được đẩy lại → sinh message trùng; worker cũ vẫn đang xử lý | Vấn đề: hai message cùng row trong stream. Xử lý: nhánh 4 (claim nguyên tử) chỉ cho một worker cầm row; nhánh 6 (`Idempotency-Key`) chặn gửi mail thứ hai. Điều kiện tránh: `stale-queued-minutes` (15 phút) phải lớn hơn thời gian xử lý tối đa của worker | Tự khỏi |
| 3.7 | Scheduler chạy trên instance mà Redis chưa sẵn sàng lúc app mới khởi động | Lượt đầu hỏng như 3.2, `retry_count` tăng không phản ánh lỗi thật nếu lỗi kéo dài | Vấn đề: `retry_count` tăng dù lỗi không thuộc về row. Xử lý: cùng đường 3.2 — lượt poll kế quét lại khi `next_retry_at` đến hạn. Vấn đề chưa ai xử lý: không có bước chờ Redis sẵn sàng trước lượt quét đầu | Tự khỏi sau khi Redis hoạt động lại; **chưa có thành phần nào xử lý phần chờ Redis sẵn sàng** |

Ba dòng 3.4, 3.6 và 3.7 là ba điểm hở đã biết của nhánh này: 3.4 là phân loại sai nguồn lỗi (DB lỗi bị tính là Redis lỗi), 3.6 là nguy cơ chuyển row về `PENDING` trong khi worker vẫn đang xử lý, 3.7 là thiếu bước chờ Redis sẵn sàng lúc khởi động. Không có nhánh nào phía sau sửa được ba lỗi này — chúng chỉ có thể sửa tại nhánh 3.

### Bàn giao

- **Sang nhánh 4 (8 worker đọc message từ stream)** — vấn đề bàn giao: hai message cùng `outboxId` trong stream (sinh ra từ 3.4 và 3.6). Nhánh 4 xử lý bằng claim nguyên tử: chỉ một worker cầm được row.
- **Tự nhận lại** — vấn đề: row `PENDING` chưa đủ điều kiện quét (chưa đến giờ `next_retry_at`); xử lý: lượt poll kế của chính scheduler này. Row `FAILED` — không có bước tự động tiếp theo, chuyển cho người vận hành.
- **Sang nhánh 6 (POST sang Brevo kèm `Idempotency-Key`)** — vấn đề bàn giao: mail có thể được gửi hai lần cho cùng một row (sinh ra từ 3.4 và 3.6). Nhánh 6 xử lý bằng header `Idempotency-Key` sinh ở nhánh 1.
