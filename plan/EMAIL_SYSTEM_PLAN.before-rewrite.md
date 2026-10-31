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
status: T1–T5 pass 2026-09-18 · doc viết lại 2026-09-19 theo chuỗi nhân quả của lỗi · code verbatim từ disk 2026-09-19, số dòng đo bằng wc -l cùng ngày
---

# Hệ thống Email FINDJOB-BE

> [!abstract] Tài liệu này là gì
> Mô tả toàn bộ hệ thống email của FINDJOB-BE: chiều gửi ra (outbox → Redis Stream → worker → Brevo) và chiều nhận về (webhook Brevo → Postgres).
>
> Tài liệu được tổ chức theo **chuỗi nhân quả của lỗi**, không theo tầng lớp. Mỗi mục là một thành phần, đứng theo thứ tự dữ liệu chảy qua. Trong mỗi mục: vấn đề nó tiếp nhận từ mục trước, cách nó xử lý, và vấn đề mới do chính cách xử lý đó sinh ra — vấn đề đó được bàn giao cho mục nào. Chuỗi chỉ kết thúc tại một trong ba điểm dừng ở §0.4.
>
> Toàn bộ code chép verbatim từ disk ngày 2026-09-19, kèm đường dẫn file, dòng bắt đầu và tổng số dòng file. Văn phong của tài liệu là văn phong kỹ thuật; comment trong code giữ nguyên như trên disk (xem việc chưa làm ở §12).

## Quy ước đọc

1. Đơn vị tổ chức là **thành phần**, sắp theo luồng dữ liệu: §1 ghi outbox → §2 đẩy chính → §3 đẩy dự phòng → §4 khởi động worker → §5 tiêu thụ → §6 route event → §7 gửi mail qua Brevo → §8 phục hồi message chưa ACK → §9 nhận webhook. §10 là bảng chỉ mục vấn đề, §11 là cấu hình/vận hành/kiểm thử, §12 là nguồn và việc chưa làm.
2. Mỗi mục §1–§9 có sáu khối theo thứ tự cố định:
   - **Vấn đề tiếp nhận** — vấn đề do mục trước sinh ra mà mục này chịu trách nhiệm, kèm mục nguồn.
   - **Luồng xử lý** — các bước theo đúng thứ tự chạy thật.
   - **Sơ đồ nhánh** — sơ đồ mermaid của chính thành phần: mỗi nhánh rẽ đi đâu (xử lý xong / bàn giao mục nào / không có thành phần nào xử lý).
   - **Bảng nhánh lỗi** — mỗi dòng: nhánh, kịch bản, hậu quả thật, ai xử lý, kết cục.
   - **Code kèm giải thích** — theo thứ tự tầng cao đến tầng thấp, chỉ những đoạn liên quan đến thành phần này. Code của method chỉ in ở mục dùng nó. Mỗi khối code được **giải thích ngay bên dưới chính khối đó**, không gom lại thành một mục riêng ở cuối thành phần.
   - **Bàn giao vấn đề** — danh sách vấn đề mà chính thành phần này sinh ra và mục nhận bàn giao.
3. **Nhãn vấn đề** (P1, P2, …) là phương tiện tham chiếu. Mỗi vấn đề luôn được viết rõ nội dung và kịch bản gây ra trước; nhãn chỉ để các mục sau gọi lại ngắn gọn. Bảng chỉ mục đầy đủ nằm ở §10.
4. Tham chiếu chéo dùng số mục (`→ §8`) và số dòng thật trong file (`dòng 41`).
5. Ký hiệu: *gửi ra* = email rời hệ thống (outbox → Redis → Brevo); *nhận về* = sự kiện trạng thái email do Brevo POST về.

## 0. Tổng quan hệ thống

```mermaid
graph TD
    subgraph OUTBOUND["GỬI RA — §1 đến §8"]
        A["Nghiệp vụ<br/>(cần gửi mail)"] -->|"1 TX duy nhất"| B[("outbox (Postgres)<br/>row PENDING")]
        B -->|"listener AFTER_COMMIT<br/>(đường chính, §2)"| C["Redis Stream<br/>findjob:event-queue"]
        B -->|"polling 10s<br/>(đường dự phòng, §3)"| C
        C -->|"XREADGROUP<br/>8 worker (§5)"| D["EventStreamConsumer<br/>claim → dispatch"]
        D -->|"route theo eventType"| E["EmailHandler<br/>→ EmailService (§6, §7)"]
        E -->|"Idempotency-Key"| F["Brevo API<br/>POST /v3/smtp/email"]
        D --> G[("outbox<br/>SENT / FAILED")]
        C -.->|"message chưa ACK<br/>nằm trong PEL (§8)"| H2["PendingReclaimer"]
    end

    F -.->|"sự kiện trạng thái email<br/>Brevo biết trước"| H((Brevo))

    subgraph INBOUND["NHẬN VỀ — §9"]
        H ==>|"POST /api/v1/webhooks/brevo?token=…<br/>delivered / hard_bounce / deferred"| I["BrevoWebhookController<br/>verify token → parse"]
        I --> J["BrevoWebhookService<br/>storeEvent"]
        J -->|"INSERT ON CONFLICT<br/>DO NOTHING (dedupe)"| K[("email_webhook_event<br/>(Postgres)")]
    end

    F -.->|"cùng 1 provider, 2 luồng độc lập"| I
```

Hai luồng độc lập, chỉ gặp nhau ở Brevo: luồng gửi ra do hệ thống khởi tạo (kiểm soát được cả hai đầu), luồng nhận về do Brevo khởi tạo (chỉ kiểm soát được đầu nhận). Cả hai áp dụng cùng một nguyên tắc:

> [!important] Nguyên tắc chung
> **Giao ít nhất 1 lần (at-least-once) — bên nhận tự lọc trùng (idempotent).**
> Gửi ra: Redis giao lại message chưa XACK (nằm trong PEL); `PendingReclaimer` (§8) claim lại → một event có thể được xử lý hai lần → lọc trùng bằng `Idempotency-Key` (§7) và guard trạng thái trong DB (§5).
> Nhận về: Brevo gửi lại event khi không nhận được phản hồi (retry 10m/1h/2h/8h) → event có thể đến hai lần → lọc trùng bằng `UNIQUE (message_id, event)` + `ON CONFLICT DO NOTHING` (§9).

### 0.1 Bảng thành phần

Cột "In ở mục" cho biết code của file được in tại mục nào. Code của `OutboxService` và `OutboxRepository` được tách theo method: mỗi method in tại mục thực sự dùng nó.

| # | File | Dòng | Vai trò một câu | In ở mục |
|---|---|---|---|---|
| 1 | `db/migration/V16__create_outbox_table.sql` | 17 | Bảng outbox, nơi event được ghi cùng transaction nghiệp vụ | §1 |
| 2 | `common/outbox/entity/Outbox.java` | 140 | Entity bảng outbox | §1 |
| 3 | `common/outbox/entity/OutboxStatus.java` | 31 | Enum 5 trạng thái và ràng buộc chuyển đổi | §1 |
| 4 | `common/outbox/event/OutboxSavedEvent.java` | 9 | Event phát ra sau khi row được ghi | §1 |
| 5 | `features/test/outbox/OutboxTestService.java` | 75 | Caller mẫu: ghi row + publish event trong một TX | §1 |
| 6 | `common/outbox/service/OutboxService.java` | 207 | Tập method chuyển trạng thái, mỗi method một TX riêng | §1, §2, §3, §5, §8 |
| 7 | `common/outbox/repository/OutboxRepository.java` | 168 | Toàn bộ SQL của outbox, kèm guard trạng thái | §1, §2, §3, §5, §8 |
| 8 | `common/outbox/event/OutboxEventListener.java` | 87 | Đường đẩy chính: sau commit → XADD → QUEUED | §2 |
| 9 | `common/outbox/producer/EventStreamProducer.java` | 49 | Lệnh XADD dùng chung cho hai đường đẩy | §2 |
| 10 | `common/outbox/scheduler/OutboxPollingScheduler.java` | 75 | Đường đẩy dự phòng: mỗi 10 giây quét PENDING | §3 |
| 11 | `common/outbox/config/OutboxStreamConfig.java` | 181 | Khởi động stream + group, quản lý vòng đời worker | §4 |
| 12 | `common/outbox/config/OutboxStreamProperties.java` | 119 | Record cấu hình `app.outbox` | §4, §11 |
| 13 | `common/outbox/consumer/EventStreamConsumer.java` | 311 | Poll → claim → dispatch → chốt trạng thái → ACK | §5 |
| 14 | `common/outbox/handler/EventHandler.java` | 26 | Hợp đồng cho handler | §6 |
| 15 | `common/outbox/handler/EventHandlerRegistry.java` | 46 | Bảng route `eventType → handler` | §6 |
| 16 | `common/outbox/handler/EmailHandler.java` | 102 | Route theo `templateName` → gọi `EmailService` | §6 |
| 17 | `infrastructure/mail/MailSender.java` | 7 | Cổng gửi mail | §7 |
| 18 | `infrastructure/mail/EmailService.java` | 105 | Render template Thymeleaf rồi giao cho `MailSender` | §7 |
| 19 | `infrastructure/mail/HttpMailSender.java` | 112 | HTTP call tới Brevo, retry 429/5xx, replay idempotent | §7 |
| 20 | `common/outbox/reclaimer/PendingReclaimer.java` | 197 | Quét PEL, claim lại message chưa ACK, quyết định theo DB | §8 |
| 21 | `db/migration/V17__create_email_webhook_event.sql` | 13 | Bảng `email_webhook_event`, dedupe theo cặp | §9 |
| 22 | `features/webhook/dto/BrevoWebhookEvent.java` | 25 | DTO payload Brevo, giữ wire-format | §9 |
| 23 | `features/webhook/repository/EmailWebhookEventRepository.java` | 45 | `INSERT … ON CONFLICT DO NOTHING` | §9 |
| 24 | `features/webhook/service/BrevoWebhookService.java` | 50 | Parse và lưu event, bỏ event thiếu định danh | §9 |
| 25 | `features/webhook/controller/BrevoWebhookController.java` | 70 | Endpoint public: verify token → parse → store → 200 | §9 |

Ngoài bảng: `MailHttpProperties.java` (15 dòng — cấu hình tầng gửi, §7.5.4), `SecurityConfig.java` (trích `PUBLIC_PATTERNS`, §11.2), `application.yml` (trích đoạn `app.outbox` + `cloudinary` + `mail`, §11.1), `OutboxTestController.java` (endpoint gọi `OutboxTestService`, nhắc ở §1), bốn template Thymeleaf trong `src/main/resources/templates/email/` (nhắc ở §7.2).

### 0.2 Bảng thuật ngữ

| Thuật ngữ | Nghĩa trong tài liệu này |
|---|---|
| **Outbox** | Row trong bảng `outbox` = một event cần xử lý, được ghi cùng transaction với nghiệp vụ |
| **PENDING / QUEUED / PROCESSING / SENT / FAILED** | 5 trạng thái của row outbox (§1.4). PENDING = chưa được đẩy vào Redis (lần đầu hoặc chờ thử lại) |
| **Trạng thái lệch** | Message đã nằm trong Redis nhưng row vẫn PENDING (hoặc ngược lại) do một trong hai bước XADD/markQueued thất bại. Đây là trạng thái được chấp nhận, không phải lỗi cần sửa ngay (§2) |
| **Redis Stream** | Cấu trúc log của Redis (`findjob:event-queue`); mỗi message là một entry, đọc theo consumer group |
| **Consumer group** | `findjob-workers` — nhiều instance đọc chung; mỗi message chỉ được giao cho đúng một consumer |
| **PEL (Pending Entries List)** | Danh sách message đã giao cho consumer nhưng chưa XACK. Message nằm trong PEL nghĩa là đang được xử lý, hoặc consumer đã dừng mà chưa ACK |
| **XADD / XREADGROUP / XACK / XCLAIM** | Thêm / đọc trong group / xác nhận xử lý xong / chuyển quyền sở hữu message sang consumer khác |
| **deliveryCount** | Số lần Redis đã giao một message mà chưa nhận XACK. Đếm phía Redis, khác `retry_count` phía DB |
| **retry_count** | Số lần **đẩy vào Redis** thất bại. Chỉ dùng cho lỗi ở giai đoạn đẩy (§3) |
| **DLQ** | Dead-letter queue = stream `findjob:event-dlq`; message hết lượt giao lại được chuyển vào đây để xử lý thủ công |
| **Idempotency-Key** | UUID sinh một lần lúc ghi row (§1), đi kèm mọi lần gửi của cùng event để Brevo chặn gửi trùng |
| **Idempotent** | Thao tác chạy hai lần cho kết quả như chạy một lần — yêu cầu bắt buộc của worker và của webhook |
| **At-least-once** | Cam kết không mất event nhưng chấp nhận giao trùng; hệ quả là bên nhận phải idempotent |
| **Dedupe** | Nhận diện event đã nhận rồi và bỏ qua bản sao |
| **Payload** | Nội dung JSON: gửi ra là dữ liệu gửi mail trong `outbox.payload`; nhận về là body do Brevo POST tới |
| **message-id** | Định danh một email do Brevo cấp (trả về lúc gửi, đính trong event lúc nhận về), dùng để nối event với email đã gửi |
| **P#** | Nhãn vấn đề dùng để tham chiếu xuyên mục; bảng đầy đủ ở §10 |

### 0.3 Quy tắc in code

- Mỗi khối code có một dòng đầu ghi đường dẫn file và tổng số dòng file, đo bằng `wc -l` ngày 2026-09-19.
- File là chủ thể của một thành phần: in toàn bộ file.
- File chỉ bị thành phần đó gọi: in đúng method liên quan, hoặc đúng nhánh `if/else` liên quan, kèm dòng bắt đầu trong file.
- Một method dùng bởi nhiều thành phần: in tại thành phần mà nó là mắt xích quyết định của một nhánh lỗi; các mục còn lại ghi "đã in ở §N, dòng bắt đầu X".
- Comment trong code giữ nguyên, kể cả phần giải thích dài: chúng là tài liệu của chính code đó.
- Mỗi khối code có phần giải thích riêng đặt **ngay dưới khối đó**, gồm ba thứ: cơ chế của đoạn code, lý do chọn cách viết đó, và nhánh lỗi mà chính đoạn code đó sinh ra. Không có mục "giải thích code" gom ở cuối thành phần.

### 0.4 Ba điểm dừng của chuỗi

Chuỗi vấn đề chỉ kết thúc tại một trong các điểm sau. Không có vấn đề nào bàn giao cho "một thành phần khác" mà không nêu tên thành phần đó, hoặc được ghi thẳng là chưa có thành phần nào xử lý.

| # | Điểm dừng | Nghĩa | Dấu hiệu nhận biết |
|---|---|---|---|
| 1 | Row ở trạng thái cuối | Row đạt `SENT` (đã gửi) hoặc `FAILED` (bỏ cuộc sau `max_retries`) | `SELECT status FROM outbox WHERE id = …` |
| 2 | Trùng lặp đã bị lọc | Event bị giao hoặc bị đẩy hai lần nhưng chỉ còn một mail cho một event | `retry_count`/`deliveryCount` tăng nhưng không có mail thứ hai |
| 3 | Chuyển cho người vận hành | Message nằm trong DLQ hoặc row `FAILED`; hệ thống không tự xử lý tiếp | `XRANGE findjob:event-dlq`, `SELECT … WHERE status = 'FAILED'` |

Trường hợp không cần điểm dừng: khi lỗi xảy ra trước commit và làm cả transaction nghiệp vụ rollback thì row không tồn tại, chuỗi không bắt đầu (§1).

---

## 1. Ghi event vào outbox trong transaction nghiệp vụ

### 1.1 Vấn đề tiếp nhận

Mục này đứng đầu chuỗi, không nhận vấn đề từ mục nào. Nó tồn tại để loại bỏ hai trạng thái không được phép có:

- Nghiệp vụ đã ghi vào DB nhưng không có event gửi mail (đăng ký xong mà người dùng không nhận OTP).
- Event gửi mail tồn tại nhưng nghiệp vụ đã rollback (gửi mail cho dữ liệu không tồn tại).

Cách loại bỏ: event là một row trong cùng transaction với nghiệp vụ. Commit thì cả hai cùng vào DB, rollback thì cả hai cùng biến mất.

### 1.2 Luồng xử lý

1. Trong method nghiệp vụ có `@Transactional`, gọi `outboxService.savePending(eventType, aggregateType, aggregateId, payload)` → `INSERT` row ở trạng thái `PENDING` (§1.5, dòng 32).
2. Ngay sau đó gọi `eventPublisher.publishEvent(new OutboxSavedEvent(saved.getId(), saved))`. Listener của event này chỉ chạy sau khi transaction commit (§2).
3. Commit: row outbox và dữ liệu nghiệp vụ cùng tồn tại. Rollback: cả hai cùng biến mất, event không bao giờ được phát.

### 1.3 Sơ đồ nhánh

```mermaid
flowchart TD
    A["Nghiệp vụ trong @Transactional<br/>gọi savePending"] --> B{"serialize payload"}
    B -->|"ném JsonProcessingException"| C["ném IllegalStateException<br/>→ rollback cả TX nghiệp vụ"]
    C --> C1["DỪNG: không có row, không có event<br/>người gọi nhận lỗi + stacktrace"]
    B -->|"ok"| D["INSERT row PENDING<br/>sinh idempotencyKey"]
    D --> E["publishEvent OutboxSavedEvent<br/>(trong TX)"]
    E --> F{"commit"}
    F -->|"rollback"| F1["DỪNG: listener AFTER_COMMIT không chạy"]
    F -->|"ok"| G["§2 OutboxEventListener.onSaved"]
```

### 1.4 Bảng nhánh lỗi

| Nhánh | Kịch bản | Hậu quả | Ai xử lý | Kết cục |
|---|---|---|---|---|
| **P1** | Payload chứa giá trị không serialize được bằng Jackson (`writeValueAsString` ném `JsonProcessingException`) | `savePending` ném `IllegalStateException`, transaction nghiệp vụ rollback: cả dữ liệu nghiệp vụ và row outbox đều không được ghi | Chưa có thành phần nào xử lý riêng. Hành vi hiện tại là fail-fast: lỗi nổi lên tầng nghiệp vụ, người gọi nhận lỗi kèm stacktrace | Dừng trước khi chuỗi bắt đầu (không có row) |
| — | Transaction nghiệp vụ rollback sau khi đã `publishEvent` | Listener `AFTER_COMMIT` không chạy; event không được đẩy vào Redis | Spring transaction event: listener chỉ chạy sau commit thành công | Dừng trước khi chuỗi bắt đầu |
| — | Commit thành công | Row `PENDING` tồn tại, event Spring được phát sau commit | §2 (đường chính) và §3 (đường dự phòng) | Bàn giao → §2 |

`P1` là nhánh duy nhất của mục này có thể gây hỏng nghiệp vụ, và nó không có cơ chế phục hồi tự động: `savePending` là `@Transactional`, exception làm rollback toàn bộ, nên không có row dở dang.

### 1.5 Code và giải thích

#### 1.5.1 Tầng dữ liệu — migration `V16`

```sql
-- FINDJOB-BE/src/main/resources/db/migration/V16__create_outbox_table.sql (17 dòng)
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

Ba index là **partial index**, mỗi index phục vụ đúng một truy vấn có thật: `idx_outbox_pending` cho `lockPendingBatch` (§3, chỉ đọc `PENDING`), `idx_outbox_status_queued` cho `requeueStaleQueued` (§3, chỉ ghi `QUEUED`), `idx_outbox_status_sent_created` cho thống kê theo trạng thái.

Cột `updated_at` được mọi câu `UPDATE` của module chạm tới (qua `@UpdateTimestamp` ở entity và qua SQL native). §8 dùng chính cột này để phân biệt "row không còn luồng nào xử lý" với "row đang được worker xử lý chậm".

#### 1.5.2 Entity `Outbox`

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/common/outbox/entity/Outbox.java (140 dòng)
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

Hai điểm cần đọc kỹ trong entity:

- `payload` là `String` nhưng cột là `jsonb`. `@JdbcTypeCode(SqlTypes.JSON)` là điều kiện bắt buộc để Hibernate ghi chuỗi vào cột `jsonb`; thiếu annotation này, câu `INSERT` lỗi kiểu dữ liệu ngay.
- Hai biến đếm lỗi phục vụ hai giai đoạn khác nhau, không thay thế nhau:

| | `retry_count` (DB) | `deliveryCount` (PEL của Redis) |
|---|---|---|
| Đếm gì | Số lần **đẩy vào Redis** thất bại | Số lần Redis **giao lại** message chưa ACK |
| Ai ghi | `registerPushFailure` (§3) | Redis tự đếm, consumer đọc bằng XPENDING (§5) |
| Khi hết lượt | Row chuyển `FAILED` | Message chuyển vào DLQ và row `FAILED` |
| Ý nghĩa trạng thái | Event chưa từng vào queue | Event đã ở trong queue nhưng xử lý thất bại |

#### 1.5.3 Enum `OutboxStatus`

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/common/outbox/entity/OutboxStatus.java (31 dòng)
package com.example.boilerplate.common.outbox.entity;

/**
 * Trạng thái của outbox event. Ràng buộc quyền chuyển trạng thái:
 *
 * PENDING  : initial state, do business service thiết lập lúc INSERT event vào db
 * QUEUED   : entry đã được XADD thành công vào Redis Stream. Do listener hoặc polling
 *            scheduler thiết lập, sau khi XADD trả về entry-id.
 * PROCESSING: trạng thái khi consumer dành được quyền xử lí event, event đang trong giai đoạn
 *             được xử lí.
 * SENT      : terminal state - handler đã thực thi thành công và đã ACK. Chỉ EventStreamConsumer
 *             mới được thiết lập trạng thái này. Đây là điều kiện cần cho idempotency check ở             *             consumer (khi xử lí event bị duplicate -> kiểm tra db đã thấy trạng thái
 *             SENT -> bỏ qua và ACK).
 * FAILED    : terminal state - vượt max_retries ở giai đoạn push (registerPushFailure) hoặc
 *             consume path (reclaimer -> DLQ)
 *
 * Sơ đồ chuyển đổi:
 * PENDING -> PROCESSING    - claimProcessing(), atomic, chống trùng
 * PROCESSING -> SENT       - markSent(), sau khi gửi mail OK
 * PROCESSING -> PENDING    - revertToPendingWithError(), khi gửi mail fail (để retry)
 *
 * Không tồn tại quá trình chuyển trạng thái từ QUEUED -> PENDING từ consumer;
 * transition ngược QUEUED <- PENDING chỉ do janitor (requeueStaleQueued) thực hiện.
 */
public enum OutboxStatus {
    PENDING,
    QUEUED,
    PROCESSING,
    SENT,
    FAILED
}
```

Bảng chuyển trạng thái kèm method thực hiện và caller:

| Chuyển đổi | Method | Caller | Guard trong SQL |
|---|---|---|---|
| (INSERT) → `PENDING` | `savePending` (§1.5.5) | Service nghiệp vụ | — |
| `PENDING` → `QUEUED` | `markQueued` (§2.5.2) | Listener (§2), polling (§3) | `WHERE id = :id AND status = 'PENDING'` |
| `PENDING`/`QUEUED` → `PROCESSING` | `claimProcessingBatch` (§5.5.2), `claimProcessing` (§5.5.2) | Consumer (§5), reclaimer qua `onMessage` (§8) | `WHERE id IN (:ids) AND status IN ('PENDING','QUEUED')` |
| `PROCESSING` → `SENT` | `markSent` (§5.5.2) | Consumer (§5) | `WHERE id = :id AND status = 'PROCESSING'` |
| `PROCESSING` → `PENDING` | `revertToPendingWithError` (§5.5.2) | Consumer (§5) | `WHERE id = :id AND status = 'PROCESSING'` |
| bất kỳ trừ `SENT` → `FAILED` | `markFailed` (§5.5.2) | Consumer, reclaimer (§8) | `WHERE id = :id AND status <> 'SENT'` |
| `PENDING` → `FAILED` | `registerPushFailure` (§3.5.2) | Polling (§3) | `WHERE id = :id AND status = 'PENDING'` |
| `QUEUED` → `PENDING` | `requeueStaleQueued` (§3.5.2) | Polling (§3) | `WHERE status = 'QUEUED' AND updated_at < …` |
| `PROCESSING` → `PENDING` | `requeueStaleProcessing` (§8.5.2) | Reclaimer (§8) | `WHERE status = 'PROCESSING' AND updated_at < …` |

`SENT` là trạng thái cuối chỉ consumer được đặt. Đây là điều kiện của cơ chế idempotent: mọi luồng thấy row đã `SENT` đều dừng — `claimProcessingBatch` không trả id đó (`status IN ('PENDING','QUEUED')`), `markSent` không cập nhật lại (`status = 'PROCESSING'`), `markFailed` bị chặn bởi `status <> 'SENT'`.

#### 1.5.4 Record `OutboxSavedEvent`

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/common/outbox/event/OutboxSavedEvent.java (9 dòng)
package com.example.boilerplate.common.outbox.event;

import com.example.boilerplate.common.outbox.entity.Outbox;

public record OutboxSavedEvent(
        Long outboxId,
        Outbox outbox
) {
}
```

Record mang cả entity `Outbox`, không chỉ `outboxId`: listener đẩy thẳng entity vào Redis mà không phải query lại DB (chi tiết ở §2).

#### 1.5.5 Tầng cao — caller mẫu và `savePending`

Caller thật hiện có là cổng test. Khi nghiệp vụ thật chuyển sang đường outbox, service nghiệp vụ làm đúng hai bước như method `send` dưới đây: ghi row rồi publish event, cả hai trong một transaction.

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/features/test/outbox/OutboxTestService.java — method send (trích; file 75 dòng, dòng 49–74)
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

Endpoint `POST /api/test/outbox/send` (`OutboxTestController`) gọi method này, được mở trong `PUBLIC_PATTERNS` (§11.2) phục vụ test tải.

**Giải thích khối caller — `eventPublisher.publishEvent(...)` dòng 70.** `publishEvent` chỉ **đăng ký** listener; listener `@TransactionalEventListener(AFTER_COMMIT)` (§2) chạy sau khi transaction commit. Vì vậy: nếu transaction nghiệp vụ rollback thì không listener nào chạy và không có lệnh `XADD` nào được thực hiện — nhánh này không sinh vấn đề. Ngược lại, nếu commit thành công mà tiến trình dừng ngay sau đó, trước khi task `@Async` kịp chạy, thì event bị bỏ lỡ — đó là **P5**, bàn giao cho §3.

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/common/outbox/service/OutboxService.java — method savePending (trích; dòng 24–50, method bắt đầu dòng 32)
    private final OutboxRepository outboxRepository;
    private final ObjectMapper objectMapper;
    private final NamedParameterJdbcTemplate jdbcTemplate;

    /**
     * Ghi 1 event cần xử lí vào bảng outbox (trạng thái PENDING)
     */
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

**Giải thích khối `savePending` — `@Transactional` dòng 31.** Ở ngữ cảnh gọi thông thường, transaction này **tham gia vào transaction nghiệp vụ đang mở** (propagation mặc định `REQUIRED`), nên row outbox và dữ liệu nghiệp vụ cùng commit hoặc cùng rollback. Đây là toàn bộ lý do tồn tại của bảng outbox: không có transaction ở đây thì hai lệnh ghi nằm ở hai transaction khác nhau và mô hình "cùng sống hoặc cùng chết" mất hiệu lực.

**Giải thích — `payload.put("idempotencyKey", UUID.randomUUID().toString())` dòng 36.** Key được sinh đúng một lần, tại thời điểm ghi row, và nằm luôn trong payload. Mọi lần xử lý lại cùng event (retry ở §3, giao lại ở §5, reclaim ở §8) đều đọc ra cùng một key này, nên `HttpMailSender` (§7) gửi cùng một `Idempotency-Key` tới Brevo ở mọi lần thử. Nếu key được sinh ở tầng gửi thì mỗi lần retry là một key mới và Brevo không chặn được gửi trùng.

**Giải thích — `objectMapper.writeValueAsString(payload)` dòng 42.** Đây là điểm có thể ném `JsonProcessingException`. Nhánh này bị bắt và đổi thành `IllegalStateException`, nghĩa là lỗi lan ra tầng nghiệp vụ và **rollback cả transaction** (P1). Không có cơ chế ghi lại row lỗi để thử lại sau: payload không serialize được thì event không tồn tại, và mail sẽ không được gửi cho dù nghiệp vụ có thành công hay không. Hành vi này là chủ ý — event không serialize được là lỗi lập trình, phải sửa ở tầng gọi, không phải lỗi tạm thời.

Tầng thấp dưới `savePending` là `JpaRepository.save` của `OutboxRepository`, không có SQL riêng.

### 1.6 Bàn giao vấn đề sang mục sau

**Vấn đề mục này sinh ra (bàn giao):**

- Sau commit, có một row `PENDING` cần được đẩy vào Redis. Nếu việc đẩy thất bại vì Redis lỗi → **P2** (row giữ `PENDING`). Nếu đẩy thành công nhưng bước cập nhật trạng thái thất bại → **P3** (trạng thái lệch). Nếu tiến trình dừng sau commit mà trước khi listener chạy → **P5**. Cả ba bàn giao → §2 (đường chính) và §3 (đường dự phòng).
- `P1` không bàn giao cho thành phần nào: nó kết thúc ở tầng nghiệp vụ.

---

## 2. Đẩy message vào Redis Stream — đường chính (`OutboxEventListener`)

### 2.1 Vấn đề tiếp nhận

Từ §1: sau khi transaction nghiệp vụ commit, tồn tại một row outbox ở trạng thái `PENDING` và một event Spring `OutboxSavedEvent` đã được phát trong transaction đó. Row cần được đưa vào Redis Stream nhanh nhất có thể; thành phần này làm việc đó ngay sau commit, không chờ chu kỳ quét của §3.

Thành phần này không tự bảo đảm sẽ luôn đẩy thành công. Nó bảo đảm điều ngược lại: **khi đẩy thất bại, nó không làm mất event và không để lại trạng thái không thể phục hồi** — row được giữ nguyên `PENDING` để §3 nhặt lại.

### 2.2 Luồng xử lý

1. Spring phát `OutboxSavedEvent` sau khi transaction commit. Listener `onSaved` chạy trên thread của pool `emailTaskExecutor` (virtual thread), không giữ thread HTTP của request.
2. `eventStreamProducer.push(event.outbox())` → lệnh `XADD` vào `findjob:event-queue` với `MAXLEN ~50000`.
3. Nếu `push` trả `true`: gọi `markQueuedWithRetry(outboxId)` — thử `markQueued` tối đa 3 lần, cách nhau 200 ms / 400 ms / 600 ms.
4. Nếu `push` ném exception: bắt ở `catch (Exception e)`, ghi log mức `warn`, **không ném tiếp**. Row giữ `PENDING`.

### 2.3 Sơ đồ nhánh

```mermaid
flowchart TD
    A["§1 commit xong<br/>AFTER_COMMIT + @Async"] --> B{"EventStreamProducer.push<br/>(XADD)"}
    B -->|"ném exception (Redis lỗi)"| C["catch: log warn, không ném<br/>row giữ PENDING"]
    C --> C1["§3 polling đẩy lại sau ≤10s"]
    B -->|"false, không exception"| D["không markQueued,<br/>không ghi nhận lỗi"]
    D --> D1["§3 polling đẩy lại"]
    B -->|"true"| E{"markQueuedWithRetry<br/>3 lần, 200/400/600ms"}
    E -->|"thành công"| F["row QUEUED<br/>DỪNG (bàn giao §5)"]
    E -->|"trả false"| G["luồng khác đã đổi trạng thái<br/>không can thiệp"]
    E -->|"lỗi cả 3 lần"| H["message đã trong stream,<br/>row vẫn PENDING"]
    H --> H1["§5 vẫn claim được<br/>nhờ status IN (PENDING, QUEUED)"]
    H --> H2["§3 đẩy lần hai<br/>→ message trùng trong stream"]
    H2 --> H3["§5 lọc trùng + §7 Idempotency-Key"]
```

### 2.4 Bảng nhánh lỗi

| Nhánh | Kịch bản | Hậu quả | Ai xử lý | Kết cục |
|---|---|---|---|---|
| **P2** | Redis không khả dụng hoặc timeout lúc `push` | `push` ném exception; listener bắt và ghi log, **không ném tiếp**; row giữ `PENDING`; event không có trong stream | §3 `OutboxPollingScheduler` — chu kỳ 10 giây quét row `PENDING` và đẩy lại | Điểm dừng 1 khi row đạt `SENT`, hoặc điểm dừng 3 nếu đẩy hỏng đủ 5 lần |
| — | `push` trả `false` mà không ném exception | Không chạy `markQueuedWithRetry`, không ghi `last_error`, không tăng `retry_count`. Row giữ `PENDING` | §3 — cùng cách xử lý như P2, nhưng không có bộ đếm lỗi nào tăng | Row được đẩy lại ở chu kỳ sau |
| **P3** | `XADD` thành công nhưng `markQueued` lỗi cả 3 lần (DB timeout, connection pool cạn) | **Trạng thái lệch**: message đã nằm trong Redis, row vẫn `PENDING` | Nhánh (a): §5 vẫn claim được row vì `claimProcessingBatch` nhận cả `PENDING` và `QUEUED` → mail được gửi bình thường. Nhánh (b): §3 thấy row `PENDING` → XADD lần hai → sinh **P4** | Mail được gửi đúng một lần, nhờ P4 được xử lý |
| **P4** | Cùng một row được đẩy vào stream hai lần (do P3 nhánh b, hoặc do app dừng sau commit rồi §3 đẩy lại) | Hai record cùng `outboxId` trong stream, có thể nằm chung một batch của một worker | §5 — `claimProcessingBatch` chỉ trả `id` cho một lần UPDATE thành công, record thứ hai bị ACK bỏ qua; Set `dispatched` chặn record trùng trong cùng batch. §7 — `Idempotency-Key` chặn Brevo gửi mail thứ hai | Điểm dừng 2: chỉ còn một mail cho một event |
| **P5** | Tiến trình dừng ngay sau commit, trước khi listener chạy (killed, mất điện, pod bị evict) | Listener không bao giờ chạy cho event này; nhìn từ DB giống hệt P2: row `PENDING`, không có message trong stream | §3 — sau khi tiến trình khởi động lại, chu kỳ quét nhặt row `PENDING` | Điểm dừng 1 |
| — | `markQueued` trả `false` | Row đã bị luồng khác chuyển trạng thái trước (thường là §3 đã đẩy row đó trước listener) | Không cần xử lý: `false` là kết quả hợp lệ, method không ghi log lỗi, không retry | Không sinh vấn đề |

`P3` và `P4` là cặp vấn đề - cách xử lý đi liền nhau: `P3` không thể tránh (hai hệ thống lưu trữ khác nhau, không có transaction chung), nên hệ thống chấp nhận nó và xử lý hệ quả `P4` ở tầng consumer.

### 2.5 Code và giải thích

#### 2.5.1 Tầng cao — `OutboxEventListener`

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/common/outbox/event/OutboxEventListener.java (87 dòng)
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

**Giải thích khối `OutboxEventListener` — `@TransactionalEventListener(phase = AFTER_COMMIT)` kèm `@Async("emailTaskExecutor")` (dòng 41–42).** `AFTER_COMMIT` là điều kiện để listener chỉ chạy khi transaction nghiệp vụ đã commit; nếu nghiệp vụ rollback, không có `XADD` nào được thực hiện. `@Async` chuyển việc gọi mạng tới Redis ra khỏi thread của request. Hai annotation này kết hợp tạo ra khoảng trống **P5**: nếu tiến trình dừng sau commit và trước khi task `@Async` kịp chạy, listener không chạy lại cho event đó.

**Giải thích — khối `try/catch` trong `onSaved` (dòng 44–56).** Toàn bộ thân method nằm trong một `try` bắt `Exception`. Sau commit không còn transaction nào để rollback, nên ném exception chỉ làm mất thông tin. Cách xử lý ở đây là: ghi log `warn`, giữ nguyên trạng thái `PENDING`, và để §3 phát hiện row đó ở chu kỳ quét kế tiếp. Vì vậy **P2** không cần bộ đếm lỗi riêng — chỉ cần row còn `PENDING` là đủ tín hiệu.

**Giải thích — `markQueuedWithRetry` (dòng 66–86).** Điều kiện để retry là: `XADD` **đã thành công**, nên message chắc chắn nằm trong stream; lỗi ở bước này chỉ có thể là lỗi tạm thời của DB. Vòng lặp thử tối đa 3 lần với `Thread.sleep(attempt * 200L)` = 200 ms, 400 ms, 600 ms. Hai chi tiết dễ bỏ qua trong vòng lặp:

- Sau khi gọi `markQueued`, method `return` bất kể kết quả `true` hay `false` (dòng 74). `false` nghĩa là row đã bị luồng khác đổi trạng thái — không phải lỗi, không retry.
- `catch (InterruptedException)` khôi phục cờ interrupt (`Thread.currentThread().interrupt()`) rồi `break` khỏi vòng lặp. Nếu không khôi phục, thread bị interrupt sẽ tiếp tục chạy mà không ai biết.

Khi cả 3 lần đều lỗi, method ghi log `error` với nội dung "chấp nhận trùng": hệ thống biết trước rằng §3 sẽ đẩy lại row `PENDING` này và stream sẽ có hai bản sao của cùng một event (**P4** sinh ra từ đây).

#### 2.5.2 Tầng giữa — `OutboxService.markQueued`

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/common/outbox/service/OutboxService.java — method markQueued (trích; dòng 52–66, method bắt đầu dòng 64)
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

**Giải thích khối `OutboxService.markQueued` (dòng 64–66).** Thân method chỉ có một dòng, nhưng ba chi tiết đều có lý do:

- `@Transactional` là bắt buộc chứ không phải trang trí: method được gọi từ listener `AFTER_COMMIT`, lúc đó transaction cũ đã đóng; thiếu annotation thì `@Modifying UPDATE` ném `TransactionRequiredException` — và exception đó rơi thẳng vào `catch` của `markQueuedWithRetry`, làm bước retry không bao giờ chạy đúng.
- `outboxRepository.markQueued(id) > 0` biến số row bị sửa thành `boolean`. Trả `false` **không phải là lỗi**: nó nghĩa là câu `UPDATE` không chạm row nào vì trạng thái không còn là `PENDING` — thường là đường còn lại (§3) đã đổi trạng thái trước.
- Vị trí của method trong chuỗi là mắt xích của **P3**: nó chạy **sau** `XADD`, nên khi nó thất bại thì message đã nằm trong stream mà DB vẫn `PENDING`. Bản thân khối này không sửa được tình trạng đó — hệ quả được bàn giao cho §5 (claim) và §3 (đẩy lại).

#### 2.5.3 Tầng thấp — SQL guard của `markQueued`

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/common/outbox/repository/OutboxRepository.java — method markQueued (trích; dòng 31–39)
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

**Giải thích khối SQL guard (dòng 31–39 của `OutboxRepository`).** Cả method nằm ở mệnh đề `WHERE id = :id AND status = 'PENDING'`:

- Guard `status = 'PENDING'` chính là cơ chế chống ghi đè chéo giữa đường listener (§2) và đường polling (§3). Hai đường có thể chạy trên cùng một row; đường đến sau thấy trạng thái đã đổi nên không sửa gì, và số row bị sửa trả về `0` → `markQueued` trả `false`. Nhờ đó không có lệnh nào đẩy một row đã `SENT`/`PROCESSING` ngược về `QUEUED`.
- `next_retry_at = NULL, last_error = NULL` xoá dấu vết lỗi đẩy của lần trước. Sau câu này, row sạch hoàn toàn: không còn lịch hẹn thử lại, không còn thông báo lỗi cũ gây nhầm khi đọc log.

#### 2.5.4 Lệnh `XADD` — `EventStreamProducer`

File này là điểm chung của cả hai đường đẩy (§2 và §3), được in tại đây; §3 chỉ tham chiếu lại.

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/common/outbox/producer/EventStreamProducer.java (49 dòng)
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

### 2.6 Bàn giao vấn đề sang mục sau

**Vấn đề mục này sinh ra (bàn giao):**

- **P3** (message trong stream, row vẫn `PENDING`) → nhánh (a) bàn giao §5, nhánh (b) bàn giao §3.
- **P4** (message trùng trong stream) → bàn giao §5 (claim atomic + Set `dispatched`) và §7 (`Idempotency-Key`).
- **P2** và **P5** không thuộc phần còn lại của §2: chúng được bàn giao toàn bộ cho §3.

---

## 3. Đẩy message vào Redis Stream — đường dự phòng (`OutboxPollingScheduler`)

### 3.1 Vấn đề tiếp nhận

Từ §2, đường đẩy chính để lại ba tình trạng mà nó không tự phục hồi:

- **P2** — `push` thất bại vì Redis lỗi: row giữ `PENDING`, không có message trong stream.
- **P5** — tiến trình dừng sau commit trước khi listener chạy: row giữ `PENDING`, listener không bao giờ chạy cho event đó.
- **P3** (nhánh b) — `XADD` thành công nhưng `markQueued` thất bại: row vẫn `PENDING` dù message đã trong stream.

Ngoài ra mục này xử lý một vấn đề phát sinh ở phía Redis: **message biến mất khỏi stream trong khi row đã `QUEUED`** (bị cắt theo `MAXLEN`, Redis mất dữ liệu, hoặc `push` thất bại mà không có exception nào). Trong trường hợp đó, cả stream lẫn listener đều không còn cách nào nhận ra, chỉ còn row trong DB là bằng chứng.

Ba việc của scheduler: đưa row `QUEUED` quá hạn về `PENDING`, quét batch row `PENDING` để đẩy lại, và ghi nhận lỗi đẩy có bộ đếm giới hạn.

### 3.2 Luồng xử lý

Một lượt `pollOutbox()`, chu kỳ mặc định 10 giây:

1. `requeueStaleQueued(staleQueuedMinutes)` — chuyển mọi row `QUEUED` có `updated_at` cũ hơn 15 phút về `PENDING` với `next_retry_at = NOW()`.
2. `lockPendingBatch(batchSize)` — `SELECT … FOR UPDATE SKIP LOCKED LIMIT 100` các row `PENDING` mà `retry_count < max_retries` và đã đến hạn thử lại.
3. Với từng row trong batch: `push(row)`.
   - `push` trả `true` → `markQueued(row.getId())` rồi ghi log.
   - Ném exception (từ `push` **hoặc** từ `markQueued`, cả hai đều nằm trong cùng khối `try`) → `registerPushFailure(row.getId(), message)`: `retry_count + 1`, ghi `last_error`, hẹn `next_retry_at` xa dần, và khi `retry_count + 1 >= max_retries` thì đặt luôn `status = 'FAILED'`.

### 3.3 Sơ đồ nhánh

```mermaid
flowchart TD
    A["@Scheduled mỗi 10s"] --> B["requeueStaleQueued<br/>QUEUED quá 15 phút → PENDING"]
    B --> C["lockPendingBatch<br/>FOR UPDATE SKIP LOCKED, 100 row"]
    C --> D{"từng row: push (XADD)"}
    D -->|"true"| E{"markQueued"}
    E -->|"ok"| E1["row QUEUED"]
    E -->|"trả false"| E2["luồng khác đã đổi<br/>không can thiệp"]
    E -->|"ném exception"| F["catch chung: registerPushFailure<br/>(tính là lỗi ĐẨY)"]
    D -->|"false, không exception"| G["không markQueued,<br/>không registerPushFailure"]
    G --> G1["CHƯA CÓ THÀNH PHẦN NÀO XỬ LÝ<br/>row PENDING lặp vô hạn, retry_count không tăng"]
    D -->|"ném exception"| F
    F --> F1{"retry_count + 1 >= max_retries"}
    F1 -->|"chưa"| F2["PENDING + backoff 30s→10p"]
    F2 --> D
    F1 -->|"rồi"| H["row FAILED, next_retry_at = NULL"]
    H --> H1["§11.4 người vận hành"]
    E1 --> I["§5 EventStreamConsumer"]
```

### 3.4 Bảng nhánh lỗi

| Nhánh | Kịch bản | Hậu quả | Ai xử lý | Kết cục |
|---|---|---|---|---|
| **P6** | `push` trả `false` mà không ném exception. `add` trả `null` trong khi kết nối Redis vẫn mở | Không `markQueued`, cũng không `registerPushFailure`: không có cột nào trong DB ghi nhận lỗi. Row giữ `PENDING` với `retry_count = 0` và `next_retry_at = NULL`, nên nó **đủ điều kiện được chọn lại ở mọi chu kỳ 10 giây** | **Chưa có thành phần nào xử lý.** Nhánh này không có bộ đếm, không có backoff, không bao giờ đạt `FAILED` | Không có điểm dừng: row bị đẩy lại vô hạn cho tới khi lỗi tự hết (§10) |
| **P7** | Redis lỗi kéo dài: mọi lần `push` đều ném exception | `registerPushFailure` tăng `retry_count`, ghi `last_error`, hẹn thử lại xa dần: 30s → 1p → 2p → 4p … tối đa 10 phút (`least(power(2, retry_count) * interval '30 seconds', interval '10 minutes')`) | Chính method này cho tới lần thứ 5; sau đó row chuyển `FAILED` và việc còn lại thuộc về người vận hành (§11.4) | Điểm dừng 3 |
| **P8** | Row đã `QUEUED` nhưng message không còn trong stream: bị cắt theo `MAXLEN`, Redis bị xoá dữ liệu, hoặc lần `push` trước thất bại mà không có exception | Row đứng nguyên `QUEUED` vĩnh viễn nếu không ai chạm. Stream không có gì để giao, nên consumer và listener đều im lặng | §3 bước 1: `requeueStaleQueued` phát hiện qua `updated_at` cũ hơn `staleQueuedMinutes` (15 phút) và đưa về `PENDING` | Xử lý lại từ đầu; nếu trùng với một bản sao còn sót trong stream thì thành P4, xử lý ở §5 và §7 |
| **P9** | Nhiều instance ứng dụng cùng chạy, cùng thấy một row `PENDING` | Hai instance cùng đẩy một event | `FOR UPDATE SKIP LOCKED` ở `lockPendingBatch`: mỗi instance nhận tập row khác nhau. Lock chỉ giữ trong transaction của `lockPendingBatch`; sau đó row vẫn `PENDING` cho tới khi `markQueued` chạy, nên instance thứ hai có thể chọn lại row đó — `markQueued` khi đó trả `0` và bị bỏ qua | Điểm dừng 2 nếu sinh bản sao |
| **P10** | `XADD` **thành công** nhưng `markQueued` ném exception (DB timeout, pool cạn). Cả hai lệnh nằm trong cùng khối `try` của vòng lặp | Exception bị hiểu là lỗi **đẩy**: `registerPushFailure` tăng `retry_count` và hẹn backoff cho một event đã nằm trong stream. Lặp đủ 5 lần (ví dụ DB lỗi kéo dài trong khi Redis vẫn tốt) → row chuyển `FAILED` dù năm lần `XADD` đều thành công | Không có thành phần nào phân biệt hai loại lỗi này ở đường polling. Hệ quả kèm theo: (a) row `PENDING` bị đẩy lại sau backoff → P4; (b) row `FAILED` không còn được `claimProcessingBatch` nhận (`status IN ('PENDING','QUEUED')`), nên message còn lại trong stream chỉ còn §8 xử lý — và §8 thấy `FAILED` thì chỉ ACK dọn PEL | Nguy cơ: mail không được gửi trong khi row báo `FAILED` (điểm dừng 3, sai bản chất) |

### 3.5 Code và giải thích

#### 3.5.1 Tầng cao — `OutboxPollingScheduler`

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/common/outbox/scheduler/OutboxPollingScheduler.java (75 dòng)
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

`eventStreamProducer.push` đã in tại §2.5.4.

**Giải thích khối `OutboxPollingScheduler` — `@Scheduled(fixedDelayString = "${app.outbox.poll-interval-ms:10000}")` (dòng 46).** `fixedDelay` nghĩa là khoảng cách được tính từ lúc lượt trước **kết thúc**, nên một lượt chậm không làm các lượt sau chồng lên nhau. Giá trị cấu hình được đọc trực tiếp qua placeholder; field `pollIntervalMs` trong `OutboxStreamProperties` chỉ dùng để ghi tài liệu (đã ghi chú trong chính record ở §4).

**Giải thích — thứ tự hai bước đầu, dòng 50 và 53.** `requeueStaleQueued` chạy **trước** `lockPendingBatch` để những row vừa được đưa về `PENDING` (với `next_retry_at = NOW()`) rơi vào đúng điều kiện `next_retry_at <= NOW()` của bước sau và được đẩy lại ngay trong cùng chu kỳ, không phải chờ 10 giây nữa.

**Giải thích — khối `try` bao cả `push` lẫn `markQueued` (dòng 61–72 của scheduler).** Đây là nguồn của **P10**: `registerPushFailure` được gọi cho mọi exception trong khối, không phân biệt exception đến từ lệnh `XADD` hay từ câu `UPDATE status = 'QUEUED'`. Về mặt dữ liệu, hai lỗi này có bản chất khác nhau: một là "event chưa vào queue", một là "event đã vào queue nhưng DB chưa biết". Cả hai đều đi vào cùng một bộ đếm và cùng một backoff.

**Giải thích — nhánh `push` trả `false` (dòng 63).** Không có `else`. Không có bộ đếm, không có log, không có `next_retry_at`. Đây là **P6**, nhánh duy nhất trong toàn bộ module đẩy khiến một row có thể được đẩy lại vô hạn mà không bao giờ bị đánh dấu `FAILED`.

#### 3.5.2 Tầng giữa — các method `OutboxService` mà scheduler gọi

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/common/outbox/service/OutboxService.java — ba method (trích; dòng 126–156; khai báo field và import đã in ở §1.5.5)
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

**Giải thích khối ba method `OutboxService` (dòng 126–156).** Cả ba method đều là vỏ mỏng quanh repository, nhưng mỗi annotation `@Transactional` ở đây có một lý do riêng:

- `registerPushFailure` chỉ được gọi từ `catch` của scheduler — một thread của Spring scheduler, **không có transaction context sẵn**. Thiếu `@Transactional` thì `@Modifying UPDATE` ném `TransactionRequiredException` ngay trong đường xử lý lỗi.
- `lockPendingBatch` là method **định phạm vi khoá**: câu `SELECT … FOR UPDATE SKIP LOCKED` dưới repository chỉ giữ row trong khoảng thời gian transaction này còn mở. Khi method trả về, transaction đóng và khoá nhả — các lệnh `push`/`markQueued` sau đó chạy ngoài khoá. Đây là giới hạn được nêu ở bảng nhánh lỗi §3.4, dòng P9.
- `requeueStaleQueued` cũng bắt buộc có transaction vì là `@Modifying @Query`; nó trả về số row đã đổi để tầng trên có thể ghi log nếu cần.

Cả ba đều **không** tự bắt exception — lỗi từ DB ném thẳng lên scheduler, và ở đó chúng rơi vào `catch` (P10) hoặc thoát khỏi `pollOutbox`.

#### 3.5.3 Tầng thấp — ba câu SQL tương ứng

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/common/outbox/repository/OutboxRepository.java — ba method (trích; dòng 15–29, 41–50, 52–71)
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

**Giải thích khối SQL thứ nhất — `FOR UPDATE SKIP LOCKED` (dòng 27 của repository).** Trong một transaction, `SELECT … FOR UPDATE` khoá các row đã chọn; `SKIP LOCKED` khiến instance khác bỏ qua chúng thay vì chờ. Đây là cách xử lý P9. Cần đọc kèm giới hạn của nó: khoá chỉ tồn tại trong transaction của `lockPendingBatch` (§3.5.2 — transaction đóng ngay khi method trả về). Các lệnh `push` và `markQueued` chạy sau đó, ngoài khoá. Vì vậy một instance khác có thể chọn lại cùng row ở chu kỳ kế tiếp nếu `markQueued` chưa chạy xong — và trong trường hợp đó `markQueued` trả `0`, không ghi đè.

**Giải thích — ba điều kiện của `lockPendingBatch` (dòng 22–24 của repository).** `status = 'PENDING'` loại các row đã vào stream; `retry_count < max_retries` loại các row đã cạn lượt; `next_retry_at IS NULL OR next_retry_at <= NOW()` giữ vai trò backoff — row vừa ghi lỗi bị hẹn giờ xa nên không được nhặt lại sớm. `ORDER BY created_at` giữ thứ tự tương đối của các event theo thời điểm tạo (mail cũ được đẩy trước).

**Giải thích — biểu thức backoff trong `registerPushFailure` (dòng 65–68 của repository).** `next_retry_at` được tính bằng `least(power(2, retry_count) * interval '30 seconds', interval '10 minutes')`, tức 30s, 60s, 120s, 240s, rồi chặn trên ở 10 phút. `CASE WHEN retry_count + 1 >= max_retries` xuất hiện hai lần trong cùng một câu lệnh: một lần để `next_retry_at = NULL` và một lần để ghi `status = 'FAILED'`. Cùng một câu `UPDATE` nên hai cột không thể lệch nhau.

**Giải thích — `WHERE id = :id AND status = 'PENDING'` của `registerPushFailure` (dòng 69).** Guard này quyết định "chỉ đếm lỗi đẩy khi row chưa từng vào stream". Nếu row đã `QUEUED` (listener đẩy thành công trước đó), câu lệnh không sửa gì, `retry_count` giữ nguyên.

### 3.6 Bàn giao vấn đề sang mục sau

**Vấn đề mục này sinh ra (bàn giao):**

- **P4** — mỗi lần `registerPushFailure` khiến row quay lại `PENDING`, chu kỳ sau row được đẩy lại; nếu message trước đó đã vào stream thì sinh bản sao → bàn giao §5 và §7.
- **P6** và **P10** không bàn giao cho thành phần nào: chúng kết thúc ở đây, với hậu quả đã ghi trong bảng nhánh lỗi.
- **P7** kết thúc ở người vận hành (§11.4); **P8** quay về chính bước 1 của mục này.

---

## 4. Khởi động stream, group và vòng đời worker (`OutboxStreamConfig`)

### 4.1 Vấn đề tiếp nhận

Từ §2 và §3: hai đường đẩy chỉ làm việc được khi **stream và consumer group đã tồn tại**. `XREADGROUP` vào một group chưa tồn tại trả lỗi `NOGROUP`; một stream rỗng thì Redis không cho tạo group. Nếu worker chạy trước khi group được tạo, mọi worker đều lỗi ngay khi khởi động.

Thành phần này chịu trách nhiệm: tạo đủ stream và group **trước** khi worker bắt đầu đọc, và khi ứng dụng dừng thì cho các task đang xử lý một khoảng thời gian để kết thúc — hạn chế việc cắt ngang một lần gửi mail đang chạy.

### 4.2 Luồng xử lý

1. Bean khởi tạo `OutboxWorkerManager` được tạo ngay từ đầu, nhưng **không nộp task nào**. Nó chỉ được nộp khi `start()` được gọi.
2. Khi ứng dụng phát `ApplicationReadyEvent`, `onAppReady()` chạy theo thứ tự:
   1. `XINFO STREAM` (qua `opsForStream().info(streamKey)`) — nếu stream chưa tồn tại, `XADD` một entry dummy `{"_": "_"}` để tạo stream rỗng.
   2. `XGROUP CREATE` với offset `0`; nếu group đã tồn tại Redis trả `BUSYGROUP`, được bắt và bỏ qua.
   3. Xoá entry dummy vừa tạo (`delete(streamKey, dummyId)`), nếu có.
   4. `start()` — bật cờ `running` và nộp `workers` task `pollLoop(workerName)` vào executor.
3. Mỗi worker có tên `INSTANCE_NAME + "-w" + i` (`INSTANCE_NAME` = hostname + timestamp base36, sinh một lần cho mỗi lần chạy tiến trình).
4. Khi Spring dừng ứng dụng (bean có `destroyMethod = "stop"`): `running = false` → `executor.shutdown()` → chờ tối đa 30 giây → nếu chưa xong thì `shutdownNow()`.

### 4.3 Sơ đồ nhánh

```mermaid
flowchart TD
    A["ApplicationReadyEvent"] --> B{"stream tồn tại?"}
    B -->|"không"| C["XADD dummy {_,_} → có stream rỗng"]
    B -->|"có"| D{"XGROUP CREATE từ offset 0"}
    C --> D
    D -->|"BUSYGROUP"| D1["group đã tồn tại, bỏ qua"]
    D -->|"ok"| D2["group mới, last-delivered-id = 0-0"]
    D -->|"lỗi khác"| D3["ném ra: app không start được<br/>(fail-fast khi khởi động)"]
    D1 --> E{"dummyId != null?"}
    D2 --> E
    E -->|"có"| F["XDEL dummy"]
    E -->|"không"| G["start(): running = true,<br/>nộp workers task pollLoop"]
    F --> G
    F -.->|"app chết giữa createGroup và XDEL"| F1["dummy ở lại stream vĩnh viễn<br/>→ P13"]
    G --> H["§5 pollLoop"]
    H -->|"exception thoát khỏi pollLoop"| I["worker thread chết<br/>OutboxWorkerManager chỉ log<br/>→ P11: không tự hồi sinh"]
    H -->|"lỗi read khi group/stream bị xoá"| I
```

### 4.4 Bảng nhánh lỗi

| Nhánh | Kịch bản | Hậu quả | Ai xử lý | Kết cục |
|---|---|---|---|---|
| **P12** | Worker gọi `XREADGROUP` khi consumer group chưa tồn tại | Redis trả lỗi `NOGROUP` cho mọi lượt đọc; worker không xử lý được gì | §4 — cấu trúc `start()` chỉ được gọi ở bước cuối của `onAppReady()`, sau `XGROUP CREATE`. Worker chưa từng đọc trước khi group tồn tại | Không xảy ra trong luồng bình thường |
| **P13** | Ứng dụng dừng đúng khoảng giữa `createGroup` và `delete(dummyId)` (crash, mất điện, pod bị evict) | Entry dummy ở lại stream vĩnh viễn. Vì group được tạo với offset `0`, worker đầu tiên đọc `">"` sẽ nhận đúng entry này. Entry dummy không có field `outboxId` | **Chưa có thành phần nào xử lý.** §5 không kiểm tra field trước khi `Long.parseLong`, nên worker chết (P11) và message dummy đi vào PEL; §8 cũng dừng ở đúng dòng đọc `outboxId` của entry đó (P29) | Không có điểm dừng: phải xoá thủ công entry khỏi stream và PEL |
| **P11** | Bất kỳ exception nào thoát ra khỏi `pollLoop` (Redis restart làm `XREADGROUP` ném lỗi, `claimProcessingBatch` lỗi DB, `acknowledge` lỗi Redis) | Thread của worker đó kết thúc. `OutboxWorkerManager` bắt `Throwable`, ghi log `"Outbox worker … chết"`, và **không nộp lại task** | **Chưa có thành phần nào xử lý việc hồi sinh worker.** Message của worker đó vẫn được cứu: chúng nằm trong PEL và §8 giao lại. Nhưng năng lực xử lý giảm vĩnh viễn cho tới khi khởi động lại ứng dụng, và mỗi lần chết là mất một worker trong số `workers` | Không có điểm dừng cho bản thân worker |
| **P14** | Worker hoặc cả tiến trình chết giữa chừng (kill -9, mất điện) trong lúc row đang `PROCESSING` | Row đứng nguyên `PROCESSING` (hoặc `QUEUED` nếu chưa kịp chốt). Message chưa ACK nằm trong PEL | §8 — `requeueStaleProcessing` đưa row về `PENDING`; số phận message do `findStaleStatus` quyết định | Điểm dừng 1 hoặc 3 |
| **P15** | Shutdown êm khi worker đang gửi mail (`processRecord` đang chạy, có thể đang trong vòng retry của `HttpMailSender`) | Nếu task kết thúc trong 30 giây, kết quả được chốt bình thường. Nếu không, `shutdownNow()` ngắt thread | Cờ `running` + `awaitTermination(30, SECONDS)`; phần chưa xong rơi vào trường hợp của §8 (message chưa ACK nằm trong PEL) | Điểm dừng 1 nếu có reclaim, ngược lại là P14 |
| — | Lỗi khác khi `createGroup` (Redis lỗi, sai cấu hình) | Exception được ném tiếp ra ngoài `onAppReady` | Spring Boot: lỗi ở `ApplicationReadyEvent` làm ứng dụng dừng | Fail-fast khi khởi động, không có mail nào bị mất vì chưa có event nào được xử lý |

### 4.5 Code và giải thích

#### 4.5.1 `OutboxStreamConfig`

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/common/outbox/config/OutboxStreamConfig.java (181 dòng)
package com.example.boilerplate.common.outbox.config;

import com.example.boilerplate.common.outbox.consumer.EventStreamConsumer;
import io.lettuce.core.RedisBusyException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.net.InetAddress;
import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Slf4j
@Configuration
@RequiredArgsConstructor
public class OutboxStreamConfig {

    /**
     * Định danh duy nhất của instance (JVM/pod) hiện tại: hostname + timestamp base36.
     * KHÔNG phải tên consumer của Redis.
     *
     * Được dùng làm PREFIX để tạo tên consumer thật:
     * - OutboxWorkerManager.start(): workerName = INSTANCE_NAME + "-w" + i
     * - PendingReclaimer: đăng kí consumer với chính tên INSTANCE_NAME (không hậu tố)
     */
    public static final String INSTANCE_NAME = buildInstanceName();
    private final StringRedisTemplate redisTemplate;
    private final ApplicationContext applicationContext;   // dùng để lấy OutboxWorkerManager
    private final OutboxStreamProperties outboxStreamProperties;

    private static String buildInstanceName() {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            host = "unknown";
        }

        return host + ":" + Long.toString(System.currentTimeMillis(), 36);
    }

    /**
     * Bean quản lý vòng đời N worker poll của outbox.
     *
     * Mỗi worker = 1 task chạy EventStreamConsumer.pollLoop(workerName) trên
     * 1 thread riêng, tự gọi XREADGROUP COUNT=N rồi xử lí lô.
     * Bean không tự nộp task: phải gọi start() (từ onAppReady, SAU khi XGROUP
     * CREATE) thì worker mới bắt đầu — như vậy worker không bao giờ XREADGROUP
     * trước khi group tồn tại (tránh NOGROUP race lúc startup).
     * destroyMethod = "stop" → Spring gọi stop() khi app shutdown.
     */
    @Bean(destroyMethod = "stop")
    OutboxWorkerManager outboxWorkerManager(EventStreamConsumer consumer,
                                            OutboxStreamProperties props) {
        return new OutboxWorkerManager(consumer, props);
    }

    /**
     * Chạy SAU KHI app ready (ApplicationReadyEvent).
     *
     * Thứ tự thực thi:
     * 1. Đảm bảo stream key tồn tại (XINFO STREAM, nếu chưa có thì XADD dummy)
     * 2. Tạo consumer group (nếu đã có thì BUSYGROUP → bỏ qua)
     * 2b. Xóa dummy entry nếu vừa tạo (consumer đọc phải thì crash)
     * 3. Start worker SAU KHI group đã tồn tại
     *
     * Nếu stream bị xóa giữa 2 lần chạy, XREADGROUP sẽ fail NOGROUP —
     * kiểm tra stream key TRƯỚC khi tạo group.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onAppReady() {
        String streamKey = outboxStreamProperties.streamKey();
        String consumerGroup = outboxStreamProperties.consumerGroup();

        // 1. Đảm bảo stream key tồn tại
        RecordId dummyId = null;
        try {
            redisTemplate.opsForStream().info(streamKey);
        } catch (RedisSystemException e) {
            dummyId = redisTemplate.opsForStream().add(
                    StreamRecords.string(Map.of("_", "_")).withStreamKey(streamKey));
            log.info("Stream '{}' created (was missing)", streamKey);
        }

        // 2. Tạo consumer group (nếu đã có thì BUSYGROUP → bỏ qua)
        try {
            redisTemplate.opsForStream().createGroup(
                    streamKey, ReadOffset.from("0"), consumerGroup);
            log.info("Consumer group '{}' created on stream '{}'",
                    consumerGroup, streamKey);
        } catch (RedisSystemException ex) {
            if (ex.getCause() instanceof RedisBusyException) {
                log.info("Consumer group '{}' already exists", consumerGroup);
            } else {
                throw ex;
            }
        }

        // 2b. Xóa dummy entry nếu vừa tạo
        if (dummyId != null) {
            redisTemplate.opsForStream().delete(streamKey, dummyId);
        }

        // 3. Bật worker sau khi stream + group đã chắc chắn tồn tại
        applicationContext.getBean(OutboxWorkerManager.class).start();
        log.info("Outbox workers started");
    }

    /**
     * Quản lý N worker poll: executor chạy pollLoop, start() nộp task sau khi
     * group đã tạo, stop() tắt cờ + shutdown khi app dừng.
     */
    static class OutboxWorkerManager {
        private final EventStreamConsumer consumer;
        private final OutboxStreamProperties props;
        private final ThreadPoolTaskExecutor executor;

        OutboxWorkerManager(EventStreamConsumer consumer, OutboxStreamProperties props) {
            this.consumer = consumer;
            this.props = props;
            int workers = props.workers();
            executor = new ThreadPoolTaskExecutor();
            executor.setCorePoolSize(workers);
            executor.setMaxPoolSize(workers);
            executor.setQueueCapacity(0);               // không xếp hàng: N worker = N task sống mãi
            executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
            executor.setThreadNamePrefix("outbox-worker-");
            executor.initialize();
        }

        /** Gọi từ onAppReady — SAU khi XGROUP CREATE xong. Idempotent. */
        public synchronized void start() {
            if (consumer.isRunning()) {
                return;
            }
            consumer.setRunning(true);                  // pollLoop bắt đầu vào vòng while
            for (int i = 0; i < props.workers(); i++) {
                String workerName = INSTANCE_NAME + "-w" + i;
                executor.execute(() -> {
                    try {
                        consumer.pollLoop(workerName);
                    } catch (Throwable t) {
                        // pollLoop đã tự try-catch bên trong — tới đây là bất khả kháng
                        log.error("Outbox worker {} chết", workerName, t);
                    }
                });
            }
            log.info("Started {} outbox worker(s)", props.workers());
        }

        /** Spring gọi khi app shutdown (destroyMethod). */
        public void stop() {
            consumer.setRunning(false);                 // pollLoop thoát sau lượt XREADGROUP block
            executor.shutdown();                        // không nhận task mới
            try {
                // Worker đang block XREADGROUP tối đa pollTimeoutMs mới thấy cờ tắt,
                // + thời gian xử lí lô đang dở. 30s đủ cho mặc định (2s + vài ms/lô);
                // nếu SMTP chậm mà timeout bị chạm → giãn con số này.
                // ThreadPoolTaskExecutor không expose awaitTermination/shutdownNow
                // → đi qua ThreadPoolExecutor bên dưới
                if (!executor.getThreadPoolExecutor().awaitTermination(30, TimeUnit.SECONDS)) {
                    log.warn("Outbox workers chưa dừng sau 30s, shutdownNow");
                    executor.getThreadPoolExecutor().shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
```

**Giải thích khối `OutboxStreamConfig` — vì sao `start()` tách khỏi việc tạo bean (dòng 58–67 và 143).** Bean `OutboxWorkerManager` được tạo ngay khi Spring dựng context, nhưng `start()` chỉ được gọi ở dòng cuối của `onAppReady()` (dòng 116). Khoảng cách này là toàn bộ cơ chế chống P12: không có worker nào gọi `XREADGROUP` trước khi `XGROUP CREATE` hoàn tất. `start()` có `synchronized` và kiểm tra `consumer.isRunning()` trước, nên gọi nhiều lần không tạo thêm task.

**Giải thích — `executor.setQueueCapacity(0)` (dòng 136).** Với `queueCapacity = 0`, executor chỉ nhận đúng `corePoolSize` task; nộp thêm sẽ bị đẩy sang `CallerRunsPolicy` và chạy trên thread gọi. Cách này bảo đảm `workers` task là `workers` thread sống mãi, không bị xếp hàng chờ.

**Giải thích — `catch (Throwable t)` quanh `pollLoop` (dòng 151–155).** Đây là nơi duy nhất có thể phát hiện worker đã chết, và nó chỉ ghi log. Comment trong code nói `pollLoop` "đã tự try-catch bên trong" — điều này đúng với phần xử lý từng message (`processRecord` có `try/catch` riêng), nhưng không đúng với các lệnh nằm ngoài `processRecord`: `claimProcessingBatch` (dòng 123), dòng đọc `outboxId` trong vòng `for` (dòng 146), và `acknowledge(toAck)` (dòng 194). Exception ở ba chỗ đó thoát khỏi `pollLoop` và kết thúc thread — đó là **P11**. Không có thành phần nào hồi sinh thread đã chết; công suất chỉ được phục hồi bằng cách khởi động lại tiến trình.

**Giải thích — tạo stream bằng entry dummy (dòng 87–92).** Redis không cho tạo consumer group trên stream không tồn tại, nhưng `XADD` tạo cả stream lẫn entry đầu tiên. Vì vậy khi stream chưa có (`info(streamKey)` ném `RedisSystemException` ở dòng 89), code ghi một entry `{"_": "_"}` để có stream rỗng, rồi xoá entry đó sau khi tạo group (`delete(streamKey, dummyId)` ở dòng 112). Hai ghi chú:

- Group được tạo với `ReadOffset.from("0")` — group mới đọc lại toàn bộ entry đã có trong stream, kể cả entry tồn đọng từ lần chạy trước. Đây là lý do phải xoá entry dummy **trước khi** worker chạy, nhưng không phải trước khi tạo group.
- Nếu tiến trình chết giữa hai bước (tạo group xong, chưa xoá dummy), entry dummy ở lại. Lần khởi động sau, `info(streamKey)` thành công nên `dummyId` là `null` và không có lệnh xoá nào được thực hiện; group đã tồn tại nên `BUSYGROUP` xảy ra, `last-delivered-id` giữ nguyên `0-0`, và worker đầu tiên đọc đúng entry dummy đó — **P13**. Đây là trường hợp duy nhất trong tài liệu mà một message không có `outboxId` có thể vào hệ thống.

**Giải thích — `INSTANCE_NAME` (dòng 37).** Tên được sinh một lần cho mỗi tiến trình (`hostname + ":" + timestamp base36`). Mỗi lần restart, worker có tên consumer mới, nên PEL của các consumer cũ không bị worker mới đọc — `XREADGROUP` với offset `">"` chỉ đọc message mới. Message cũ trong PEL vì vậy chỉ còn một đường xử lý: §8.

**Giải thích — `stop()` (dòng 163–181).** Ba bước: tắt cờ `running`, `executor.shutdown()`, chờ tối đa 30 giây, hết hạn thì `shutdownNow()`. Worker đang `block` trong `XREADGROUP` tối đa `pollTimeoutMs` (2 giây) mới thấy cờ tắt; thời gian còn lại dành cho lô đang xử lý. Con số 30 giây không liên quan tới `staleProcessingMinutes` (2 phút) của §8 — nếu một lần gửi mail chậm hơn 30 giây cộng thời gian chờ, task bị ngắt giữa chừng và rơi vào P14.

#### 4.5.2 Record cấu hình `OutboxStreamProperties`

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/common/outbox/config/OutboxStreamProperties.java (119 dòng)
package com.example.boilerplate.common.outbox.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties cho outbox module (prefix: app.outbox).
 * Tất cả giá trị đều có thể override qua biến môi trường hoặc command line.
 *
 * Các giá trị mặc định được định nghĩa trong application.yml.
 */
@ConfigurationProperties(prefix = "app.outbox")
public record OutboxStreamProperties(
        /**
         * Tên Redis Stream chính — nơi producer XADD entry vào.
         * Mặc định: findjob:event-queue
         */
        String streamKey,

        /**
         * Tên Redis Stream DLQ (Dead Letter Queue) — các entry đã được thử gửi mail
         * vượt quá số lần cho phép (maxRetries) sẽ được move vào đây để debug và xử lý thủ công.
         * Số lần thử là deliveryCount do Redis quản lý, không phải retry_count trong DB.
         * Mặc định: findjob:event-dlq
         */
        String dlqStreamKey,

        /**
         * Tên consumer group — tất cả instance trong cùng group chia sẻ việc
         * consume entry (mỗi entry chỉ 1 consumer nhận).
         * Mặc định: findjob-workers
         */
        String consumerGroup,

        /**
         * Số lượng worker consumer xử lý đồng thời (container receive trong group).
         * Xác định corePoolSize/maxPoolSize của ThreadPoolTaskExecutor và số lần
         * registerReceive đăng ký consumer (-w0..-w(N-1)).
         * Mặc định: 8
         */
        int workers,

        /**
         * Chu kỳ polling scheduler (đường fallback) — đơn vị ms.
         * Mặc định: 10000 (10 giây)
         * Lưu ý: @Scheduled dùng placeholder trực tiếp, field này chỉ để document.
         */
        long pollIntervalMs,

        /**
         * Thời gian BLOCK của XREADGROUP khi stream trống — container chờ tối đa
         * bao lâu trước khi poll lại.
         * Mặc định: 2000 (2 giây)
         */
        long pollTimeoutMs,

        /**
         * Số lượng row PENDING tối đa được lấy mỗi vòng polling.
         * Mặc định: 100
         */
        int batchSize,

        /**
         * Giới hạn số entry tối đa trong stream chính (MAXLEN ~).
         * Trim xấp xỉ để giữ RAM Redis có giới hạn.
         * Mặc định: 50000
         */
        long maxlen,

        /**
         * Ngưỡng (phút) để janitor phát hiện row QUEUED bị kẹt.
         * Row QUEUED có updated_at cũ hơn giá trị này sẽ được đưa về PENDING.
         * Mặc định: 15 phút
         */
        int staleQueuedMinutes,

        /**
         * Chu kỳ quét PEL (Pending Entries List) của PendingReclaimer — đơn vị ms.
         * Mặc định: 30000 (30 giây)
         * Lưu ý: @Scheduled dùng placeholder trực tiếp, field này chỉ để document.
         */
        long reclaimIntervalMs,

        /**
         * Thời gian idle tối thiểu (ms) để reclaimer claim một entry từ PEL.
         * Dưới ngưỡng này, entry được coi là đang được consumer xử lý hợp lệ.
         * Đồng thời là khoảng thời gian tối thiểu giữa các lần retry phía consume.
         * Mặc định: 60000 (60 giây)
         */
        long reclaimIdleMs,

        /**
         * Số message tối đa mà 1 consumer poll về.
         */
        int consumerBatchSize,

        /**
         * Bật đường xử lý song song trong worker (nhánh B §4.3).
         * false = giữ đường tuần tự hiện tại (COUNT=1) — rollback nhanh bằng cách đổi false.
         * Env: OUTBOX_PARALLEL_BATCH. Mặc định: false.
         */
        boolean parallelBatch,

        /**
         * Số permit của semaphore chặn trước phần đụng DB/Redis trong task song song.
         * Quy tắc: batchParallelism < DB_POOL_SIZE (chừa web + scheduler còn connection dự phòng).
         * Env: OUTBOX_BATCH_PARALLELISM. Mặc định: 16.
         */
        int batchParallelism,

        /**
         * Thời gian (phút) một row PROCESSING bị coi là bỏ rơi: tính từ lần UPDATE cuối
         * của row (updated_at — với row PROCESSING thường là lúc claimProcessing chuyển
         * nó sang trạng thái này) tới hiện tại mà không có UPDATE nào chạm tới,
         * nghĩa là worker giữ row đã chết thật → reclaimer reclaim.
         * Phải lớn hơn reclaimIdleMs/60 đủ nhiều để có đệm (worker sống sleep chờ Brevo
         * không bị cướp việc). Mặc định: 2 phút.
         */
        int staleProcessingMinutes
) {}
```

Giá trị mặc định thực tế trong `application.yml` được in ở §11.1. Hai ghi chú trong javadoc không còn đúng với code hiện tại và cần đọc kèm khi cấu hình:

- `pollIntervalMs` và `reclaimIntervalMs` được ghi là "chỉ để document" — đúng, vì `@Scheduled` ở §3 và §8 đọc placeholder trực tiếp.
- `parallelBatch` ghi mặc định `false` — giá trị trong `application.yml` là `true` (§11.1), và `batchParallelism` ghi mặc định 16 trong khi `application.yml` là 32.
- Javadoc của `parallelBatch` còn dẫn "nhánh B §4.3" theo số mục của tài liệu cũ; trong tài liệu này nhánh đó nằm ở §5.

### 4.6 Bàn giao vấn đề sang mục sau

**Vấn đề mục này sinh ra (bàn giao):**

- **P14** (worker hoặc tiến trình chết khi row đang `PROCESSING`) → bàn giao §8.
- **P11** và **P13** không bàn giao cho thành phần nào: chúng kết thúc ở đây, với hậu quả đã ghi trong bảng nhánh lỗi. **P13** đặc biệt cần lưu ý vì nó không chỉ giết một worker (P11) mà còn vô hiệu hoá cả lượt reclaim ở §8 (P29).

---

## 5. Tiêu thụ message: poll, claim, dispatch, chốt trạng thái, ACK (`EventStreamConsumer`)

### 5.1 Vấn đề tiếp nhận

Từ §3, stream đã có message. Hai đặc điểm của dữ liệu vào mục này quyết định toàn bộ thiết kế của nó:

- **P4** — cùng một event có thể có nhiều bản sao trong stream. Worker phải bảo đảm mỗi event chỉ được gửi mail một lần, kể cả khi hai bản sao được giao cho hai worker khác nhau, hoặc nằm chung một lô của cùng một worker.
- Message đã được Redis giao (nằm trong PEL) nhưng có thể chưa được xử lý xong. Việc giao lại và phục hồi thuộc §8, nhưng mục này phải để lại đúng dấu vết trong DB để §8 quyết định được.

### 5.2 Luồng xử lý

Một lượt `pollLoop(workerName)`:

1. `XREADGROUP` với `Consumer.from(consumerGroup, workerName)`, `COUNT = consumerBatchSize` (mặc định 8), `BLOCK = pollTimeoutMs` (2 giây), offset `">"` (`ReadOffset.lastConsumed()`) — chỉ đọc message **mới**, không đọc PEL. Nếu không có message, lặp lại.
2. `claimProcessingBatch(danh sách outboxId trong lô)` — một lệnh `UPDATE … SET status = 'PROCESSING' … RETURNING id`; chỉ những row đang `PENDING`/`QUEUED` mới được cập nhật, và lệnh trả về **đúng danh sách id đã cập nhật**. Kết quả được đưa vào Set `claimed`.
3. Với từng record trong lô, theo thứ tự:
   - `outboxId` không nằm trong `claimed` → thêm `RecordId` vào `toAck` (ACK bỏ qua, không xử lý).
   - `outboxId` đã xuất hiện trong Set `dispatched` → thêm vào `toAck` (bản sao trong cùng lô).
   - Còn lại → thêm vào `dispatched`; nếu `parallelBatch = true` thì đóng gói thành task cho virtual thread (qua `processRecordWithGuard`, có semaphore), nếu `false` thì gọi `processRecord` tuần tự và thêm vào `toAck` khi trả `true`.
4. Nếu có task song song: `vtExecutor.invokeAll(tasks)` — chờ cả lô xong, mỗi task trả `RecordId` cần ACK hoặc `null` (thất bại).
5. `acknowledge(toAck)` — một lệnh XACK cho cả lô. Record của message xử lý thất bại **không** nằm trong `toAck`.

Bên trong `processRecord`, một message đi theo các bước sau:

1. `getDeliveryCount(record)` — đọc số lần giao lại từ PEL bằng XPENDING.
2. Nếu `deliveryCount >= maxRetries` (mặc định 5) → `sendToDlq(record)` rồi `markFailed(outboxId, …)`, trả `true` (message được ACK, rời PEL).
3. Ngược lại → `eventHandlerRegistry.getByEventType(eventType).handle(payload)`.
4. Thành công → `markSent(outboxId)`, trả `true`.
5. Bất kỳ exception nào → `revertToPendingWithError(outboxId, message)`, trả `false` (message **không** được ACK, giữ nguyên trong PEL).

### 5.3 Sơ đồ nhánh

```mermaid
flowchart TD
    A["pollLoop: XREADGROUP count=8<br/>block 2s, offset '>'"] --> A1{"có record?"}
    A1 -->|"không"| A2["lặp lại (kiểm tra cờ running)"]
    A1 -->|"có"| B["claimProcessingBatch<br/>UPDATE ... RETURNING id"]
    B -->|"exception (DB lỗi)"| B1["thoát pollLoop → worker chết<br/>P11"]
    B --> C{"outboxId ∈ claimed?"}
    C -->|"không (đã SENT / luồng khác giữ)"| C1["P20: ACK bỏ qua"]
    C -->|"có, trùng trong lô"| C2["P18: Set dispatched → ACK bỏ qua"]
    C -->|"có, lần đầu"| D["processRecord"]
    D --> E{"deliveryCount ≥ maxRetries"}
    E -->|"rồi"| F["sendToDlq + markFailed"]
    F --> F1["P17: ACK, row FAILED"]
    F1 --> F2["§11.4 người vận hành"]
    E -->|"chưa"| G["handler.handle(payload)"]
    G -->|"ok"| H["markSent → PENDING/PROCESSING → SENT"]
    H --> I["ACK"]
    H -.->|"crash giữa markSent và XACK"| I1["P19: message thừa trong PEL → §8 chỉ ACK"]
    G -->|"ném exception"| J["revertToPendingWithError<br/>KHÔNG ACK"]
    J --> J1["P16: message ở PEL<br/>→ §8 giao lại"]
```

### 5.4 Bảng nhánh lỗi

| Nhánh | Kịch bản | Hậu quả | Ai xử lý | Kết cục |
|---|---|---|---|---|
| **P20** | `claimProcessingBatch` không trả về `outboxId`: row đã `SENT`, đang `PROCESSING` bởi luồng khác, hoặc đã `FAILED` | Không gửi mail cho record này | §5 — record được đưa vào `toAck` và XACK bỏ qua | Điểm dừng 2: bản sao của một event đã hoặc đang được xử lý |
| **P18** | Hai record cùng `outboxId` nằm chung một lô (do P4). `claimProcessingBatch` chỉ trả `id` một lần, nên `claimed.contains` không loại được record thứ hai | Nếu không chặn: hai task song song cùng gửi một event với cùng `Idempotency-Key` trong cùng một thời điểm | §5 — Set `dispatched` (dòng 158): record thứ hai bị ACK ngay, không vào `tasks` | Điểm dừng 2 |
| **P17** | `deliveryCount >= maxRetries`: handler đã thất bại đủ số lần giao lại | Message được `XADD` sang `findjob:event-dlq`, row chuyển `FAILED`, message được ACK nên rời PEL | §5 thực hiện; việc xử lý tiếp thuộc người vận hành (§11.4). Nếu `markFailed` thất bại sau khi `sendToDlq` đã thành công thì exception rơi vào `catch` bên dưới, message không được ACK → lần giao lại kế tiếp lại `sendToDlq` lần nữa (sinh bản sao trong DLQ, giới hạn bởi `MAXLEN ~10000`) | Điểm dừng 3 |
| **P16** | `handler.handle(payload)` ném exception: Brevo trả lỗi, template Thymeleaf lỗi, handler thiếu cấu hình, `eventType` không có handler (§6) | `revertToPendingWithError` đưa row về `PENDING` và ghi `last_error` trong cùng một lệnh `UPDATE`; record **không** được ACK nên message vẫn nằm trong PEL | §8 — sau `reclaimIdleMs` (60 giây) message được claim lại; `processRecord` tự kiểm tra `deliveryCount` để chuyển DLQ khi hết lượt | Điểm dừng 1, hoặc điểm dừng 3 |
| **P19** | Gửi mail thành công, `markSent` thành công, nhưng tiến trình chết trước khi XACK | Row đã `SENT`, message còn nằm trong PEL | §8 — `findStaleStatus` trả `SENT` → chỉ XACK dọn PEL, không gửi lại | Điểm dừng 1, không có mail trùng |
| **P21** | Consumer đang gửi mail thành công đúng lúc luồng khác quyết định đưa message xuống DLQ | Hai kết quả xung đột cho cùng một row | SQL guard: `markFailed` có `WHERE status <> 'SENT'`, nên kết quả `SENT` không bị ghi đè bởi `FAILED` | Điểm dừng 1 |
| **P22** | Exception nằm ngoài `processRecord`: `claimProcessingBatch` (dòng 123), đọc `outboxId` (dòng 146), `acknowledge(toAck)` (dòng 194) | Thoát khỏi `pollLoop`; worker thread kết thúc | Thuộc **P11** (§4). Message vẫn được cứu bởi §8; năng lực xử lý mất một worker | Không có điểm dừng cho worker |

`P22` không phải một cơ chế mới: nó là cùng một vấn đề P11 nhìn từ phía consumer. Ba dòng được nêu là ba đường duy nhất khiến worker chết từ trong `pollLoop`, vì `processRecord` đã có `try/catch` riêng bao toàn bộ thân method.

### 5.5 Code và giải thích

#### 5.5.1 Tầng cao — `EventStreamConsumer`

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/common/outbox/consumer/EventStreamConsumer.java (311 dòng)
package com.example.boilerplate.common.outbox.consumer;

import com.example.boilerplate.common.outbox.config.OutboxStreamProperties;
import com.example.boilerplate.common.outbox.handler.EventHandlerRegistry;
import com.example.boilerplate.common.outbox.service.OutboxService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.RedisStreamCommands;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;

/**
 * Consumer chính: nhận message từ Redis Stream (container giao tới),
 * gọi handler xử lí event, rồi tự quyết định ACK
 *
 * Luồng xử lí 1 event:
 * 1. Claim quyền xử lí event
 * 2. Nếu claim fail -> ACK và bỏ qua
 * 3. Kiểm tra deliveryCount >= maxRetries -> hết lượt, chuyển DLQ + markFailed + ACK
 * 4. Gọi handler theo eventType để xử lí event
 * 5. Thành công -> markSent() rồi mới ACK
 * 6. Thất bại -> revertToPendingWithError (revert + ghi lỗi 1 TX), ko ACK,
 * để message ở lại PEL cho PendingReclaimer xử lí sau (retry hoặc DLQ)
 */
@Slf4j
@Component
@RequiredArgsConstructor
@Getter
@Setter
public class EventStreamConsumer {

    // semaphore giới hạn số task đồng thời chạm DB/Redis
    private Semaphore permits;

    // Virtual Thread Executor: mỗi message trong batch sẽ được xử lí bằng 1 virtual
    private final ExecutorService vtExecutor = Executors.newVirtualThreadPerTaskExecutor();

    private final OutboxService outboxService;
    private final StringRedisTemplate stringRedisTemplate;
    private final OutboxStreamProperties outboxStreamProperties;
    private final EventHandlerRegistry eventHandlerRegistry;

    // Khởi tạo semaphore với số lượng nhất định khi tạo bean xong
    @PostConstruct
    void initPermits() {
        permits = new Semaphore(Math.max(1, outboxStreamProperties.batchParallelism()));
    }

    @PreDestroy
    void shutdownExecutor() {
        vtExecutor.shutdownNow();
    }

    @Getter
    private volatile boolean running = false;   // mặc định TẮT — OutboxWorkerManager.start() bật
                                                // true sau khi consumer group tồn tại; stop() tắt

    // Vòng lặp poll của 1 worker - chạy trên thread riêng
    public void pollLoop(String workerName) {
        while (running) {

            @SuppressWarnings("unchecked")
            List<MapRecord<String, String, String>> records =
                    stringRedisTemplate.<String, String>opsForStream().read(
                            // Consumer đại diện cho một consumer cụ thể trong một consumer group.
                            // - consumerGroup: tên consumer group. Redis dùng group để:
                            //     + phân phối message cho nhiều consumer (mỗi message chỉ giao cho 1 consumer);
                            //     + lưu last-delivered-id (message mới nhất đã giao);
                            //     + lưu PEL (Pending Entries List) - các message đã giao nhưng chưa ACK.
                            // - workerName: tên định danh consumer trong group (thường là workerId/processId).
                            //   Redis dùng tên này để ghi vào PEL, biết message nào đang thuộc consumer nào.
                            Consumer.from(outboxStreamProperties.consumerGroup(), workerName),

                            // Tùy chọn cho lệnh đọc (tương ứng tham số của XREADGROUP).
                            StreamReadOptions.empty()
                                    // Số bản ghi tối đa lấy về mỗi lần gọi (batch size).
                                    .count(outboxStreamProperties.consumerBatchSize())
                                    // Thời gian block tối đa nếu stream chưa có dữ liệu mới.
                                    // Hết timeout mà vẫn không có message -> trả về danh sách rỗng.
                                    // Lưu ý: giá trị 0 được Redis hiểu là block vô hạn, nên cần đảm bảo
                                    // pollTimeoutMs > 0 nếu muốn tránh block mãi mãi.
                                    .block(Duration.ofMillis(outboxStreamProperties.pollTimeoutMs())),

                            // Đọc message từ 1 StreamKey cụ thể và vị trí bắt đầu đọc:
                            // - streamKey: tên stream trong redis
                            // - ReadOffSet.lastConsumed(): bắt đầu từ vị trí cuối cùng mà consumer group
                            // tiêu thụ từ lần trước. Đảm bảo mỗi message chỉ được xử lí đúng 1 lần bởi
                            // 1 consumer trong group
                            // - Điều này làm cho các message không được ack sau khi xử lí (do lỗi) sẽ nằm
                            // trong PEL, chờ PendingReclaimer reclaim lại
                            StreamOffset.create(outboxStreamProperties.streamKey(),
                                    ReadOffset.lastConsumed()));

            if (records == null || records.isEmpty()) {
                continue;
            }

            // 2. Claim 1 lần cả lô — RETURNING trả đúng các id được UPDATE thành công
            List<Long> ids = outboxService.claimProcessingBatch(
                    records.stream()
                            .map(r -> Long.parseLong(r.getValue().get("outboxId")))
                            .toList());

            // Lưu vào Set
            Set<Long> claimed = new HashSet<>(ids);

            // danh sách RecordId cần ACK
            List<RecordId> toAck = new ArrayList<>();
            List<Callable<RecordId>> tasks = new ArrayList<>();

            // Chống lặp trong batch: listener và polling scheduler có thể đẩy cùng 1 row
            // vào stream 2 lần → 2 record cùng outboxId có thể nằm chung 1 batch
            // (claimProcessingBatch UPDATE 1 row chỉ trả id 1 lần, claimed.contains
            // không loại được record trùng). Batch=1 thì không bao giờ xảy ra; batch>1
            // + parallelBatch=true thì 2 record trùng được dispatch SONG SONG → 2 request
            // đồng thời cùng Idempotency-Key, Brevo có thể không chặn được case này.
            // Guard: id đã dispatch trong batch này thì record trùng ACK luôn.
            Set<Long> dispatched = new HashSet<>();

            // lặp qua từng records
            for (MapRecord<String, String, String> record : records) {
                long outboxId = Long.parseLong(record.getValue().get("outboxId"));

                // Nếu outboxId của record ko nằm trong danh sách đã được claim quyền, tức là
                // event đã được SENT hoặc worker khác claim trước -> ACK bỏ qua
                if (!claimed.contains(outboxId)) {
                    toAck.add(record.getId());
                    continue;
                }

                // Record trùng id trong cùng batch: lần dispatch đầu đã cầm việc
                // (tuần tự thì gửi rồi; song song thì đang gửi) → ACK luôn,
                // idempotencyKey của row vẫn chặn trùng nếu lô trước fail sau đó.
                if (!dispatched.add(outboxId)) {
                    toAck.add(record.getId());
                    continue;
                }

                // Nếu có bật chế độ xử lí song song thì thêm task xử lí record vào
                // danh sách tasks
                if (outboxStreamProperties.parallelBatch()) {
                    tasks.add(() -> processRecordWithGuard(record));
                } else {
                    // Nếu parallelBatch ko được bật trong env
                    if (processRecord(record)) {
                        toAck.add(record.getId());
                    }
                }
            }

            if (!tasks.isEmpty()) {
                try {
                    // Chờ cả lô xong rồi mới ACK gộp 1 lần
                    List<Future<RecordId>> futures = vtExecutor.invokeAll(tasks);
                    for (Future<RecordId> future : futures) {
                        RecordId ackId = future.get(); // null = fail
                        if (ackId != null) {
                            toAck.add(ackId);
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (ExecutionException e) {
                    log.error("Task song song ném lỗi ngoài dự kiến", e);
                }
            }

            // 3. XACK 1 lần cả lô (gồm id được UPDATE + id không được UPDATE + id vào DLQ); message fail KHÔNG nằm trong toAck
            acknowledge(toAck);
        }
    }

    /** Bọc semaphore quanh phần đụng DB/Redis — chặn TRƯỚC khi lấy connection, release bắt buộc trong finally. */
    private RecordId processRecordWithGuard(MapRecord<String, String, String> record) {
        try {
            permits.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;   // bị shutdown → coi như fail, chờ reclaimer
        }
        try {
            return processRecord(record) ? record.getId() : null;
        } finally {
            permits.release();
        }
    }

    // ===== Đường 1 message — giữ nguyên cho PendingReclaimer (call site không đổi) =====
    public void onMessage(MapRecord<String, String, String> mapRecord) {
        long outboxId = Long.parseLong(mapRecord.getValue().get("outboxId"));

        // Nhánh reclaimer vẫn claim từng message như cũ
        if (!outboxService.claimProcessing(outboxId)) {
            log.debug("[OUTBOX] Skip outbox={} (already processing or SENT) -> ACK", outboxId);
            acknowledge(List.of(mapRecord.getId()));
            return;
        }

        acknowledge(processRecord(mapRecord) ? List.of(mapRecord.getId()) : List.of());
    }

    private boolean processRecord(MapRecord<String, String, String> mapRecord) {
        long outboxId = Long.parseLong(mapRecord.getValue().get("outboxId"));
        try {
            // Đọc deliveryCount của record
            long deliveryCount = getDeliveryCount(mapRecord);   // XPENDING — giữ nguyên từng message

            // đọc max retries
            int maxRetries = Integer.parseInt(
                    mapRecord.getValue().getOrDefault("maxRetries", "5"));

            // Nếu số lần giao message cho consumer chạm ngưỡng max retries
            if (deliveryCount >= maxRetries) {
                log.warn("[OUTBOX] outbox={} deliveryCount({}) >= maxRetries({}) → DLQ",
                        outboxId, deliveryCount, maxRetries);

                // Đưa vào dead-letter-queue
                sendToDlq(mapRecord);

                // đánh dấu là failed
                outboxService.markFailed(outboxId,
                        "Exceeded max deliveries (" + deliveryCount + ")");

                return true;
            }

            // xử lí record theo eventType của record đó
            eventHandlerRegistry.getByEventType(mapRecord.getValue().get("eventType"))
                    .handle(mapRecord.getValue().get("payload"));

            // đánh dấu đã xử lí record
            outboxService.markSent(outboxId);

            log.info("[OUTBOX] SUCCESS outbox={} → SENT + ACK", outboxId);

            return true;
        } catch (Exception e) {
            // Fail -> revert PROCESSING -> PENDING + ghi lỗi trong 1 TX (1 lệnh UPDATE atomic),
            // KHÔNG XACK — message nằm lại PEL chờ reclaimer
            log.error("Handle fail out={} - revert to PENDING, chờ reclaimer", outboxId, e);
            outboxService.revertToPendingWithError(outboxId, e.getMessage());
            return false;
        }
    }

    // XACK nhiều id 1 lần — thay cho acknowledge(MapRecord) cũ
    private void acknowledge(List<RecordId> ids) {
        if (ids.isEmpty()) return;
        stringRedisTemplate.opsForStream().acknowledge(
                outboxStreamProperties.streamKey(),
                outboxStreamProperties.consumerGroup(),
                ids.toArray(RecordId[]::new));
    }

    /**
     * Lấy deliveryCount từ PEL - số lần Redis đã giao message này cho consumer
     * mà chưa nhận XACK. Dùng XPENDING tra theo message ID.
     */
    private long getDeliveryCount(MapRecord<String, String, String> mapRecord) {

        var pending = stringRedisTemplate.opsForStream().pending(
                outboxStreamProperties.streamKey(),
                outboxStreamProperties.consumerGroup(),
                Range.just(mapRecord.getId().getValue()), // start = end = ID message đang check
                1);                             // count: range chỉ 1 ID nên tối đa 1 message khớp, để 1 là đủ

        // Nếu có pending thì lấy ra DeliveryCount của message pending đó
        if (pending != null && !pending.isEmpty()) {
            return pending.get(0).getTotalDeliveryCount();
        }

        return 0;
    }

    /**
     * Chuyển message sang DLQ (dead-letter stream) để debug/requeue thủ công.
     * Giới hạn 10000 entry trong DLQ bằng MAXLEN ~.
     */
    private void sendToDlq(MapRecord<String, String, String> mapRecord) {
        stringRedisTemplate.opsForStream().add(
                StreamRecords.string(mapRecord.getValue())
                        .withStreamKey(outboxStreamProperties.dlqStreamKey()),
                RedisStreamCommands.XAddOptions.maxlen(10000)
                        .approximateTrimming(true));
    }
}
```

**Giải thích khối `EventStreamConsumer` — điều kiện `status IN ('PENDING', 'QUEUED')`.** Đây là chỗ xử lý P3 nhánh (a) và P4: message đã trong stream trong khi row còn `PENDING` vẫn được claim bình thường, không bị chặn. Ngược lại, row đã `SENT` hoặc `FAILED` không bao giờ được claim — tạo ra P20.

**Giải thích — `RecordId` vs `boolean` khi trả kết quả (dòng 199–210).** `processRecordWithGuard` trả về `RecordId` thay vì `boolean` để luồng song song gom được danh sách id cần ACK sau `invokeAll`; `null` nghĩa là thất bại (hoặc semaphore bị ngắt do shutdown). Cách đặt ACK ở cuối cùng của vòng lặp kèm gộp một lệnh `acknowledge(toAck)` giữ đúng một lượt ACK cho cả lô.

**Giải thích — thứ tự `markSent` trước XACK (dòng 257 và 194).** Điều kiện `markSent` chỉ cập nhật row đang `PROCESSING`, nên nó là chốt chặn cuối trước khi ACK. Nếu tiến trình chết sau `markSent` và trước XACK, row đã `SENT` còn message nằm trong PEL (P19) — §8 sẽ thấy `SENT` và chỉ ACK, không gửi lại. Nếu đảo ngược thứ tự (ACK trước), cùng tình huống đó làm mail mất hẳn vì không còn bản ghi nào để giao lại.

**Giải thích — `getDeliveryCount` (dòng 284–298).** Dùng XPENDING với `Range.just(id)` và `count = 1` để đọc đúng message đang xét. Giá trị trả về là `getTotalDeliveryCount()` — số lần Redis đã giao message này cho một consumer mà chưa nhận XACK. Lần giao đầu tiên có `deliveryCount = 1`, nên điều kiện `>= maxRetries` với giá trị mặc định 5 nghĩa là lần giao thứ năm mới bị đưa vào DLQ.

**Giải thích — `processRecord` bắt `Exception` và không ACK (dòng 262–268).** Toàn bộ thân method nằm trong một `try`. Khi handler thất bại, method gọi `revertToPendingWithError` rồi trả `false`; record không vào `toAck`, nên message vẫn nằm trong PEL của consumer hiện tại. Đây là điểm nối duy nhất giữa §5 và §8: consumer không tự retry, nó để Redis và reclaimer làm việc đó.

**Giải thích — nhánh DLQ (dòng 238–249).** Khi hết lượt, thứ tự là `sendToDlq(mapRecord)` rồi `markFailed(...)` rồi `return true`. Message được chuyển sang `findjob:event-dlq` (giới hạn `MAXLEN ~10000`) và được ACK nên rời PEL. Nếu `sendToDlq` thành công mà `markFailed` thất bại, exception rơi vào `catch`: row quay về `PENDING`, message không được ACK, và lần giao lại sau đó sẽ chuyển DLQ thêm một bản sao (P17).

**Giải thích — semaphore và `virtualThreadPerTaskExecutor` (dòng 57, 68–71, 199–210).** Mỗi lô tối đa 8 record, nhưng nhiều worker chạy song song, nên số tác vụ đồng thời có thể lớn. Semaphore chỉ chặn phần thân `processRecord` (đụng DB và HTTP), số permit là `batchParallelism` (32 trong `application.yml`). `processRecordWithGuard` giải phóng permit trong `finally`, nên exception từ handler không làm rò permit.

**Giải thích — nhánh `onMessage` (dòng 214–225).** Đây là đường dành riêng cho §8: `claimProcessing` từng message, không ACK nếu `processRecord` thất bại. Vì vậy mọi kết luận về P16 và P17 ở trên áp dụng y hệt cho đường reclaimer.

#### 5.5.2 Tầng giữa — các method `OutboxService` mà consumer gọi

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/common/outbox/service/OutboxService.java — bốn method (trích; dòng 68–124)
    /**
     * Claim quyền gửi mail - ATOMIC, chống trùng.
     * PENDING/QUEUED → PROCESSING. Chỉ 1 luồng (trong 8 worker + reclaimer) giành được:
     *   affected = 1 → giành được → gửi mail
     *   affected = 0 → thua (luồng khác đang gửi) → bỏ qua
     */
    @Transactional
    public boolean claimProcessing(Long id) {
        return outboxRepository.claimProcessing(id) > 0;
    }

    /**
     * PROCESSING → SENT. CHỈ consumer được gọi — sau khi mail gửi THẬT thành công.
     *
     * Thứ tự bắt buộc: markSent() TRƯỚC, XACK Redis SAU.
     * Nếu app crash giữa 2 bước → Redis giao lại message → consumer thấy
     * row đã SENT → chỉ ACK, không gửi mail lần nữa. Đảo ngược thứ tự
     * (ACK trước) mà crash = mail mất trắng, không ai giao lại nữa.
     *
     * @Transactional riêng: consumer gọi từ thread riêng, cần TX cho @Modifying.
     */
    @Transactional
    public boolean markSent(Long id) {
        return outboxRepository.markSent(id) > 0;
    }

    /**
     * Xử lí fail: revert PROCESSING → PENDING để retry + ghi lỗi vào last_error
     * trong CÙNG 1 transaction (repository gộp 2 UPDATE thành 1 lệnh atomic).
     *
     * Trước đây là 2 TX rời (revertToPending + noteProcessingError): lệnh thứ 2
     * fail là mất note lỗi. Giờ revert + ghi lỗi commit/rollback cùng nhau.
     *
     * Chỉ áp dụng khi row vẫn PROCESSING (chưa bị luồng khác đụng — đã SENT thì
     * thôi, không ghi đè kết quả cuối bằng lỗi).
     *
     * @Transactional riêng: consumer gọi từ thread riêng, cần TX cho @Modifying.
     */
    @Transactional
    public void revertToPendingWithError(Long id, String error) {
        outboxRepository.revertToPendingWithError(id, error);
    }

    /**
     * → FAILED. Consumer (hết lượt: deliveryCount >= maxRetries) hoặc reclaimer
     * gọi sau khi message đã bị chuyển vào DLQ — thử đủ lượt vẫn hỏng.
     *
     * Guard WHERE status <> 'SENT': consumer vừa gửi mail thành công đúng lúc
     * thằng kia quyết định đưa message xuống DLQ → SENT luôn thắng, không
     * ghi đè kết quả thành công bằng thất bại.
     *
     * @Transactional riêng: consumer/reclaimer gọi từ thread riêng, cần TX cho @Modifying.
     */
    @Transactional
    public void markFailed(Long id, String reason) {
        outboxRepository.markFailed(id, reason);
    }
```

**Giải thích khối ba method — vì sao mỗi method vẫn cần `@Transactional` riêng.** Consumer gọi chúng từ thread worker (thread ảo), không có transaction nào đang mở, nên thiếu annotation thì `@Modifying UPDATE` ném `TransactionRequiredException`. Ba method còn khác nhau ở kết quả trả về: `markSent` trả `boolean` để tầng trên biết row có thực sự được chuyển sang `SENT` hay không; `revertToPendingWithError` và `markFailed` trả `void` vì chúng chạy trên đường thất bại — không còn quyết định nào phụ thuộc vào kết quả. Chi tiết quan trọng nằm ở `revertToPendingWithError`: việc revert và ghi `last_error` đã được gộp vào **một** câu `UPDATE` ở repository, nên hai cột luôn đồng bộ, không còn khả năng "revert xong nhưng mất note lỗi".

Method claim cả lô nằm trong `OutboxService` nhưng gọi trực tiếp `NamedParameterJdbcTemplate`, không qua repository: câu `UPDATE … RETURNING` cần trả về danh sách `id` đã cập nhật, điều mà `@Modifying` không trả được.

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/common/outbox/service/OutboxService.java — method claimProcessingBatch (trích; dòng 168–184)
    /**
     * Update status của outbox event hàng loạt , trả về danh sách
     * id được update thành công.
     */
    @Transactional
    public List<Long> claimProcessingBatch(List<Long> ids) {
        if (ids.isEmpty()) return List.of();
        // Postgres: UPDATE ... RETURNING id trả CHÍNH XÁC các id được UPDATE thành công.
        return jdbcTemplate.queryForList(
                """
                UPDATE outbox SET status = 'PROCESSING'
                WHERE id IN (:ids) AND status IN ('PENDING', 'QUEUED')
                RETURNING id
                """,
                Map.of("ids", ids),
                Long.class);
    }
```

**Giải thích khối `claimProcessingBatch` — vì sao claim cả lô bằng một câu lệnh (dòng 168–184).** `claimProcessingBatch` nhận toàn bộ `outboxId` của lô và trả về đúng những id được cập nhật. Với một event có nhiều bản sao, cùng một row chỉ có thể được `UPDATE` sang `PROCESSING` một lần, nên lệnh trả về `id` một lần duy nhất — đó là lý do Set `claimed` không đủ để chặn bản sao thứ hai trong cùng lô, và Set `dispatched` ra đời (P18). Claim theo lô cũng có nghĩa: một `UPDATE` cho cả lô thay vì 8 lệnh rời, và không có khoảng trống giữa các lệnh để hai worker cùng claim một row. Method này phải dùng `NamedParameterJdbcTemplate` thay vì `@Modifying @Query` vì cần `RETURNING id`.

#### 5.5.3 Tầng thấp — bốn câu SQL guard tương ứng

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/common/outbox/repository/OutboxRepository.java — bốn method (trích; dòng 73–121)
    /**
     * Claim quyền xử lí 1 event
     * Chỉ 1 luồng giành được quyền này:
     * - affected = 1; giành được quyền xử lí event
     * - affected = 0; luồng khác giành được quyền, bỏ qua
     */
    @Modifying
    @Query(value = """
        UPDATE Outbox o SET o.status = 'PROCESSING'
        WHERE o.id = :id AND o.status IN ('PENDING', 'QUEUED')
    """)
    int claimProcessing(@Param("id") Long id);

    /**
     * PROCESSING -> SENT, chỉ consumer được gọi sau khi event được xử lí thành công,
     * và chỉ luồng đã ở trạng thái PROCESSING mới được cập nhật qua SENT.
     */
    @Modifying
    @Query("""
        UPDATE Outbox o SET o.status = 'SENT', o.lastError = NULL
        WHERE o.id = :id AND o.status = 'PROCESSING'
    """)
    int markSent(@Param("id") Long id);

    /**
     * Xử lí event thất bại: revert PROCESSING -> PENDING + ghi lỗi vào last_error
     * trong CÙNG 1 lệnh UPDATE — tự atomic trong DB, không còn cảnh 2 TX rời
     * (hồi revertToPending() + noteProcessingError() tách nhau: lệnh thứ 2 fail
     * là mất note lỗi).
     *
     * Guard WHERE status = 'PROCESSING' giống revertToPending() cũ: nếu row đã SENT
     * (luồng khác gửi thành công đúng lúc) thì thôi — không ghi đè kết quả cuối bằng lỗi.
     */
    @Modifying
    @Query("""
        UPDATE Outbox o SET o.status = 'PENDING', o.lastError = :error
        WHERE o.id = :id AND o.status = 'PROCESSING'
    """)
    int revertToPendingWithError(@Param("id") Long id, @Param("error") String error);

    /**
     * Hết lượt thử (message đã vào DLQ) -> đánh status là FAILED + lưu lí do
     * WHERE status <> 'SENT': nếu consumer vừa gửi mail thành công đúng
     * lúc này thì thôi — SENT là kết quả cuối, không ghi đè.
     */
    @Modifying
    @Query("UPDATE Outbox o SET o.status = 'FAILED', o.lastError = :reason"
            + " WHERE o.id = :id AND o.status <> 'SENT'")
    int markFailed(@Param("id") Long id, @Param("reason") String reason);
```

**Giải thích khối bốn câu SQL — `claimProcessing` (dòng 73–85 của repository).** Guard `status IN ('PENDING','QUEUED')` là điều kiện duy nhất quyết định "ai được xử lý event này": mỗi row chỉ có thể chuyển sang `PROCESSING` một lần, nên hai luồng cùng giành một row thì chỉ một luồng nhận `affected = 1`. Điều kiện này cũng là chỗ xử lý P3 nhánh (a): row `PENDING` có message trong stream — tình trạng lệch do §2 tạo ra — vẫn được claim bình thường.

**Giải thích — `markSent` (dòng 89–96).** Guard `status = 'PROCESSING'` biến câu lệnh thành chốt idempotent: chỉ luồng đang giữ quyền xử lý mới chốt được kết quả, và một row đã `SENT` không thể bị chốt lần hai. `lastError = NULL` xoá lỗi của các lần thử trước, để trạng thái cuối của row không còn mang dấu vết thất bại.

**Giải thích — `revertToPendingWithError` (dòng 103–112).** Hai việc (đưa về `PENDING` và ghi `last_error`) nằm trong **một** câu `UPDATE`, nên tự atomic trong DB; javadoc ghi rõ lý do không tách thành hai câu (bản cũ có `revertToPending()` và `noteProcessingError()` riêng — lệnh thứ hai hỏng là mất note lỗi). Guard `status = 'PROCESSING'` chặn trường hợp ghi đè: nếu luồng khác vừa gửi thành công thì row đã `SENT`, lệnh không sửa gì.

**Giải thích — `markFailed` (dòng 118–121).** Guard `status <> 'SENT'` là điều kiện ưu tiên cuối cùng trong hệ thống: `SENT` luôn thắng. Nếu consumer vừa gửi mail xong đúng lúc reclaimer kết luận hết lượt, row giữ `SENT` và không bị ghi đè thành `FAILED` — không có kết quả thành công nào bị đảo ngược.

### 5.6 Bàn giao vấn đề sang mục sau

**Vấn đề mục này sinh ra (bàn giao):**

- **P16** (xử lý thất bại, message ở lại PEL) và **P19** (crash sau `markSent`, trước XACK), **P17** (hết lượt, message vào DLQ) → bàn giao §8 cho phần giao lại, và §11.4 cho phần người vận hành.
- **P17** khi `markFailed` thất bại → `revertToPendingWithError` khiến vấn đề quay lại chính mục này ở lần giao sau, kèm hiệu ứng phụ là bản sao trong DLQ.
- **P22** thuộc P11 (§4): không có thành phần nào hồi sinh worker.

---

## 6. Định tuyến event tới đúng nội dung mail (`EventHandlerRegistry`, `EmailHandler`)

### 6.1 Vấn đề tiếp nhận

Từ §5: consumer đã có record trong tay và cần gọi một thành phần xử lý. Nhưng payload chỉ là một chuỗi JSON, và cùng một consumer phải gửi được nhiều loại mail khác nhau (OTP, welcome, kết quả ứng tuyển, mail test). Hai việc cần giải quyết:

- Chọn handler theo `eventType` của message — việc này không được hard-code trong consumer, vì thêm loại mail mới thì consumer phải sửa theo.
- Chọn mẫu mail theo `templateName` trong payload.

Mục này cũng là nơi phát sinh hai lỗi cấu hình quan trọng: `eventType` không có handler, và `templateName` không khớp nhánh nào.

### 6.2 Luồng xử lý

1. Lúc Spring dựng context, `EventHandlerRegistry` nhận **tất cả** bean `EventHandler` qua constructor injection, rồi lặp qua `supportedTypes()` của từng handler để dựng map `eventType → handler` trong `ConcurrentHashMap`.
2. Khi consumer cần xử lý, `getByEventType(eventType)` tra map; không có kết quả thì ném `IllegalStateException`.
3. `EmailHandler.handle(payloadJson)` parse JSON, đọc `to`, `templateName`, `variables`, `idempotencyKey`, rồi rẽ nhánh theo `templateName`:
   - `email/otp` → `sendOtpEmail(to, username, otp, key)`
   - `email/welcome` → `sendWelcomeEmail(to, username, key)`
   - `email/application-accepted` → `sendApplicationAcceptedEmail(to, fullName, jobTitle, companyName, key)`
   - `email/application-rejected` → `sendApplicationRejectedEmail(to, fullName, jobTitle, companyName, rejectedReason, key)`
   - `default` → `sendHtmlEmail(to, subject, htmlContent, key)` — dùng cho `EMAIL_GENERIC`, đọc thẳng `subject` và `htmlContent` từ payload.

### 6.3 Sơ đồ nhánh

```mermaid
flowchart TD
    A["§5 gọi registry.getByEventType(eventType)"] --> B{"eventType có trong map?"}
    B -->|"không"| B1["P23: IllegalStateException<br/>→ P16 (§5) → hết lượt → DLQ"]
    B -->|"có"| C["EmailHandler.handle(payloadJson)"]
    C --> D{"templateName"}
    D -->|"email/otp | welcome | accepted | rejected"| E["EmailService.send*Email(...)<br/>→ §7"]
    D -->|"giá trị khác (kể cả rỗng/sai chính tả)"| F["default: sendHtmlEmail(to, subject, htmlContent)<br/>đọc thẳng từ payload"]
    F --> F1["P24: subject/htmlContent rỗng<br/>→ mail rỗng vẫn được gửi và markSent"]
    E --> G{"EmailService/HttpMailSender"}
    G -->|"ném exception"| G1["P16 (§5): revert PENDING, không ACK"]
    G -->|"ok"| G2["§5 markSent"]
```

### 6.4 Bảng nhánh lỗi

| Nhánh | Kịch bản | Hậu quả | Ai xử lý | Kết cục |
|---|---|---|---|---|
| **P23** | `eventType` gửi vào không có handler nào đăng ký (thêm loại event mới mà quên viết handler, hoặc đặt sai tên) | `getByEventType` ném `IllegalStateException` trước khi có bất kỳ lệnh gọi Brevo nào | §5 — exception rơi vào `catch` của `processRecord`, row revert `PENDING`, message không ACK (P16). Redis giao lại; sau `maxRetries` lần, message vào DLQ và row `FAILED` | Điểm dừng 3. Lỗi cấu hình nhưng không bị im lặng lờ đi |
| **P24** | `templateName` không khớp bốn nhánh có tên: sai chính tả, đổi tên template, hoặc payload test thiếu `subject`/`htmlContent` | Rơi vào `default` và gọi `sendHtmlEmail` với `subject`/`htmlContent` lấy từ payload. `JsonNode.path()` trả `MissingNode` và `asText()` trả chuỗi rỗng, **không ném exception**. Kết quả: một mail rỗng (không tiêu đề, không nội dung) vẫn được gửi, và row được `markSent` | **Chưa có thành phần nào xử lý.** Không có validate nào cho `templateName` hay cho các field bắt buộc; kết quả được coi là thành công | Điểm dừng 1, nhưng với nội dung sai — lỗi chỉ phát hiện được khi có người mở mail |
| **P25** | Hai handler cùng khai báo một `eventType` | `byEventType.put(type, h)` trong constructor ghi đè theo thứ tự bean do Spring cung cấp; không có kiểm tra trùng và không có log | **Chưa có thành phần nào phát hiện.** Handler thắng phụ thuộc thứ tự bean | Không xác định; một trong hai handler trở thành code chết |

Ba vấn đề này đều thuộc nhóm "lỗi cấu hình không tự báo": P23 là lỗi duy nhất có tín hiệu rõ (exception rồi DLQ), P24 và P25 đều im lặng.

### 6.5 Code và giải thích

#### 6.5.1 Hợp đồng — `EventHandler`

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/common/outbox/handler/EventHandler.java (26 dòng)
package com.example.boilerplate.common.outbox.handler;

import java.util.Set;

/**
 * Hợp đồng cho các handler xử lí payload của outbox event
 *
 * EventStreamConsumer dựa vào eventType để tìm kiếm handler phù hợp
 * trong EventHandlerRegistry, sau đó gọi handle() để thực thi logic
 */
public interface EventHandler {

    /**
     * Các event type mà handler này nhận.
     * EventHandlerRegistry sẽ dùng kết quả của method này để xây dựng
     * routing table (eventType -> handler) vào lúc khởi tạo bean
     *
     * @return tập eventType (ví dụ: {"EMAIL_OTP", "EMAIL_WELCOME"})
     */
    Set<String> supportedTypes();

    /**
     * Xử lí payload JSON của event
     */
    void handle(String payloadJson) throws Exception;
}
```

**Giải thích khối `EventHandler`.** Hợp đồng chỉ có hai method, và không tầng nào phụ thuộc vào class cụ thể của handler. `supportedTypes()` trả về `Set<String>` chứ không phải một `String`, nên một handler có thể nhận nhiều `eventType` cùng lúc. Vì routing table được dựng từ chính các bean (§6.5.2), không có danh sách đăng ký viết tay — và cũng không có chỗ nào kiểm tra tính duy nhất của `eventType` (P25) hay tính đầy đủ của nó (P23). `handle` khai báo `throws Exception`: mọi lỗi của handler đi thẳng lên consumer (§5), nơi nhánh `catch` biến nó thành `revertToPendingWithError` + không ACK.

#### 6.5.2 Tầng giữa — `EventHandlerRegistry`

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/common/outbox/handler/EventHandlerRegistry.java (46 dòng)
package com.example.boilerplate.common.outbox.handler;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Registry ánh xạ eventType -> EventHandler
 *
 * Được xây dựng tự động từ tất cả các bean EventHandler trong Spring Context.
 * Mỗi handler khai báo tập eventType mình xử lí qua supportedTypes().
 *
 * Consumer dùng registry này để dispatch payload tới handler đúng loại.
 * Nếu không tìm thấy handler cho eventType -> throw Exception -> consumer
 * không ACK -> entry sẽ bị reclaimer đưa vào DLQ (không bị mất message)
 */
@Component
public class EventHandlerRegistry {

    private final Map<String, EventHandler> byEventType = new ConcurrentHashMap<>();

    /**
     * Constructor injection: Spring cung cấp tất cả bean EventHandler.
     * Registry tự đăng kí từng handler với các eventType nó hỗ trợ.
     */
    public EventHandlerRegistry(List<EventHandler> allHandlers) {
        allHandlers.forEach(h -> h.supportedTypes()
                .forEach(type -> byEventType.put(type, h)));
    }

    /**
     * Lấy handler theo eventType.
     *
     * @throws IllegalStateException nếu không tìm thấy handler — đây là lỗi
     *         cấu hình, cần được surface để entry vào DLQ thay vì bị bỏ qua.
     */
    public EventHandler getByEventType(String eventType) {
        EventHandler eventHandler = byEventType.get(eventType);
        if (eventHandler == null) {
            throw new IllegalStateException("No handler for event type " + eventType);
        }
        return eventHandler;
    }
}
```

**Giải thích khối `EventHandlerRegistry` — registry dựng map trong constructor (dòng 28–31).** Event được gom từ Spring, không có danh sách đăng ký viết tay, nên thêm handler mới chỉ cần thêm bean. Đánh đổi là hai tính chất không được kiểm tra: trùng `eventType` (P25) và `eventType` bị gõ sai ở phía ghi row (P23 — bút toán sẽ lộ ra ở DLQ, không phải ở lúc khởi động).

**Giải thích — `throw new IllegalStateException` (dòng 41–43).** Ném exception là lựa chọn có chủ ý, ghi rõ trong javadoc: nếu registry trả `null` hoặc bỏ qua im lặng, event sẽ bị ACK và biến mất. Với cách này, lỗi cấu hình biến thành một chuỗi có thể quan sát: exception → log `error` của §5 → row `FAILED` → DLQ.

#### 6.5.3 Handler duy nhất hiện có — `EmailHandler`

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/common/outbox/handler/EmailHandler.java (102 dòng)
package com.example.boilerplate.common.outbox.handler;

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

            default:
                // EMAIL_GENERIC – không có template định sẵn, lấy subject và html content từ payload
                emailService.sendHtmlEmail(
                        to,
                        root.path("subject").asText(),
                        root.path("htmlContent").asText(),
                        idempotencyKey);
                break;
        }
    }
}
```

**Giải thích khối `EmailHandler` — `root.path(...).asText()` (dòng 52–56).** `path()` không bao giờ ném exception kể cả khi field không tồn tại; nó trả `MissingNode`, và `asText()` trên node đó trả chuỗi rỗng. Với bốn template có tên, chuỗi rỗng đi vào biến Thymeleaf và mail vẫn gửi được (chỉ thiếu dữ liệu). Với nhánh `default`, chuỗi rỗng trở thành `subject` và `htmlContent` của mail — đó là **P24**.

**Giải thích — `asText(null)` cho `idempotencyKey` (dòng 56).** Điểm khác biệt duy nhất so với các field còn lại: tham số mặc định là `null` chứ không phải chuỗi rỗng. Nếu dùng `asText()` (mặc định chuỗi rỗng), `HttpMailSender` sẽ thấy key không `null` và gửi lên Brevo một `Idempotency-Key` rỗng; khi đó mọi mail đều mang cùng một key và Brevo coi các mail sau là trùng. Marker `// ← 1 dòng duy nhất` trong code chính là chỗ này.

**Giải thích — hai tầng chọn lựa khác nhau giữa §6.5.2 và §6.5.3.** Tầng thứ nhất chọn **ai xử lý** (theo `eventType`, có kiểm tra và báo lỗi rõ). Tầng thứ hai chọn **gửi cái gì** (theo `templateName`, không kiểm tra và im lặng khi không khớp). Đây là lý do P23 và P24 có hành vi trái ngược nhau hoàn toàn dù cùng là "giá trị không nhận diện được".

### 6.6 Bàn giao vấn đề sang mục sau

**Vấn đề mục này sinh ra (bàn giao):**

- **P23** → bàn giao §5 (đường revert → DLQ) rồi §11.4.
- **P24** và **P25** không bàn giao cho thành phần nào.

---

## 7. Gửi mail qua Brevo (`EmailService`, `MailSender`, `HttpMailSender`)

### 7.1 Vấn đề tiếp nhận

Từ §6: đã xác định được nội dung và người nhận. Việc còn lại là một HTTP request tới `POST /v3/smtp/email` của Brevo. Ba đặc điểm của bước này định hình thiết kế:

- Brevo là hệ thống **bên ngoài**: nó có thể chậm, trả 429 khi vượt hạn mức, hoặc lỗi tạm thời 5xx. Cần tự thử lại trong một giới hạn, nhưng không được để tầng tự thử lại chồng lên tầng giao lại của Redis (§5, §8) — hai tầng retry chồng nhau sẽ nhân số lần gửi.
- Mọi lần giao lại từ §5 và §8 đều gọi lại đúng method này cho cùng một event. Bước này phải tự bảo đảm không tạo mail thứ hai: nhiệm vụ đó thuộc `Idempotency-Key` do §1 sinh ra.
- Thời gian chờ của mỗi lần thử phải nằm dưới ngưỡng `staleProcessingMinutes` của §8, nếu không worker đang gửi sẽ bị §8 coi là đã chết.

### 7.2 Luồng xử lý

1. `EmailService` nhận tham số nội dung, dựng `Context` của Thymeleaf, render template (`email/otp`, `email/welcome`, `email/application-accepted`, `email/application-rejected` — bốn file trong `src/main/resources/templates/email/`) rồi gọi `mailSender.sendHtmlEmail(to, subject, content, idempotencyKey)`.
2. `HttpMailSender` ghép body JSON: `sender`, `to`, `subject`, `htmlContent`; nếu `idempotencyKey != null` thì thêm `headers: {"Idempotency-Key": key}` **trong body** (không phải HTTP header).
3. Vòng lặp `while (true)` gửi request, đếm `attempts`:
   - Thành công → ghi log và `return`.
   - HTTP 400 với body chứa `duplicate_parameter` → coi như thành công → `return`.
   - HTTP 429 hoặc 5xx và còn lượt (`attempts < maxRetries`) → chờ rồi thử lại.
   - Mọi trường hợp khác (4xx không phải 429, hoặc hết lượt) → ném `RuntimeException`.
4. Exception ném ra được xử lý bởi `processRecord` ở §5: `revertToPendingWithError`, không ACK.

### 7.3 Sơ đồ nhánh

```mermaid
flowchart TD
    A["§6 EmailHandler"] --> B["EmailService: render Thymeleaf<br/>rồi gọi MailSender"]
    B --> C["HttpMailSender.sendHtmlEmail<br/>POST /v3/smtp/email"]
    C --> D{"kết quả HTTP"}
    D -->|"2xx"| D1["thành công → §5 markSent"]
    D -->|"400 duplicate_parameter"| D2["P27: key đã dùng → coi là THÀNH CÔNG"]
    D2 --> D1
    D -->|"429 / 5xx, còn lượt"| E["P26: chờ rồi thử lại<br/>backoff 500ms→1s→2s hoặc x-sib-ratelimit-reset, cap 30s"]
    E --> C
    D -->|"429 / 5xx, hết lượt"| F["P26: ném RuntimeException"]
    D -->|"4xx khác (401 IP allowlist, 402 quota)"| G["P28: ném ngay, không thử lại"]
    F --> H["§5 catch → revertToPendingWithError<br/>không ACK"]
    G --> H
    H --> H1["§8 giao lại → hết lượt → DLQ + FAILED<br/>→ §11.4 người vận hành"]
```

### 7.4 Bảng nhánh lỗi

| Nhánh | Kịch bản | Hậu quả | Ai xử lý | Kết cục |
|---|---|---|---|---|
| **P26** | Brevo trả 429 (vượt hạn mức) hoặc 5xx (lỗi tạm thời phía Brevo) | Lần thử đầu không thành công. Nếu vẫn còn lượt, `HttpMailSender` tự chờ và thử lại trong cùng lời gọi; nếu hết lượt, nó ném exception | §7 — vòng lặp `while (true)` với `maxRetries = 3` (`MailHttpProperties`). Thời gian chờ: giá trị `x-sib-ratelimit-reset` nếu có, ngược lại backoff 500 ms → 1 s → 2 s, và luôn bị chặn trên 30 giây | Nếu thành công trong 3 lượt: điểm dừng 1. Nếu hết lượt: bàn giao §5 (P16) rồi §8 |
| **P27** | Gửi lại một event có cùng `Idempotency-Key` trong vòng TTL 30 phút của Brevo | Brevo không gửi mail thứ hai mà trả HTTP 400 với `duplicate_parameter` | §7 — nhánh kiểm tra chuỗi response body: coi đây là **thành công** và `return`, vì mail đã được gửi ở lần trước | Điểm dừng 2. Nếu nhánh này bị xử lý như lỗi (coi là thất bại), một mail đã gửi sẽ bị đánh dấu `FAILED` — sai ngược |
| **P28** | 4xx không thể sửa bằng cách thử lại: 401 do IP chưa nằm trong danh sách cho phép của Brevo, 402 hết quota | Không thử lại lần nào; ném `RuntimeException` ngay ở lần gọi đầu | §7 quyết định ném (`retryable = false`), §5 nhận exception → revert `PENDING`, không ACK → §8 giao lại tối đa `maxRetries` lần → DLQ + row `FAILED` | Điểm dừng 3. Với 401 do allowlist, hành động đúng là thêm IP vào Brevo hoặc tắt allowlist (ghi trong §11.4) rồi đưa row về `PENDING` |
| — | Lỗi mạng (connection refused, timeout TLS) | `RestClient` ném exception không phải `RestClientResponseException`, nên rơi ra khỏi vòng `catch` và không được thử lại trong `HttpMailSender` | §5 — cùng đường revert `PENDING` như P16 | Bàn giao §8 |
| **P29** | Nghiệp vụ gọi thẳng `EmailService.sendOtpEmail(to, username, otp)` (bản không có `idempotencyKey`) từ `AuthServiceImplement` hoặc `ApplicationService` | Mail được gửi **ngay trong request**, không đi qua outbox, không có `Idempotency-Key`, không có retry, không có trạng thái trong DB | **Chưa có thành phần nào xử lý.** Đây là hai đường gửi còn tồn tại song song; javadoc của `EmailService` (dòng 23) ghi rõ các overload không key được giữ lại cho caller gọi trực tiếp | Nếu request thất bại sau khi gửi, không ai biết đã gửi hay chưa; không có điểm dừng nào trong hệ thống outbox |

### 7.5 Code và giải thích

#### 7.5.1 Tầng cao — `EmailService`

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/infrastructure/mail/EmailService.java (105 dòng)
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
    // API request, không có key. null = HttpMailSender không thêm header Idempotency-Key.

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
```

**Giải thích khối `EmailService`.** Class này là tầng ghép cặp "template + người nhận": nó render Thymeleaf rồi gọi cổng `MailSender`. Ba điểm cần đọc:

- Cả bốn method nghiệp vụ đều tồn tại ở **hai overload**, khác nhau duy nhất ở tham số `idempotencyKey`. Overload cũ (`sendOtpEmail(to, username, otp)`) truyền `null` xuống, tức mail phát ra ngoài đường outbox không có `Idempotency-Key` — nhánh này là **P29**; overload mới nhận key từ payload do `EmailHandler` (§6) đọc ra.
- **Không có `try/catch`** ở bất kỳ method nào. Mọi exception từ `templateEngine.process` (template sai, biến thiếu) hoặc từ `HttpMailSender` ném thẳng lên handler → consumer §5 → nhánh revert + không ACK → §8 giao lại.
- Bốn template có tên được gọi ở đây (`email/otp`, `email/welcome`, `email/application-accepted`, `email/application-rejected`) đúng bằng bốn nhánh `switch` của `EmailHandler`; nhánh `email/generic` chỉ đi qua `sendHtmlEmail` trực tiếp.

#### 7.5.2 Cổng — `MailSender`

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/infrastructure/mail/MailSender.java (7 dòng)
package com.example.boilerplate.infrastructure.mail;

public interface MailSender {
    void sendHtmlEmail(String to, String subject, String htmlContent);

    void sendHtmlEmail(String to, String subject, String htmlContent, String idempotencyKey);
}
```

**Giải thích khối `MailSender`.** Hợp đồng chỉ có hai method `void`, không có kiểu trả về để báo thành công hay thất bại: cách duy nhất để báo lỗi là **ném exception**, và đó chính là cơ chế mà consumer §5 dựa vào để quyết định revert hay `markSent`. Interface không mang thông tin gì về retry, timeout hay HTTP — toàn bộ chi tiết đó thuộc `HttpMailSender` (§7.5.3), nên thay nhà cung cấp gửi mail không đụng tới `EmailService`.

#### 7.5.3 Tầng thấp — `HttpMailSender`

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/infrastructure/mail/HttpMailSender.java (112 dòng)
package com.example.boilerplate.infrastructure.mail;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import java.util.List;
import java.util.Map;

@Slf4j
@Component
public class HttpMailSender implements MailSender {

    private final MailHttpProperties props;

    /**
     * RestClient build MỘT LẦN duy nhất — tái sử dụng connection pool + TLS session
     * qua các lần gửi. Trước đây build mới từng email → mỗi mail phải TCP connect
     * + TLS handshake lại từ đầu tới api.brevo.com (tốn vài trăm ms/mail).
     * RestClient bên dưới dùng connection pool của JDK HttpClient nên an toàn khi
     * gọi đồng thời từ nhiều worker thread.
     */
    private final RestClient client;

    public HttpMailSender(MailHttpProperties props) {
        this.props = props;
        this.client = RestClient.builder()
                .baseUrl(props.getApiUrl())
                .defaultHeader("api-key", props.getApiKey()) // header xác thực Brevo (không phải Bearer)
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .build();
    }

    @Override
    public void sendHtmlEmail(String to, String subject, String htmlContent) {
        sendHtmlEmail(to, subject, htmlContent, null);   // delegate sang bản mới
    }

    @Override
    public void sendHtmlEmail(String to, String subject, String htmlContent, String idempotencyKey) {
        Map<String, Object> sender = Map.of(
                "name", props.getSenderName(),
                "email", props.getSenderEmail()
        );

        // Map.of cũ là immutable → dùng HashMap để put headers có điều kiện
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("sender", sender);
        body.put("to", List.of(Map.of("email", to)));
        body.put("subject", subject);
        body.put("htmlContent", htmlContent);
        if (idempotencyKey != null) {
            // Key nằm trong BODY headers, KHÔNG phải HTTP header (docs Brevo)
            body.put("headers", Map.of("Idempotency-Key", idempotencyKey));
        }

        int attempts = 0;
        long backoff = props.getRetryBaseMs();
        long startNs = System.nanoTime();

        while (true) {
            attempts++;
            try {
                client.post().body(body).retrieve().toBodilessEntity();

                long elapsedMs = (System.nanoTime() - startNs) / 1_000_000;
                log.info("[BREVO] OK to={} total={}ms (attempt={})", to, elapsedMs, attempts);
                return;
            } catch (RestClientResponseException e) {
                int status = e.getStatusCode().value();

                // Key đã dùng trong TTL 30 phút = mail ĐÃ gửi thành công trước đó
                // → coi như THÀNH CÔNG. Coi là fail = đánh dấu mail đã-gửi thành FAILED (bug ngược).
                if (status == 400 && e.getResponseBodyAsString().contains("duplicate_parameter")) {
                    log.info("[BREVO] Idempotent replay — mail đã gửi trước đó, to={} key={}", to, idempotencyKey);
                    return;
                }

                boolean retryable = status == 429 || status >= 500;

                if (!retryable || attempts >= props.getMaxRetries()) {
                    throw new RuntimeException("Brevo send failed (HTTP " + status + ") to: " + to, e);
                }

                long wait;
                String resetHeader = e.getResponseHeaders().getFirst("x-sib-ratelimit-reset");
                try {
                    wait = resetHeader != null ? Long.parseLong(resetHeader) * 1000L : backoff;
                } catch (NumberFormatException nfe) {
                    // header rác/không parse được → dùng backoff thường thay vì crash oan mail
                    wait = backoff;
                }
                // Cap 30s: ngủ lâu hơn staleProcessingMinutes (2 phút) là vào cửa sổ
                // bị requeue sau lưng — mail gửi xong sớm hơn thì hết race từ gốc.
                wait = Math.min(wait, 30_000);
                log.warn("Brevo HTTP {} — retry {}/{} sau {}ms, to={}", status, attempts,
                        props.getMaxRetries(), wait, to);
                sleep(wait);
                backoff *= 2;
            }
        }
    }

    private void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while retrying Brevo send", ie);
        }
    }
}
```

**Giải thích khối `HttpMailSender` — `RestClient` dựng một lần trong constructor (dòng 27–33).** `RestClient` giữ connection pool của `HttpClient` bên dưới, nên các lần gửi sau tái sử dụng kết nối và phiên TLS thay vì bắt tay lại từ đầu cho từng mail. Đối tượng này được chia sẻ cho mọi worker thread; `RestClient` an toàn khi dùng đồng thời.

**Giải thích — xác thực bằng `api-key` (dòng 31).** Brevo dùng HTTP header `api-key`, không phải `Authorization: Bearer`. Header được đặt làm mặc định trên client nên mọi request đều có.

**Giải thích — `Idempotency-Key` nằm trong body (dòng 55–57).** Theo tài liệu Brevo, key phải nằm trong object `headers` của body JSON; đặt ở HTTP header thì Brevo bỏ qua. Điều kiện `idempotencyKey != null` là điểm nối với §6: nhánh gọi trực tiếp (không qua outbox) truyền `null` và do đó không có key nào được gửi (P29).

**Giải thích — `while (true)` với biến `attempts` (dòng 59–63).** Vòng lặp không có điều kiện dừng riêng; mọi đường thoát đều là `return` (thành công hoặc replay) hay `throw` (hết lượt). `attempts < props.getMaxRetries()` với `maxRetries = 3` cho tối đa 3 lần gọi trong một lần được giao xử lý.

**Giải thích — nhánh `duplicate_parameter` (dòng 76–79).** Đây là xử lý P27. Kiểm tra dựa trên nội dung response body, không phải mã lỗi: cùng HTTP 400 còn có thể là lỗi tham số khác, nên chỉ khi body chứa chuỗi `duplicate_parameter` mới được coi là replay thành công.

**Giải thích — `retryable = status == 429 || status >= 500` (dòng 81).** Quyết định này phân loại lỗi Brevo thành hai nhóm: tạm thời (thử lại) và vĩnh viễn trong ngữ cảnh cấu hình (không thử lại). Nhóm thứ hai đi vào đường DLQ của outbox, nơi có người xem xét (P28).

**Giải thích — thời gian chờ và trần 30 giây (dòng 87–99).** Hai nguồn giá trị: header `x-sib-ratelimit-reset` (đơn vị giây, được nhân 1000) khi Brevo cho biết thời điểm hạn mức được đặt lại, hoặc backoff nhân đôi từ `retryBaseMs`. `NumberFormatException` khi header không phải số được bắt và thay bằng backoff. Trần `Math.min(wait, 30_000)` là ràng buộc trực tiếp với §8: `staleProcessingMinutes` mặc định là 2 phút, nên thời gian ngủ ngắn hơn trần này giữ cho `updated_at` của row còn mới trong mắt §8.

**Giải thích — `throw new RuntimeException("Interrupted while retrying…")` (dòng 106–111).** Sau khi khôi phục cờ interrupt, exception được ném tiếp thay vì `return`; nếu không, một lần shutdown có thể khiến event được ACK như đã gửi trong khi request Brevo bị huỷ giữa chừng.

#### 7.5.4 Cấu hình của tầng gửi — `MailHttpProperties`

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/infrastructure/mail/MailHttpProperties.java (15 dòng)
package com.example.boilerplate.infrastructure.mail;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "mail.http")
public class MailHttpProperties {
    private String apiUrl;              // https://api.brevo.com/v3/smtp/email
    private String apiKey;              // BREVO_API_KEY từ .env
    private String senderEmail;         // địa chỉ người gửi (đã verify trên Brevo)
    private String senderName;          // tên hiển thị
    private int maxRetries = 3;         // số lần retry 429/5xx
    private long retryBaseMs = 500;     // backoff: 500ms -> 1s -> 2s
}
```

**Giải thích khối `MailHttpProperties`.** `@ConfigurationProperties(prefix = "mail.http")` gắn class với khối `mail.http` của `application.yml`. Bốn field đầu (`apiUrl`, `apiKey`, `senderEmail`, `senderName`) **không có giá trị mặc định** — chúng phải đến từ cấu hình, `apiKey` lấy từ biến môi trường `BREVO_API_KEY`; thiếu chúng thì `HttpMailSender` gửi request sai đích hoặc bị 401 (P28). Hai field cuối có mặc định trong class (`maxRetries = 3`, `retryBaseMs = 500`) và `application.yml` **không** đặt lại (§11.1), nên vòng lặp retry của `HttpMailSender` chạy tối đa 3 lần cho mỗi lần được giao xử lý — đây là con số độc lập với `max_retries = 5` của bảng outbox (một bên đếm lần gọi HTTP trong cùng lượt, một bên đếm số lượt Redis giao lại).

### 7.6 Bàn giao vấn đề sang mục sau

**Vấn đề mục này sinh ra (bàn giao):**

- **P26** khi hết lượt, **P28** trong mọi trường hợp → bàn giao §5 (P16) rồi §8.
- **P27** và **P29** không bàn giao cho thành phần nào.

---

## 8. Phục hồi message chưa ACK (`PendingReclaimer`)

### 8.1 Vấn đề tiếp nhận

Mục này nhận ba vấn đề từ phía trước:

- **P14** (§4) — worker hoặc tiến trình chết giữa chừng khi row đang `PROCESSING`. Không ai còn sống để gọi `markSent` cho row đó.
- **P16** (§5) — xử lý thất bại, consumer cố ý không ACK. Message nằm lại trong PEL và không có đường nào tự giao lại cho worker: `XREADGROUP` ở §5 chỉ đọc message **mới** (`">"`), không đọc PEL.
- **P19** (§5) — gửi mail xong và `markSent` xong nhưng tiến trình chết trước khi XACK. Message thừa còn nằm trong PEL.

Nếu không có mục này, P16 và P19 sẽ để message nằm trong PEL vĩnh viễn: row vẫn `PENDING`/`PROCESSING` mà không ai xử lý, mail có thể chưa bao giờ được gửi.

### 8.2 Luồng xử lý

Một lượt `reclaim()`, chu kỳ mặc định 30 giây. Ba nhóm việc theo thứ tự:

1. **Đường DB trước, đường Redis sau.** `requeueStaleProcessing(staleProcessingMinutes)` — đưa mọi row `PROCESSING` có `updated_at` cũ hơn 2 phút về `PENDING`. Row này sau đó được §3 đẩy lại vào stream, nên nếu chỉ có P14 thì bước 1 là đủ và không cần đụng PEL.
2. **Quét PEL.** `ops.pending(streamKey, consumerGroup, Range.unbounded(), 50)` lấy tối đa 50 entry trong PEL (XPENDING không trả body). Với từng entry có `elapsedTimeSinceLastDelivery >= reclaimIdleMs` (60 giây): gọi `ops.claim(...)` (XCLAIM) để chuyển quyền sở hữu message sang consumer `INSTANCE_NAME` của reclaimer, rồi ép kiểu map và gom vào danh sách `claimed`.
3. **Hỏi DB trước khi quyết định.** `findStaleStatus(danh sách outboxId vừa claim, staleProcessingMinutes)` trả về map chỉ chứa những row đứng yên quá 2 phút. Với từng record:
   - Không có trong map (`null`) → không làm gì, **không ACK**.
   - `SENT` hoặc `FAILED` → chỉ ACK để dọn PEL.
   - `QUEUED` hoặc `PROCESSING` → gọi `eventStreamConsumer.onMessage(record)` (§5), vào lại đúng đường claim và gửi mail.

### 8.3 Sơ đồ nhánh

```mermaid
flowchart TD
    A["@Scheduled mỗi 30s"] --> B["requeueStaleProcessing<br/>PROCESSING quá 2 phút → PENDING"]
    B -->|"db lỗi"| B1["exception ném ra, bỏ cả lượt<br/>lượt sau 30s quyết định lại"]
    B --> C["XPENDING Range.unbounded(), 50"]
    C -->|"NOGROUP (app vừa start)"| C1["bỏ qua lượt này"]
    C --> D{"từng entry: idle ≥ 60s?"}
    D -->|"chưa đủ"| D1["bỏ qua (chờ lượt sau)"]
    D -->|"đủ"| E["XCLAIM về consumer INSTANCE_NAME"]
    E --> F["findStaleStatus(ids, 2 phút)"]
    F -->|"db lỗi"| F1["P31: bỏ cả lượt reclaim"]
    F --> G{"status"}
    G -->|"null: worker còn sống"| G1["P30: không làm gì, không ACK<br/>idle đã bị reset về 0"]
    G -->|"SENT / FAILED"| G2["P33: chỉ XACK dọn PEL"]
    G -->|"QUEUED / PROCESSING"| H["eventStreamConsumer.onMessage(record)"]
    H -->|"ok"| H1["§5 markSent + ACK"]
    H -->|"ném exception"| H2["P32: hỏng cả lượt reclaim,<br/>các record cùng lượt bị bỏ dở"]
    H --> H3["§5 processRecord → hết lượt → DLQ"]
```

### 8.4 Bảng nhánh lỗi

| Nhánh | Kịch bản | Hậu quả | Ai xử lý | Kết cục |
|---|---|---|---|---|
| **P30** | XCLAIM đã chuyển quyền message sang reclaimer, nhưng worker còn sống và chỉ đang xử lý chậm (Brevo chậm, GC pause) | Nếu reclaimer gửi lại ngay, cùng một event có thể được gửi hai lần từ hai thread | §8 — sau khi claim vẫn hỏi DB: `findStaleStatus` chỉ trả row có `updated_at` cũ hơn `staleProcessingMinutes`, nên row vừa được worker cập nhật sẽ **không** có trong map → nhánh `status == null` không làm gì | Không can thiệp vào worker đang sống. Hiệu ứng phụ đã biết: XCLAIM đặt lại thời gian idle về 0, nên nếu worker đó thật ra đã chết, message phải chờ thêm một chu kỳ `reclaimIdleMs` (60 giây) mới được xét lại |
| **P31** | DB lỗi khi gọi `findStaleStatus` | Không đủ thông tin để quyết định, và không được đoán | §8 — bắt exception, ghi log `warn`, `return`: bỏ cả lượt reclaim. Các message đã XCLAIM vẫn nằm PEL của reclaimer và được xét ở lượt sau (30 giây) | Trễ tối đa 30 giây, không mất event |
| **P32** | `onMessage` ném exception, hoặc dòng tính `idsOfClaimRecords` không đọc được `outboxId` (entry dummy — P13) | Vòng lặp bị ngắt giữa đường: các record đã XCLAIM trong cùng lượt nhưng chưa tới lượt xử lý vẫn nằm trong PEL của reclaimer, với idle vừa bị reset. Với entry dummy, lỗi lặp lại mỗi ~60 giây và mọi lượt reclaim đều hỏng ở dòng 136 | **Chưa có thành phần nào xử lý.** Không có `try/catch` quanh vòng lặp quyết định, cũng không có kiểm tra sự tồn tại của `outboxId` trước khi parse | Không có điểm dừng: reclaim hỏng lặp lại cho tới khi entry được xoá thủ công |
| **P33** | Tiến trình chết sau `markSent`/`markFailed` nhưng trước XACK (P19) | Row đã ở trạng thái cuối, message thừa còn nằm trong PEL; nếu để lại, mỗi lượt reclaim sẽ claim lại nó mãi | §8 — `findStaleStatus` trả `SENT`/`FAILED` → nhánh chỉ gọi `ops.acknowledge(streamKey, consumerGroup, record.getId())`, không xử lý lại | Điểm dừng 1 (đã gửi) hoặc 3 (đã vào DLQ), không sinh mail trùng |
| **P34** | PEL có nhiều hơn 50 entry | Mỗi lượt chỉ lấy 50 entry đầu theo thứ tự ID; entry nằm sau phải chờ các entry trước được dọn. Ngoài ra lệnh XCLAIM được gọi riêng cho từng entry, nên một lượt đủ 50 entry là 50 round-trip tới Redis | **Chưa có thành phần nào xử lý.** Không có cấu hình cho số entry mỗi lượt, cũng không ưu tiên entry cũ nhất theo thời gian idle | Xử lý chậm dần khi PEL tích tụ, không mất event |
| — | `XPENDING` ném `RedisSystemException` với `NOGROUP` (ứng dụng vừa khởi động, `onAppReady` chưa chạy) | Lỗi này là race lúc khởi động, không phải lỗi dữ liệu | §8 — bắt riêng trường hợp `NOGROUP`, ghi log `debug` và bỏ qua lượt; các lỗi khác được ném tiếp | Lượt sau (30 giây) chạy bình thường |

### 8.5 Code và giải thích

#### 8.5.1 Tầng cao — `PendingReclaimer`

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/common/outbox/reclaimer/PendingReclaimer.java (197 dòng)
package com.example.boilerplate.common.outbox.reclaimer;

import com.example.boilerplate.common.outbox.config.OutboxStreamConfig;
import com.example.boilerplate.common.outbox.config.OutboxStreamProperties;
import com.example.boilerplate.common.outbox.consumer.EventStreamConsumer;
import com.example.boilerplate.common.outbox.service.OutboxService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Component
@RequiredArgsConstructor
@Slf4j
public class PendingReclaimer {

    /**
     * Tên consumer Redis của reclaimer — dùng chung định danh instance (xem
     * OutboxStreamConfig.INSTANCE_NAME). XCLAIM tự tạo consumer này nếu chưa
     * tồn tại; tách khỏi workerName (-wN) để PEL của reclaimer dễ truy vết.
     */
    private static final String RECLAIMER_CONSUMER_NAME = OutboxStreamConfig.INSTANCE_NAME;
    private final StringRedisTemplate stringRedisTemplate;
    private final OutboxStreamProperties outboxStreamProperties;
    private final EventStreamConsumer eventStreamConsumer;
    private final OutboxService outboxService;

    // Chạy nền mỗi 30 giây
    @Scheduled(fixedDelayString = "${app.outbox.reclaim-interval-ms:30000}")
    public void reclaim() {
        // Lưới cứu: row PROCESSING bị worker chết bỏ rơi (crash/kill -9 giữa chừng)
        // → PENDING, để polling scheduler đẩy lại stream. Phải chạy TRƯỚC quét PEL:
        // row vừa về PENDING thì đường claim bình thường xử lý được, không cần
        // đụng guard của claimProcessing. Nếu DB lỗi → exception ném ra, cả lượt
        // reclaim bỏ — fail-safe, lượt sau (30s) quyết định đúng.
        int requeued = outboxService.requeueStaleProcessing(
                outboxStreamProperties.staleProcessingMinutes());
        if (requeued > 0) {
            log.warn("[RECLAIM] Requeue {} row PROCESSING stale → PENDING (worker chết)", requeued);
        }

        var ops = stringRedisTemplate.opsForStream();
        String streamKey = outboxStreamProperties.streamKey();
        String consumerGroup = outboxStreamProperties.consumerGroup();

        // Lấy tối đa 50 message đang nằm trong PEL (không giới hạn khoảng ID).
        // Spring API không hỗ trợ lọc theo idle trực tiếp — lấy toàn bộ rồi lọc
        // ở vòng lặp bên dưới theo reclaimIdleMs (mặc định 60 giây).
        PendingMessages pendings;
        try {
            pendings = ops.pending(
                    // tên Redis Stream mà ta muốn kiểm tra.
                    streamKey,
                    // Consumer Group cần kiểm tra Pending.
                    consumerGroup,
                    // phạm vi ID của message cần lấy: Không giới hạn khoảng ID.
                    // lấy Pending Entry từ đầu đến cuối, thay vì: Range.closed("1000-0", "2000-0")
                    Range.unbounded(),
                    50                  // số lượng Pending Entry tối đa muốn lấy.
            );
        } catch (RedisSystemException ex) {
            // NOGROUP: consumer group chưa được tạo (app vừa start, onAppReady chưa chạy).
            // Đây là race lúc startup — bỏ qua, lần chạy sau (30s) group đã có.
            if (ex.getCause() instanceof io.lettuce.core.RedisCommandExecutionException
                    && ex.getCause().getMessage() != null
                    && ex.getCause().getMessage().contains("NOGROUP")) {
                log.debug("Consumer group chưa tồn tại, bỏ qua lượt reclaim này");
                return;
            }
            throw ex;
        }

        if (pendings == null) {
            return;
        }

        // Các record vừa XCLAIM thành công (đã ép Map<Object,Object> → Map<String,String>).
        // Phải claim TRƯỚC rồi mới đọc payload: XPENDING chỉ trả metadata
        // (ID, consumer, idle time, delivery count) chứ không trả body,
        // nên muốn đọc outboxId thì bắt buộc phải claim (hoặc XRANGE) trước.
        List<MapRecord<String, String, String>> claimed = new ArrayList<>();

        for(PendingMessage pendingMessage : pendings) {

            // nếu PendingMessage chưa chờ đủ lâu để reclaim thì bỏ qua
            if (pendingMessage.getElapsedTimeSinceLastDelivery().toMillis() < outboxStreamProperties.reclaimIdleMs()) {
                continue; // chưa đủ thời gian chờ
            }

            // XCLAIM: giành quyền sở hữu message pending này về PEL của
            // RECLAIMER_CONSUMER_NAME (Redis tự tạo consumer nếu chưa tồn tại —
            // không cần đăng kí trước). min-idle-time là điều kiện để claim:
            // message phải idle quá reclaimIdleMs thì Redis mới cho chuyển quyền.
            // Sau lệnh này message thuộc reclaimer — thread @Scheduled bên dưới
            // xử lý + XACK luôn, workerName (-wN) không bao giờ đụng lại nó vì
            // XREADGROUP chỉ đọc message mới (" > "), không đọc PEL.
            List<MapRecord<String, Object, Object>> reclaimed = ops.claim(
                    streamKey, consumerGroup, RECLAIMER_CONSUMER_NAME,
                    Duration.ofMillis(outboxStreamProperties.reclaimIdleMs()),
                    pendingMessage.getId());

            if (reclaimed.isEmpty()) {
                continue;
            }

            // Ép kiểu của record về string và thêm vào danh sách claimed
            claimed.add(reclaimed.getFirst()
                    .mapEntries(entry -> Map.entry(
                            String.valueOf(entry.getKey()),
                            String.valueOf(entry.getValue())))
                    .withId(reclaimed.getFirst().getId()));
        }

        if (claimed.isEmpty()) {
            return;
        }

        // Tập outboxId của các record vừa claim, dùng để tra DB.
        // XCLAIM chỉ cho biết message đã idle quá lâu trong Redis, nhưng KHÔNG
        // chắc worker đã chết: worker có thể chỉ đang xử lý chậm (SMTP chậm,
        // GC pause...) trong khi DB vẫn được cập nhật. Nên bước tiếp theo phải
        // hỏi DB (findStaleStatus) xem row này có thật sự đứng yên (QUEUED/
        // PROCESSING) quá staleProcessingMinutes hay không rồi mới quyết định:
        // xử lý lại / bỏ qua / chỉ ACK dọn PEL.
        List<Long> idsOfClaimRecords = claimed.stream()
                .map(r -> Long.parseLong(r.getValue().get("outboxId")))
                .toList();

        // Map<OutboxId, Status>
        Map<Long, String> abandonedRowStatus;

        try {
            // Truy DB: trong các outboxId vừa claim, chỉ trả về row thật sự
            // đứng yên quá staleProcessingMinutes (updatedAt cũ) -> Map<id, status>.
            // Id KHÔNG có trong Map = row vừa được cập nhật gần đây → worker còn
            // sống, chỉ xử lý chậm → bỏ qua (nhánh status == null bên dưới).
            // Xử lý theo status:
            // - QUEUED: row chưa từng được cầm (entry stream có thể đã bị trim
            //   MAXLEN hoặc đẩy thất bại âm thầm) → xử lý lại từ đầu.
            // - PROCESSING: worker cầm row đã chết thật (crash/kill -9 giữa chừng)
            //   → không ai sẽ markSent nữa → xử lý lại (processRecord tự check
            //   deliveryCount → DLQ nếu hết lượt).
            // - SENT/FAILED: crash giữa markSent/markFailed và XACK → message
            //   thừa nằm lại PEL → chỉ cần ACK dọn dẹp, KHÔNG xử lý lại.
            abandonedRowStatus = outboxService.findStaleStatus(idsOfClaimRecords,
                    outboxStreamProperties.staleProcessingMinutes());
        } catch (Exception ex) {
            // DB lỗi -> hủy, chờ reclaim ở lượt sau
            log.warn("DB lỗi, bỏ qua lượt reclaim: {}", ex.getMessage());
            return;
        }

        // lặp qua danh sách từng Record cần được XCLAIM
        for (MapRecord<String, String, String > record : claimed) {
            long outboxId = Long.parseLong(record.getValue().get("outboxId"));
            String status = abandonedRowStatus.get(outboxId);

            if (status == null) {
                // DB cập nhật gần đây → khả năng cao worker đang xử lý chậm.
                // (Cả row PROCESSING vừa được requeueStaleProcessing về PENDING
                // cũng rơi vào đây — row đã được nhặt bởi polling, message PEL
                // này sẽ được ACK dọn ở lượt reclaim sau khi row kịp SENT.)
                // Không đụng gì: nếu worker sống, nó tự markSent + XACK khi xong
                // (XACK chỉ cần id, không cần đúng consumer). Nếu thật ra worker
                // đã chết: idle tăng lại sau lần claim này (bị reset về 0) →
                // lượt reclaim sau claim lần nữa, lúc đó DB stale → xử lý/ACK.
                // ACK luôn thì worker chết sau đó là mất event (đã rời PEL).
                log.debug("Outbox={} idle quá hạn nhưng DB cập nhật gần đây — worker sống, bỏ qua",
                        outboxId);
            }

            // Nếu các event đã được xử lí hoặc fail mà vẫn còn nằm ở PEL
            // -> sau khi xử lí, lưu db nhưng ko kịp ack message -> ack ở đây lại
            else if (status.equals("SENT") || status.equals("FAILED")) {
                ops.acknowledge(streamKey, consumerGroup, record.getId());
                log.info("Outbox={} đã {} trước đó — ACK dọn PEL", outboxId, status);
            } else {
                // Worker chết thật (QUEUED/PROCESSING đứng yên quá lâu) → xử lý lại.
                // onMessage: claimProcessing thành công (worker chết không cầm row);
                // bên trong processRecord tự check deliveryCount → DLQ nếu hết lượt.
                eventStreamConsumer.onMessage(record);
                log.info("Reclaimed outbox {} (status {})", outboxId, status);
            }
        }
    }
}
```

**Giải thích khối `PendingReclaimer` — thứ tự bắt buộc: `requeueStaleProcessing` trước khi quét PEL (dòng 47).** Bước này tạo ra hai kết quả:

- Nếu vấn đề chỉ là P14 (worker chết khi row đang `PROCESSING`), row được đưa về `PENDING` và §3 đẩy lại vào stream; message cũ trong PEL sau đó được dọn bằng nhánh `status == null` ở lượt sau.
- Nếu row quay về `PENDING` nhưng vẫn còn trong danh sách `claimed` của lượt này, `findStaleStatus` sẽ không trả nó về (vì lệnh `UPDATE` vừa chạm `updated_at`), nên rơi vào nhánh `status == null` — không bị xử lý hai lần trong cùng một lượt.

**Giải thích — `Range.unbounded()` và `50` (dòng 62–70).** XPENDING chỉ trả metadata; để đọc được `outboxId` thì phải XCLAIM trước. Vì vậy lượt này lấy tối đa 50 entry rồi mới biết nội dung. Điều đó dẫn tới P34: nếu PEL lớn hơn 50, các entry sau phải chờ lượt sau. Bộ lọc `reclaimIdleMs` được áp ở vòng lặp dòng 97–99 chứ không phải ở câu XPENDING, vì Spring Data Redis không hỗ trợ lọc theo idle trực tiếp.

**Giải thích — `ops.claim(...)` (dòng 108–111).** Tham số thứ ba là `RECLAIMER_CONSUMER_NAME = OutboxStreamConfig.INSTANCE_NAME` (§4), tách khỏi tên worker (`-wN`) để PEL của reclaimer dễ truy vết. Redis tự tạo consumer này nếu chưa tồn tại. `min-idle-time` trong lệnh XCLAIM là điều kiện thứ hai (ngoài bộ lọc phía Java): message phải idle đủ lâu mới được chuyển quyền. Hiệu ứng phụ quan trọng là XCLAIM **đặt lại** thời gian idle của message về 0 — đây là lý do nhánh `status == null` không thể "thử lại ngay ở lượt sau" mà phải chờ hết một chu kỳ `reclaimIdleMs` (P30).

**Giải thích — `findStaleStatus` chỉ trả row đứng yên quá `staleProcessingMinutes`.** Đây là toàn bộ cơ chế xử lý P30: XCLAIM chỉ chứng minh message **idle lâu trong Redis**, không chứng minh worker đã chết. Quyết định cuối cùng dựa vào DB, qua `updated_at` — cột được mọi `UPDATE` của module chạm tới. Hai ngưỡng thời gian khác nhau có lý do riêng: `reclaimIdleMs` (60 giây) là ngưỡng **phía Redis** để claim cho được; `staleProcessingMinutes` (2 phút) là ngưỡng **phía DB** để kết luận. Claim trước, kết luận sau.

**Giải thích — nhánh `status == null` không ACK (dòng 169–183).** Lựa chọn này được ghi rõ trong comment: nếu ACK ngay, một worker đang sống nhưng chậm sẽ mất message khỏi PEL, và khi worker đó chết giữa chừng thì không còn bản sao nào để phục hồi. Giá phải trả là một chu kỳ chờ thêm mỗi lần claim nhầm.

**Giải thích — `catch (Exception ex)` quanh `findStaleStatus` (dòng 155–162).** DB lỗi thì không đủ thông tin để quyết định; chọn không làm gì (P31) thay vì đoán theo dữ liệu Redis.

**Giải thích — `onMessage` (dòng 192).** Reclaimer không tự gửi mail: nó giao lại cho `EventStreamConsumer.onMessage` (§5), nơi có đủ logic `claimProcessing` → `processRecord` → `markSent`/`revert`/DLQ. Nhờ vậy P16 và P17 chỉ tồn tại ở một chỗ duy nhất trong codebase.

**Giải thích — vòng lặp quyết định không có `try/catch` (dòng 165–196).** Đây là P32: một exception từ `onMessage` hoặc từ dòng tính `idsOfClaimRecords` (dòng 136) làm hỏng cả lượt reclaim, kể cả các record đã XCLAIM xong trong cùng lượt.

#### 8.5.2 Tầng giữa — hai method `OutboxService` mà reclaimer gọi

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/common/outbox/service/OutboxService.java — hai method (trích; dòng 158–166, 186–206)
    /**
     * Lưới cứu: row PROCESSING bị worker chết bỏ rơi (crash/kill -9 giữa chừng)
     * → PENDING, để các đường cứu bình thường (polling scheduler, claimProcessing)
     * retry lại. Guard updated_at + status nằm trong query — worker sống không bị cướp việc.
     */
    @Transactional
    public int requeueStaleProcessing(int minutes) {
        return outboxRepository.requeueStaleProcessing(minutes);
    }

    /**
     * Query DB cho danh sách id vừa XCLAIM: row nào đang bỏ hoang
     * (updated_at cũ hơn staleMinutes phút mà chưa xong).
     * Map trả về CHỈ chứa row bỏ hoang — id vắng mặt = worker sống đang giữ
     * (vừa kịp đổi status, nên updated_at còn mới) hoặc row không tồn tại.
     */
    @Transactional(readOnly = true)
    public Map<Long, String> findStaleStatus(List<Long> ids, int staleMinutes) {
        if (ids.isEmpty()) return Map.of();

        Map<Long, String> result = new HashMap<>();

        List<Object[]> queryResult = outboxRepository.findStaleStatusByIds(ids, staleMinutes);

        for (Object[] row : queryResult) {
            // Postgres bigint trả về BigInteger — phải qua Number, cast thẳng (Long) sẽ crash
            result.put(((Number) row[0]).longValue(), (String) row[1]);
        }

        return result;
    }
```

**Giải thích khối hai method `OutboxService`.** `requeueStaleProcessing` là vỏ mỏng quanh repository, nhưng `@Transactional` là bắt buộc: reclaimer gọi nó từ thread `@Scheduled`, không có transaction nào đang mở, và câu lệnh là `@Modifying UPDATE`.

`findStaleStatus` có thêm ba chi tiết đáng chú ý:

- `@Transactional(readOnly = true)` — chỉ đọc, nên không cần transaction ghi; annotation vẫn được giữ để Hibernate biết ngữ cảnh.
- `if (ids.isEmpty()) return Map.of();` chặn câu SQL không cần thiết khi lượt quét không claim được message nào — tránh `IN ()` không hợp lệ với Postgres.
- Vòng `for` ghi chú rõ một chi tiết dễ vỡ: Postgres trả `bigint` về dưới dạng `BigInteger`, phải đi qua `Number.longValue()`; cast thẳng `(Long) row[0]` sẽ ném `ClassCastException` và giết cả lượt reclaim (đúng vào P32).

Hợp đồng của method là **"chỉ trả row bỏ hoang"**: id không có trong map nghĩa là worker sống đang giữ row (vừa chạm `updated_at`) hoặc row không tồn tại — cả hai đều không phải việc của reclaimer.

#### 8.5.3 Tầng thấp — hai câu SQL tương ứng

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/common/outbox/repository/OutboxRepository.java — hai method (trích; dòng 123–139, 141–167)
    /**
     * Lưới cứu cho row PROCESSING bị worker chết bỏ rơi (crash/kill -9 giữa chừng):
     * PROCESSING đứng yên quá staleMinutes → PENDING để polling scheduler
     * và đường claim bình thường nhặt lại xử lý.
     *
     * Guard status = 'PROCESSING': row vừa được worker sống markSent → là SENT,
     * query không đụng — không ghi đè kết quả thành công.
     * Guard updated_at: worker sống vừa claim (claim chạm updated_at) → row mới,
     * không bị revert oan.
     */
    @Modifying
    @Query(value = """
        UPDATE outbox SET status = 'PENDING', last_error = 'reclaimed: stale PROCESSING'
        WHERE status = 'PROCESSING'
          AND updated_at < NOW() - (:minutes * interval '1 minutes')
    """, nativeQuery = true)
    int requeueStaleProcessing(@Param("minutes") int minutes);

    /**
     * Trong danh sách ids vừa XCLAIM từ PEL, trả về (id, status) của những row
     * BỎ HOANG: updated_at cũ hơn staleMinutes phút mà chưa xong việc.
     * Reclaimer dùng kết quả này để quyết định: QUEUED/PROCESSING → xử lý lại,
     * SENT/FAILED → chỉ ACK dọn PEL, id vắng mặt → worker sống, bỏ qua.
     *
     * Từng trạng thái nghĩa là gì:
     * - QUEUED: entry trong stream có thể đã bị trim (MAXLEN) hoặc đẩy thất bại
     *   âm thầm → xử lý lại từ đầu.
     * - PROCESSING: worker cầm row đã chết thật (crash/kill -9 giữa chừng)
     *   → không ai sẽ markSent nữa → gửi lại mail.
     * - SENT/FAILED: crash giữa markSent/markFailed và XACK → message thừa
     *   nằm lại PEL → chỉ cần ACK dọn dẹp, không xử lý lại.
     *
     * Dùng updated_at làm mốc đo: mọi UPDATE của module outbox đều chạm cột này
     * (@UpdateTimestamp), nên row còn worker sống đụng đến (markSent,
     * revertToPendingWithError...) thì updated_at luôn mới — row "đứng yên"
     * quá staleMinutes nghĩa là không còn ai giữ nó.
     */
    @Query(value = """
        SELECT id, status FROM outbox
        WHERE id IN (:ids)
          AND status IN ('QUEUED', 'PROCESSING', 'SENT', 'FAILED')
          AND updated_at < NOW() - (:staleMinutes * interval '1 minutes')
    """, nativeQuery = true)
    List<Object[]> findStaleStatusByIds(@Param("ids") List<Long> ids,
                                        @Param("staleMinutes") int staleMinutes);
```

**Giải thích khối SQL thứ nhất — `requeueStaleProcessing` (dòng 123–139 của repository).** Câu lệnh là một `UPDATE` gộp hai điều kiện: `status = 'PROCESSING'` và `updated_at < NOW() - (:minutes * interval '1 minutes')`. Điều kiện thứ hai chính là lưới cứu cho P14 — row đang `PROCESSING` mà không ai chạm tới trong `staleProcessingMinutes`. Điều kiện thứ nhất chặn hai trường hợp ghi đè: worker vừa `markSent` xong (row là `SENT`) và worker vừa chuyển `PENDING` vì lỗi gửi (row là `PENDING`) đều không bị revert lần hai. `last_error = 'reclaimed: stale PROCESSING'` là dấu vết duy nhất để biết row đã đi qua đường reclaim.

**Giải thích khối SQL thứ hai — `findStaleStatusByIds` (dòng 141–167 của repository).** Đây là câu hỏi mà reclaimer đặt cho DB: "trong những id vừa XCLAIM, id nào đang bỏ hoang?". Ba mệnh đề `WHERE` định nghĩa câu trả lời:

- `id IN (:ids)` giới hạn đúng tập vừa claim.
- `status IN ('QUEUED','PROCESSING','SENT','FAILED')` loại các trạng thái không còn ý nghĩa với reclaimer; vì phép lọc này, **id vắng mặt trong kết quả là thông tin**, không phải thiếu sót: id đó không còn ở trạng thái nào kể trên (đúng nhánh `status == null` của reclaimer) hoặc row không tồn tại.
- `updated_at < NOW() - (:staleMinutes * interval '1 minutes')` là cùng một ngưỡng `staleProcessingMinutes`; row còn được worker sống chạm tới thì `updated_at` mới và bị loại khỏi kết quả (xử lý P30).

Câu lệnh dùng `updated_at` làm mốc đo vì **mọi** `UPDATE` của module outbox đều chạm cột này (`@UpdateTimestamp` ở entity), nên nó là dấu hiệu duy nhất đáng tin về việc "row còn ai giữ hay không".

### 8.6 Bàn giao vấn đề sang mục sau

**Vấn đề mục này sinh ra (bàn giao):**

- **P30** (claim nhầm worker còn sống) quay lại chính mục này ở lượt sau — trả giá bằng một chu kỳ `reclaimIdleMs`.
- **P32** và **P34** không bàn giao cho thành phần nào.
- **P33** kết thúc chuỗi cho P19: message được ACK dọn khỏi PEL, không sinh mail thứ hai.

---

## 9. Nhận sự kiện trạng thái email (`BrevoWebhookController` → `BrevoWebhookService` → `EmailWebhookEventRepository`)

### 9.1 Vấn đề tiếp nhận

Mục này bắt đầu luồng **nhận về**, độc lập với §1–§8. Vấn đề nó tiếp nhận đến từ phía Brevo, không từ một mục trước đó:

- "Brevo trả 2xx" chỉ có nghĩa Brevo đã **nhận** mail, chưa phải người nhận đã nhận. Địa chỉ không tồn tại, hộp thư đầy, ISP chặn — Brevo chỉ báo bằng cách POST một event về URL đã đăng ký.
- Đầu nhận là **endpoint public**: Brevo không có JWT của hệ thống, nên không thể dùng xác thực thông thường; mọi request phải được coi là không tin cậy cho tới khi qua bước xác thực token.
- Brevo cũng giao **at-least-once**: không nhận được phản hồi thì nó gửi lại theo lịch 10 phút / 1 giờ / 2 giờ / 8 giờ. Event có thể đến hai lần.

Đặc điểm cuối cùng quyết định toàn bộ chính sách trạng thái HTTP của mục này: theo tài liệu Brevo, **4xx và 5xx đều làm event bị hủy vĩnh viễn, không gửi lại**. Vì vậy trả lỗi chỉ được làm khi chắc chắn event là rác; mọi lỗi nội bộ phải trả 200 và ghi log.

### 9.2 Luồng xử lý

1. `BrevoWebhookController.receive(token, rawBody)` — nhận body dạng **chuỗi gốc** (`@RequestBody String`).
2. Xác thực: `webhookToken.isBlank() || !webhookToken.equals(token)` → trả 401, dừng.
3. Parse: `service.parse(rawBody)` dùng `objectMapper.readValue` thành `BrevoWebhookEvent`; `JsonProcessingException` → trả 400, dừng.
4. Lưu: `service.storeEvent(event, rawBody)` — bỏ qua nếu thiếu `messageId`/`event`, ngược lại gọi `repository.insertIfAbsent(...)` với một câu `INSERT … ON CONFLICT (message_id, event) DO NOTHING`. Mọi exception được bắt tại controller, ghi log `error` đầy đủ kèm body, và **không** đổi status code.
5. Trả 200 cho mọi request đã qua bước xác thực và parse.

### 9.3 Sơ đồ nhánh

```mermaid
flowchart TD
    A["Brevo POST /api/v1/webhooks/brevo?token=…"] --> B{"token hợp lệ?"}
    B -->|"thiếu cấu hình hoặc sai"| B1["P35: 401 — Brevo HỦY VĨNH VIỄN"]
    B -->|"ok"| C{"body parse được JSON?"}
    C -->|"không"| C1["P36: 400 — Brevo HỦY VĨNH VIỄN"]
    C -->|"được"| D{"có messageId và event?"}
    D -->|"thiếu"| D1["P39: log warn, bỏ qua, vẫn 200"]
    D -->|"đủ"| E["INSERT ... ON CONFLICT DO NOTHING"]
    E -->|"đã tồn tại (message_id, event)"| E1["P38: 0 row, vẫn 200"]
    E -->|"chèn được"| E2["1 row trong email_webhook_event"]
    E -->|"db lỗi"| F["P37: controller bắt exception,<br/>log ERROR kèm body, vẫn 200"]
    F --> F1["event không vào DB<br/>chỉ còn dấu vết trong log"]
    E2 --> G["P40: chưa có thành phần nào đọc bảng này"]
```

### 9.4 Bảng nhánh lỗi

| Nhánh | Kịch bản | Hậu quả | Ai xử lý | Kết cục |
|---|---|---|---|---|
| **P35** | Sai token, thiếu tham số `token`, hoặc biến `MAIL_WEBHOOK_TOKEN` chưa được cấu hình | Trả 401. Brevo hủy event vĩnh viễn, không gửi lại. Toàn bộ chuỗi event của email đó mất | §9 — điều kiện `webhookToken.isBlank()` được kiểm tra **trước** phép so sánh, nên quên cấu hình làm endpoint chặn mọi request (an toàn) thay vì cho qua (mở endpoint cho tất cả) | Mất event, phát hiện bằng cách đối chiếu số row trong `email_webhook_event` (§11.3) |
| **P36** | Body không phải JSON hợp lệ (nguồn gọi không đúng, payload bị cắt) | Trả 400. Brevo hủy event vĩnh viễn | §9 — bắt `JsonProcessingException` riêng và trả 400, không trả 500 | Mất event, có log `warn` kèm body |
| **P37** | DB không phản hồi lúc lưu event (kết nối lỗi, disk đầy, migration chưa chạy) | Event không vào DB. Nếu trả 5xx thì Brevo hủy vĩnh viễn — mất event nhanh hơn cả việc server không phản hồi | §9 — controller bắt `Exception`, ghi log `error` kèm `event` và `rawBody`, rồi vẫn trả 200. Brevo coi như đã giao và không gửi lại | **Chưa có thành phần nào xử lý tiếp.** Body đầy đủ nằm trong log nên có thể nạp tay, nhưng không có cơ chế nạp lại tự động |
| **P38** | Hai request giống nhau đến gần như đồng thời (Brevo retry nhanh, hoặc bấm resend tay) | Nếu tách thành “SELECT kiểm tra rồi INSERT” thì hai request có thể cùng thấy “chưa có” và cùng chèn | §9 — một câu `INSERT … ON CONFLICT (message_id, event) DO NOTHING`: request thứ hai phải chờ lock trên unique index rồi bị bỏ qua im lặng, trả 0 row | Điểm dừng 2: một row, cả hai request đều 200 |
| **P39** | Payload parse được nhưng thiếu `message-id` hoặc `event` | Không thể lọc trùng vì thiếu khóa — nếu vẫn chèn thì mỗi lần Brevo gửi lại là thêm một row rác; nếu trả 4xx thì Brevo gửi lại vô hạn một event không thể xử lý | §9 — service ghi log `warn` và `return`, controller vẫn trả 200 | Bỏ qua event, có log |
| **P40** | Một event hợp lệ đã vào bảng (`delivered`, `hard_bounce`, `deferred`…) | Không có thành phần nào đọc bảng `email_webhook_event`. Ví dụ: `hard_bounce` nghĩa là địa chỉ không tồn tại, nhưng không có gì chặn các mail sau đó gửi tới địa chỉ này | **Chưa có thành phần nào xử lý.** Tài liệu cũ cũng ghi: hiện chỉ có ghi, chưa có nghiệp vụ đọc | Bảng chỉ là nơi lưu vết; dữ liệu đúng nhưng chưa có tác dụng |

Ghi chú hai điểm đã biết và chấp nhận:

- So token bằng `equals` thay vì so sánh thời gian hằng định (`MessageDigest.isEqual`): với token 64 ký tự hex và so sánh qua mạng, rủi ro không được đánh giá là cần thiết ở thời điểm này.
- Không viết filter riêng cho bước xác thực: hiện chỉ có một endpoint webhook, nên bước xác thực nằm ngay trong controller. Khi có endpoint thứ hai dùng chung cách xác thực thì việc tách filter sẽ có lý do.

### 9.5 Code và giải thích

#### 9.5.1 Tầng dữ liệu — migration `V17`

```sql
-- FINDJOB-BE/src/main/resources/db/migration/V17__create_email_webhook_event.sql (13 dòng)
-- Event webhook Brevo nhận về: append-only, chỉ INSERT, không UPDATE/DELETE.
CREATE TABLE email_webhook_event (
    id          BIGSERIAL PRIMARY KEY,
    event       VARCHAR(50)  NOT NULL,   -- delivered / hard_bounce / deferred ... (giá trị payload Brevo)
    email       VARCHAR(255) NOT NULL,
    message_id  VARCHAR(255) NOT NULL,   -- trường "message-id" của payload Brevo
    ts_event    BIGINT,                  -- trường "ts_event": epoch GIÂY UTC (chú ý: không phải ms)
    raw         JSONB        NOT NULL,   -- payload gốc nguyên vẹn — debug/replay về sau
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),

    -- Khóa idempotent. Một email có NHIỀU event khác nhau (delivered + opened + ...)
    -- nên dedupe theo CẶP (message_id, event), không phải message_id một mình.
    CONSTRAINT uq_email_webhook_event UNIQUE (message_id, event)
);
```

**Giải thích khối migration `V17`.** Bảng `email_webhook_event` là bảng **append-only**: chỉ có `INSERT`, không `UPDATE`/`DELETE` — ghi chú này nằm ngay dòng đầu file migration. Ba chi tiết quyết định tính chất của bảng:

- `raw jsonb` lưu nguyên payload gốc. Đây là lý do P37 vẫn có thể chữa bằng tay: body đầy đủ nằm trong DB, không phải chỉ trong log.
- `ts_event BIGINT` lưu epoch **giây** UTC, đúng như Brevo gửi; không đổi sang ms để tránh phải suy diễn đơn vị.
- `CONSTRAINT uq_email_webhook_event UNIQUE (message_id, event)` là khóa dedupe và cũng là thứ mà câu `ON CONFLICT` ở §9.5.3 bám vào.

**Giải thích — khóa dedupe là **cặp** `(message_id, event)`, không phải `message_id` (dòng 11–12 của migration).** Một email sinh nhiều event khác nhau theo thời gian (`delivered`, rồi `opened`, rồi có thể `hard_bounce`). Nếu khóa chỉ theo `message_id`, event thứ hai trở đi bị chặn và mất dữ liệu. Đổi lại, cùng một `message_id` với cùng một `event` (Brevo gửi lặp) chỉ vào được một row — đó chính là P38.

#### 9.5.2 DTO — `BrevoWebhookEvent`

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/features/webhook/dto/BrevoWebhookEvent.java (25 dòng)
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
```

**Giải thích khối DTO.** Record ánh xạ trực tiếp wire-format của Brevo, không đổi tên field: javadoc ghi rõ `"message-id"` là kebab-case và `"ts_event"` là snake_case, nên hai field này dùng `@JsonProperty` để map còn hai field `event`/`email` trùng tên nên không cần annotation. `@JsonIgnoreProperties(ignoreUnknown = true)` là chi tiết sống còn: Brevo trả nhiều field hơn bốn field DTO khai báo (`id`, `date`, `ts`, `subject`, `tags`, `sending_ip`…); thiếu annotation này, mỗi lần Brevo thêm field mới là endpoint vỡ (parse lỗi → 400 → mất toàn bộ event của mọi email). `tsEvent` để kiểu `Long` (không phải `long`) vì field có thể vắng trong gói tin, và cột DB cho phép `NULL`.

#### 9.5.3 Tầng thấp — `EmailWebhookEventRepository`

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/features/webhook/repository/EmailWebhookEventRepository.java (45 dòng)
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
}
```

**Giải thích khối `EmailWebhookEventRepository` — `ON CONFLICT (message_id, event) DO NOTHING` (dòng 36).** Postgres kiểm tra tính duy nhất và ghi trong cùng một câu lệnh, nên không tồn tại khoảng trống giữa hai bước để một request khác chen vào. Javadoc của method ghi rõ lý do không dùng cách "SELECT kiểm tra rồi INSERT": hai câu lệnh là hai transaction, và giữa chúng là một cửa sổ race. Method trả về `int` — số row thực sự được chèn (0 hoặc 1) — để service ghi log phân biệt trùng lặp với ghi thành công. Đây là cách xử lý **P38**.

**Giải thích — `CAST(:raw AS jsonb)` (dòng 35).** Tham số được truyền dưới dạng chuỗi; nếu không cast, Postgres không tự suy ra kiểu cho cột `jsonb` và câu lệnh lỗi kiểu dữ liệu — biến một lần nhận webhook bình thường thành lỗi ở nhánh P37.

#### 9.5.4 Tầng giữa — `BrevoWebhookService`

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/features/webhook/service/BrevoWebhookService.java (50 dòng)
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
```

**Giải thích khối `BrevoWebhookService` — `@Transactional` trên `storeEvent` (dòng 34).** Chỉ có một câu `INSERT` cần transaction, nhưng nếu `insertIfAbsent` ném exception thì transaction này đánh dấu rollback-only và exception được ném tiếp ra controller để bắt.

**Giải thích — nhánh thiếu định danh (P39).** `if (event.messageId() == null || event.event() == null)` là nhánh duy nhất trong method mà method **không** chạm DB. Ghi log `warn` kèm toàn bộ `rawBody` rồi `return` — hệ thống chọn bỏ qua event thay vì chèn row không có khóa dedupe (mỗi lần Brevo gửi lại sẽ sinh thêm một row rác) hay trả 4xx (Brevo gửi lại vô hạn một event không thể xử lý). Đổi lại, dấu vết duy nhất của event này là log.

#### 9.5.5 Tầng cao — `BrevoWebhookController`

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/features/webhook/controller/BrevoWebhookController.java (70 dòng)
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
            @RequestParam(name = "token", required = false) String token,
            @RequestBody String rawBody) {

        // (1) Xác thực nguồn gửi — sai/thiếu token: 401, không xử lý gì thêm.
        if (webhookToken.isBlank() || !webhookToken.equals(token)) {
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

        // (3) Lưu event. Lỗi nội bộ (DB chết...) KHÔNG BAO GIỜ trả 5xx:
        //     policy Brevo = 5xx là hủy event vĩnh viễn không retry — trả 5xx
        //     còn mất event nhanh hơn server crash. Log ERROR đầy đủ là dấu vết
        //     để xử lý tay.
        try {
            service.storeEvent(event, rawBody);
        } catch (Exception e) {
            log.error("[BREVO-WEBHOOK] Lưu event thất bại — event={}, body={}",
                    event, rawBody, e);
        }

        // (4) Luôn 200 với event hợp lệ — báo "đã nhận, đã chịu trách nhiệm".
        return ResponseEntity.ok().build();
    }
}
```

**Giải thích khối `BrevoWebhookController` — `webhookToken.isBlank() || !webhookToken.equals(token)` (dòng 42).** Thứ tự hai vế là có chủ ý và được ghi rõ trong comment: khi biến môi trường chưa được đặt, `isBlank()` đúng nên mọi request bị 401. Nếu đảo thứ tự, `"".equals(token)` với `token` cũng rỗng sẽ trả `true` và endpoint mở cho tất cả.

**Giải thích — `@RequestBody String rawBody` (dòng 39).** Nhận chuỗi gốc thay vì để Spring bind thẳng vào DTO, để cùng một chuỗi được dùng cho hai việc: parse (đọc các field) và lưu vào cột `raw` JSONB. Parse hai lần bằng hai cơ chế khác nhau có thể cho ra hai kết quả khác nhau.

**Giải thích — hai khối `try/catch` với hai hành vi khác nhau (dòng 49–53 và 60–65).** Khối thứ nhất đổi `JsonProcessingException` thành 400. Khối thứ hai bắt mọi `Exception`, ghi log `error` kèm cả `event` và `rawBody`, và **không** đổi status code. Sự khác biệt này là toàn bộ cách xử lý P36 so với P37: body rác là lỗi của bên gọi nên trả 400; lỗi nội bộ thì hệ thống tự chịu trách nhiệm và ghi lại dấu vết — Brevo coi 200 là đã giao xong và không gửi lại.

### 9.6 Bàn giao vấn đề sang mục sau

**Vấn đề mục này sinh ra (bàn giao):**

- **P37** và **P40** không bàn giao cho thành phần nào: một cái kết thúc ở log, một cái ở bảng dữ liệu.
- **P35** và **P36** kết thúc ngay tại chỗ trả lỗi — Brevo hủy event vĩnh viễn, không có bước tiếp theo trong hệ thống.

---

## 10. Bảng chỉ mục vấn đề

Toàn bộ 40 vấn đề trong tài liệu, theo thứ tự xuất hiện. Cột "Xử lý bởi" ghi thành phần chịu trách nhiệm; "Không có" nghĩa là chưa có thành phần nào xử lý.

| # | Vấn đề | Sinh ra ở | Xử lý bởi | Kết cục |
|---|---|---|---|---|
| P1 | Payload không serialize được → `IllegalStateException` làm rollback cả transaction nghiệp vụ | §1 | Không có cơ chế tự động (fail-fast có chủ ý) | Chuỗi không bắt đầu |
| P2 | `XADD` thất bại vì Redis lỗi sau commit → row giữ `PENDING` | §2 | §3 (chu kỳ 10 giây) | Điểm dừng 1, hoặc P7 nếu lỗi kéo dài |
| P3 | `XADD` thành công nhưng `markQueued` thất bại → message trong stream, row vẫn `PENDING` | §2 | §5 (nhánh row `PENDING` vẫn claim được) + §3 (đẩy lần hai) | Điểm dừng 2 |
| P4 | Cùng một event có nhiều bản sao trong stream | §2, §3 | §5 (claim theo lô + Set `dispatched`), §7 (`Idempotency-Key`) | Điểm dừng 2 |
| P5 | Tiến trình dừng sau commit, trước khi listener chạy | §1, §2 | §3 sau khi khởi động lại | Điểm dừng 1 |
| P6 | `push` trả `false` mà không ném exception → không bộ đếm, không backoff | §3 | **Không có** | Row đẩy lại vô hạn, không bao giờ `FAILED` |
| P7 | Redis lỗi kéo dài, đẩy hỏng đủ `max_retries` lần | §3 | §3 `registerPushFailure` → `FAILED`; §11.4 | Điểm dừng 3 |
| P8 | Row `QUEUED` nhưng message không còn trong stream | §2, §3 | §3 `requeueStaleQueued` (15 phút) | Xử lý lại từ đầu |
| P9 | Nhiều instance cùng nhặt một row `PENDING` | §3 | §3 (`FOR UPDATE SKIP LOCKED`, guard `status = 'PENDING'`) | Điểm dừng 2 nếu sinh bản sao |
| P10 | `markQueued` ném exception ở đường polling nhưng bị tính là lỗi **đẩy** | §3 | **Không có** phân biệt hai loại lỗi | `retry_count` tăng sai; có thể `FAILED` trong khi mail đã gửi |
| P11 | Exception thoát khỏi `pollLoop` → worker thread chết | §4, §5 | **Không có** (chỉ log) | Năng lực xử lý giảm tới khi restart |
| P12 | Worker đọc trước khi consumer group tồn tại (`NOGROUP`) | §4 | §4 (thứ tự `start()` sau `XGROUP CREATE`) | Đã chặn |
| P13 | Entry dummy còn sót lại trong stream (app chết giữa `createGroup` và `delete`) | §4 | **Không có** | Worker chết + reclaim hỏng lặp lại; phải xoá tay (§11.4) |
| P14 | Worker hoặc tiến trình chết khi row đang `PROCESSING` | §4 | §8 `requeueStaleProcessing` | Điểm dừng 1 hoặc 3 |
| P15 | Shutdown khi worker đang gửi mail | §4 | §4 (`running = false` + chờ 30 giây) | Điểm dừng 1, hoặc thành P14 |
| P16 | Handler ném exception → revert `PENDING`, không ACK | §5 | §8 giao lại (sau `reclaimIdleMs`) | Điểm dừng 1 hoặc 3 |
| P17 | `deliveryCount >= maxRetries` → chuyển DLQ + `markFailed` | §5 | §5, sau đó §11.4 | Điểm dừng 3 |
| P18 | Hai record cùng `outboxId` trong một lô | §2, §3 (qua P4) | §5 Set `dispatched` | Điểm dừng 2 |
| P19 | Crash giữa `markSent` và XACK → message thừa trong PEL | §5 | §8 (thấy `SENT` → chỉ ACK) | Điểm dừng 1 |
| P20 | Claim thất bại: row đã `SENT`, đang `PROCESSING`, hoặc `FAILED` | §5 | §5 (ACK bỏ qua) | Điểm dừng 2 |
| P21 | Đưa xuống DLQ đúng lúc consumer gửi mail thành công | §5 | Guard `status <> 'SENT'` trong `markFailed` | Điểm dừng 1 |
| P22 | Exception ngoài `processRecord` → worker chết (nhìn từ phía consumer của P11) | §5 | **Không có** | Như P11 |
| P23 | `eventType` không có handler → `IllegalStateException` | §6 | §5 (revert → DLQ), §11.4 | Điểm dừng 3 |
| P24 | `templateName` không khớp nhánh nào → gửi mail rỗng rồi `markSent` | §6 | **Không có** | Điểm dừng 1 với nội dung sai |
| P25 | Hai handler khai báo trùng `eventType`, ghi đè im lặng | §6 | **Không có** | Không xác định handler nào thắng |
| P26 | Brevo trả 429/5xx | §7 | §7 (tối đa 3 lần, cap 30 giây); hết lượt → §5 → §8 | Điểm dừng 1 hoặc 3 |
| P27 | Brevo trả 400 `duplicate_parameter` (key đã dùng) | §7 | §7 — coi là thành công | Điểm dừng 2 |
| P28 | Brevo trả 4xx không thể thử lại (401 IP allowlist, 402 quota) | §7 | §7 ném ngay → §5 → §8 → DLQ → §11.4 | Điểm dừng 3 |
| P29 | Nghiệp vụ gọi `EmailService` trực tiếp, không có `Idempotency-Key`, không qua outbox | §7 | **Không có** | Ngoài hệ thống outbox |
| P30 | XCLAIM message của worker còn sống nhưng xử lý chậm | §8 | §8 `findStaleStatus` (dựa `updated_at`) | Không can thiệp; tốn thêm một chu kỳ 60 giây nếu worker thật sự đã chết |
| P31 | DB lỗi khi gọi `findStaleStatus` | §8 | §8 — bỏ cả lượt reclaim | Trễ tối đa 30 giây |
| P32 | `onMessage` ném exception, hoặc dòng tính `idsOfClaimRecords` không đọc được `outboxId` | §8 (liên đới P13) | **Không có** | Hỏng cả lượt reclaim, lặp lại mỗi ~60 giây nếu là entry dummy |
| P33 | Crash giữa `markSent`/`markFailed` và XACK → row `SENT`/`FAILED` còn trong PEL | §5 (P19) | §8 — chỉ XACK dọn PEL | Điểm dừng 1 hoặc 3 |
| P34 | PEL có nhiều hơn 50 entry | §8 | **Không có** (mỗi lượt 50, XCLAIM từng entry) | Xử lý chậm dần khi PEL tích tụ |
| P35 | Token webhook sai, thiếu, hoặc chưa cấu hình → 401 | §9 | §9 (có chủ ý); phát hiện qua §11.3 | Brevo hủy event vĩnh viễn |
| P36 | Body webhook không parse được JSON → 400 | §9 | §9 (có chủ ý) | Brevo hủy event vĩnh viễn, có log |
| P37 | DB lỗi khi lưu webhook → log ERROR, vẫn trả 200 | §9 | **Không có** cơ chế nạp lại tự động | Event chỉ còn trong log |
| P38 | Hai request webhook trùng đến gần như đồng thời | §9 | `ON CONFLICT (message_id, event) DO NOTHING` | Điểm dừng 2 |
| P39 | Payload webhook thiếu `message-id` hoặc `event` | §9 | §9 — bỏ qua, vẫn 200 | Bỏ qua, có log |
| P40 | Không có thành phần nào đọc bảng `email_webhook_event` | §9 | **Không có** | Dữ liệu đúng nhưng chưa có tác dụng |

### 10.1 Các vấn đề chưa có thành phần nào xử lý

Mười hai vấn đề dưới đây được ghi lại đầy đủ ở mục gốc nhưng hiện không có cơ chế nào xử lý. Nhóm này là đầu vào tự nhiên cho các thay đổi tiếp theo.

| # | Tóm tắt | Hậu quả nếu gặp |
|---|---|---|
| P6 | `push` trả `false` không exception ở đường polling | Đẩy lại vô hạn, không backoff, không bao giờ `FAILED` |
| P10 | Lỗi `markQueued` ở polling bị tính là lỗi đẩy | Row có thể `FAILED` dù mọi lần `XADD` đều thành công |
| P11 | Worker thread chết không tự hồi sinh | Mất dần worker cho tới khi restart |
| P13 | Entry dummy còn sót | Worker chết và reclaim hỏng lặp lại |
| P22 | Exception ngoài `processRecord` | Cùng hậu quả như P11 |
| P24 | `templateName` không khớp → mail rỗng | Khách nhận mail trống, row báo `SENT` |
| P25 | Trùng `eventType` giữa hai handler | Handler thắng phụ thuộc thứ tự bean |
| P29 | Đường gọi `EmailService` trực tiếp không có key | Không chống trùng, không retry, không có trạng thái |
| P32 | Exception trong vòng lặp quyết định của reclaimer | Hỏng cả lượt reclaim |
| P34 | PEL lớn hơn 50 entry | Mỗi lượt chỉ xử lý được 50 entry đầu |
| P37 | Lỗi lưu webhook chỉ còn trong log | Không có cách nạp lại tự động |
| P40 | Không có nghiệp vụ đọc `email_webhook_event` | `hard_bounce` không được dùng để chặn mail hỏng |

Ngoài danh sách trên, **P1** cũng không có cơ chế phục hồi, nhưng đó là lựa chọn có chủ ý: lỗi serialize là lỗi lập trình, cần sửa ở tầng gọi chứ không cần retry.

---

## 11. Cấu hình, vận hành, kiểm thử

### 11.1 Cấu hình đầy đủ (`application.yml`)

```yaml
-- FINDJOB-BE/src/main/resources/application.yml (dòng 142–178)
  outbox:
    stream-key: ${OUTBOX_STREAM_KEY:findjob:event-queue}
    dlq-stream-key: ${OUTBOX_DLQ_KEY:findjob:event-dlq}
    consumer-group: ${OUTBOX_GROUP:findjob-workers}
    # Số worker consumer chạy đồng thời trong container; tăng kèm DB_POOL_SIZE theo công thức pool >= workers*2 + 5
    workers: ${OUTBOX_WORKERS:8}
    poll-interval-ms: ${OUTBOX_POLL_MS:10000}
    batch-size: ${OUTBOX_BATCH:100}
    maxlen: ${OUTBOX_MAXLEN:50000}
    stale-queued-minutes: ${OUTBOX_STALE_QUEUED_MIN:15}
    reclaim-interval-ms: ${OUTBOX_RECLAIM_MS:30000}
    reclaim-idle-ms: ${OUTBOX_RECLAIM_IDLE_MS:60000}
    poll-timeout-ms: ${OUTBOX_POLL_TIMEOUT_MS:2000}   # BLOCK của XREADGROUP trong container
    # COUNT XREADGROUP của worker — số message nhận mỗi lần poll.
    # batch>1 chỉ có lợi khi bật parallel-batch=true (xử lý song song trong lô);
    # tuần tự thì gộp chỉ thưa round-trip, không nhanh hơn. Đã có guard dedup
    # record trùng id trong batch (EventStreamConsumer.pollLoop).
    consumer-batch-size: ${OUTBOX_CONSUMER_BATCH:8}
    parallel-batch: ${OUTBOX_PARALLEL_BATCH:true}
    batch-parallelism: ${OUTBOX_BATCH_PARALLELISM:32}
    # Semaphore giới hạn task song song chạm DB/HTTP trong lô. Throughput ≈ giá trị này ÷
    # latency 1 request Brevo (~1s): 16 → ~15 mail/s, 32 → ~30 mail/s (đo thực tế 15,3/s với 16).
    # Ràng buộc: phải nhỏ hơn DB pool size (pool >= workers*2 + 5, xem OutboxStreamProperties).
    stale-processing-minutes: ${OUTBOX_STALE_PROCESSING_MIN:2}

cloudinary:
  cloud-name: ${CLOUDINARY_CLOUD_NAME}
  api-key: ${CLOUDINARY_API_KEY}
  api-secret: ${CLOUDINARY_API_SECRET}

mail:
  http:
    api-url: ${BREVO_API_URL:https://api.brevo.com/v3/smtp/email}
    api-key: ${BREVO_API_KEY:}
    sender-email: ${MAIL_FROM_EMAIL:}
    sender-name: ${MAIL_FROM_NAME:FindJob}
  webhook-token: ${MAIL_WEBHOOK_TOKEN:}
```

Khối `cloudinary` không thuộc hệ thống email, được giữ lại trong trích đoạn vì nằm giữa hai khối liên quan. Khối `mail.http` **không** đặt `max-retries` và `retry-base-ms`, nên `MailHttpProperties` dùng giá trị mặc định trong class: `maxRetries = 3`, `retryBaseMs = 500` (§7.5.4).

Bốn tham số mà thay đổi phải kiểm tra ràng buộc kèm theo:

| Tham số | Mặc định | Ràng buộc |
|---|---|---|
| `workers` | 8 | `DB_POOL_SIZE ≥ workers × 2 + 5` |
| `batch-parallelism` | 32 | `< DB_POOL_SIZE` (chừa connection cho web và scheduler) |
| `stale-processing-minutes` | 2 | Phải lớn hơn trần chờ retry 30 giây của `HttpMailSender` (§7) |
| `stale-queued-minutes` | 15 | Phải lớn hơn `reclaim-idle-ms` đủ nhiều để không đổi trạng thái row đang được xử lý |

Ba tham số có giá trị dùng bởi `@Scheduled` qua placeholder, không đi qua `OutboxStreamProperties`: `poll-interval-ms`, `reclaim-interval-ms` (đã ghi trong javadoc của record ở §4.5.2).

### 11.2 SecurityConfig — các đường public

```java
-- FINDJOB-BE/src/main/java/com/example/boilerplate/infrastructure/security/SecurityConfig.java (trích PUBLIC_PATTERNS, dòng 43–52)
    public static final String[] PUBLIC_PATTERNS = {
            "/api/v1/auth/**",
            "/oauth2/**",
            "/login/oauth2/code/**",
            "/v3/api-docs/**",
            "/swagger-ui/**",
            "/actuator/health",
            "/api/test/outbox/send",
            "/api/v1/webhooks/**"
    };
```

Hai đường liên quan hệ thống email:

- `/api/v1/webhooks/**` — mở cho Brevo gọi vào. Xác thực thay cho JWT do token trong controller đảm nhiệm (§9).
- `/api/test/outbox/send` — cổng test của §1, gọi `OutboxTestService.send` để tạo hàng loạt event. Chỉ nên mở ở môi trường phát triển; ở production, đường này cho phép bất kỳ ai chèn event gửi mail. Đây là một vấn đề vận hành chưa được xử lý trong cấu hình hiện tại.

### 11.3 Kịch bản test T1–T5 (chiều nhận về) — đã chạy 2026-09-18, đạt hết

```bash
# T1 — Token đúng + payload delivered hợp lệ → 200, +1 row
curl -i -X POST "http://localhost:8080/api/v1/webhooks/brevo?token=$MAIL_WEBHOOK_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"event":"delivered","email":"customer@example.com","id":5,"date":"2026-09-18 10:00:00","ts":1789473699,"message-id":"20260915.709@relay.mailservice.com","ts_event":1789473699}'

# T2 — Gửi LẠI y nguyên → 200, VẪN 1 row (dedupe)
# T3 — Token sai (token=sai) → 401, 0 row mới
# T4 — Body rác (not-json) → 400, 0 row mới
# T5 — Event KHÁC cùng message-id (hard_bounce) → 200, +1 row (dedupe theo CẶP)
```

Kết quả đo lúc 07:01: `T1=200 rows=1, T2=200 rows=1, T3=401, T4=400, T5=200 rows=2`.

SQL đối soát:

```sql
SELECT id, event, email, message_id, to_timestamp(ts_event) AS at, created_at
FROM email_webhook_event
ORDER BY id DESC;
```

### 11.4 Vận hành — lệnh xử lý khi có sự cố

**Đưa mail `FAILED` về `PENDING` để xử lý lại** (sau khi đã xử lý nguyên nhân, ví dụ thêm IP vào danh sách cho phép của Brevo):

```sql
UPDATE "find-job".outbox
SET status='PENDING', retry_count=0, next_retry_at=NULL
WHERE status='FAILED';
```

**Xem nội dung DLQ** (message hết số lần giao lại nằm ở đây, payload giữ nguyên):

```bash
redis-cli XRANGE findjob:event-dlq - +
```

Chuyển một message từ DLQ về queue chính: `XADD` lại vào `findjob:event-queue` rồi `XDEL` khỏi DLQ — thực hiện thủ công từng message, sau khi xác nhận đã xử lý nguyên nhân gốc.

**Xem trạng thái outbox:**

```sql
SELECT status, count(*) FROM "find-job".outbox GROUP BY status;
SELECT id, status, retry_count, left(coalesce(last_error,''),80) AS err
FROM "find-job".outbox
WHERE status IN ('PENDING','FAILED') ORDER BY id DESC LIMIT 10;
```

**Xử lý entry dummy còn sót (P13)** — triệu chứng: log có `Outbox worker … chết` kèm `NumberFormatException`/`NullPointerException` ở `EventStreamConsumer`, và reclaimer ghi log lỗi lặp lại mỗi ~60 giây. Các bước:

```bash
# 1. Tìm entry lạ trong stream: entry dummy có field "_" và không có outboxId
redis-cli XRANGE findjob:event-queue - + | head -20

# 2. Xem PEL để lấy đúng message id đang gây lỗi
redis-cli XPENDING findjob:event-queue findjob-workers

# 3. Xoá khỏi stream và khỏi PEL (thay <id> bằng id vừa tìm được)
redis-cli XDEL findjob:event-queue <id>
redis-cli XACK findjob:event-queue findjob-workers <id>
```

Sau khi xoá, worker đã chết không tự sống lại: phải khởi động lại ứng dụng (P11).

**Sự cố đã gặp (ghi lại để nhận diện nhanh):** Brevo trả 401 `unrecognised IP address` nghĩa là tài khoản bật allowlist IP mà IP hiện tại không nằm trong danh sách. Nhà mạng thay đổi IP công khai thường xuyên nên whitelist từng IP không bền; môi trường phát triển nên tắt blocking (Settings > Security > Authorized IPs > Deactivate for API), môi trường production whitelist IP tĩnh của server.

### 11.5 Checklist khi deploy production

- [ ] Thêm IP server vào Brevo authorized IPs (IP tĩnh — làm một lần)
- [ ] `MAIL_WEBHOOK_TOKEN` production **khác** môi trường phát triển (sinh bằng `openssl rand -hex 32`)
- [ ] `BREVO_API_KEY`, `MAIL_FROM_EMAIL` đã đặt và địa chỉ gửi đã verify trên Brevo
- [ ] Kiểm tra `DB_POOL_SIZE ≥ workers × 2 + 5` và `DB_POOL_SIZE > batch-parallelism`
- [ ] `mvn clean verify` đạt (chạy trước deploy)
- [ ] Deploy domain HTTPS → đăng ký webhook với Brevo (dashboard hoặc `POST /v3/webhooks`; events camelCase: `delivered`, `hardBounce`, `deferred`; KHÔNG bật `batched`)
- [ ] Test sau đăng ký: gửi một mail thật → kiểm tra `email_webhook_event` có row `delivered` trong vài phút
- [ ] Cân nhắc đóng `/api/test/outbox/send` trên môi trường production (§11.2)
- [ ] `localhost` không được Brevo gọi tới — webhook chỉ hoạt động khi có domain public

---

## 12. Nguồn, trạng thái kiểm chứng và việc chưa làm

### 12.1 Nguồn

| Nội dung trong tài liệu | Nguồn |
|---|---|
| Toàn bộ code: 23 khối in trọn file (21 file Java + 2 migration), 4 file Java trích theo method (`OutboxService`, `OutboxRepository`, `OutboxTestService`, `SecurityConfig`), 1 đoạn `application.yml` | Chép từ disk ngày 2026-09-19; số dòng tổng đo bằng `wc -l`, dòng bắt đầu method đo bằng `grep -n` cùng ngày |
| Danh sách caller của `OutboxSavedEvent`, `EmailService`, `MailSender` | Kết quả tra tham chiếu trên cây nguồn, 2026-09-19 |
| Quy tắc retry webhook Brevo (10m/1h/2h/8h; 4xx và 5xx đều hủy vĩnh viễn) | developers.brevo.com/docs/transactional-webhooks + retry-mechanism |
| Payload, tên event (camelCase lúc đăng ký, snake_case lúc nhận), `Idempotency-Key` nằm trong body headers | developers.brevo.com |
| `ON CONFLICT … DO NOTHING` nguyên tử dưới đồng thời cao | postgresql.org/docs/current/sql-insert.html |
| Hành vi `XCLAIM` đặt lại thời gian idle của message | redis.io/docs/latest/commands/xclaim |
| Test T1–T5 đạt | Chạy trên máy 2026-09-18 07:01, curl + psql (§11.3) |
| IP allowlist Brevo | help.brevo.com |

Ghi chú về độ trung thực của code: các file Java trong repo dùng ký tự kết thúc dòng CRLF, riêng `EventStreamConsumer.java` dùng LF. Khối code trong tài liệu được chuẩn hoá về LF; nội dung ký tự giữ nguyên.

Hai file migration `V16__create_outbox_table.sql` và `V17__create_email_webhook_event.sql` không có ký tự xuống dòng ở cuối file (byte cuối cùng là `;`), nên `wc -l` báo 17 và 13 dòng trong khi nội dung đầy đủ là 18 và 14 dòng. Khối code trong tài liệu in đủ cả dòng cuối. Cùng tình trạng với `EmailHandler.java`: `wc -l` báo 102 dòng, nội dung đầy đủ là 103 dòng.

### 12.2 Việc chưa làm

1. **Viết lại comment trong source Java.** Nhiều comment còn dùng lối so sánh/ẩn dụ và tham chiếu số mục của tài liệu cũ, ví dụ:
   - `OutboxService.requeueStaleProcessing` — "Lưới cứu: row PROCESSING bị worker chết bỏ rơi"
   - `OutboxStreamProperties.parallelBatch` — "Đường xử lý song song trong worker (nhánh B §4.3)" (số mục này thuộc tài liệu cũ)
   - `OutboxPollingScheduler` — "janitor", `OutboxRepository` — "không tính hỏng oan"
   - `OutboxEventListener.markQueuedWithRetry` — "thôi can thiệp nữa", `OutboxService.markFailed` — "SENT luôn thắng"
   Sau khi sửa comment trong code, các khối code trong tài liệu cần được chép lại cho khớp. Đây là lý do tài liệu này ghi rõ ngày chép code ở mỗi phần đầu file.
2. **Các vấn đề chưa có thành phần nào xử lý** — danh sách 12 mục ở §10.1. Trong đó ba mục có ảnh hưởng vận hành rõ nhất: P11 (worker chết không hồi sinh), P13 (entry dummy gây hỏng reclaim), P6 (`push` trả `false` không được ghi nhận).
3. **Chưa có nghiệp vụ đọc `email_webhook_event` (P40).** Bảng đã nhận và lưu đúng dữ liệu, nhưng chưa có thành phần nào dùng nó — ví dụ chưa dùng `hard_bounce` để ngừng gửi tới địa chỉ hỏng.
4. **Hai đường gửi còn tồn tại song song (P29).** `AuthServiceImplement` và `ApplicationService` vẫn gọi thẳng `EmailService` với bản overload không có `idempotencyKey`. Khi chuyển hai chỗ này sang đường outbox thì các overload cũ ở `EmailService` (dòng 23–43) có thể xoá.
5. **`/api/test/outbox/send` đang nằm trong `PUBLIC_PATTERNS`** (§11.2) — cổng test tạo event gửi mail hàng loạt, cần được đóng trên môi trường production.

---

Tài liệu lịch sử triển khai: [[EMAIL_REDIS_STREAM_OUTBOX_PLAN]] · [[EMAIL_WEBHOOK_PLAN]] · [[EMAIL_FLOW_OUTBOX_VA_WEBHOOK]] · Lý thuyết nền: [[80. Webhook]] (mục 3.1/4/5) và pattern Outbox (Chris Richardson, microservices.io).

