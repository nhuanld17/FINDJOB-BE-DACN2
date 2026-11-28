# Hướng dẫn tự triển khai Email Outbox + Redis Stream + Brevo

> Cách học: triển khai từng đợt nhỏ. Chỉ đợt đang mở mới có hướng dẫn chi tiết.
> Khi code xong, gửi lại để review. Chỉ sau khi đợt hiện tại đạt tiêu chí thì mới mở đợt kế tiếp.

## Trạng thái

- Đợt đã hoàn thành: **Đợt 1, Đợt 2, Đợt 3, Đợt 4 và Đợt 5**
- Đợt đang mở: **Đợt 6 — API test end-to-end và failure tests**
- Trạng thái review Đợt 1: **ĐẠT — 4/4 test pass**
- Trạng thái review Đợt 2: **ĐẠT — tổng 7/7 test pass**
- Trạng thái review Đợt 3: **ĐẠT — tổng 13/13 test pass**
- Trạng thái review Đợt 4: **ĐẠT — tổng 23/23 test pass**
- Trạng thái review Đợt 5: **ĐẠT — 30 test Email Outbox, 31 test toàn suite pass**
- Đợt kế tiếp (Đợt 7): **ĐANG KHÓA**
- Tài liệu kiến trúc tổng thể: `plan/EMAIL_OUTBOX_REDIS_BREVO_REDESIGN_PLAN.md`

## Quy ước làm việc

1. Không code trước phần của đợt đang khóa.
2. Mỗi đợt phải compile và có test tối thiểu trước khi chuyển tiếp.
3. PostgreSQL là nguồn sự thật cho payload, retry và trạng thái.
4. Redis chỉ là transport; vì vậy Đợt 1 cố ý chưa có Redis.
5. Không gọi Brevo trong transaction ghi outbox.
6. Không sửa migration V16/V17 đã chạy. Nếu cần đổi schema, tạo migration mới.

---

# Đợt 1 — Nền móng PostgreSQL Outbox

## 1. Mục tiêu của đợt này

Sau Đợt 1, ứng dụng phải làm được đúng một việc:

```text
Business transaction
        |
        +---- insert một row outbox có status PENDING
```

Row phải chứa đủ dữ liệu để các đợt sau có thể gửi email, gồm người nhận, template,
variables, thời hạn email và một `idempotencyKey` ổn định.

Đợt này **chưa gửi mail**. Thành công của API nghiệp vụ chỉ có nghĩa là business data và
outbox row cùng được commit. Nếu transaction rollback thì cả hai cùng biến mất.

## 2. Những thứ không được làm trong Đợt 1

- Không tạo Redis Stream.
- Không tạo producer, consumer hoặc consumer group.
- Không tạo scheduler relay.
- Không gọi `EmailService`, `MailSender` hoặc Brevo.
- Không viết retry/backoff.
- Không viết reclaimer hoặc DLQ.
- Không tạo API test gửi mail.
- Không tích hợp vào Auth/Application thật ở đợt này.

Nếu trong code Đợt 1 xuất hiện `StringRedisTemplate`, `RedisTemplate`, `EmailService` hoặc
`MailSender` thì scope đang bị đi quá xa.

## 3. Package và file cần tạo

Dùng package theo feature để phần email queue nằm cùng một khu vực:

```text
src/main/java/com/example/boilerplate/features/email/outbox/
├── entity/
│   ├── EmailOutbox.java
│   └── EmailOutboxStatus.java
├── model/
│   ├── CreateEmailOutboxCommand.java
│   └── EmailOutboxPayload.java
├── repository/
│   └── EmailOutboxRepository.java
└── service/
    └── EmailOutboxService.java
```

Thêm một migration mới và một integration test:

```text
src/main/resources/db/migration/V18__add_outbox_processing_ownership.sql
src/test/java/com/example/boilerplate/features/email/outbox/EmailOutboxPersistenceTest.java
```

Nếu project đã có migration sau V17 thì dùng số kế tiếp, không cố dùng V18.

## 4. Bước 0 — Tạo checkpoint trước khi code

Phần Outbox cũ vừa được xóa nhưng thay đổi hiện chưa commit. Trước khi bắt đầu Đợt 1, nên tạo một
commit checkpoint chỉ chứa việc xóa legacy runtime và hai file plan. Không đưa hai file log local vào
commit.

Mục đích: nếu triển khai sai, có thể quay lại đúng thời điểm “đã dọn sạch code cũ” mà không phải khôi
phục từng file.

## 5. Bước 1 — Migration ownership

V16 đã tạo bảng `outbox`; không tạo lại bảng. Migration mới chỉ bổ sung quyền sở hữu một attempt:

```sql
-- Hai cột này tạo "quyền sở hữu có thời hạn" cho một lần xử lý.
-- Row PENDING/QUEUED chưa có owner nên cả hai cột đều NULL.
-- Khi consumer claim row, nó ghi một UUID riêng và thời điểm lease hết hạn.
ALTER TABLE outbox
    ADD COLUMN processing_token UUID,
    ADD COLUMN lease_until TIMESTAMPTZ;

-- Reclaimer chỉ cần quét lease của các row đang PROCESSING, nên dùng partial index
-- để index nhỏ hơn và không chứa các row terminal như SENT/FAILED.
CREATE INDEX idx_outbox_processing_lease
    ON outbox (lease_until)
    WHERE status = 'PROCESSING';

-- Hỗ trợ tìm các row QUEUED bị kẹt lâu mà chưa được consumer claim.
CREATE INDEX idx_outbox_queued_updated
    ON outbox (updated_at)
    WHERE status = 'QUEUED';
```

Ý nghĩa:

- `processing_token`: UUID xác định worker đang sở hữu attempt hiện tại.
- `lease_until`: hạn sở hữu của worker đó.
- Hai cột nullable để code rollback về phiên bản chưa biết token/lease vẫn đọc được bảng.
- Index `PROCESSING` phục vụ tìm lease hết hạn ở đợt reclaimer.
- Index `QUEUED` phục vụ tìm row bị kẹt trước khi được consumer xử lý.

Chưa thêm default cho token/lease. Row mới ở trạng thái `PENDING` phải để hai cột này là `NULL`.

## 6. Bước 2 — Enum trạng thái

Tạo `EmailOutboxStatus` với đúng năm trạng thái:

```java
package com.example.boilerplate.features.email.outbox.entity;

/**
 * Trạng thái nghiệp vụ của một yêu cầu gửi email trong PostgreSQL.
 *
 * <p>PostgreSQL là nguồn sự thật cho state machine này. Trạng thái Redis Stream
 * hoặc số lần Redis giao message không được dùng để thay thế các giá trị bên dưới.</p>
 */
public enum EmailOutboxStatus {
    /** Đã lưu vào DB và đang chờ relay đưa sang Redis Stream. */
    PENDING,

    /** Relay đã tạo Redis entry, đang chờ một consumer nhận. */
    QUEUED,

    /** Một consumer đang sở hữu row bằng processing token và lease. */
    PROCESSING,

    /** Brevo đã chấp nhận email; đây là trạng thái terminal thành công. */
    SENT,

    /** Email lỗi permanent hoặc đã hết business retry. */
    FAILED
}
```

Hiểu state machine trước khi code:

```text
PENDING -> QUEUED -> PROCESSING -> SENT
                         |
                         +------> PENDING  (retryable)
                         |
                         +------> FAILED   (permanent/hết lượt)
```

Đợt 1 chỉ được tạo `PENDING`; chưa implement các transition còn lại.

## 7. Bước 3 — Payload và command

### 7.1 `CreateEmailOutboxCommand`

Command là dữ liệu caller truyền vào trước khi tạo outbox. Nó **không chứa** `idempotencyKey` vì key
phải do `EmailOutboxService` sinh, tránh caller tái sử dụng nhầm key của event khác.

Code hoàn chỉnh:

```java
package com.example.boilerplate.features.email.outbox.model;

import java.time.Instant;
import java.util.Map;

/**
 * Dữ liệu đầu vào để tạo một outbox event mới.
 *
 * <p>Command không nhận {@code idempotencyKey} từ caller. Service phải sinh key mới
 * cho từng event để caller không vô tình tái sử dụng key của một email khác.</p>
 *
 * @param eventType loại event để consumer chọn handler, ví dụ {@code EMAIL}
 * @param aggregateType loại business aggregate liên quan, có thể {@code null}
 * @param aggregateId ID business aggregate liên quan, có thể {@code null}
 * @param to địa chỉ email người nhận
 * @param templateName tên template email cần render
 * @param variables snapshot biến truyền vào template; có thể {@code null}
 * @param expiresAt thời điểm event hết giá trị, bắt buộc với OTP và có thể {@code null} với mail thường
 * @param maxRetries số lần business retry tối đa, không phải Redis delivery count
 */
public record CreateEmailOutboxCommand(
        String eventType,
        String aggregateType,
        Long aggregateId,
        String to,
        String templateName,
        Map<String, Object> variables,
        Instant expiresAt,
        int maxRetries
) {}
```

Quy ước:

- `eventType`: trong đợt này dùng `EMAIL`; đừng tạo registry/enum phức tạp trước khi có handler.
- `aggregateType`, `aggregateId`: nullable; dùng để truy dấu mail thuộc nghiệp vụ nào.
- `to`, `templateName`: bắt buộc có giá trị.
- `variables`: không được lưu `null`; đổi thành empty map khi caller không truyền.
- `expiresAt`: nullable với mail thường, bắt buộc khi sau này tích hợp OTP.
- `maxRetries`: phải lớn hơn hoặc bằng 0. Đợt này chỉ lưu, chưa sử dụng.

Không đặt Bean Validation annotation vào record nội bộ rồi kỳ vọng nó tự chạy. Đây chưa phải request
DTO của controller. Validate trực tiếp trong service bằng `Objects.requireNonNull`, `isBlank()` và
`IllegalArgumentException`.

### 7.2 `EmailOutboxPayload`

Payload là snapshot bất biến được lưu vào JSONB:

```java
package com.example.boilerplate.features.email.outbox.model;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Snapshot bất biến được serialize vào cột {@code outbox.payload} kiểu JSONB.
 *
 * <p>Mọi attempt của cùng một outbox row phải đọc lại payload này từ PostgreSQL.
 * Đặc biệt, {@code idempotencyKey} phải được giữ nguyên qua tất cả lần retry.</p>
 *
 * @param to địa chỉ email người nhận tại thời điểm tạo event
 * @param templateName template cần render
 * @param variables snapshot dữ liệu template
 * @param idempotencyKey key gửi sang Brevo để giảm gửi trùng
 * @param expiresAt thời điểm event hết giá trị; chủ yếu dùng cho OTP
 */
public record EmailOutboxPayload(
        String to,
        String templateName,
        Map<String, Object> variables,
        UUID idempotencyKey,
        Instant expiresAt
) {}
```

`idempotencyKey` được sinh một lần khi insert row. Mọi retry ở các đợt sau phải đọc lại chính key này
từ PostgreSQL; tuyệt đối không sinh key mới theo attempt.

## 8. Bước 4 — Entity `EmailOutbox`

Map entity vào bảng `outbox` hiện có. Các field cần map:

| Java field | DB column | Ghi chú |
|---|---|---|
| `id` | `id` | `IDENTITY` |
| `eventType` | `event_type` | bắt buộc |
| `aggregateType` | `aggregate_type` | nullable |
| `aggregateId` | `aggregate_id` | nullable |
| `payload` | `payload` | `JsonNode`, JSONB |
| `status` | `status` | `EnumType.STRING` |
| `retryCount` | `retry_count` | khởi tạo `0` |
| `maxRetries` | `max_retries` | lấy từ command |
| `nextRetryAt` | `next_retry_at` | lúc tạo đặt bằng thời điểm hiện tại |
| `lastError` | `last_error` | lúc tạo là `null` |
| `processingToken` | `processing_token` | lúc tạo là `null` |
| `leaseUntil` | `lease_until` | lúc tạo là `null` |
| `createdAt` | `created_at` | set ở `@PrePersist` |
| `updatedAt` | `updated_at` | set ở `@PrePersist/@PreUpdate` |

Đây là code hoàn chỉnh của entity cho Đợt 1:

```java
package com.example.boilerplate.features.email.outbox.entity;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Bản ghi nguồn sự thật cho một yêu cầu gửi email bất đồng bộ.
 *
 * <p>Row mới luôn bắt đầu ở trạng thái {@link EmailOutboxStatus#PENDING}.
 * Mọi chuyển trạng thái phải có điều kiện kiểm tra tại database để nhiều application
 * instance không cùng xử lý một row.</p>
 */
@Getter
@Entity
@Table(name = "outbox")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class EmailOutbox {

    /**
     * Khóa chính của row trong PostgreSQL.
     * Redis Stream chỉ cần mang ID này để consumer quay lại DB lấy payload và claim row.
     */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * Loại event dùng để định tuyến tới handler phù hợp, ví dụ {@code EMAIL}.
     * Đây không phải tên template; template cụ thể nằm trong {@link #payload}.
     */
    @Column(name = "event_type", nullable = false, length = 100)
    private String eventType;

    /**
     * Tên loại đối tượng nghiệp vụ đã phát sinh email, ví dụ {@code USER} hoặc {@code APPLICATION}.
     * Field này chỉ phục vụ truy vết, không phải foreign key và có thể {@code null}.
     */
    @Column(name = "aggregate_type", length = 50)
    private String aggregateType;

    /**
     * ID của đối tượng nghiệp vụ tương ứng với {@link #aggregateType}.
     * Dùng cùng aggregate type để tìm nguồn phát sinh email khi debug.
     */
    @Column(name = "aggregate_id")
    private Long aggregateId;

    /**
     * Snapshot email tại thời điểm business transaction được commit.
     * JSONB chứa người nhận, template, variables, idempotency key và thời hạn nếu có;
     * consumer luôn đọc payload từ DB thay vì tin dữ liệu copy trong Redis.
     */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "payload", nullable = false, columnDefinition = "jsonb")
    private JsonNode payload;

    /**
     * Trạng thái nghiệp vụ hiện tại của email trong state machine outbox.
     * Giá trị này nằm trong DB và không được suy ra từ Redis delivery count.
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private EmailOutboxStatus status;

    /**
     * Số attempt gửi qua provider đã thất bại.
     * Lỗi publish Redis không phải lỗi gửi email nên không tăng bộ đếm này.
     */
    @Column(name = "retry_count", nullable = false)
    private int retryCount;

    /**
     * Số business retry tối đa được phép trước khi chuyển sang {@code FAILED}.
     * Giới hạn này áp dụng cho lỗi provider, không áp dụng cho lỗi transport Redis.
     */
    @Column(name = "max_retries", nullable = false)
    private int maxRetries;

    /**
     * Giờ hẹn để row {@code PENDING} được đưa vào Redis Stream.
     *
     * <p>Chỉ đẩy row vào Redis khi thời gian hiện tại đã bằng hoặc vượt qua giờ hẹn:
     * {@code thời gian hiện tại >= nextRetryAt}. Ví dụ field này là 10:00:30 thì
     * lúc 10:00:20 chưa được đẩy; từ 10:00:30 trở đi mới được đẩy.</p>
     */
    @Column(name = "next_retry_at")
    private Instant nextRetryAt;

    /**
     * Mô tả lỗi gần nhất để debug và vận hành.
     * Field này không điều khiển state machine và không nên lưu toàn bộ stack trace quá dài.
     */
    @Column(name = "last_error", columnDefinition = "TEXT")
    private String lastError;

    /**
     * UUID chứng minh consumer nào đang sở hữu attempt {@code PROCESSING} hiện tại.
     * Mọi update hoàn tất attempt phải kèm token này để worker cũ không ghi đè worker mới.
     */
    @Column(name = "processing_token")
    private UUID processingToken;

    /**
     * Hạn sở hữu của {@link #processingToken}.
     * Sau thời điểm này, reclaimer có thể coi owner cũ đã chết và thu hồi row.
     */
    @Column(name = "lease_until")
    private Instant leaseUntil;

    /** Thời điểm row được tạo; dùng để audit, sắp xếp và đo tuổi event. */
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    /**
     * Thời điểm row thay đổi gần nhất.
     * Dùng để phát hiện row QUEUED/PROCESSING bị kẹt và phục vụ retention/monitoring.
     */
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /**
     * Tạo một outbox row mới với toàn bộ invariant của trạng thái PENDING.
     *
     * @param eventType loại event để consumer chọn handler
     * @param aggregateType loại business aggregate liên quan, có thể {@code null}
     * @param aggregateId ID business aggregate liên quan, có thể {@code null}
     * @param payload snapshot JSONB đã chứa idempotency key
     * @param maxRetries số business retry tối đa
     * @param now thời điểm event được tạo và có thể được relay lấy
     * @return outbox entity mới chưa persist
     * @throws NullPointerException nếu event type, payload hoặc thời điểm tạo là {@code null}
     * @throws IllegalArgumentException nếu event type blank hoặc max retries âm
     */
    public static EmailOutbox pending(
            String eventType,
            String aggregateType,
            Long aggregateId,
            JsonNode payload,
            int maxRetries,
            Instant now
    ) {
        Objects.requireNonNull(eventType, "eventType must not be null");
        Objects.requireNonNull(payload, "payload must not be null");
        Objects.requireNonNull(now, "now must not be null");

        if (eventType.isBlank()) {
            throw new IllegalArgumentException("eventType must not be blank");
        }
        if (maxRetries < 0) {
            throw new IllegalArgumentException("maxRetries must be greater than or equal to 0");
        }

        EmailOutbox outbox = new EmailOutbox();
        outbox.eventType = eventType;
        outbox.aggregateType = aggregateType;
        outbox.aggregateId = aggregateId;
        outbox.payload = payload;
        outbox.status = EmailOutboxStatus.PENDING;
        outbox.retryCount = 0;
        outbox.maxRetries = maxRetries;
        // Hẹn bằng "bây giờ" để row mới có thể được đưa vào Redis ngay lập tức.
        outbox.nextRetryAt = now;
        outbox.lastError = null;
        // Chỉ PROCESSING mới có owner; PENDING phải chưa thuộc consumer nào.
        outbox.processingToken = null;
        outbox.leaseUntil = null;
        return outbox;
    }

    /** Gán timestamp khi Hibernate insert entity lần đầu. */
    @PrePersist
    private void onCreate() {
        Instant now = Instant.now();
        if (createdAt == null) {
            createdAt = now;
        }
        updatedAt = now;
    }

    /** Cập nhật timestamp mỗi khi Hibernate flush một thay đổi của entity. */
    @PreUpdate
    private void onUpdate() {
        updatedAt = Instant.now();
    }
}
```

Điểm cần hiểu trong code trên:

- `@JdbcTypeCode(SqlTypes.JSON)` bảo Hibernate map `JsonNode` sang PostgreSQL `JSONB`.
- Dùng `Instant`, không dùng `LocalDateTime`, vì database dùng `TIMESTAMPTZ`.
- Không có `@Setter`; row chỉ được sinh qua `pending()`, nên caller không thể tự gán `SENT/FAILED`.
- `nextRetryAt = now` nghĩa là row mới có thể được relay lấy ngay ở đợt sau.
- `createdAt/updatedAt` được set ở entity để object sau `save` có timestamp nhất quán, không phải đợi
  đọc lại database default.
- `processingToken/leaseUntil` cố ý là `null`; chúng chỉ được gán khi consumer claim một attempt.

Đừng viết method `markQueued`, `markSent`, `markFailed` ở Đợt 1. Các transition này cần atomic SQL và
ownership token; thêm sớm rất dễ tạo method đổi trạng thái chỉ trong memory nhưng không chống race.

## 9. Bước 5 — Repository tối thiểu

Repository ở Đợt 1 cố ý rất nhỏ:

```java
package com.example.boilerplate.features.email.outbox.repository;

import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Truy cập bảng {@code outbox}.
 *
 * <p>Các thao tác lock, claim và chuyển trạng thái có cạnh tranh phải được thực hiện
 * bằng query có điều kiện tại database, không dựa vào việc đọc entity rồi kiểm tra
 * trạng thái trong memory.</p>
 */
public interface EmailOutboxRepository extends JpaRepository<EmailOutbox, Long> {
}
```

Chưa thêm query `findPending`, `claim`, `SKIP LOCKED` hoặc `@Modifying`. Query relay và atomic claim sẽ
được thiết kế khi mở đợt tương ứng; viết trước thường dẫn tới đổi hai lần.

## 10. Bước 6 — Service tạo `PENDING`

`EmailOutboxService` có hai dependency:

- `EmailOutboxRepository`
- `ObjectMapper`

Luồng của method `enqueue`:

```text
validate command
    -> UUID.randomUUID()
    -> tạo EmailOutboxPayload
    -> ObjectMapper.valueToTree(payload)
    -> EmailOutbox.pending(...)
    -> repository.save(...)
    -> trả về entity vừa tạo
```

Code hoàn chỉnh:

```java
package com.example.boilerplate.features.email.outbox.service;

import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import com.example.boilerplate.features.email.outbox.model.CreateEmailOutboxCommand;
import com.example.boilerplate.features.email.outbox.model.EmailOutboxPayload;
import com.example.boilerplate.features.email.outbox.repository.EmailOutboxRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Tạo email outbox event trong cùng transaction với thay đổi nghiệp vụ.
 *
 * <p>Service này chỉ ghi PostgreSQL. Nó cố ý không gọi Redis hoặc Brevo để nếu
 * transaction rollback thì cả business data và outbox event cùng rollback.</p>
 */
@Service
@RequiredArgsConstructor
public class EmailOutboxService {

    private final EmailOutboxRepository repository;
    private final ObjectMapper objectMapper;

    /**
     * Tạo một outbox row PENDING và tham gia transaction hiện tại của caller.
     *
     * <p>{@link Propagation#MANDATORY} làm method fail ngay nếu caller chưa mở
     * transaction, nhờ đó không thể vô tình commit outbox tách khỏi business data.</p>
     *
     * @param command snapshot dữ liệu email cần lưu
     * @return entity vừa được persist
     * @throws IllegalTransactionStateException nếu không có transaction hiện hành
     * @throws NullPointerException nếu command là {@code null}
     * @throws IllegalArgumentException nếu field bắt buộc blank hoặc max retries âm
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public EmailOutbox enqueue(CreateEmailOutboxCommand command) {
        Objects.requireNonNull(command, "command must not be null");

        // Validate trước khi sinh key hoặc chạm DB để input sai không tạo side effect.
        String eventType = requireNotBlank(command.eventType(), "eventType");
        String to = requireNotBlank(command.to(), "to");
        String templateName = requireNotBlank(command.templateName(), "templateName");

        if (command.maxRetries() < 0) {
            throw new IllegalArgumentException("maxRetries must be greater than or equal to 0");
        }

        // Copy map để caller không thể sửa snapshot sau khi gọi enqueue().
        Map<String, Object> variables = command.variables() == null
                ? Map.of()
                : Map.copyOf(command.variables());

        // Key sinh đúng một lần cho event và được lưu trong DB để mọi retry reuse.
        EmailOutboxPayload payload = new EmailOutboxPayload(
                to,
                templateName,
                variables,
                UUID.randomUUID(),
                command.expiresAt()
        );

        // Entity lưu JsonNode để Hibernate map trực tiếp sang PostgreSQL JSONB.
        JsonNode payloadJson = objectMapper.valueToTree(payload);
        Instant now = Instant.now();

        EmailOutbox outbox = EmailOutbox.pending(
                eventType,
                command.aggregateType(),
                command.aggregateId(),
                payloadJson,
                command.maxRetries(),
                now
        );

        return repository.save(outbox);
    }

    /** Trả về chuỗi hợp lệ hoặc ném lỗi với tên field rõ ràng. */
    private static String requireNotBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return value;
    }
}
```

Không thêm `try/catch` quanh `valueToTree()` hoặc `repository.save()`. Nếu tạo payload/insert lỗi thì
exception phải thoát ra để transaction nghiệp vụ rollback.

Vì sao dùng `MANDATORY`:

- Outbox chỉ có ý nghĩa khi nó cùng transaction với business change.
- Nếu ai đó gọi từ controller/non-transactional code, ứng dụng fail ngay thay vì âm thầm tạo một
  transaction riêng và phá tính atomic.
- API test ở đợt sau sẽ gọi nó qua một test service có `@Transactional`.

Validation tối thiểu:

- command khác `null`;
- `eventType`, `to`, `templateName` khác null và không blank;
- `maxRetries >= 0`;
- nếu `variables == null`, dùng `Map.of()`;
- copy variables trước khi lưu (`Map.copyOf`) để caller không thay đổi snapshot trong cùng request.

Không catch exception của repository. Nếu serialize hoặc insert lỗi, để exception propagate để toàn bộ
business transaction rollback.

## 11. Bước 7 — Integration test bằng PostgreSQL thật

Project đã có Testcontainers PostgreSQL. Không dùng H2 vì cần kiểm tra JSONB, Flyway và kiểu
`TIMESTAMPTZ` thật.

Test có thể dùng:

- `@DataJpaTest`
- `@Testcontainers`
- `PostgreSQLContainer<?>`
- `@DynamicPropertySource`
- `@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)`
- `@Import` cho `EmailOutboxService` và một `ObjectMapper` test bean nếu slice không có sẵn.

### Code integration test hoàn chỉnh

```java
package com.example.boilerplate.features.email.outbox;

import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import com.example.boilerplate.features.email.outbox.entity.EmailOutboxStatus;
import com.example.boilerplate.features.email.outbox.model.CreateEmailOutboxCommand;
import com.example.boilerplate.features.email.outbox.repository.EmailOutboxRepository;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Integration test persistence của Email Outbox trên PostgreSQL thật.
 *
 * <p>Không dùng H2 vì test cần xác nhận Flyway, JSONB và TIMESTAMPTZ hoạt động
 * giống môi trường chạy thật.</p>
 */
@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true"
})
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({
        EmailOutboxService.class,
        EmailOutboxPersistenceTest.JacksonTestConfiguration.class
})
class EmailOutboxPersistenceTest {

    /** Database cô lập; test không bao giờ chạm PostgreSQL dev của máy. */
    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("findjob_outbox_test")
                    .withUsername("test")
                    .withPassword("test");

    /** Ghi đè datasource của Spring bằng địa chỉ ngẫu nhiên do Testcontainers cấp. */
    @DynamicPropertySource
    static void configurePostgres(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private EmailOutboxService service;

    @Autowired
    private EmailOutboxRepository repository;

    @PersistenceContext
    private EntityManager entityManager;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void enqueueCreatesPendingRowWithExpectedInvariant() {
        EmailOutbox saved = service.enqueue(validCommand());
        repository.flush();
        // Xóa persistence context để findById buộc đọc lại row và JSONB từ PostgreSQL.
        entityManager.clear();

        EmailOutbox persisted = repository.findById(saved.getId()).orElseThrow();
        JsonNode payload = persisted.getPayload();

        assertThat(persisted.getId()).isNotNull();
        assertThat(persisted.getStatus()).isEqualTo(EmailOutboxStatus.PENDING);
        assertThat(persisted.getRetryCount()).isZero();
        assertThat(persisted.getMaxRetries()).isEqualTo(5);
        assertThat(persisted.getNextRetryAt()).isNotNull();
        assertThat(persisted.getProcessingToken()).isNull();
        assertThat(persisted.getLeaseUntil()).isNull();
        assertThat(persisted.getLastError()).isNull();

        assertThat(payload.path("to").asText()).isEqualTo("alice@example.com");
        assertThat(payload.path("templateName").asText()).isEqualTo("welcome");
        assertThat(payload.path("variables").path("username").asText()).isEqualTo("Alice");
        assertThatCodeIsUuid(payload.path("idempotencyKey").asText());
    }

    @Test
    void eachEventGetsDifferentIdempotencyKey() {
        EmailOutbox first = service.enqueue(validCommand());
        EmailOutbox second = service.enqueue(validCommand());

        String firstKey = first.getPayload().path("idempotencyKey").asText();
        String secondKey = second.getPayload().path("idempotencyKey").asText();

        assertThat(firstKey).isNotBlank();
        assertThat(secondKey).isNotBlank();
        assertThat(firstKey).isNotEqualTo(secondKey);
    }

    @Test
    void invalidInputDoesNotCreateRow() {
        long countBefore = repository.count();

        CreateEmailOutboxCommand invalid = new CreateEmailOutboxCommand(
                "EMAIL",
                "USER",
                42L,
                " ",
                "welcome",
                Map.of("username", "Alice"),
                null,
                5
        );

        assertThatThrownBy(() -> service.enqueue(invalid))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("to must not be blank");

        assertThat(repository.count()).isEqualTo(countBefore);
    }

    @Test
    void enqueueRequiresExistingTransaction() {
        // @DataJpaTest tự mở transaction; tạm suspend nó để kiểm tra MANDATORY thật sự.
        TransactionTemplate withoutTransaction = new TransactionTemplate(transactionManager);
        withoutTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);

        withoutTransaction.executeWithoutResult(ignored ->
                assertThatThrownBy(() -> service.enqueue(validCommand()))
                        .isInstanceOf(IllegalTransactionStateException.class)
        );
    }

    private static CreateEmailOutboxCommand validCommand() {
        return new CreateEmailOutboxCommand(
                "EMAIL",
                "USER",
                42L,
                "alice@example.com",
                "welcome",
                Map.of("username", "Alice"),
                null,
                5
        );
    }

    private static void assertThatCodeIsUuid(String value) {
        assertThat(UUID.fromString(value)).isNotNull();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class JacksonTestConfiguration {

        /** ObjectMapper tối thiểu có Java Time module để serialize Instant trong payload. */
        @Bean
        ObjectMapper testObjectMapper() {
            return JsonMapper.builder()
                    .findAndAddModules()
                    .build();
        }
    }
}
```

Bốn test trên lần lượt chứng minh:

1. Row mới giữ đúng invariant `PENDING` và JSONB đọc lại được.
2. Idempotency key thuộc về event, không thuộc về nội dung email.
3. Validation xảy ra trước insert.
4. `enqueue()` không thể chạy ngoài transaction nghiệp vụ.

## 12. Tự kiểm tra sau khi code

Chạy Java 21:

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-21'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
./mvnw.cmd -DskipTests compile
./mvnw.cmd -Dtest=EmailOutboxPersistenceTest test
```

Quét để chắc chắn chưa lấn sang Đợt 2:

```powershell
rg -n "StringRedisTemplate|RedisTemplate|EmailService|MailSender" `
  src/main/java/com/example/boilerplate/features/email/outbox
```

Kết quả mong đợi của lệnh `rg`: không có output.

## 13. Tiêu chí hoàn thành Đợt 1

Chỉ coi Đợt 1 hoàn thành khi đủ tất cả:

- [x] Migration mới chạy thành công trên PostgreSQL.
- [x] Không sửa V16/V17.
- [x] Entity map được JSONB và `TIMESTAMPTZ`.
- [x] Row mới luôn là `PENDING`, `retry_count = 0`.
- [x] `processing_token` và `lease_until` của row mới là `NULL`.
- [x] `idempotencyKey` nằm trong payload, là UUID và mỗi event chỉ sinh một lần.
- [x] `enqueue` bắt buộc tham gia transaction có sẵn.
- [x] Input lỗi không insert row.
- [x] Compile thành công.
- [x] Bốn integration test bắt buộc pass.
- [x] Chưa có bất kỳ code Redis/Brevo/consumer/scheduler nào.

## 14. Khi code xong cần gửi gì để review

Gửi yêu cầu: **“Review Đợt 1”**.

Giữ nguyên working tree để có thể kiểm tra:

- migration mới;
- entity/model/repository/service;
- integration test;
- output test nếu môi trường Docker có vấn đề.

Mình sẽ kiểm tra invariant, transaction boundary, JSONB mapping, migration và test. Nếu có lỗi thì chỉ
sửa trong scope Đợt 1. Khi toàn bộ exit criteria đạt, file này mới được cập nhật để mở Đợt 2.

---

# Đợt 2 — DB relay → Redis Stream

## 15. Mục tiêu của đợt này

Sau Đợt 2, hệ thống có luồng:

```text
PostgreSQL row PENDING đã tới nextRetryAt
        ↓
relay lock row bằng FOR UPDATE SKIP LOCKED
        ↓
Redis XADD {outboxId, eventType}
        ↓
PostgreSQL PENDING → QUEUED
```

PostgreSQL vẫn giữ payload và trạng thái. Redis Stream chỉ chứa định danh để consumer ở đợt sau quay
lại DB claim row và đọc payload.

## 16. Những thứ không được làm trong Đợt 2

- Không tạo consumer group.
- Không đọc Stream bằng `XREADGROUP`.
- Không gọi `EmailService`, `MailSender` hoặc Brevo.
- Không ACK Redis entry.
- Không xử lý PEL, reclaim hoặc DLQ.
- Không tăng `retryCount` khi Redis lỗi.
- Không copy payload hoặc `maxRetries` vào Redis.

Đợt này chỉ xây đường **DB → Redis**. Đường **Redis → consumer → Brevo** vẫn bị khóa.

## 17. File cần tạo và file cần sửa

Tạo mới:

```text
src/main/java/com/example/boilerplate/features/email/outbox/
├── config/
│   └── EmailOutboxProperties.java
├── producer/
│   └── EmailOutboxStreamProducer.java
├── scheduler/
│   └── EmailOutboxRelayScheduler.java
└── service/
    └── EmailOutboxRelayService.java

src/test/java/com/example/boilerplate/features/email/outbox/
├── EmailOutboxRelayIntegrationTest.java
└── EmailOutboxRelayServiceTest.java
```

Sửa:

```text
src/main/java/com/example/boilerplate/features/email/outbox/entity/EmailOutbox.java
src/main/java/com/example/boilerplate/features/email/outbox/repository/EmailOutboxRepository.java
src/main/resources/application.yml
```

Không cần migration mới. V16 đã có index PENDING phù hợp và V18 đã có ownership columns.

## 18. Hai failure window phải chấp nhận

Không có transaction chung giữa PostgreSQL và Redis, nên relay là at-least-once:

### XADD thành công nhưng DB commit thất bại

Redis có entry nhưng DB vẫn `PENDING`. Lần relay sau có thể tạo entry trùng. Đây là hành vi được chấp
nhận; consumer phải claim DB atomically để chỉ một entry được gửi mail.

### Redis đã nhận XADD nhưng client timeout

Relay không biết Redis đã nhận hay chưa nên giữ row `PENDING` và thử lại sau. Trường hợp này cũng có thể
tạo duplicate entry. Không được mark `FAILED` vì chưa có lần gọi Brevo nào.

## 19. Bước 1 — Configuration properties

Tạo `EmailOutboxProperties.java`:

```java
package com.example.boilerplate.features.email.outbox.config;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * Cấu hình cho relay và consumer của hệ thống Email Outbox.
 */
@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "app.email-outbox")
public class EmailOutboxProperties {

    /** Redis key của Stream chứa các email attempt đang chờ consumer. */
    @NotBlank
    private String streamKey = "findjob:email:outbox";

    /** Số row PENDING tối đa được lock và publish trong một transaction relay. */
    @Min(1)
    private int relayBatchSize = 100;

    /** Khoảng nghỉ trước khi thử publish lại sau lỗi Redis; không phải business backoff. */
    @NotNull
    private Duration relayFailureDelay = Duration.ofSeconds(5);

    /** Khoảng nghỉ giữa hai lần scheduler chạy relay. */
    @Min(100)
    private long relayIntervalMs = 1_000;
}
```

Project đã có `@ConfigurationPropertiesScan` trong application class nên không cần tạo thêm config bean.

Thêm dưới key `app:` trong `application.yml`:

```yaml
app:
  email-outbox:
    stream-key: ${EMAIL_OUTBOX_STREAM_KEY:findjob:email:outbox}
    relay-batch-size: ${EMAIL_OUTBOX_RELAY_BATCH_SIZE:100}
    relay-failure-delay: ${EMAIL_OUTBOX_RELAY_FAILURE_DELAY:5s}
    relay-interval-ms: ${EMAIL_OUTBOX_RELAY_INTERVAL_MS:1000}
```

Không thêm consumer group, consumer name hoặc reclaim config ở đợt này vì chưa có code sử dụng chúng.

## 20. Bước 2 — Transition trên entity

Thêm các method sau vào `EmailOutbox`, trước `@PrePersist`:

```java
/**
 * Xác nhận Redis entry đã được tạo và chuyển row sang trạng thái chờ consumer.
 *
 * <p>Method chỉ được gọi khi row PENDING đang bị relay giữ row lock.</p>
 *
 * @throws IllegalStateException nếu row không còn ở trạng thái PENDING
 */
public void markQueued() {
    requireStatus(EmailOutboxStatus.PENDING);
    status = EmailOutboxStatus.QUEUED;
    nextRetryAt = null;
    lastError = null;
}

/**
 * Ghi nhận một lần XADD Redis thất bại và hẹn thời điểm thử XADD lại.
 *
 * <p>Row vẫn giữ trạng thái PENDING. Method chỉ đổi giờ hẹn và lưu thông báo lỗi;
 * retryCount không tăng vì email chưa được gửi tới Brevo.</p>
 *
 * @param nextPublishAt thời điểm sớm nhất được thử XADD lại
 * @param redisError mô tả lỗi Redis gần nhất
 * @throws IllegalStateException nếu row không còn ở trạng thái PENDING
 */
public void markRedisPushFailed(Instant nextPublishAt, String redisError) {
    requireStatus(EmailOutboxStatus.PENDING);
    nextRetryAt = Objects.requireNonNull(nextPublishAt, "nextPublishAt must not be null");
    lastError = redisError;
}

/** Bảo vệ state machine khỏi transition sai trạng thái. */
private void requireStatus(EmailOutboxStatus expected) {
    if (status != expected) {
        throw new IllegalStateException(
                "Expected status " + expected + " but was " + status
        );
    }
}
```

`markQueued()` đặt `nextRetryAt = null` vì giờ hẹn chỉ có ý nghĩa khi row đang `PENDING`.

## 21. Bước 3 — Repository lock các row đã tới giờ

Thay nội dung `EmailOutboxRepository` bằng:

```java
package com.example.boilerplate.features.email.outbox.repository;

import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;

/** Truy cập và claim các row trong bảng {@code outbox}. */
public interface EmailOutboxRepository extends JpaRepository<EmailOutbox, Long> {

    /**
     * Lock một batch row PENDING đã tới giờ publish.
     *
     * <p>{@code SKIP LOCKED} cho phép nhiều application instance chạy relay đồng thời:
     * instance sau bỏ qua row đang bị instance trước giữ thay vì chờ lock.</p>
     *
     * @param now thời điểm dùng để xác định row đã tới giờ
     * @param batchSize số row tối đa cần lock
     * @return các row đã được transaction hiện tại giữ row lock
     */
    @Query(value = """
            SELECT *
            FROM outbox
            WHERE status = 'PENDING'
              AND (next_retry_at IS NULL OR next_retry_at <= :now)
            ORDER BY next_retry_at NULLS FIRST, created_at
            LIMIT :batchSize
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<EmailOutbox> findAndLockPendingEmailsReadyForRedis(
            @Param("now") Instant now,
            @Param("batchSize") int batchSize
    );
}
```

Method này bắt buộc được gọi bên trong transaction. Row lock phải sống cho tới khi XADD xong và trạng
thái DB được đổi sang `QUEUED`.

## 22. Bước 4 — Redis Stream producer

Tạo `EmailOutboxStreamProducer.java`:

```java
package com.example.boilerplate.features.email.outbox.producer;

import com.example.boilerplate.features.email.outbox.config.EmailOutboxProperties;
import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StringRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Objects;

/**
 * Ghi entry vào Redis Stream của hệ Email Outbox.
 *
 * <p>Class có hai nhiệm vụ tách biệt và không được lẫn vào nhau:</p>
 *
 * <ul>
 *   <li>{@link #pushEmailToRedis}: đưa một row còn sống vào stream chính để worker gửi mail;</li>
 *   <li>{@link #pushToTransportDlq}: chép một entry hỏng sang stream DLQ để lưu dấu vết.</li>
 * </ul>
 *
 * <p>Producer chỉ XADD. Nó không XACK, không claim, không quyết định entry nào bị bỏ. Nhờ vậy thứ tự
 * "ghi xong rồi mới xử lý tiếp" luôn nằm ở caller, nơi nhìn thấy được cả hai bước.</p>
 */
@Component
@RequiredArgsConstructor
public class EmailOutboxStreamProducer {

    /** Client Redis dùng để XADD entry vào Stream. */
    private final StringRedisTemplate redisTemplate;

    /** Cấu hình chứa stream key của outbox. */
    private final EmailOutboxProperties properties;

    /**
     * Tạo một Redis Stream entry cho outbox row đã persist.
     *
     * <p>Entry chỉ mang định danh. Payload, retry policy và trạng thái vẫn được đọc
     * từ PostgreSQL để Redis không trở thành nguồn sự thật thứ hai.</p>
     *
     * @param outbox row cần đưa sang Stream
     * @return Redis record ID do XADD tạo
     * @throws NullPointerException nếu outbox chưa có database ID
     * @throws IllegalStateException nếu Redis không trả record ID
     */
    public RecordId pushEmailToRedis(EmailOutbox outbox) {
        Objects.requireNonNull(outbox, "outbox must not be null");
        Long outboxId = Objects.requireNonNull(outbox.getId(), "outbox.id must not be null");

        // Record chỉ mang hai trường định danh, không mang nội dung email. Payload thật nằm trong
        // cột payload của PostgreSQL, nên nếu ai đó sửa row giữa hai lần thử thì lần sau tự động
        // dùng bản mới. Nếu chép nội dung vào Redis, bản sao trong stream sẽ cũ dần và trở thành
        // nguồn sự thật thứ hai. withStreamKey gắn luôn key đích để lần add() bên dưới không cần
        // truyền lại.
        StringRecord record = StringRecord.of(Map.of(
                "outboxId", outboxId.toString(),
                "eventType", outbox.getEventType()
        )).withStreamKey(properties.getStreamKey());

        // XADD. Trả về null nghĩa là Redis không cấp được ID — coi là thất bại, không được im lặng
        // cho qua vì caller dựa vào việc "có ID" để biết row đã thực sự vào stream hay chưa.
        RecordId recordId = redisTemplate.opsForStream().add(record);

        if (recordId == null) {
            throw new IllegalStateException("Redis XADD returned no record ID");
        }
        
        return recordId;
    }
}
```

Không dùng `MAXLEN`/`XTRIM` ở đây. Trim Stream khi chưa có consumer/reclaimer có thể xóa entry mà row DB
vẫn đang `QUEUED`. Retention sẽ được thêm sau khi recovery path đã tồn tại.

## 23. Bước 5 — Relay service

Tạo `EmailOutboxRelayService.java`:

```java
package com.example.boilerplate.features.email.outbox.service;

import com.example.boilerplate.features.email.outbox.config.EmailOutboxProperties;
import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import com.example.boilerplate.features.email.outbox.producer.EmailOutboxStreamProducer;
import com.example.boilerplate.features.email.outbox.repository.EmailOutboxRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

/** Chuyển các outbox row đã tới giờ từ PostgreSQL sang Redis Stream. */
@Slf4j
@Service
@RequiredArgsConstructor
public class EmailOutboxRelayService {

    private final EmailOutboxRepository repository;
    private final EmailOutboxStreamProducer producer;
    private final EmailOutboxProperties properties;

    /**
     * Lock và publish tối đa một batch row PENDING.
     *
     * <p>Row lock được giữ trong suốt XADD và update trạng thái. Nếu Redis lỗi,
     * row vẫn PENDING, retryCount không đổi và lần publish tiếp theo được hẹn lại.</p>
     *
     * @return số row đã XADD thành công và được chuyển sang QUEUED
     */
    @Transactional
    public int pushPendingEmailBatchToRedis() {

        // Lấy 1 batch các outbox đang có trạng thái pending trong database
        List<EmailOutbox> batch = repository.findAndLockPendingEmailsReadyForRedis(
                Instant.now(),
                properties.getRelayBatchSize()
        );

        // đếm số lượng các outbox được đẩy vào redis stream
        int published = 0;
        for (EmailOutbox outbox : batch) {
            try {

                // Đẩy outbox vào Redis Stream
                RecordId recordId = producer.pushEmailToRedis(outbox);

                // Đánh dấu outbox đã được publish thành công
                outbox.markQueued();

                // tăng số lượng các outbox đã được thêm vào redis thành công
                published++;

                log.debug("Published outboxId={} as Redis recordId={}",
                        outbox.getId(), recordId.getValue());
            } catch (DataAccessException exception) {
                // Thiết lập thời điểm sẽ được publish lại cho outbox khi thao tác update status
                // thành QUEUED thất bại
                Instant nextPublishAt = Instant.now().plus(properties.getRelayFailureDelay());

                // Lấy lí do fail từ exception
                String reason = summarize(exception);

                // Cập nhật outbox trong db với thời điểm sẽ được publish lại vào redis + lí do fail
                outbox.markRedisPushFailed(nextPublishAt, reason);

                log.warn("Cannot publish outboxId={} to Redis; nextPublishAt={}, reason={}",
                        outbox.getId(), nextPublishAt, reason);

                // Lỗi do SQL hoặc Redis -> dừng vòng lặp để không giữ DB Lock qua nhiều lần
                // timout liên tiếp
                break;
            }
        }

        return published;
    }

    /** Lấy thông báo nguyên nhân gần nhất nhưng không lưu toàn bộ stack trace vào DB. */
    private static String summarize(DataAccessException exception) {
        String message = exception.getMostSpecificCause().getMessage();
        return message == null || message.isBlank()
                ? exception.getClass().getSimpleName()
                : message;
    }
}
```

Không gọi `repository.save()` trong loop. Các row từ query đang là managed entities; Hibernate dirty
checking sẽ flush thay đổi khi transaction commit.

## 24. Bước 6 — Scheduler

Tạo `EmailOutboxRelayScheduler.java`:

```java
package com.example.boilerplate.features.email.outbox.scheduler;

import com.example.boilerplate.features.email.outbox.service.EmailOutboxRelayService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Kích hoạt relay theo chu kỳ cố định sau khi lần chạy trước hoàn tất. */
@Slf4j
@Component
@RequiredArgsConstructor
public class EmailOutboxRelayScheduler {

    private final EmailOutboxRelayService relayService;

    /**
     * Đẩy một batch email PENDING vào Redis theo chu kỳ.
     *
     * <p>{@code fixedDelay} được tính sau khi lần chạy trước kết thúc. Với giá trị
     * mặc định 1000 ms, method hoàn tất xong thì chờ 1 giây mới chạy lần tiếp theo.</p>
     */
    @Scheduled(fixedDelayString = "${app.email-outbox.relay-interval-ms:1000}")
    public void runRedisPushTask() {
        try {
            int pushedCount = relayService.pushPendingEmailBatchToRedis();
            if (pushedCount > 0) {
                // Không log khi không có email cần publish, tránh tạo log không cần thiết mỗi lần Scheduler chạy.
                log.debug("Pushed {} pending email(s) to Redis Stream", pushedCount);
            }
        } catch (RuntimeException exception) {
            // Ghi lại lỗi của lần chạy hiện tại với ngữ cảnh Email Outbox.
            log.error("Cannot push pending email batch to Redis", exception);
        }
    }
}
```

Project đã bật `@EnableScheduling`, vì vậy không thêm annotation này lần thứ hai.

`${app.email-outbox.relay-interval-ms:1000}` có nghĩa là đọc cấu hình
`app.email-outbox.relay-interval-ms`; nếu không có thì dùng `1000` milliseconds.

`try/catch` ở đây dùng để ghi lỗi của lần chạy hiện tại với ngữ cảnh Email Outbox. Nó không có
nhiệm vụ “giữ scheduler sống”; Spring vẫn lập lịch chu kỳ tiếp theo. Nếu DB lỗi, transaction rollback;
lỗi XADD Redis thông thường đã được `EmailOutboxRelayService` xử lý bằng cách giữ row `PENDING`
và hẹn lần thử tiếp theo.

## 25. Bước 7 — Integration test PostgreSQL + Redis

Tạo `EmailOutboxRelayIntegrationTest.java`:

```java
package com.example.boilerplate.features.email.outbox;

import com.example.boilerplate.features.email.outbox.config.EmailOutboxProperties;
import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import com.example.boilerplate.features.email.outbox.entity.EmailOutboxStatus;
import com.example.boilerplate.features.email.outbox.model.CreateEmailOutboxCommand;
import com.example.boilerplate.features.email.outbox.producer.EmailOutboxStreamProducer;
import com.example.boilerplate.features.email.outbox.repository.EmailOutboxRepository;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxRelayService;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Kiểm tra relay bằng PostgreSQL và Redis thật trong hai container cô lập. */
@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "app.email-outbox.stream-key=test:email:outbox",
        "app.email-outbox.relay-batch-size=10",
        "app.email-outbox.relay-failure-delay=5s",
        "app.email-outbox.relay-interval-ms=1000"
})
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ImportAutoConfiguration(RedisAutoConfiguration.class)
@EnableConfigurationProperties(EmailOutboxProperties.class)
@Import({
        EmailOutboxService.class,
        EmailOutboxStreamProducer.class,
        EmailOutboxRelayService.class,
        EmailOutboxRelayIntegrationTest.JacksonTestConfiguration.class
})
class EmailOutboxRelayIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("findjob_outbox_relay_test")
                    .withUsername("test")
                    .withPassword("test")
                    // Native query dùng FROM outbox nên connection phải giữ cùng schema với Flyway.
                    .withUrlParam("currentSchema", "find-job");

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
                    .withExposedPorts(6379);

    /** Gắn cả datasource và Redis client vào container tương ứng. */
    @DynamicPropertySource
    static void configureContainers(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);

        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", REDIS::getFirstMappedPort);
        registry.add("spring.data.redis.password", () -> "");
        registry.add("spring.data.redis.database", () -> 0);
    }

    @Autowired
    private EmailOutboxService outboxService;

    @Autowired
    private EmailOutboxRelayService relayService;

    @Autowired
    private EmailOutboxRepository repository;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private EmailOutboxProperties properties;

    @PersistenceContext
    private EntityManager entityManager;

    @BeforeEach
    void clearStream() {
        redisTemplate.delete(properties.getStreamKey());
    }

    @Test
    void pendingRowReadyForPublishIsAddedToStreamAndMarkedQueued() {
        EmailOutbox saved = outboxService.enqueue(validCommand());
        repository.flush();

        int published = relayService.pushPendingEmailBatchToRedis();
        repository.flush();
        entityManager.clear();

        EmailOutbox persisted = repository.findById(saved.getId()).orElseThrow();
        assertThat(published).isEqualTo(1);
        assertThat(persisted.getStatus()).isEqualTo(EmailOutboxStatus.QUEUED);
        assertThat(persisted.getRetryCount()).isZero();
        assertThat(persisted.getNextRetryAt()).isNull();
        assertThat(persisted.getLastError()).isNull();

        StreamOperations<String, String, String> stream = redisTemplate.opsForStream();
        List<MapRecord<String, String, String>> records =
                stream.range(properties.getStreamKey(), Range.unbounded());

        assertThat(records).hasSize(1);
        Map<String, String> fields = records.getFirst().getValue();
        assertThat(fields).containsExactlyInAnyOrderEntriesOf(Map.of(
                "outboxId", saved.getId().toString(),
                "eventType", "EMAIL"
        ));
        assertThat(fields).doesNotContainKeys("payload", "maxRetries", "retryCount");
    }

    @Test
    void pendingRowBeforeNextRetryAtIsNotPublished() {
        EmailOutbox saved = outboxService.enqueue(validCommand());
        Instant future = Instant.now().plusSeconds(60);
        saved.markRedisPushFailed(future, "wait before next Redis publish");
        repository.flush();

        int published = relayService.pushPendingEmailBatchToRedis();

        assertThat(published).isZero();
        assertThat(saved.getStatus()).isEqualTo(EmailOutboxStatus.PENDING);
        assertThat(saved.getNextRetryAt()).isEqualTo(future);
        assertThat(redisTemplate.opsForStream().size(properties.getStreamKey())).isZero();
    }

    private static CreateEmailOutboxCommand validCommand() {
        return new CreateEmailOutboxCommand(
                "EMAIL",
                "USER",
                42L,
                "alice@example.com",
                "welcome",
                Map.of("username", "Alice"),
                null,
                5
        );
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class JacksonTestConfiguration {

        /** ObjectMapper có Java Time module để serialize Instant trong payload. */
        @Bean
        ObjectMapper testObjectMapper() {
            return JsonMapper.builder()
                    .findAndAddModules()
                    .build();
        }
    }
}
```

Test đầu chứng minh Redis entry chỉ có hai field định danh. Test thứ hai chứng minh `nextRetryAt` thật sự
chặn relay trước giờ hẹn.

## 26. Bước 8 — Unit test khi Redis lỗi

Tạo `EmailOutboxRelayServiceTest.java`:

```java
package com.example.boilerplate.features.email.outbox;

import com.example.boilerplate.features.email.outbox.config.EmailOutboxProperties;
import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import com.example.boilerplate.features.email.outbox.entity.EmailOutboxStatus;
import com.example.boilerplate.features.email.outbox.producer.EmailOutboxStreamProducer;
import com.example.boilerplate.features.email.outbox.repository.EmailOutboxRepository;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxRelayService;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Kiểm tra transport failure không tiêu business retry. */
@ExtendWith(MockitoExtension.class)
class EmailOutboxRelayServiceTest {

    @Mock
    private EmailOutboxRepository repository;

    @Mock
    private EmailOutboxStreamProducer producer;

    @Test
    void redisFailureKeepsPendingWithoutIncreasingRetryCountAndStopsBatch() {
        EmailOutboxProperties properties = new EmailOutboxProperties();
        properties.setRelayBatchSize(10);
        properties.setRelayFailureDelay(Duration.ofSeconds(5));

        EmailOutboxRelayService relayService =
                new EmailOutboxRelayService(repository, producer, properties);

        Instant dueAt = Instant.now().minusSeconds(1);
        EmailOutbox first = pendingEvent(dueAt);
        EmailOutbox second = pendingEvent(dueAt);

        when(repository.findAndLockPendingEmailsReadyForRedis(any(Instant.class), eq(10)))
                .thenReturn(List.of(first, second));
        when(producer.pushEmailToRedis(first))
                .thenThrow(new RedisConnectionFailureException("redis unavailable"));

        Instant beforeRelay = Instant.now();
        int published = relayService.pushPendingEmailBatchToRedis();

        assertThat(published).isZero();
        assertThat(first.getStatus()).isEqualTo(EmailOutboxStatus.PENDING);
        assertThat(first.getRetryCount()).isZero();
        assertThat(first.getNextRetryAt()).isAfter(beforeRelay);
        assertThat(first.getLastError()).contains("redis unavailable");

        // Dừng ngay sau lỗi đầu tiên để không chờ timeout cho toàn bộ batch.
        verify(producer, times(1)).pushEmailToRedis(any(EmailOutbox.class));

        // Row chưa được thử vẫn giữ nguyên lịch cũ và không tiêu retry.
        assertThat(second.getStatus()).isEqualTo(EmailOutboxStatus.PENDING);
        assertThat(second.getRetryCount()).isZero();
        assertThat(second.getNextRetryAt()).isEqualTo(dueAt);
    }

    private static EmailOutbox pendingEvent(Instant dueAt) {
        return EmailOutbox.pending(
                "EMAIL",
                "USER",
                42L,
                JsonNodeFactory.instance.objectNode(),
                5,
                dueAt
        );
    }
}
```

Unit test gọi service trực tiếp nên annotation `@Transactional` không được kích hoạt; điều đó có chủ ý
vì test này chỉ kiểm tra nhánh xử lý Redis exception. Integration test phía trên kiểm tra transaction và
database thật.

## 27. Tự kiểm tra sau khi code

Chạy Java 21:

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-21'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
./mvnw.cmd -DskipTests compile
./mvnw.cmd "-Dtest=EmailOutboxPersistenceTest,EmailOutboxRelayServiceTest,EmailOutboxRelayIntegrationTest" test
```

Quét để chắc chắn chưa lấn sang consumer/Brevo:

```powershell
rg -n "XREADGROUP|read\(|acknowledge|EmailService|MailSender|Brevo" `
  src/main/java/com/example/boilerplate/features/email/outbox
```

Kết quả mong đợi: không có code consumer, ACK hoặc gọi Brevo.

## 28. Tiêu chí hoàn thành Đợt 2

- [x] Properties bind thành công từ `application.yml`.
- [x] Repository chỉ lấy `PENDING` đã tới `nextRetryAt`.
- [x] Query dùng `FOR UPDATE SKIP LOCKED`.
- [x] Redis entry chỉ chứa `outboxId` và `eventType`.
- [x] XADD thành công chuyển row sang `QUEUED`.
- [x] Row `QUEUED` có `nextRetryAt = null` và `lastError = null`.
- [x] Redis lỗi giữ row `PENDING`.
- [x] Redis lỗi không tăng `retryCount`.
- [x] Redis lỗi hẹn lần transport tiếp theo bằng `nextRetryAt`.
- [x] Relay dừng batch sau Redis failure đầu tiên.
- [x] Không có consumer, Brevo, ACK, PEL hoặc DLQ.
- [x] Compile thành công.
- [x] Test Đợt 1 và toàn bộ test Đợt 2 pass.

## 29. Khi code xong cần gửi gì để review

Gửi yêu cầu: **“Review Đợt 2”**.

Mình sẽ kiểm tra:

- transaction và thời gian giữ row lock;
- query `SKIP LOCKED`;
- nội dung Redis entry;
- failure window XADD/DB commit;
- Redis outage có làm tăng business retry hay không;
- test PostgreSQL + Redis có thực sự dùng container cô lập hay không.

Chỉ khi các tiêu chí trên đạt thì mới mở code consumer.

---

# Đợt 3 — Consumer claim bằng token + gửi một attempt

## 30. Mục tiêu của đợt này

Sau Đợt 3, một Redis entry đi qua luồng sau:

```text
Redis entry {outboxId, eventType}
        ↓ một trong N consumer worker đọc bằng XREADGROUP >
claim DB: QUEUED/PENDING-due → PROCESSING + token + lease
        ↓
đọc payload thật từ PostgreSQL
        ↓
render template và gọi Brevo ngoài transaction DB
        ↓ thành công
PROCESSING → SENT, có guard processingToken
        ↓ DB commit thành công
XACK Redis entry
```

Nếu Brevo/handler ném exception trong đợt này:

```text
PROCESSING
        ↓ ghi DB thành công
PENDING + retryCount + nextRetryAt
        ↓
XACK entry cũ
        ↓ đến nextRetryAt
relay tạo entry mới
```

Điểm quan trọng nhất: **ghi kết quả vào PostgreSQL trước, ACK Redis sau**. Nếu ghi DB thất bại hoặc
token không còn sở hữu row, consumer không được ACK.

Trong một application instance mặc định:

```text
1 relay task:       PostgreSQL → Redis
4 consumer worker: Redis → PostgreSQL claim → Brevo → PostgreSQL result → ACK
```

Relay không gọi HTTP nên một task thường đủ. Bốn consumer worker tồn tại vì lời gọi Brevo là I/O chậm;
mỗi worker có thể chờ một request riêng mà không chặn ba worker còn lại.

## 31. Giới hạn có chủ ý của Đợt 3

- Mọi `RuntimeException` từ handler tạm thời được xem là lỗi có thể retry.
- Backoff tạm thời là một khoảng cố định `failed-attempt-delay`.
- Khi đã dùng hết `maxRetries`, row chuyển sang `FAILED`.
- Chưa phân biệt HTTP 400 permanent với 429/5xx/network; việc đó thuộc Đợt 4.
- Chưa reclaim PEL, chưa transport DLQ và chưa xử lý malformed entry; việc đó thuộc Đợt 5.
- Chưa chuyển business caller thật sang outbox.
- Không dùng `StreamMessageListenerContainer`; Java 21 virtual thread chạy các blocking worker loop rõ ràng hơn.
- Một instance tạo số worker cố định; mỗi worker có Redis consumer name riêng và xử lý một record mỗi lần.
- Không tạo handler registry/interface khi hiện tại chỉ có một loại event `EMAIL`.

`maxRetries` được hiểu là **số lần thử lại sau lần gửi đầu tiên**. Ví dụ `maxRetries = 1`: lần gửi đầu
thất bại sẽ quay về `PENDING` một lần; nếu lần retry tiếp theo vẫn thất bại thì row thành `FAILED`.

## 32. File cần tạo và file cần sửa

Tạo mới:

```text
src/main/java/com/example/boilerplate/features/email/outbox/
├── consumer/
│   └── EmailOutboxStreamConsumer.java
├── handler/
│   └── EmailOutboxMailHandler.java
├── model/
│   └── ClaimedEmailTask.java
└── service/
    └── EmailOutboxAttemptService.java

src/test/java/com/example/boilerplate/features/email/outbox/
├── EmailOutboxAttemptServiceIntegrationTest.java
├── EmailOutboxConsumerIntegrationTest.java
└── consumer/
    └── EmailOutboxStreamConsumerTest.java
```

Sửa:

```text
src/main/java/com/example/boilerplate/features/email/outbox/config/EmailOutboxProperties.java
src/main/java/com/example/boilerplate/features/email/outbox/repository/EmailOutboxRepository.java
src/main/resources/application.yml
```

Không cần migration mới. V18 đã có `processing_token`, `lease_until` và index cần thiết.

## 33. Bước 1 — Thêm consumer configuration

Thêm các field sau vào `EmailOutboxProperties.java`:

Đồng thời đổi Javadoc của class từ “cấu hình cho relay” thành:

```java
/** Cấu hình cho relay và consumer của hệ thống Email Outbox. */
```

```java
/** Tên consumer group dùng chung cho tất cả worker gửi email. */
@NotBlank
private String consumerGroup = "findjob-email-workers";

/** Tiền tố để tạo tên consumer: email-worker-local-1, -2, ... */
@NotBlank
private String consumerNamePrefix = "email-worker-local";

/** Số consumer worker chạy đồng thời trong application instance hiện tại. */
@Min(1)
private int consumerWorkerCount = 4;

/** Thời gian XREADGROUP chờ entry mới trước khi trả về danh sách rỗng. */
@NotNull
private Duration consumerBlockTimeout = Duration.ofSeconds(2);

/** Thời gian worker chờ trước khi kết nối lại sau lỗi Redis. */
@NotNull
private Duration consumerReconnectDelay = Duration.ofSeconds(1);

/**
 * Khoảng thời gian một processing token được quyền hoàn tất attempt.
 * Giá trị này phải dài hơn timeout xấu nhất của lời gọi Brevo hiện tại.
 */
@NotNull
private Duration processingLease = Duration.ofMinutes(10);

/**
 * Khoảng chờ cố định trước khi relay tạo attempt tiếp theo sau lỗi gửi.
 * Đợt 4 sẽ thay chính sách đơn giản này bằng phân loại lỗi và backoff phù hợp.
 */
@NotNull
private Duration failedAttemptDelay = Duration.ofSeconds(30);
```

Thêm dưới `app.email-outbox` trong `application.yml`:

```yaml
app:
  email-outbox:
    stream-key: ${EMAIL_OUTBOX_STREAM_KEY:findjob:email:outbox}
    relay-batch-size: ${EMAIL_OUTBOX_RELAY_BATCH_SIZE:100}
    relay-failure-delay: ${EMAIL_OUTBOX_RELAY_FAILURE_DELAY:5s}
    relay-interval-ms: ${EMAIL_OUTBOX_RELAY_INTERVAL_MS:1000}

    consumer-group: ${EMAIL_OUTBOX_CONSUMER_GROUP:findjob-email-workers}
    consumer-name-prefix: ${EMAIL_OUTBOX_CONSUMER_NAME_PREFIX:email-worker-local}
    consumer-worker-count: ${EMAIL_OUTBOX_CONSUMER_WORKER_COUNT:4}
    consumer-block-timeout: ${EMAIL_OUTBOX_CONSUMER_BLOCK_TIMEOUT:2s}
    consumer-reconnect-delay: ${EMAIL_OUTBOX_CONSUMER_RECONNECT_DELAY:1s}
    processing-lease: ${EMAIL_OUTBOX_PROCESSING_LEASE:10m}
    failed-attempt-delay: ${EMAIL_OUTBOX_FAILED_ATTEMPT_DELAY:30s}
```

Với một instance, tên consumer cố định là `email-worker-local-1` tới `email-worker-local-4`. Nếu sau
này chạy nhiều instance, mỗi instance phải truyền prefix khác nhau, thường là hostname hoặc pod name.

## 34. Bước 2 — Snapshot của attempt đã claim

Tạo `ClaimedEmailTask.java`:

```java
package com.example.boilerplate.features.email.outbox.model;

import java.util.UUID;

/**
 * Sau khi worker chiếm quyền xử lý email trong DB thành công, hệ thống sao chép
 * những dữ liệu cần thiết vào {@code ClaimedEmailTask} để worker tiếp tục gửi mail.
 *
 * <p>Không trả JPA entity ra ngoài transaction. Consumer chỉ cần dữ liệu gửi mail
 * và processing token để hoàn tất đúng attempt mà nó đang sở hữu.</p>
 *
 * @param outboxId ID row đang được xử lý
 * @param eventType loại event đọc từ PostgreSQL
 * @param payload payload email đã deserialize từ JSONB
 * @param processingToken token sở hữu attempt hiện tại
 */
public record ClaimedEmailTask(
        Long outboxId,
        String eventType,
        EmailOutboxPayload payload,
        UUID processingToken
) {}
```

## 35. Bước 3 — Atomic claim và atomic completion trong repository

Thêm import vào `EmailOutboxRepository.java`:

```java
import org.springframework.data.jpa.repository.Modifying;

import java.util.UUID;
```

Sau đó thêm các method dưới đây vào interface:

```java
    /**
     * Claim đúng một outbox row có ID được consumer lấy từ Redis entry.
     *
     * <p>Method này không quét các row {@code PENDING} trong database. Nó chỉ cập nhật
     * row có ID bằng {@code outboxId} lấy từ redis. Vì vậy, row PENDING đã tới hạn nhưng chưa được
     * đưa vào Redis sẽ không bị claim; row đó vẫn do relay chịu trách nhiệm xử lý.</p>
     *
     * <p>Thông thường row phải có trạng thái {@code QUEUED}, nghĩa là relay đã đưa
     * entry vào Redis và commit trạng thái mới vào PostgreSQL.</p>
     *
     * <p>Row {@code PENDING} đã tới hạn cũng được phép claim để xử lý trường hợp:
     * outbox PENDING đã được commit từ transaction nghiệp vụ trước đó, sau đó relay
     * XADD vào Redis thành công nhưng transaction cập nhật row thành QUEUED bị rollback.
     * Khi đó Redis đã có entry trong khi PostgreSQL vẫn giữ trạng thái PENDING -> lấy outboxId từ
     * Redis Entry rồi tìm trong database. </p>
     *
     * <p>Claim thành công sẽ chuyển row sang {@code PROCESSING} và gắn processing token
     * để chỉ consumer sở hữu token mới được phép hoàn tất attempt.</p>
     *
     * @param outboxId ID row lấy từ Redis entry
     * @param processingToken token xác định consumer sở hữu attempt
     * @param leaseUntil thời điểm token hết quyền sở hữu
     * @param now thời điểm thực hiện claim
     * @return 1 nếu claim thành công; 0 nếu row không còn đủ điều kiện để claim
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE outbox
            SET status = 'PROCESSING',
                processing_token = :processingToken,
                lease_until = :leaseUntil,
                next_retry_at = NULL,
                last_error = NULL,
                updated_at = :now
            WHERE id = :outboxId
              AND (
                    status = 'QUEUED'
                    OR (
                        status = 'PENDING'
                        AND (next_retry_at IS NULL OR next_retry_at <= :now)
                    )
              )
            """, nativeQuery = true)
    int claimEmailForProcessing(
            @Param("outboxId") Long outboxId,
            @Param("processingToken") UUID processingToken,
            @Param("leaseUntil") Instant leaseUntil,
            @Param("now") Instant now
    );

    /**
     * Chuyển email từ {@code PROCESSING} sang {@code SENT} sau khi gửi thành công.
     *
     * <p>Chỉ worker đã claim email mới được phép hoàn tất nó. Vì vậy, câu lệnh chỉ
     * update row khi {@code processingToken} truyền vào trùng với token đang lưu
     * trong database. Nếu token không trùng, row không bị thay đổi.</p>
     *
     * <p>Khi update thành công, token, lease, lịch retry và lỗi cũ được xóa vì
     * email không còn cần xử lý lại.</p>
     *
     * <p>Cũng như {@code markProcessingEmailAsFailed}, câu update này chỉ guard bằng
     * {@code processing_token} mà không kiểm tra {@code lease_until} — xem giải thích đầy đủ
     * ở method đó.</p>
     *
     * @param outboxId ID email vừa gửi thành công
     * @param processingToken token được cấp khi worker claim email
     * @param now thời điểm hoàn tất việc gửi
     * @return 1 nếu email được chuyển sang SENT; 0 nếu row không còn PROCESSING
     * hoặc token không còn khớp
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE outbox
            SET status = 'SENT',
                processing_token = NULL,
                lease_until = NULL,
                next_retry_at = NULL,
                last_error = NULL,
                updated_at = :now
            WHERE id = :outboxId
              AND status = 'PROCESSING'
              AND processing_token = :processingToken
            """, nativeQuery = true)
    int markProcessingEmailAsSent(
            @Param("outboxId") Long outboxId,
            @Param("processingToken") UUID processingToken,
            @Param("now") Instant now
    );

    /**
     * Ghi một lần gửi thất bại và hẹn retry khi vẫn còn lượt.
     *
     * <p>Điều kiện {@code retry_count < max_retries} nghĩa là row vẫn còn quyền
     * tạo thêm một attempt sau lần thất bại hiện tại.</p>
     *
     * <p>Cũng như {@code markProcessingEmailAsFailed}, câu update này chỉ guard bằng
     * {@code processing_token} mà không kiểm tra {@code lease_until} — xem giải thích đầy đủ
     * ở method đó.</p>
     *
     * @return 1 nếu row được đưa về PENDING; 0 nếu hết lượt hoặc token không khớp
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE outbox
            SET status = 'PENDING',
                retry_count = retry_count + 1,
                next_retry_at = :nextRetryAt,
                last_error = :error,
                processing_token = NULL,
                lease_until = NULL,
                updated_at = :now
            WHERE id = :outboxId
              AND status = 'PROCESSING'
              AND processing_token = :processingToken
              AND retry_count < max_retries
            """, nativeQuery = true)
    int scheduleProcessingEmailForRetry(
            @Param("outboxId") Long outboxId,
            @Param("processingToken") UUID processingToken,
            @Param("nextRetryAt") Instant nextRetryAt,
            @Param("error") String error,
            @Param("now") Instant now
    );

    /**
     * Chuyển row sang {@code FAILED} khi không còn business retry.
     *
     * <p><b>Vì sao câu update này KHÔNG kiểm tra {@code lease_until}.</b> Lease là thời điểm
     * token hết quyền hợp lệ, nhưng hệ thống thi hành nó theo kiểu "lazy": worker chỉ mất quyền
     * khi có người khác thực sự lấy row, chứ không tự khoá mình khi đồng hồ trôi qua. Lý do:</p>
     *
     * <ul>
     *   <li>Trong toàn bộ các câu update, chỉ {@code requeueExpiredProcessingEmail} của reclaimer
     *       được xoá {@code processing_token} khi row còn {@code PROCESSING}, và nó bắt buộc kiểm
     *       tra {@code lease_until <= now} trước khi làm vậy. Nghĩa là nếu token vẫn khớp thì
     *       <b>chưa ai lấy được row</b> — token một mình đã là bằng chứng sở hữu đầy đủ.</li>
     *   <li>Nếu thêm {@code lease_until > :now} vào đây, một worker đang gọi Brevo bị chậm bất
     *       thường (lease hết hạn, reclaimer chưa kịp chạy) sẽ ghi 0 dòng, consumer không ACK,
     *       entry ở lại PEL, reclaimer requeue row về {@code PENDING} và hệ thống
     *       <b>gửi lại một email đã lỗi vĩnh viễn</b>.</li>
     *   <li>Với {@code processing-lease} mặc định 10 phút so với {@code read-timeout} 30 giây của
     *       Brevo, tình huống worker còn hợp lệ mà lease đã hết gần như không xảy ra, nên guard
     *       theo thời gian không mua thêm an toàn thực tế nào.</li>
     * </ul>
     *
     * <p>Đánh đổi được chấp nhận: nếu reclaimer không chạy, một worker treo rất lâu vẫn ghi được
     * kết quả dù lease đã hết. Điều đó vẫn an toàn, vì nó ghi kết quả thật của attempt mà nó đang
     * sở hữu, và điều kiện {@code status = 'PROCESSING'} + {@code processing_token = :token} bảo
     * đảm nó không thể ghi đè lên attempt mới hơn.</p>
     *
     * @return 1 nếu row được đánh dấu FAILED; 0 nếu token không khớp hoặc vẫn còn lượt
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE outbox
            SET status = 'FAILED',
                retry_count = retry_count + 1,
                next_retry_at = NULL,
                last_error = :error,
                processing_token = NULL,
                lease_until = NULL,
                updated_at = :now
            WHERE id = :outboxId
              AND status = 'PROCESSING'
              AND processing_token = :processingToken
              AND retry_count >= max_retries
            """, nativeQuery = true)
    int markProcessingEmailAsFailed(
            @Param("outboxId") Long outboxId,
            @Param("processingToken") UUID processingToken,
            @Param("error") String error,
            @Param("now") Instant now
    );
```

Không dùng `repository.findById()` rồi gọi setter để hoàn tất attempt. Worker cũ có thể đọc entity trước,
worker mới claim sau, rồi worker cũ flush đè trạng thái. Mỗi completion phía trên đều có guard
`id + PROCESSING + processing_token` ngay trong câu SQL.

## 36. Bước 4 — Service quản lý transaction của một attempt

Tạo `EmailOutboxAttemptService.java`:

```java
package com.example.boilerplate.features.email.outbox.service;

import com.example.boilerplate.features.email.outbox.config.EmailOutboxProperties;
import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import com.example.boilerplate.features.email.outbox.model.ClaimedEmailTask;
import com.example.boilerplate.features.email.outbox.model.EmailOutboxPayload;
import com.example.boilerplate.features.email.outbox.repository.EmailOutboxRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Ghi ba trạng thái của một lần gửi email vào bảng {@code outbox}: claim, thành công, thất bại.
 *
 * <p><b>Vì sao tách riêng thành service này.</b> Consumer phải gọi Brevo qua HTTP, một lời gọi
 * mạng có thể mất vài giây hoặc timeout. Nếu mở transaction PostgreSQL rồi gọi Brevo bên trong,
 * connection bị giữ suốt thời gian chờ và row bị khoá; Brevo chậm là pool cạn theo. Vì vậy
 * consumer chia việc thành ba nhịp:</p>
 *
 * <ol>
 *   <li>claim row (transaction 1) — commit ngay, không giữ connection trong lúc gửi mail;</li>
 *   <li>gọi Brevo — hoàn toàn ngoài transaction;</li>
 *   <li>ghi kết quả (transaction 2) — commit ngay.</li>
 * </ol>
 *
 * <p>Mỗi method ở đây đúng là một nhịp như vậy. Chúng dùng {@link Propagation#REQUIRES_NEW} để
 * luôn chạy trong transaction riêng và commit độc lập, không bị treo theo transaction của nơi
 * gọi nếu nơi đó đang mở transaction.</p>
 *
 * <p><b>Vì sao mọi câu update đều kèm {@code processingToken}.</b> Giữa lúc claim và lúc ghi
 * kết quả, lease có thể hết hạn và worker khác (hoặc PendingReclaimer) đã lấy lại row. Token là
 * bằng chứng "row này vẫn thuộc về tôi". Câu update nào không khớp token sẽ sửa 0 dòng, nhờ đó
 * worker cũ không ghi đè được trạng thái của worker mới.</p>
 */
@Service
@RequiredArgsConstructor
public class EmailOutboxAttemptService {

    private final EmailOutboxRepository repository;
    private final EmailOutboxProperties properties;
    private final ObjectMapper objectMapper;

    /**
     * Claim một row và trả snapshot dùng để gửi mail ngoài transaction.
     *
     * @param outboxId ID lấy từ Redis entry
     * @return attempt đã claim; empty nếu entry là duplicate hoặc row không còn sẵn sàng
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<ClaimedEmailTask> claimEmail(Long outboxId) {
        Instant now = Instant.now();

        // Tạo token duy nhất để xác định quyền xử lý của worker
        UUID token = UUID.randomUUID();

        // Xác định thời điểm hết hạn quyền xử lý (processing lease)
        Instant leaseUntil = now.plus(properties.getProcessingLease());

        // Claim outbox bằng cách cập nhật trạng thái và thông tin xử lý trong Database
        int claimed = repository.claimEmailForProcessing(outboxId, token, leaseUntil, now);

        // Không claim được outbox, có thể do worker khác đã claim hoặc outbox không đủ điều kiện xử lý
        if (claimed == 0) {
            return Optional.empty();
        }

        // Lấy thông tin outbox sau khi claim thành công
        EmailOutbox outbox = repository.findById(outboxId)
                .orElseThrow(() -> new IllegalStateException(
                        "Claimed outbox row disappeared: " + outboxId
                ));

        // Tạo snapshot chứa dữ liệu cần thiết để xử lý email sau khi transaction kết thúc
        return Optional.of(new ClaimedEmailTask(
                outbox.getId(),
                outbox.getEventType(),
                readPayload(outbox),
                token
        ));
    }

    /**
     * Đánh dấu attempt thành công nếu token vẫn còn sở hữu row.
     *
     * @param attempt attempt đã claim trước khi gọi Brevo
     * @return true nếu SENT đã được commit; false nếu token không còn hợp lệ
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markEmailAsSent(ClaimedEmailTask attempt) {
        return repository.markProcessingEmailAsSent(
                attempt.outboxId(),
                attempt.processingToken(),
                Instant.now()
        ) == 1;
    }

    /**
     * Ghi kết quả thất bại của attempt hiện tại.
     *
     * <p>Nếu còn lượt, row về PENDING với giờ retry mới. Nếu hết lượt, row thành
     * FAILED. Cả hai nhánh đều yêu cầu processing token còn hợp lệ.</p>
     *
     * @param attempt attempt đã claim
     * @param failure lỗi do handler hoặc provider ném ra
     * @return true nếu kết quả đã được commit; false nếu token không còn hợp lệ
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean recordEmailFailure(ClaimedEmailTask attempt, RuntimeException failure) {
        Instant now = Instant.now();
        String error = describe(failure);

        int scheduled = repository.scheduleProcessingEmailForRetry(
                attempt.outboxId(),
                attempt.processingToken(),
                now.plus(properties.getFailedAttemptDelay()),
                error,
                now
        );
        if (scheduled == 1) {
            return true;
        }

        return repository.markProcessingEmailAsFailed(
                attempt.outboxId(),
                attempt.processingToken(),
                error,
                now
        ) == 1;
    }

    /** Chuyển JSONB thành payload có kiểu rõ ràng cho handler. */
    private EmailOutboxPayload readPayload(EmailOutbox outbox) {
        try {
            return objectMapper.treeToValue(outbox.getPayload(), EmailOutboxPayload.class);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException(
                    "Cannot deserialize payload for outboxId=" + outbox.getId(),
                    exception
            );
        }
    }

    /** Tạo thông báo ngắn để lưu vào cột last_error. */
    private static String describe(RuntimeException failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank()
                ? failure.getClass().getSimpleName()
                : failure.getClass().getSimpleName() + ": " + message;
    }
}
```

Ba method public dùng `REQUIRES_NEW` để mỗi bước có transaction riêng:

1. claim DB rồi commit;
2. gọi Brevo **không giữ transaction/row lock**;
3. ghi kết quả DB rồi commit;
4. consumer mới XACK.

Không đặt toàn bộ consumer trong một `@Transactional`. Làm vậy sẽ giữ connection/transaction DB suốt
thời gian gọi HTTP tới Brevo và vẫn không thể gộp Redis ACK vào cùng transaction PostgreSQL.

## 37. Bước 5 — Handler render đúng email template

Tạo `EmailOutboxMailHandler.java`:

```java
package com.example.boilerplate.features.email.outbox.handler;

import com.example.boilerplate.features.email.outbox.model.ClaimedEmailTask;
import com.example.boilerplate.features.email.outbox.model.EmailOutboxPayload;
import com.example.boilerplate.infrastructure.mail.EmailService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Objects;

/** Validate payload rồi chuyển Email Outbox thành lời gọi EmailService tương ứng. */
@Component
@RequiredArgsConstructor
public class EmailOutboxMailHandler {

    /** Ranh giới gọi provider: render template rồi gửi mail thật. */
    private final EmailService emailService;

    /**
     * Xác định template email cần sử dụng, chuẩn bị dữ liệu và gửi email
     * với idempotency key ổn định được lấy từ outbox payload.
     *
     * @param attempt thông tin email đã được claim để xử lý
     * @throws IllegalArgumentException nếu event type hoặc template không được hỗ trợ
     * @throws NullPointerException nếu attempt hoặc dữ liệu bắt buộc bị null
     */
    public void send(ClaimedEmailTask attempt) {

        // Đảm bảo attempt không null trước khi xử lý
        Objects.requireNonNull(attempt, "attempt must not be null");

        // Chỉ xử lý những outbox có event type là EMAIL
        if (!"EMAIL".equals(attempt.eventType())) {
            throw new IllegalArgumentException("Unsupported eventType: " + attempt.eventType());
        }
        
        // Đảm bảo payload tồn tại trước khi truy xuất dữ liệu
        EmailOutboxPayload payload = Objects.requireNonNull(
                attempt.payload(),
                "attempt.payload must not be null"
        );

        // Lấy idempotency key để nhận diện duy nhất yêu cầu gửi email
        String idempotencyKey = Objects.requireNonNull(
                payload.idempotencyKey(),
                "payload.idempotencyKey must not be null"
        ).toString();

        // Chọn phương thức gửi email tương ứng với template được chỉ định trong payload
        Map<String, Object> variables = payload.variables() == null
                ? Map.of()
                : payload.variables();

        // Chọn phương thức gửi email tương ứng với template được chỉ định trong payload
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

    /** Lấy một biến text bắt buộc từ payload snapshot. */
    private static String requiredText(Map<String, Object> variables, String name) {
        Object value = variables.get(name);
        if (value == null || value.toString().isBlank()) {
            throw new IllegalArgumentException("Missing email variable: " + name);
        }
        return value.toString();
    }
}
```

Handler dùng chính các overload có `idempotencyKey` đang có trong `EmailService`. Không sinh key mới
ở đây; mọi retry của cùng outbox row phải gửi lại key đã lưu trong JSONB.

Đợt 3 chưa kiểm tra `expiresAt` của OTP. Đợt 4 phải xử lý OTP hết hạn thành lỗi permanent trước khi gọi
Brevo; nếu thêm vội tại đây trong khi mọi exception còn bị xem là retryable thì OTP hết hạn sẽ bị retry
sai nhiều lần.

## 38. Bước 6 — Redis Stream consumer

Tạo `EmailOutboxStreamConsumer.java`:

> Đây là **bản cuối** của file, khớp từng dòng với code trong repo. Nó dùng `EmailOutboxRecordParser`
> (tạo ở **mục 73**); nếu đang làm tuần tự từ đầu thì tạm dùng method `parseOutboxId` nội bộ như mục 73 mô tả,
> rồi tách ra khi tới mục đó.

```java
package com.example.boilerplate.features.email.outbox.consumer;

import com.example.boilerplate.features.email.outbox.config.EmailOutboxProperties;
import com.example.boilerplate.features.email.outbox.handler.EmailOutboxMailHandler;
import com.example.boilerplate.features.email.outbox.model.ClaimedEmailTask;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxAttemptService;
import io.lettuce.core.RedisBusyException;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Khởi động và quản lý các worker đọc và xử lý Email Outbox từ Redis Stream. */
@Slf4j
@Component
@RequiredArgsConstructor
public class EmailOutboxStreamConsumer {

    /** Client Redis dùng để XREADGROUP entry mới và XACK entry đã xử lý. */
    private final StringRedisTemplate redisTemplate;

    /** Tên group, consumer name, block timeout và số worker của instance này. */
    private final EmailOutboxProperties properties;

    /** Ghi trạng thái claim và kết quả attempt vào PostgreSQL. */
    private final EmailOutboxAttemptService attemptService;

    /** Chuyển payload thành lời gọi EmailService, nơi thật sự gọi Brevo. */
    private final EmailOutboxMailHandler mailHandler;

    // Tạo ExecutorService sử dụng Virtual Thread để thực thi mỗi task trên một thread riêng.
    // Các thread được đặt tên theo tiền tố "email-outbox-worker-" kèm số thứ tự tăng dần.
    private final ExecutorService workerExecutor = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("email-outbox-worker-", 1).factory()
    );

    /** Cho biết các worker còn được phép tiếp tục vòng lặp hay application đang dừng. */
    private final AtomicBoolean running = new AtomicBoolean();

    /** Cho biết consumer group đã được tạo hoặc đã tồn tại trong Redis hiện tại. */
    private volatile boolean consumerGroupReady;

    /**
     * Khởi động đúng số worker đã cấu hình sau khi Spring hoàn tất startup.
     *
     * <p>Mỗi worker có consumer name riêng để Redis PEL ghi nhận chính xác worker
     * nào đang sở hữu entry.</p>
     */
    @EventListener(ApplicationReadyEvent.class)
    public void startWorkers() {
        // Đảm bảo các worker chỉ được khởi động 1 lần
        // Đây là thao tác Atomic:
        // - Nếu running đang là false: chuyển thành true, trả về true và tiếp tục khởi động worker.
        // - Nếu running đã là true: không thay đổi giá trị, trả về false và thoát method.
        if (!running.compareAndSet(false, true)) {
            return;
        }

        // Khởi tạo các worker theo số lượng được cấu hình
        for (int workerNumber = 1;
             workerNumber <= properties.getConsumerWorkerCount();
             workerNumber++) {

            // Tạo consumer name riêng cho từng worker
            String consumerName = properties.getConsumerNamePrefix() + "-" + workerNumber;

            // Gửi task chạy worker vào ExecutorService
            workerExecutor.submit(() -> runWorker(consumerName));
        }

        log.info(
                "Started {} Email Outbox consumer worker(s)",
                properties.getConsumerWorkerCount()
        );
    }

    /**
     * Dừng các worker và yêu cầu interrupt những tác vụ đang chạy
     * khi Spring container thực hiện quá trình shutdown.
     */
    @PreDestroy
    public void stopWorkers() {
        // Đặt running = false để yêu cầu các worker kết thúc vòng lặp xử lý
        running.set(false);

        // Ngừng nhận task mới và gửi yêu cầu interrupt đến các task đang chạy
        workerExecutor.shutdownNow();
    }

    /**
     * Liên tục đọc và xử lý các entry từ Redis Stream bằng consumer name
     * được gán cho worker hiện tại.
     *
     * @param consumerName tên consumer duy nhất trong Redis Consumer Group
     */
    private void runWorker(String consumerName) {
        // Tiếp tục chạy khi ứng dụng chưa yêu cầu shutdown
        // và thread hiện tại chưa nhận được interrupt
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try {

                // Đảm bảo Redis Consumer Group đã tồn tại trước khi đọc message
                ensureConsumerGroupExists();

                // Đọc và xử lý một entry từ Redis Stream
                readAndProcessOneRecord(consumerName);
            } catch (RuntimeException exception) {
                // Redis có thể restart và làm mất group;
                // đánh dấu Consumer Group chưa sẵn sàng để lần lặp tiếp theo kiểm tra và tạo lại
                consumerGroupReady = false;


                log.error("Email consumer {} cannot read Redis Stream", consumerName, exception);

                // Tạm dừng trước khi thử kết nối lại Redis
                pauseBeforeReconnect();
            }
        }
    }

    /**
     * Đọc tối đa một entry mới từ Redis Stream và xử lý entry đó
     * để mỗi worker chỉ nhận một email mới trong mỗi lần đọc.
     *
     * <p>Sử dụng {@code ReadOffset.lastConsumed()} tương ứng với ký hiệu {@code >}
     * để chỉ đọc những entry mới chưa từng được giao cho Consumer Group.
     *
     * @param consumerName tên Consumer đại diện cho worker hiện tại
     */
    private void readAndProcessOneRecord(String consumerName) {
        // Đọc tối đa một entry mới từ Redis Stream bằng Consumer hiện tại
        List<MapRecord<String, String, String>> records = streamOperations().read(
                // Xác định Consumer Group và Consumer đang thực hiện việc đọc
                Consumer.from(properties.getConsumerGroup(), consumerName),

                // Cấu hình cách đọc message từ Redis Stream
                StreamReadOptions.empty()
                        // Mỗi lần đọc tối đa một entry
                        .count(1)
                        // Chờ tối đa thời gian được cấu hình nếu chưa có entry mới
                        .block(properties.getConsumerBlockTimeout()),

                // Xác định Redis Stream và vị trí bắt đầu đọc
                StreamOffset.create(
                        // Đọc từ Stream findjob:email:outbox
                        properties.getStreamKey(),
                        // Đọc các entry mới chưa từng được giao cho Consumer nào trong group.
                        ReadOffset.lastConsumed()
                )
        );

        if (records != null && !records.isEmpty()) {
            // Xử lý record vừa lấy ra từ Stream
            processRecordSafely(records.getFirst());
        }
    }

    /** Chờ ngắn sau lỗi Redis để các worker không tạo vòng lặp log liên tục. */
    private void pauseBeforeReconnect() {
        try {
            // Ngủ mặc định 1 giây (theo app.email-outbox.consumer-reconnect-delay)
            Thread.sleep(properties.getConsumerReconnectDelay().toMillis());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Cô lập lỗi trong quá trình xử lý từng record để một record gặp lỗi
     * không làm dừng vòng lặp hoạt động của worker.
     *
     * <p>Nếu xử lý ném exception, entry KHÔNG được XACK: nó vẫn nằm trong PEL
     * (row trong Database có thể đang PROCESSING hoặc đã SENT) và
     * {@code EmailOutboxPendingReclaimer} sẽ thu hồi sau khi lease hết hạn.</p>
     *
     * <p>Việc ACK nằm bên trong processRecord(): ACK sau khi kết quả đã commit,
     * hoặc ACK ngay khi không claim được row (không có gì để ghi).</p>
     *
     * @param record record được đọc từ Redis Stream cần xử lý
     */
    void processRecordSafely(MapRecord<String, String, String> record) {
        try {
            // Xử lý record
            processRecord(record);
        } catch (RuntimeException exception) {
            // Ghi log lỗi; KHÔNG XACK nên entry còn trong PEL để Reclaimer xử lý lại
            log.error(
                    "Cannot finish Redis entry {}; entry remains pending for recovery",
                    record.getId(),
                    exception
            );
        }
    }

    /**
     * Điều phối quá trình xử lý một Redis Stream entry:
     * lấy outboxId, claim bản ghi trong Database, gửi email,
     * ghi nhận kết quả xử lý và cuối cùng ACK entry trên Redis.
     *
     * <p>Entry chỉ được ACK khi không còn việc gì để làm với nó: hoặc không claim
     * được row (không có gì để ghi vào Database), hoặc kết quả xử lý đã commit
     * thành công. Mọi nhánh còn lại giữ entry trong PEL để
     * {@code EmailOutboxPendingReclaimer} thu hồi sau khi lease hết hạn.</p>
     *
     * @param record entry được đọc từ Redis Stream cần xử lý
     */
    private void processRecord(MapRecord<String, String, String> record) {

        // Dùng chung parser với reclaimer để hai bên hiểu "entry hợp lệ" theo cùng một định nghĩa.
        // Parser không log, không ACK: nó chỉ đổi field chuỗi thành số, còn policy xử lý entry rác
        // do từng caller tự quyết (ở đây là giữ PEL, ở reclaimer là DLQ rồi ACK).
        OptionalLong parsedOutboxId = EmailOutboxRecordParser.parseOutboxId(record);

        // Không xác định được outboxId: entry rác, không thể query DB nên cũng không có gì để ghi.
        if (parsedOutboxId.isEmpty()) {

            // Cố ý KHÔNG ACK. Entry nằm lại PEL; reclaimer sẽ thấy nó quá hạn, chép nguyên dữ liệu
            // gốc sang transport DLQ (kèm lý do MALFORMED_OUTBOX_ID) rồi mới ACK bản gốc. Nếu ACK
            // ngay tại đây thì entry rác biến mất không dấu vết, không còn gì để điều tra.
            log.error("Malformed outboxId in Redis entry {}", record.getId());
            return;
        }

        // Đã có ID dương và hợp lệ kiểu số, giờ mới được dùng để chạm vào PostgreSQL.
        Long outboxId = parsedOutboxId.getAsLong();

        // Claim email trong Database để xác lập quyền xử lý cho worker hiện tại
        Optional<ClaimedEmailTask> claimed = attemptService.claimEmail(outboxId);

        // Không claim được row: xem giải thích đầy đủ về 3 trạng thái và lý do ACK an toàn
        // ở EmailOutboxAttemptService#claimEmail.
        // Hệ quả tại đây: ACK entry đang cầm (bản trùng) rồi đi tiếp.
        if (claimed.isEmpty()) {
            acknowledge(record);
            return;
        }

        // Lấy thông tin email đã claim thành công
        ClaimedEmailTask attempt = claimed.orElseThrow();

        try {
            // Gửi email thông qua handler tương ứng với template trong payload
            mailHandler.send(attempt);
        } catch (RuntimeException sendFailure) {
            // Ghi nhận thất bại và lên lịch retry hoặc chuyển sang FAILED trong Database
            // Chỉ ACK nếu kết quả cập nhật Database thành công bằng đúng processing token
            // false = token đã mất (lease hết hạn, Reclaimer đã đưa row về PENDING):
            // lần gửi này không được ghi nhận và sẽ được gửi lại -> có thể trùng mail
            if (attemptService.recordEmailFailure(attempt, sendFailure)) {

                // ACK Redis entry sau khi kết quả thất bại đã được commit
                acknowledge(record);
            } else {
                log.warn(
                        "Cannot record failure for outboxId={}; Redis entry {} is not ACKed",
                        outboxId,
                        record.getId()
                );
            }
            return;
        }

        // Brevo đã accept (mailHandler.send không ném lỗi) nhưng chỉ ACK sau khi
        // SENT được commit bằng đúng processing token.
        // false = row không còn PROCESSING hoặc token đã bị Reclaimer xoá vì lease
        // hết hạn: Database không ghi nhận lần gửi này, row đã về PENDING và sẽ được
        // relay đẩy lại -> khách CÓ THỂ nhận email lần thứ hai (at-least-once, không
        // phải lỗi ở bước ACK). Log bên dưới chỉ báo "not ACKed", không phản ánh
        // rủi ro gửi trùng này.
        if (attemptService.markEmailAsSent(attempt)) {
            acknowledge(record);
        } else {
            log.warn(
                    "Cannot mark outboxId={} as SENT; Redis entry {} is not ACKed",
                    outboxId,
                    record.getId()
            );
        }
    }

    /**
     * Đảm bảo Redis Consumer Group tồn tại trước khi worker đọc message.
     *
     * <p>Sử dụng ReadOffset 0-0 để group bắt đầu đọc từ entry đầu tiên
     * trong Stream. Nếu nhiều worker đồng thời tạo cùng một group,
     * worker tạo sau sẽ nhận BUSYGROUP và xem group đã tồn tại là hợp lệ.</p>
     */
    private void ensureConsumerGroupExists() {

        // Nếu Consumer Group đã được xác nhận tồn tại thì không cần kiểm tra lại.
        // Đây là cờ đánh dấu trạng thái Consumer Group.
        // - true: worker đã xác nhận group tồn tại, không cần tạo lại.
        // - false: cần kiểm tra và tạo group nếu chưa tồn tại.
        if (consumerGroupReady) {
            return;
        }

        try {
            // Tạo Consumer Group findjob-email-workers trên Stream findjob:email:outbox
            // - Group chưa tồn tại → Redis tạo stream rỗng nếu chưa có, rồi tạo group.
            // - Group đã tồn tại → Redis trả BUSYGROUP, được bắt và coi là hợp lệ.
            streamOperations().createGroup(
                    // Tên Redis Stream để tạo Consumer Group.
                    properties.getStreamKey(),
                    // Vị trí bắt đầu đọc message của Consumer Group: Bắt đầu đọc từ entry đầu tiên hiện có
                    ReadOffset.from("0-0"),
                    // Đây là tên Consumer Group cần tạo.
                    properties.getConsumerGroup()
            );
            log.info(
                    "Created email consumer group {} on stream {}",
                    properties.getConsumerGroup(),
                    properties.getStreamKey()
            );
        } catch (RedisSystemException exception) {

            // Chỉ bỏ qua lỗi nếu nguyên nhân là Consumer Group đã tồn tại (BUSYGROUP)
            if (!hasCause(exception, RedisBusyException.class)) {
                throw exception;
            }
        }

        // Đánh dấu Consumer Group đã sẵn sàng để sử dụng
        consumerGroupReady = true;
    }

    /**
     * XACK entry khỏi PEL của group hiện tại; không XDEL nên entry vẫn nằm trong stream.
     */
    private void acknowledge(MapRecord<String, String, String> record) {
        streamOperations().acknowledge(
                properties.getStreamKey(),
                properties.getConsumerGroup(),
                record.getId()
        );
    }

    /** Kiểm tra một exception type trong toàn bộ cause chain. */
    private static boolean hasCause(Throwable error, Class<? extends Throwable> type) {
        Throwable current = error;
        while (current != null) {
            if (type.isInstance(current)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /** Giữ generic của StreamOperations rõ ràng tại một chỗ. */
    private StreamOperations<String, String, String> streamOperations() {
        return redisTemplate.opsForStream();
    }
}
```

### Vì sao mỗi worker có consumer name riêng?

Với cấu hình mặc định, một instance tạo:

```text
email-worker-local-1
email-worker-local-2
email-worker-local-3
email-worker-local-4
```

Redis PEL vì vậy cho biết chính xác worker nào đang giữ entry. Mỗi worker đọc `COUNT 1`, xử lý xong
hoặc ghi failure rồi ACK trước khi đọc entry tiếp theo. Không có hàng đợi task vô hạn nằm trong JVM.

### Vì sao claim thất bại lại ACK?

`claimEmail()` trả empty khi câu `UPDATE` không khớp điều kiện, tức row không nhận claim:

```sql
WHERE id = :outboxId
  AND ( status = 'QUEUED'
     OR (status = 'PENDING' AND (next_retry_at IS NULL OR next_retry_at <= :now)) )
```

`lease_until` không có mặt trong điều kiện này. Row đang `PROCESSING` thì claim fail bất kể lease còn
hạn hay đã hết; lease chỉ được kiểm tra ở `requeueExpiredProcessingEmail` do Reclaimer gọi.

Điểm dễ hiểu nhầm: `acknowledge(record)` ở đây **không ACK row đang `PROCESSING`**, cũng không ACK
entry mà owner đang giữ. Nó chỉ ACK đúng entry vừa đọc được trong tay — entry này là **bản trùng**
của cùng `outboxId`. Entry của owner là một record ID khác, vẫn nguyên trong PEL.

Nhánh này an toàn vì:

- Relay chỉ `XADD` row `PENDING`, nên hai entry cùng `outboxId` chỉ xuất hiện khi lần `XADD` trước
  ghi vào Redis thành công nhưng transaction đánh dấu `QUEUED` bị rollback.
- `XREADGROUP >` chỉ giao mỗi entry đúng một lần, nên entry đã claim row không thể bị worker khác đọc.
- Một entry chỉ được ACK sau khi row rời `PROCESSING` (do chính attempt hoặc do Reclaimer). Nghĩa là
  khi row còn `PROCESSING`, entry của owner **chắc chắn** còn trong PEL.

Reclaimer đọc PEL theo group (không theo consumer) nên thấy entry của owner kể cả khi process đã chết:
`XCLAIM` entry đó, thấy lease hết hạn thì requeue row về `PENDING`, rồi mới ACK. Sau đó relay publish
entry mới và một worker claim và gửi lại.

Tóm theo trạng thái row khi claim fail:

- `SENT`/`FAILED`: row đã kết thúc, entry bản trùng không còn giá trị.
- `PROCESSING`: owner còn giữ row; entry của owner vẫn trong PEL, Reclaimer xử lý khi lease hết hạn.
- `PENDING` chưa tới `next_retry_at`: đang chờ backoff, relay sẽ publish entry mới khi tới giờ.

### Vì sao lỗi ghi DB lại không ACK?

Nếu Brevo lỗi nhưng consumer không ghi được `PENDING/FAILED`, hoặc Brevo thành công nhưng không ghi được
`SENT`, PostgreSQL chưa lưu kết quả attempt. ACK lúc đó sẽ xóa bằng chứng transport duy nhất khỏi PEL.
Đợt 5 sẽ reclaim entry này và hòa giải với trạng thái DB.

### Vì sao create group dùng offset `0-0`?

Group mới phải đọc cả entry đã tồn tại trước lúc application consumer khởi động. Dùng `$` sẽ bỏ qua các
entry cũ. Method `StreamOperations.createGroup(...)` của Spring Data Redis hiện tại gọi `XGROUP CREATE`
với `MKSTREAM`, nên stream chưa tồn tại vẫn tạo group được.

## 39. Bước 7 — Integration test token ownership trên PostgreSQL thật

Tạo `EmailOutboxAttemptServiceIntegrationTest.java`:

```java
package com.example.boilerplate.features.email.outbox;

import com.example.boilerplate.features.email.outbox.config.EmailOutboxProperties;
import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import com.example.boilerplate.features.email.outbox.entity.EmailOutboxStatus;
import com.example.boilerplate.features.email.outbox.model.ClaimedEmailTask;
import com.example.boilerplate.features.email.outbox.model.CreateEmailOutboxCommand;
import com.example.boilerplate.features.email.outbox.repository.EmailOutboxRepository;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxAttemptService;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Kiểm tra claim/completion thật trên PostgreSQL, không thay bằng mock. */
@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "app.email-outbox.processing-lease=10m",
        "app.email-outbox.failed-attempt-delay=0s"
})
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnableConfigurationProperties(EmailOutboxProperties.class)
@Import({
        EmailOutboxService.class,
        EmailOutboxAttemptService.class,
        EmailOutboxAttemptServiceIntegrationTest.JacksonTestConfiguration.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class EmailOutboxAttemptServiceIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("findjob_outbox_attempt_test")
                    .withUsername("test")
                    .withPassword("test")
                    // Native query FROM outbox phải dùng cùng schema với Flyway.
                    .withUrlParam("currentSchema", "find-job");

    @DynamicPropertySource
    static void configurePostgres(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private EmailOutboxAttemptService attemptService;

    @Autowired
    private EmailOutboxService outboxService;

    @Autowired
    private EmailOutboxRepository repository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void onlyCurrentProcessingTokenCanMarkEmailAsSent() {
        Long outboxId = createQueuedEmail(1);

        ClaimedEmailTask claimed = attemptService.claimEmail(outboxId).orElseThrow();
        assertThat(attemptService.claimEmail(outboxId)).isEmpty();

        ClaimedEmailTask staleWorker = new ClaimedEmailTask(
                claimed.outboxId(),
                claimed.eventType(),
                claimed.payload(),
                UUID.randomUUID()
        );
        assertThat(attemptService.markEmailAsSent(staleWorker)).isFalse();
        assertThat(attemptService.markEmailAsSent(claimed)).isTrue();

        EmailOutbox persisted = repository.findById(outboxId).orElseThrow();
        assertThat(persisted.getStatus()).isEqualTo(EmailOutboxStatus.SENT);
        assertThat(persisted.getProcessingToken()).isNull();
        assertThat(persisted.getLeaseUntil()).isNull();
    }

    @Test
    void failureSchedulesOneRetryThenMarksEmailFailed() {
        Long outboxId = createQueuedEmail(1);

        ClaimedEmailTask firstAttempt = attemptService.claimEmail(outboxId).orElseThrow();
        assertThat(attemptService.recordEmailFailure(
                firstAttempt,
                new RuntimeException("temporary Brevo failure")
        )).isTrue();

        EmailOutbox pending = repository.findById(outboxId).orElseThrow();
        assertThat(pending.getStatus()).isEqualTo(EmailOutboxStatus.PENDING);
        assertThat(pending.getRetryCount()).isEqualTo(1);
        assertThat(pending.getNextRetryAt()).isNotNull();
        assertThat(pending.getProcessingToken()).isNull();

        // Giả lập relay của Đợt 2 đã tới hạn và chuyển row retry sang QUEUED.
        inTransaction(() -> repository.findById(outboxId).orElseThrow().markQueued());

        ClaimedEmailTask secondAttempt = attemptService.claimEmail(outboxId).orElseThrow();
        assertThat(attemptService.recordEmailFailure(
                secondAttempt,
                new RuntimeException("Brevo still unavailable")
        )).isTrue();

        EmailOutbox failed = repository.findById(outboxId).orElseThrow();
        assertThat(failed.getStatus()).isEqualTo(EmailOutboxStatus.FAILED);
        assertThat(failed.getRetryCount()).isEqualTo(2);
        assertThat(failed.getNextRetryAt()).isNull();
        assertThat(failed.getProcessingToken()).isNull();
    }

    /** Tạo row QUEUED trong một transaction đã commit trước khi claim. */
    private Long createQueuedEmail(int maxRetries) {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        return transaction.execute(ignored -> {
            EmailOutbox outbox = outboxService.enqueue(new CreateEmailOutboxCommand(
                    "EMAIL",
                    "USER",
                    42L,
                    "alice@example.com",
                    "welcome",
                    Map.of("username", "Alice"),
                    null,
                    maxRetries
            ));
            outbox.markQueued();
            return outbox.getId();
        });
    }

    /** Chạy thay đổi entity trong một transaction riêng và commit ngay. */
    private void inTransaction(Runnable action) {
        new TransactionTemplate(transactionManager).executeWithoutResult(ignored -> action.run());
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class JacksonTestConfiguration {

        @Bean
        ObjectMapper testObjectMapper() {
            return JsonMapper.builder().findAndAddModules().build();
        }
    }
}
```

`@Transactional(NOT_SUPPORTED)` rất quan trọng trong test này. Nếu test giữ một transaction bao ngoài,
`REQUIRES_NEW` của `claimEmail()` không nhìn thấy row chưa commit và test có thể treo vì chờ lock.

## 40. Bước 8 — Unit test quy tắc DB trước, ACK sau

Tạo `consumer/EmailOutboxStreamConsumerTest.java`:

```java
package com.example.boilerplate.features.email.outbox.consumer;

import com.example.boilerplate.features.email.outbox.config.EmailOutboxProperties;
import com.example.boilerplate.features.email.outbox.handler.EmailOutboxMailHandler;
import com.example.boilerplate.features.email.outbox.model.ClaimedEmailTask;
import com.example.boilerplate.features.email.outbox.model.EmailOutboxPayload;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxAttemptService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StringRecord;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Kiểm tra consumer chỉ ACK sau khi kết quả attempt đã được lưu vào DB. */
@ExtendWith(MockitoExtension.class)
class EmailOutboxStreamConsumerTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private StreamOperations<String, String, String> streamOperations;

    @Mock
    private EmailOutboxAttemptService attemptService;

    @Mock
    private EmailOutboxMailHandler mailHandler;

    private EmailOutboxProperties properties;
    private EmailOutboxStreamConsumer consumer;
    private ClaimedEmailTask attempt;
    private StringRecord record;

    @BeforeEach
    void setUp() {
        properties = new EmailOutboxProperties();
        properties.setStreamKey("test:email:outbox");
        properties.setConsumerGroup("test-email-workers");

        consumer = new EmailOutboxStreamConsumer(
                redisTemplate,
                properties,
                attemptService,
                mailHandler
        );

        EmailOutboxPayload payload = new EmailOutboxPayload(
                "alice@example.com",
                "welcome",
                Map.of("username", "Alice"),
                UUID.randomUUID(),
                null
        );
        attempt = new ClaimedEmailTask(42L, "EMAIL", payload, UUID.randomUUID());
        record = StringRecord.of(Map.of(
                        "outboxId", "42",
                        "eventType", "EMAIL"
                ))
                .withStreamKey(properties.getStreamKey())
                .withId(RecordId.of("1-0"));
    }

    @AfterEach
    void tearDown() {
        consumer.stopWorkers();
    }

    @Test
    void successfulAttemptIsAckedAfterSentWasStored() {
        when(attemptService.claimEmail(42L)).thenReturn(Optional.of(attempt));
        when(attemptService.markEmailAsSent(attempt)).thenReturn(true);
        when(redisTemplate.<String, String>opsForStream()).thenReturn(streamOperations);

        consumer.processRecordSafely(record);

        verify(mailHandler).send(attempt);
        verify(attemptService).markEmailAsSent(attempt);
        verify(streamOperations).acknowledge(
                properties.getStreamKey(),
                properties.getConsumerGroup(),
                record.getId()
        );
    }

    @Test
    void sendFailureIsAckedOnlyAfterFailureWasStored() {
        RuntimeException sendFailure = new RuntimeException("Brevo unavailable");
        when(attemptService.claimEmail(42L)).thenReturn(Optional.of(attempt));
        doThrow(sendFailure).when(mailHandler).send(attempt);
        when(attemptService.recordEmailFailure(attempt, sendFailure)).thenReturn(true);
        when(redisTemplate.<String, String>opsForStream()).thenReturn(streamOperations);

        consumer.processRecordSafely(record);

        verify(attemptService).recordEmailFailure(attempt, sendFailure);
        verify(streamOperations).acknowledge(
                properties.getStreamKey(),
                properties.getConsumerGroup(),
                record.getId()
        );
    }

    @Test
    void databaseFailureLeavesRedisEntryUnacked() {
        when(attemptService.claimEmail(42L)).thenReturn(Optional.of(attempt));
        when(attemptService.markEmailAsSent(attempt))
                .thenThrow(new DataAccessResourceFailureException("database unavailable"));

        consumer.processRecordSafely(record);

        verify(mailHandler).send(attempt);
        verifyNoInteractions(streamOperations);
    }
}
```

Để test cùng package gọi được `processRecordSafely`, method này cố ý dùng package-private thay vì
`private`. Nó vẫn không phải public API của application.

## 41. Bước 9 — Integration test bốn worker với PostgreSQL + Redis thật

Tạo `EmailOutboxConsumerIntegrationTest.java`:

```java
package com.example.boilerplate.features.email.outbox;

import com.example.boilerplate.features.email.outbox.config.EmailOutboxProperties;
import com.example.boilerplate.features.email.outbox.consumer.EmailOutboxStreamConsumer;
import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import com.example.boilerplate.features.email.outbox.entity.EmailOutboxStatus;
import com.example.boilerplate.features.email.outbox.handler.EmailOutboxMailHandler;
import com.example.boilerplate.features.email.outbox.model.ClaimedEmailTask;
import com.example.boilerplate.features.email.outbox.model.CreateEmailOutboxCommand;
import com.example.boilerplate.features.email.outbox.producer.EmailOutboxStreamProducer;
import com.example.boilerplate.features.email.outbox.repository.EmailOutboxRepository;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxAttemptService;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxRelayService;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.connection.stream.PendingMessagesSummary;
import org.springframework.data.redis.connection.stream.StreamInfo;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** Kiểm tra nhiều consumer worker bằng PostgreSQL và Redis thật. */
@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "app.email-outbox.stream-key=test:email:outbox:consumer",
        "app.email-outbox.relay-batch-size=20",
        "app.email-outbox.consumer-group=test-email-workers",
        "app.email-outbox.consumer-name-prefix=test-email-worker",
        "app.email-outbox.consumer-worker-count=4",
        "app.email-outbox.consumer-block-timeout=200ms",
        "app.email-outbox.consumer-reconnect-delay=100ms",
        "app.email-outbox.processing-lease=1m",
        "app.email-outbox.failed-attempt-delay=0s"
})
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ImportAutoConfiguration(RedisAutoConfiguration.class)
@EnableConfigurationProperties(EmailOutboxProperties.class)
@Import({
        EmailOutboxService.class,
        EmailOutboxStreamProducer.class,
        EmailOutboxRelayService.class,
        EmailOutboxAttemptService.class,
        EmailOutboxConsumerIntegrationTest.JacksonTestConfiguration.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class EmailOutboxConsumerIntegrationTest {

    private static final int EMAIL_COUNT = 8;
    private static final Duration WAIT_TIMEOUT = Duration.ofSeconds(10);

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("findjob_outbox_consumer_test")
                    .withUsername("test")
                    .withPassword("test")
                    .withUrlParam("currentSchema", "find-job");

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
                    .withExposedPorts(6379);

    /** Gắn datasource và Redis client vào hai container của test. */
    @DynamicPropertySource
    static void configureContainers(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);

        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", REDIS::getFirstMappedPort);
        registry.add("spring.data.redis.password", () -> "");
        registry.add("spring.data.redis.database", () -> 0);
    }

    @Autowired
    private EmailOutboxService outboxService;

    @Autowired
    private EmailOutboxRelayService relayService;

    @Autowired
    private EmailOutboxAttemptService attemptService;

    @Autowired
    private EmailOutboxRepository repository;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private EmailOutboxProperties properties;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private EmailOutboxMailHandler mailHandler;
    private EmailOutboxStreamConsumer consumer;

    @BeforeEach
    void setUp() {
        redisTemplate.delete(properties.getStreamKey());
        mailHandler = mock(EmailOutboxMailHandler.class);
        consumer = new EmailOutboxStreamConsumer(
                redisTemplate,
                properties,
                attemptService,
                mailHandler
        );
    }

    @AfterEach
    void tearDown() {
        consumer.stopWorkers();
    }

    @Test
    void fourWorkersConsumeAllEntriesAndLeavePendingListEmpty() {
        List<Long> outboxIds = createPendingEmails(EMAIL_COUNT);

        assertThat(relayService.pushPendingEmailBatchToRedis()).isEqualTo(EMAIL_COUNT);

        consumer.startWorkers();

        awaitUntil(() -> allEmailsAreSent(outboxIds));
        awaitUntil(() -> registeredConsumerNames().size() == 4);
        awaitUntil(() -> pendingMessageCount() == 0);

        List<EmailOutbox> persisted = repository.findAllById(outboxIds);
        assertThat(persisted)
                .hasSize(EMAIL_COUNT)
                .allSatisfy(outbox -> {
                    assertThat(outbox.getStatus()).isEqualTo(EmailOutboxStatus.SENT);
                    assertThat(outbox.getRetryCount()).isZero();
                });

        assertThat(registeredConsumerNames()).containsExactlyInAnyOrder(
                "test-email-worker-1",
                "test-email-worker-2",
                "test-email-worker-3",
                "test-email-worker-4"
        );
        assertThat(pendingMessageCount()).isZero();

        ArgumentCaptor<ClaimedEmailTask> attempts =
                ArgumentCaptor.forClass(ClaimedEmailTask.class);
        verify(mailHandler, times(EMAIL_COUNT)).send(attempts.capture());
        assertThat(attempts.getAllValues())
                .extracting(ClaimedEmailTask::outboxId)
                .containsExactlyInAnyOrderElementsOf(outboxIds);
    }

    /** Tạo các row PENDING và commit trước khi relay/worker bắt đầu đọc. */
    private List<Long> createPendingEmails(int count) {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        return transaction.execute(ignored -> {
            List<Long> ids = new ArrayList<>();
            for (int index = 1; index <= count; index++) {
                EmailOutbox outbox = outboxService.enqueue(new CreateEmailOutboxCommand(
                        "EMAIL",
                        "USER",
                        (long) index,
                        "user" + index + "@example.com",
                        "welcome",
                        Map.of("username", "User " + index),
                        null,
                        2
                ));
                ids.add(outbox.getId());
            }
            return List.copyOf(ids);
        });
    }

    /** Kiểm tra tất cả row đã được consumer hoàn tất. */
    private boolean allEmailsAreSent(List<Long> outboxIds) {
        List<EmailOutbox> outboxes = repository.findAllById(outboxIds);
        return outboxes.size() == outboxIds.size()
                && outboxes.stream().allMatch(
                        outbox -> outbox.getStatus() == EmailOutboxStatus.SENT
                );
    }

    /** Lấy tên các consumer Redis đã đăng ký trong group của test. */
    private Set<String> registeredConsumerNames() {
        StreamInfo.XInfoConsumers consumers = streamOperations().consumers(
                properties.getStreamKey(),
                properties.getConsumerGroup()
        );
        return consumers.stream()
                .map(StreamInfo.XInfoConsumer::consumerName)
                .collect(Collectors.toSet());
    }

    /** Đọc tổng số entry còn nằm trong Pending Entries List của group. */
    private long pendingMessageCount() {
        PendingMessagesSummary pending = streamOperations().pending(
                properties.getStreamKey(),
                properties.getConsumerGroup()
        );
        return pending.getTotalPendingMessages();
    }

    /** Poll trạng thái bất đồng bộ với timeout ngắn để test không chờ vô hạn. */
    private static void awaitUntil(BooleanSupplier condition) {
        long deadline = System.nanoTime() + WAIT_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            try {
                if (condition.getAsBoolean()) {
                    return;
                }
            } catch (RuntimeException ignored) {
                // Group có thể chưa được worker đầu tiên tạo; vòng sau sẽ kiểm tra lại.
            }

            try {
                Thread.sleep(50);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while waiting for consumers", exception);
            }
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    /** Giữ generic của StreamOperations rõ ràng tại một chỗ. */
    private StreamOperations<String, String, String> streamOperations() {
        return redisTemplate.opsForStream();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class JacksonTestConfiguration {

        @Bean
        ObjectMapper testObjectMapper() {
            return JsonMapper.builder().findAndAddModules().build();
        }
    }
}

```

Test này cố ý chỉ mock `EmailOutboxMailHandler` — ranh giới sẽ gọi Brevo thật. Các phần còn lại đều
chạy thật: PostgreSQL, Flyway, Redis Stream, relay, consumer group, bốn worker, transaction claim,
transaction ghi `SENT` và `XACK`.

`@Transactional(NOT_SUPPORTED)` bảo đảm các row test được commit trước khi worker ở thread khác
claim. Hai bước chờ riêng cho trạng thái `SENT` và PEL bằng 0 cũng rất quan trọng: DB có thể đã commit
`SENT` trước khi lệnh `XACK` kế tiếp hoàn tất.

Test chứng minh đồng thời:

- relay đưa đủ tám row vào Stream;
- Redis đăng ký đúng bốn consumer name khác nhau;
- tám row đều thành `SENT` và không tăng `retryCount`;
- handler nhận đúng tám outbox ID, không thiếu và không trùng;
- Pending Entries List của group cuối cùng bằng 0.

## 42. Những failure window Đợt 3 đã xử lý và chưa xử lý

| Tình huống | Hành vi sau Đợt 3 |
|---|---|
| Hai Redis entry cùng trỏ một row | Chỉ một token claim được; entry còn lại ACK mà không gửi |
| Brevo thành công, mark SENT thành công, ACK lỗi | DB đã SENT; entry nằm PEL và Đợt 5 sẽ ACK |
| Brevo thành công, ghi SENT lỗi | Không ACK; row/entry chờ Đợt 5 hòa giải |
| Brevo ném exception, ghi PENDING/FAILED thành công | ACK entry hiện tại; retry dùng entry mới |
| Brevo ném exception, ghi DB lỗi | Không ACK; entry còn trong PEL |
| Worker cũ hoàn tất sau khi token đã đổi | Atomic update trả 0; không ACK |
| Redis restart mất group | Worker log lỗi, chờ reconnect delay rồi tạo lại group |
| Application chết khi row đang PROCESSING | Chưa tự cứu ở Đợt 3; Đợt 5 dùng lease + PEL reclaimer |
| Malformed `outboxId` | Không ACK; Đợt 5 chuyển transport DLQ rồi ACK |
| HTTP 400 permanent | Tạm bị retry như lỗi thường; Đợt 4 phân loại đúng |
| OTP hết hạn | Chưa xử lý; Đợt 4 phải chặn trước lời gọi Brevo |

Hai dòng “chưa xử lý” không được che bằng code tạm phức tạp trong Đợt 3. Token/lease và nguyên tắc
không ACK đã giữ đủ dữ liệu để các đợt sau xử lý an toàn.

## 43. Tự kiểm tra sau khi code

Chạy Java 21:

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-21'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
./mvnw.cmd -DskipTests compile
./mvnw.cmd "-Dtest=EmailOutboxPersistenceTest,EmailOutboxRelayServiceTest,EmailOutboxRelayIntegrationTest,EmailOutboxAttemptServiceIntegrationTest,EmailOutboxStreamConsumerTest,EmailOutboxConsumerIntegrationTest" test
```

Với số test trong hướng dẫn hiện tại, kết quả dự kiến:

```text
Tests run: 13, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

Quét để chắc Đợt 3 chưa lấn sang reclaimer/DLQ:

```powershell
rg -n "XAUTOCLAIM|XPENDING|XCLAIM|transport.*DLQ|dead.?letter" `
  src/main/java/com/example/boilerplate/features/email/outbox
```

Kết quả mong đợi: chưa có code reclaim hoặc transport DLQ. Comment nói “Đợt 5” không tính là
implementation.

Kiểm tra transaction boundary bằng cách đọc lại flow:

```text
claimEmail()             REQUIRES_NEW, commit
mailHandler.send()       không có transaction DB
markEmailAsSent() hoặc
recordEmailFailure()     REQUIRES_NEW, commit
XACK                     chỉ chạy sau khi method trên trả true
```

## 44. Tiêu chí hoàn thành Đợt 3

- [ ] Consumer group được tạo bằng `MKSTREAM` và group mới đọc từ `0-0`.
- [ ] Một relay task đưa DB sang Redis; mặc định có bốn consumer worker gửi mail.
- [ ] Mỗi worker có consumer name riêng theo dạng `email-worker-local-{n}`.
- [ ] Integration test xác nhận Redis đăng ký đủ bốn consumer và PEL về 0 sau khi xử lý.
- [ ] Mỗi worker `XREADGROUP COUNT 1`, không giữ sẵn cả batch trong PEL.
- [ ] Redis entry chỉ cung cấp `outboxId`; payload thật được đọc lại từ PostgreSQL.
- [ ] Claim là atomic update và chấp nhận `QUEUED` hoặc `PENDING` đã tới hạn.
- [ ] Claim thành công gán `PROCESSING`, token và lease.
- [ ] Duplicate entry không gọi handler và được ACK.
- [ ] Gọi Brevo diễn ra ngoài transaction DB.
- [ ] Thành công chỉ chuyển `SENT` khi processing token còn khớp.
- [ ] Lỗi gửi tăng `retryCount`; còn lượt thì về `PENDING`, hết lượt thì `FAILED`.
- [ ] Redis entry lỗi đã ghi DB thành công được ACK; retry sau dùng entry mới.
- [ ] Ghi kết quả DB lỗi hoặc token không khớp thì không ACK.
- [ ] Idempotency key được đọc từ JSONB và giữ nguyên khi gọi `EmailService`.
- [ ] Chưa có PEL reclaimer, transport DLQ hoặc business caller migration.
- [ ] Compile thành công và toàn bộ 13 test pass.

## 45. Khi code xong cần gửi gì để review

Gửi yêu cầu: **“Review Đợt 3”**.

Mình sẽ kiểm tra:

- SQL claim/completion có guard token thật hay không;
- bốn worker có consumer name khác nhau và dừng sạch khi application shutdown hay không;
- transaction có bị giữ trong lúc gọi Brevo hay không;
- mọi nhánh ACK có xảy ra sau DB commit hay không;
- duplicate entry có gọi mail lần hai hay không;
- handler có reuse đúng idempotency key hay không;
- failure test có chứng minh DB lỗi thì entry vẫn nằm PEL hay không.

Chỉ khi các tiêu chí trên đạt mới mở typed Brevo failure và backoff của Đợt 4.

---

# Đợt 4 — Phân loại lỗi Brevo, business backoff và OTP expiry

## 46. Mục tiêu của đợt này

Đợt 3 đang coi mọi `RuntimeException` từ handler là lỗi có thể retry và dùng một delay cố định. Đợt 4
thay chính sách tạm đó bằng luồng rõ ràng:

```text
Brevo/handler thành công
        → SENT → XACK

Lỗi retryable: 408 / 429 / 5xx / timeout / connection
        → PENDING + retryCount + nextRetryAt → XACK

Lỗi permanent: 4xx khác / payload sai / template sai / OTP hết hạn
        → FAILED → XACK
```

Mỗi Redis entry vẫn đại diện cho **một lần gửi**. `HttpMailSender` không được tự sleep rồi gửi lại nhiều
lần, vì PostgreSQL Outbox đã là nơi duy nhất quyết định retry và backoff.

Backoff mặc định:

```text
lần thất bại 1 → chờ 30 giây
lần thất bại 2 → chờ 1 phút
lần thất bại 3 → chờ 2 phút
lần thất bại 4 trở đi → chờ 5 phút
```

`maxRetries` vẫn mang nghĩa **số lần thử lại sau lần gửi đầu tiên**. Ví dụ `maxRetries = 1` cho phép
tối đa hai lần gọi Brevo: lần đầu và một lần retry.

## 47. Giới hạn có chủ ý của Đợt 4

- Chưa đọc lại PEL và chưa có lease reclaimer; phần đó thuộc Đợt 5.
- Chưa tạo transport DLQ cho Redis entry malformed.
- Chưa di chuyển Auth/Application thật sang outbox.
- Chưa dùng webhook để xác nhận email đã gửi ngoài TTL idempotency.
- Không tạo hierarchy nhiều exception; một `MailDeliveryException` là đủ.
- Không thêm Resilience4j hoặc thư viện retry. `next_retry_at` đã là cơ chế retry cần thiết.
- Không retry ngay bên trong HTTP client; worker phải được trả lại sớm để xử lý email khác.

Nếu Brevo đã nhận email nhưng application chết trước khi ghi `SENT`, entry vẫn nằm trong PEL. Đợt 4
giữ nguyên hành vi đó; Đợt 5 mới hòa giải PEL bằng lease và cùng `idempotencyKey`.

## 48. File cần tạo và file cần sửa

Tạo mới:

```text
src/main/java/com/example/boilerplate/infrastructure/mail/
└── MailDeliveryException.java

src/test/java/com/example/boilerplate/
├── features/email/outbox/
│   ├── config/EmailOutboxPropertiesTest.java
│   └── handler/EmailOutboxMailHandlerTest.java
└── infrastructure/mail/
    └── HttpMailSenderTest.java
```

Sửa:

```text
src/main/java/com/example/boilerplate/infrastructure/mail/HttpMailSender.java
src/main/java/com/example/boilerplate/infrastructure/mail/MailHttpProperties.java
src/main/java/com/example/boilerplate/features/email/outbox/config/EmailOutboxProperties.java
src/main/java/com/example/boilerplate/features/email/outbox/model/ClaimedEmailTask.java
src/main/java/com/example/boilerplate/features/email/outbox/repository/EmailOutboxRepository.java
src/main/java/com/example/boilerplate/features/email/outbox/service/EmailOutboxAttemptService.java
src/main/java/com/example/boilerplate/features/email/outbox/handler/EmailOutboxMailHandler.java
src/main/resources/application.yml
```

Các test cũ có constructor `new ClaimedEmailTask(...)` cũng phải thêm `retryCount` và `maxRetries`.
Không cần migration mới vì V16 đã có đủ `retry_count`, `max_retries`, `next_retry_at` và `last_error`.

## 49. Bước 1 — Tạo typed failure cho việc gửi mail

Tạo `infrastructure/mail/MailDeliveryException.java`:

```java
package com.example.boilerplate.infrastructure.mail;

import java.time.Duration;
import java.util.Objects;

/** Mô tả một lần gửi mail thất bại và cho biết Outbox có được retry hay không. */
public class MailDeliveryException extends RuntimeException {

    /** Mã ngắn, ví dụ {@code BREVO_HTTP_429}; đứng đầu chuỗi lưu vào cột {@code last_error}. */
    private final String code;

    /** Cho biết Outbox có được phép tạo attempt tiếp theo hay không. */
    private final boolean retryable;

    /** Delay provider yêu cầu; {@code null} khi provider không chỉ định. */
    private final Duration retryAfter;

    /** Chỉ tạo qua hai factory tĩnh bên dưới để mọi lỗi đều có mã và phân loại rõ ràng. */
    private MailDeliveryException(
            String code,
            String message,
            boolean retryable,
            Duration retryAfter,
            Throwable cause
    ) {
        super(message, cause);
        this.code = requireCode(code);
        this.retryable = retryable;
        this.retryAfter = retryAfter;
    }

    /** Tạo lỗi tạm thời mà Outbox có thể thử lại sau. */
    public static MailDeliveryException retryable(
            String code,
            String message,
            Duration retryAfter,
            Throwable cause
    ) {
        return new MailDeliveryException(code, message, true, retryAfter, cause);
    }

    /** Tạo lỗi vĩnh viễn mà retry cùng payload không thể sửa được. */
    public static MailDeliveryException permanent(
            String code,
            String message,
            Throwable cause
    ) {
        return new MailDeliveryException(code, message, false, null, cause);
    }

    /** Mã ngắn được lưu vào last_error để tìm kiếm và thống kê. */
    public String code() {
        return code;
    }

    /** Cho biết Outbox có được phép tạo attempt tiếp theo hay không. */
    public boolean isRetryable() {
        return retryable;
    }

    /** Delay tối thiểu provider yêu cầu; {@code null} nếu provider không chỉ định. */
    public Duration retryAfter() {
        return retryAfter;
    }

    private static String requireCode(String code) {
        Objects.requireNonNull(code, "code must not be null");
        if (code.isBlank()) {
            throw new IllegalArgumentException("code must not be blank");
        }
        return code;
    }
}
```

`retryAfter` chỉ là gợi ý của provider, chủ yếu lấy từ `x-sib-ratelimit-reset` khi Brevo trả 429.
PostgreSQL vẫn là nơi tính và lưu `next_retry_at` cuối cùng.

## 50. Bước 2 — Bỏ HTTP retry lồng bên trong HttpMailSender

Thay `MailHttpProperties.java` bằng:

```java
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
```

Xóa `maxRetries` và `retryBaseMs`. Đây là retry lồng trong HTTP client, không còn được dùng.

Trong `application.yml`, bổ sung:

```yaml
mail:
  http:
    api-url: ${BREVO_API_URL:https://api.brevo.com/v3/smtp/email}
    api-key: ${BREVO_API_KEY:}
    sender-email: ${MAIL_FROM_EMAIL:}
    sender-name: ${MAIL_FROM_NAME:FindJob}
    connect-timeout: ${BREVO_CONNECT_TIMEOUT:5s}
    read-timeout: ${BREVO_READ_TIMEOUT:30s}
    max-provider-retry-after: ${BREVO_MAX_RETRY_AFTER:10m}
```

## 51. Bước 3 — Phân loại response Brevo ngay tại HTTP adapter

Thay `HttpMailSender.java` bằng:

```java
package com.example.boilerplate.infrastructure.mail;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Adapter HTTP gửi transactional email qua Brevo.
 *
 * <p>Mỗi lần gọi {@link #sendHtmlEmail} tương ứng đúng một Outbox attempt và đúng
 * một HTTP request. Class này không sleep và không retry: retry thuộc tầng Outbox,
 * nơi PostgreSQL ghi {@code next_retry_at}. Nhờ vậy worker được giải phóng trong
 * lúc chờ backoff thay vì giữ thread.</p>
 *
 * <p>Nhiệm vụ chính ở đây là dịch kết quả HTTP thành hai loại lỗi mà tầng trên hiểu
 * được: lỗi tạm thời ({@code retryable}) và lỗi vĩnh viễn ({@code permanent}).
 * Nhờ vậy consumer không phải đọc message text của Brevo để đoán xem có nên thử lại.</p>
 */
@Slf4j
@Component
public class HttpMailSender implements MailSender {

    /** Cấu hình endpoint, credential, timeout và trần retry-after của Brevo. */
    private final MailHttpProperties properties;

    /** Dùng để parse error JSON của Brevo; chỉ đọc hai field code và message. */
    private final ObjectMapper objectMapper;

    /** HTTP client dùng chung để tái sử dụng connection pool và TLS session. */
    private final RestClient client;

    /**
     * Constructor dùng trong application thật.
     *
     * <p>Dựng {@link RestClient} đúng một lần lúc bean khởi tạo, không dựng lại cho
     * từng email, để mỗi lần gửi không phải mở TCP và bắt tay TLS mới.</p>
     */
    @Autowired
    public HttpMailSender(MailHttpProperties properties, ObjectMapper objectMapper) {
        this(properties, objectMapper, buildClient(properties));
    }

    /**
     * Constructor package-private để unit test truyền vào một {@link RestClient}
     * trỏ tới mock HTTP server thay vì Brevo thật.
     */
    HttpMailSender(
            MailHttpProperties properties,
            ObjectMapper objectMapper,
            RestClient client
    ) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.client = client;
    }

    /**
     * Gửi email không kèm idempotency key.
     *
     * <p>Chỉ dùng cho luồng không cần chống gửi trùng. Outbox luôn gọi bản bốn tham
     * số bên dưới để giữ nguyên key qua mọi lần retry.</p>
     */
    @Override
    public void sendHtmlEmail(String to, String subject, String htmlContent) {
        sendHtmlEmail(to, subject, htmlContent, null);
    }

    /**
     * Gửi đúng một HTTP request tới Brevo và chuyển lỗi provider thành typed failure.
     *
     * <p>Không sleep, không retry. Retry dài hạn thuộc PostgreSQL Outbox để worker
     * không bị giữ trong lúc chờ backoff.</p>
     *
     * @param to              địa chỉ người nhận
     * @param subject         tiêu đề mail
     * @param htmlContent     nội dung HTML đã render
     * @param idempotencyKey  key ổn định qua mọi attempt của cùng một outbox row;
     *                        {@code null} nếu caller không cần chống gửi trùng
     * @throws MailDeliveryException lỗi tạm thời (retryable) hoặc vĩnh viễn (permanent)
     */
    @Override
    public void sendHtmlEmail(
            String to,
            String subject,
            String htmlContent,
            String idempotencyKey
    ) {
        // Dựng body JSON theo schema Brevo. Idempotency key nằm trong headers nên
        // phải được dựng cùng lúc với body, không phải thêm vào sau.
        Map<String, Object> body = requestBody(to, subject, htmlContent, idempotencyKey);

        // Mốc thời gian để log độ trễ thật của lời gọi provider.
        long startedAt = System.nanoTime();

        try {
            // Một POST duy nhất. Brevo trả 2xx kèm body rỗng nên chỉ cần đọc status,
            // không cần bind response thành object.
            client.post().body(body).retrieve().toBodilessEntity();

            long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;
            log.info("[BREVO] accepted to={} elapsed={}ms", to, elapsedMs);
        } catch (RestClientResponseException failure) {
            // Brevo trả 4xx/5xx: đọc code/message trong body để phân loại chính xác
            // thay vì chỉ nhìn status.
            BrevoErrorResponse response = readErrorResponse(failure);

            // 400 duplicate_parameter nghĩa là một lần gửi trước đã tới Brevo với đúng
            // idempotency key này. Đây là lần lặp do retry, không phải lỗi nghiệp vụ.
            // Coi là thành công: nếu ném lỗi, Outbox sẽ retry tiếp và có thể sinh thêm
            // bản gửi trùng thật.
            if (failure.getStatusCode().value() == 400
                    && "duplicate_parameter".equals(response.code())) {
                log.info(
                        "[BREVO] idempotent replay accepted to={} key={}",
                        to,
                        idempotencyKey
                );
                return;
            }

            // 408/429/5xx -> retryable; các 4xx còn lại -> permanent.
            throw classifyHttpFailure(failure, to, response);
        } catch (ResourceAccessException failure) {
            // Không có response từ Brevo: DNS lỗi, connect timeout, read timeout, TLS lỗi.
            // Có hai khả năng không phân biệt được: request chưa tới provider, hoặc đã
            // tới và Brevo đã gửi mail nhưng response không về. Vì không chắc, phải xem
            // là retryable và chấp nhận khả năng gửi trùng (at-least-once).
            throw MailDeliveryException.retryable(
                    "BREVO_NETWORK",
                    "Cannot reach Brevo for recipient " + to,
                    null,
                    failure
            );
        }
    }

    /**
     * Dựng body JSON theo schema {@code POST /v3/smtp/email} của Brevo.
     *
     * <p>{@code idempotencyKey} không phải field của schema mà được đặt trong
     * {@code headers} để Brevo nhận ra lần gửi lặp. {@code X-Mailin-custom} giữ cùng
     * giá trị để tiện tra cứu log phía Brevo.</p>
     */
    private Map<String, Object> requestBody(
            String to,
            String subject,
            String htmlContent,
            String idempotencyKey
    ) {
        Map<String, Object> body = new HashMap<>();

        // Người gửi hiển thị trong hộp thư của người nhận.
        body.put("sender", Map.of(
                "name", properties.getSenderName(),
                "email", properties.getSenderEmail()
        ));

        // Brevo nhận danh sách người nhận; luồng này gửi 1-1 nên chỉ có một phần tử.
        body.put("to", List.of(Map.of("email", to)));

        body.put("subject", subject);
        body.put("htmlContent", htmlContent);

        // Chỉ gắn key khi caller có nhu cầu chống gửi trùng.
        if (idempotencyKey != null) {
            body.put("headers", Map.of(
                    "idempotencyKey", idempotencyKey,
                    "X-Mailin-custom", idempotencyKey
            ));
        }

        return body;
    }

    /**
     * Phân loại HTTP status tại biên Brevo, để tầng Outbox không phải đọc message text.
     *
     * <ul>
     *   <li>408, 429, 5xx: provider hoặc đường truyền tạm thời có vấn đề -> retryable.</li>
     *   <li>4xx còn lại: payload, key hoặc credential sai -> permanent, retry không sửa được.</li>
     * </ul>
     */
    private MailDeliveryException classifyHttpFailure(
            RestClientResponseException failure,
            String recipient,
            BrevoErrorResponse response
    ) {
        int status = failure.getStatusCode().value();

        // Ưu tiên message của Brevo vì nó nói rõ field nào sai; nếu body rỗng hoặc
        // không parse được thì dùng thông báo tự dựng từ status.
        String message = response.message() == null || response.message().isBlank()
                ? "Brevo returned HTTP " + status + " for recipient " + recipient
                : "Brevo returned HTTP " + status + ": " + response.message();

        if (status == 408 || status == 429 || status >= 500) {
            return MailDeliveryException.retryable(
                    "BREVO_HTTP_" + status,
                    message,
                    providerRetryAfter(failure),
                    failure
            );
        }

        return MailDeliveryException.permanent(
                "BREVO_HTTP_" + status,
                message,
                failure
        );
    }

    /**
     * Parse error JSON của Brevo.
     *
     * <p>Body không đúng JSON không được làm hỏng luồng: khi đó trả về object rỗng
     * và phân loại cuối cùng vẫn dựa trên HTTP status.</p>
     */
    private BrevoErrorResponse readErrorResponse(RestClientResponseException failure) {
        try {
            return objectMapper.readValue(
                    failure.getResponseBodyAsByteArray(),
                    BrevoErrorResponse.class
            );
        } catch (IOException ignored) {
            return new BrevoErrorResponse(null, null);
        }
    }

    /**
     * Đọc thời gian chờ Brevo đề nghị khi trả 429.
     *
     * <p>Header {@code x-sib-ratelimit-reset} là số giây còn lại. Giá trị được kẹp bởi
     * {@code maxProviderRetryAfter} để header sai không đẩy lần retry ra quá xa.
     * Trả {@code null} khi không phải 429, thiếu header hoặc giá trị không hợp lệ —
     * lúc đó Outbox dùng backoff mặc định của mình.</p>
     */
    private Duration providerRetryAfter(RestClientResponseException failure) {
        if (failure.getStatusCode().value() != 429) {
            return null;
        }

        HttpHeaders headers = failure.getResponseHeaders();
        String rawSeconds = headers == null
                ? null
                : headers.getFirst("x-sib-ratelimit-reset");
        if (rawSeconds == null) {
            return null;
        }

        try {
            long seconds = Long.parseLong(rawSeconds);
            if (seconds <= 0) {
                return null;
            }
            Duration parsed = Duration.ofSeconds(seconds);
            return parsed.compareTo(properties.getMaxProviderRetryAfter()) > 0
                    ? properties.getMaxProviderRetryAfter()
                    : parsed;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /**
     * Dựng {@link RestClient} một lần cho cả vòng đời ứng dụng.
     *
     * <p>{@code connectTimeout} chặn trường hợp không mở được kết nối TCP/TLS;
     * {@code readTimeout} chặn trường hợp Brevo đã nhận request nhưng không trả lời.
     * Cả hai phải nhỏ hơn {@code processingLease} để worker kịp ghi kết quả về DB
     * trước khi lease hết hạn và Reclaimer lấy lại row.</p>
     */
    private static RestClient buildClient(MailHttpProperties properties) {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(properties.getConnectTimeout())
                .build();
        JdkClientHttpRequestFactory requestFactory =
                new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(properties.getReadTimeout());

        return RestClient.builder()
                .baseUrl(properties.getApiUrl())
                .requestFactory(requestFactory)
                .defaultHeader("api-key", properties.getApiKey())
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .build();
    }

    /**
     * Shape tối thiểu của error JSON Brevo: {@code {"code":"...","message":"..."}}.
     * Các field khác trong response bị bỏ qua.
     */
    private record BrevoErrorResponse(String code, String message) {}
}
```

`duplicate_parameter` return ngay như một lần gửi thành công, nên không tăng `retryCount` và consumer
tiếp tục ghi `SENT`. Chỉ HTTP adapter được phép hiểu response riêng của Brevo; consumer không parse
status hoặc chuỗi lỗi.

## 52. Bước 4 — Đưa retryCount vào snapshot mà worker đang xử lý

Thay `ClaimedEmailTask.java` bằng:

```java
package com.example.boilerplate.features.email.outbox.model;

import java.util.UUID;

/**
 * Snapshot được trả ra sau khi worker claim email thành công.
 *
 * <p>Consumer dùng payload để gửi mail, token để hoàn tất đúng attempt và hai bộ
 * đếm retry để quyết định còn được phép tạo attempt tiếp theo hay không.</p>
 *
 * @param outboxId ID row đang được xử lý
 * @param eventType loại event đọc từ PostgreSQL
 * @param payload payload email đã deserialize từ JSONB
 * @param processingToken token sở hữu attempt hiện tại
 * @param retryCount số attempt trước đó đã kết thúc thất bại
 * @param maxRetries số lần retry tối đa sau lần gửi đầu tiên
 */
public record ClaimedEmailTask(
        Long outboxId,
        String eventType,
        EmailOutboxPayload payload,
        UUID processingToken,
        int retryCount,
        int maxRetries
) {}
```

Trong `EmailOutboxAttemptService.claimEmail()`, sửa constructor:

```java
        return Optional.of(new ClaimedEmailTask(
                outbox.getId(),
                outbox.getEventType(),
                readPayload(outbox),
                token,
                outbox.getRetryCount(),
                outbox.getMaxRetries()
        ));
```

## 53. Bước 5 — Cấu hình business backoff trong EmailOutboxProperties

Trong `EmailOutboxProperties.java`, xóa field `failedAttemptDelay` và thêm:

```java
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Size;

import java.util.List;
```

```java
    /** Các khoảng chờ sau lần thất bại thứ 1, 2, 3... của provider. */
    @Size(min = 1)
    private List<@NotNull Duration> retryDelays = List.of(
            Duration.ofSeconds(30),
            Duration.ofMinutes(1),
            Duration.ofMinutes(2),
            Duration.ofMinutes(5)
    );

    /** Bảo đảm configuration không chứa delay bằng 0 hoặc âm. */
    @AssertTrue(message = "app.email-outbox.retry-delays must contain only positive durations")
    public boolean isRetryDelaysValid() {
        return retryDelays != null
                && !retryDelays.isEmpty()
                && retryDelays.stream().allMatch(
                        delay -> delay != null && !delay.isZero() && !delay.isNegative()
                );
    }

    /**
     * Lấy delay cho lần thất bại hiện tại; nếu danh sách hết thì dùng phần tử cuối.
     *
     * @param failedAttemptNumber số thứ tự lần thất bại, bắt đầu từ 1
     * @return khoảng chờ trước attempt tiếp theo
     */
    public Duration retryDelayFor(int failedAttemptNumber) {
        if (failedAttemptNumber < 1) {
            throw new IllegalArgumentException("failedAttemptNumber must be at least 1");
        }
        int index = Math.min(failedAttemptNumber - 1, retryDelays.size() - 1);
        return retryDelays.get(index);
    }
```

Trong `application.yml`, thay:

```yaml
failed-attempt-delay: ${EMAIL_OUTBOX_FAILED_ATTEMPT_DELAY:30s}
```

bằng:

```yaml
retry-delays: ${EMAIL_OUTBOX_RETRY_DELAYS:30s,1m,2m,5m}
```

Không dùng jitter ở giai đoạn này. Khi lưu lượng thực tế đủ lớn để nhiều row retry cùng thời điểm mới
cần thêm jitter; hiện tại thêm nó chỉ làm test và việc học khó hơn.

## 54. Bước 6 — Cho phép lỗi permanent chuyển thẳng sang FAILED

Trong `EmailOutboxRepository`, giữ query `scheduleProcessingEmailForRetry()` hiện tại và thay query
`markProcessingEmailAsFailed()` bằng:

```java
    /**
     * Kết thúc attempt bằng trạng thái {@code FAILED}.
     *
     * <p>Service gọi method này khi lỗi permanent hoặc khi đã dùng hết business retry.
     * Processing token vẫn là guard bắt buộc để worker cũ không sửa attempt mới.</p>
     *
     * <p><b>Vì sao câu update này KHÔNG kiểm tra {@code lease_until}.</b> Lease là thời điểm
     * token hết quyền hợp lệ, nhưng hệ thống thi hành nó theo kiểu "lazy": worker chỉ mất quyền
     * khi có người khác thực sự lấy row, chứ không tự khoá mình khi đồng hồ trôi qua. Lý do:</p>
     *
     * <ul>
     *   <li>Trong toàn bộ các câu update, chỉ {@code requeueExpiredProcessingEmail} của reclaimer
     *       được xoá {@code processing_token} khi row còn {@code PROCESSING}, và nó bắt buộc kiểm
     *       tra {@code lease_until <= now} trước khi làm vậy. Nghĩa là nếu token vẫn khớp thì
     *       <b>chưa ai lấy được row</b> — token một mình đã là bằng chứng sở hữu đầy đủ.</li>
     *   <li>Nếu thêm {@code lease_until > :now} vào đây, một worker đang gọi Brevo bị chậm bất
     *       thường (lease hết hạn, reclaimer chưa kịp chạy) sẽ ghi 0 dòng, consumer không ACK,
     *       entry ở lại PEL, reclaimer requeue row về {@code PENDING} và hệ thống
     *       <b>gửi lại một email đã lỗi vĩnh viễn</b>.</li>
     *   <li>Với {@code processing-lease} mặc định 10 phút so với {@code read-timeout} 30 giây của
     *       Brevo, tình huống worker còn hợp lệ mà lease đã hết gần như không xảy ra, nên guard
     *       theo thời gian không mua thêm an toàn thực tế nào.</li>
     * </ul>
     *
     * <p>Đánh đổi được chấp nhận: nếu reclaimer không chạy, một worker treo rất lâu vẫn ghi được
     * kết quả dù lease đã hết. Điều đó vẫn an toàn, vì nó ghi kết quả thật của attempt mà nó đang
     * sở hữu, và điều kiện {@code status = 'PROCESSING'} + {@code processing_token = :token} bảo
     * đảm nó không thể ghi đè lên attempt mới hơn.</p>
     *
     * @param outboxId ID email cần kết thúc
     * @param processingToken token được cấp khi claim attempt
     * @param error mã và mô tả lỗi cuối cùng
     * @param now thời điểm kết thúc attempt, dùng cho cột {@code updated_at}
     * @return 1 nếu update thành công; 0 nếu row không còn {@code PROCESSING} hoặc token không
     *         còn sở hữu row
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE outbox
            SET status = 'FAILED',
                retry_count = retry_count + 1,
                next_retry_at = NULL,
                last_error = :error,
                processing_token = NULL,
                lease_until = NULL,
                updated_at = :now
            WHERE id = :outboxId
              AND status = 'PROCESSING'
              AND processing_token = :processingToken
            """, nativeQuery = true)
    int markProcessingEmailAsFailed(
            @Param("outboxId") Long outboxId,
            @Param("processingToken") UUID processingToken,
            @Param("error") String error,
            @Param("now") Instant now
    );
```

Điểm thay đổi là bỏ điều kiện `retry_count >= max_retries`. Service đã biết lỗi permanent hay đã hết
lượt; repository chỉ chịu trách nhiệm update atomic theo token.

## 55. Bước 7 — Áp dụng typed failure và backoff trong AttemptService

Thay `EmailOutboxAttemptService.java` bằng:

```java
package com.example.boilerplate.features.email.outbox.service;

import com.example.boilerplate.features.email.outbox.config.EmailOutboxProperties;
import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import com.example.boilerplate.features.email.outbox.model.ClaimedEmailTask;
import com.example.boilerplate.features.email.outbox.model.EmailOutboxPayload;
import com.example.boilerplate.features.email.outbox.repository.EmailOutboxRepository;
import com.example.boilerplate.infrastructure.mail.MailDeliveryException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Ghi ba trạng thái của một lần gửi email vào bảng {@code outbox}: claim, thành công, thất bại.
 *
 * <p><b>Vì sao tách riêng thành service này.</b> Consumer phải gọi Brevo qua HTTP, một lời gọi
 * mạng có thể mất vài giây hoặc timeout. Nếu mở transaction PostgreSQL rồi gọi Brevo bên trong,
 * connection bị giữ suốt thời gian chờ và row bị khoá; Brevo chậm là pool cạn theo. Vì vậy
 * consumer chia việc thành ba nhịp:</p>
 *
 * <ol>
 *   <li>claim row (transaction 1) — commit ngay, không giữ connection trong lúc gửi mail;</li>
 *   <li>gọi Brevo — hoàn toàn ngoài transaction;</li>
 *   <li>ghi kết quả (transaction 2) — commit ngay.</li>
 * </ol>
 *
 * <p>Mỗi method ở đây đúng là một nhịp như vậy. Chúng dùng {@link Propagation#REQUIRES_NEW} để
 * luôn chạy trong transaction riêng và commit độc lập, không bị treo theo transaction của nơi
 * gọi nếu nơi đó đang mở transaction.</p>
 *
 * <p><b>Vì sao mọi câu update đều kèm {@code processingToken}.</b> Giữa lúc claim và lúc ghi
 * kết quả, lease có thể hết hạn và worker khác (hoặc PendingReclaimer) đã lấy lại row. Token là
 * bằng chứng "row này vẫn thuộc về tôi". Câu update nào không khớp token sẽ sửa 0 dòng, nhờ đó
 * worker cũ không ghi đè được trạng thái của worker mới.</p>
 */
@Service
@RequiredArgsConstructor
public class EmailOutboxAttemptService {

    private final EmailOutboxRepository repository;
    private final EmailOutboxProperties properties;
    private final ObjectMapper objectMapper;

    /**
     * Xin quyền xử lý một row và trả về ảnh chụp dữ liệu cần để gửi mail.
     *
     * <p>Bước này phải nguyên tử. Hai worker có thể gọi method này với cùng {@code outboxId}
     * khi có entry trùng (relay publish lại, hoặc lần XADD trước đã ghi Redis nhưng update
     * QUEUED bị rollback). Không có kiểu "đọc trạng thái rồi mới update": quyết định thắng thua
     * nằm trong một câu UPDATE duy nhất ({@code claimEmailForProcessing}) với điều kiện trạng
     * thái đặt ngay trong mệnh đề {@code WHERE}. PostgreSQL bảo đảm chỉ một câu sửa được row,
     * nên chỉ một worker nhận 1, worker còn lại nhận 0.</p>
     *
     * @param outboxId ID lấy từ Redis entry
     * @return attempt đã claim; {@link Optional#empty()} nếu row không còn nhận claim
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<ClaimedEmailTask> claimEmail(Long outboxId) {
        Instant now = Instant.now();

        // Token ngẫu nhiên đóng vai "chứng minh chủ sở hữu" của lần claim này. Nó được ghi vào
        // cột processing_token và phải xuất hiện lại y nguyên ở mọi câu update sau đó. Dùng
        // UUID thay vì worker id để hai lần claim khác nhau của cùng một worker vẫn phân biệt.
        UUID token = UUID.randomUUID();

        // Hạn chót mà token còn giá trị. Quá mốc này, PendingReclaimer được phép coi row là bị
        // bỏ rơi và trả về PENDING cho worker khác. Vì vậy processing-lease phải dài hơn timeout
        // xấu nhất của lời gọi Brevo; nếu ngắn hơn, worker đang gửi dở sẽ bị tước quyền trước
        // khi kịp ghi kết quả.
        Instant leaseUntil = now.plus(properties.getProcessingLease());

        // Một câu UPDATE quyết định: QUEUED -> PROCESSING, hoặc PENDING đã tới hạn -> PROCESSING
        // (nhánh thứ hai cứu trường hợp Redis đã có entry nhưng lần update QUEUED trước rollback).
        // Trả 1 là thắng, 0 là thua.
        int claimed = repository.claimEmailForProcessing(outboxId, token, leaseUntil, now);

        // ===== Claim thất bại là kết quả bình thường, không phải sự cố =====
        // claimEmailForProcessing trả 0 dòng khi row không còn nhận claim. Cả hai tầng đều KHÔNG
        // throw, vì đó chỉ có nghĩa "row này không còn thuộc về attempt hiện tại". Ba trạng thái:
        //
        //   SENT / FAILED        : row đã kết thúc, không còn gì để làm.
        //   PROCESSING           : attempt khác đang giữ row — bất kể lease còn hạn hay đã hết, vì
        //                          câu claim không kiểm tra lease_until. Entry ta đang cầm là BẢN
        //                          TRÙNG, không phải entry của owner: entry của owner là record ID
        //                          khác và vẫn nằm trong PEL, do Reclaimer XCLAIM rồi requeue row
        //                          về PENDING khi lease hết hạn. Nên ACK entry trùng không làm mất
        //                          entry của owner.
        //   PENDING chưa tới hạn : đang chờ backoff. Relay sẽ publish lại khi tới next_retry_at.
        //
        // Vì sao chắc entry đang cầm là bản trùng: XREADGROUP ">" chỉ giao mỗi entry đúng một lần
        // cho group, và Relay chỉ XADD row PENDING. Entry dư sinh ra khi lần XADD trước đã tới Redis
        // nhưng row không thành QUEUED — hoặc transaction đánh dấu QUEUED bị rollback, hoặc client
        // timeout sau khi Redis đã nhận (Relay catch DataAccessException rồi hẹn publish lại).
        //
        // Hệ quả tại đây: trả Optional.empty() để consumer ACK entry trùng và đi tiếp.
        if (claimed == 0) {
            return Optional.empty();
        }

        // Claim đã commit nên row chắc chắn tồn tại và đang PROCESSING với token vừa cấp. Đọc lại
        // trong chính transaction này để lấy payload/retryCount tại đúng thời điểm claim.
        EmailOutbox outbox = repository.findById(outboxId)
                .orElseThrow(() -> new IllegalStateException(
                        "Claimed outbox row disappeared: " + outboxId
                ));

        // Trả snapshot thay vì entity: khi method return, transaction đóng và entity thành
        // detached, mọi truy cập lazy sau đó sẽ ném exception. Snapshot cũng chốt dữ liệu tại
        // thời điểm claim nên payload không thể đổi giữa chừng.
        return Optional.of(new ClaimedEmailTask(
                outbox.getId(),
                outbox.getEventType(),
                readPayload(outbox),
                token,
                outbox.getRetryCount(),
                outbox.getMaxRetries()
        ));
    }

    /**
     * Ghi nhận lần gửi đã thành công: {@code PROCESSING -> SENT}.
     *
     * <p>Gọi method này nghĩa là Brevo đã trả 2xx và nhận mail. Method không tự gửi mail, chỉ
     * chốt trạng thái trong DB.</p>
     *
     * <p>Câu update có điều kiện {@code status = 'PROCESSING' AND processing_token = :token},
     * nên {@code false} nghĩa là: mail ĐÃ gửi nhưng row không còn thuộc worker này — thường do
     * lease hết hạn và Reclaimer đã trả row về PENDING, hoặc worker khác đã claim lại. Khi đó DB
     * không ghi nhận lần gửi này, row sẽ được đẩy lại và người nhận có thể nhận email lần hai.
     * Đây là đánh đổi at-least-once đã biết, không phải nhánh bị bỏ sót.</p>
     *
     * <p>Cố tình KHÔNG bỏ điều kiện token để "chắc chắn row thành SENT": update mù sẽ cho worker
     * cũ ghi đè trạng thái mà worker mới đang xử lý.</p>
     *
     * @param attempt attempt đã claim trước khi gọi Brevo, mang token của lần claim đó
     * @return {@code true} nếu SENT đã commit; {@code false} nếu token không còn sở hữu row
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markEmailAsSent(ClaimedEmailTask attempt) {
        // == 1: câu UPDATE sửa đúng 1 dòng. Sửa 0 dòng là status/token không còn khớp; consumer
        // dùng kết quả này để quyết định có ACK Redis entry hay không.
        return repository.markProcessingEmailAsSent(
                attempt.outboxId(),
                attempt.processingToken(),
                Instant.now()
        ) == 1;
    }

    /**
     * Ghi nhận lần gửi thất bại và quyết định bước tiếp theo của row.
     *
     * <p>Ba nhánh, xét theo thứ tự:</p>
     *
     * <ol>
     *   <li><b>Lỗi permanent</b> (Brevo trả 400, địa chỉ sai, template hỏng...) → row thành
     *       {@code FAILED}. Gửi lại đúng payload đó cũng hỏng y như vậy.</li>
     *   <li><b>Retryable nhưng đã hết lượt</b> ({@code retryCount >= maxRetries}) → {@code FAILED}.
     *       {@code retryCount} là số lần thất bại đã ghi nhận TRƯỚC lần này, nên bằng
     *       {@code maxRetries} nghĩa là lần vừa rồi đã là lần thử cuối.</li>
     *   <li><b>Retryable còn lượt</b> → row về {@code PENDING} kèm {@code next_retry_at} trong
     *       tương lai; relay scheduler đẩy lại khi tới giờ.</li>
     * </ol>
     *
     * <p>Method không {@code Thread.sleep()}: chỉ tính mốc thời gian rồi commit, worker quay về
     * đọc Redis tiếp. Việc chờ nằm ở đồng hồ, không chiếm thread.</p>
     *
     * @param attempt attempt đã claim, mang token và bộ đếm retry tại thời điểm claim
     * @param failure lỗi do handler hoặc provider ném ra
     * @return {@code true} nếu kết quả đã commit; {@code false} nếu token không còn hợp lệ
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean recordEmailFailure(ClaimedEmailTask attempt, RuntimeException failure) {
        // Chuẩn hoá trước để phần còn lại chỉ phải xử lý một kiểu exception duy nhất.
        MailDeliveryException deliveryFailure = normalize(failure);
        Instant now = Instant.now();
        String error = describe(deliveryFailure);

        // Nhánh 1 và 2 gộp lại: dù vì lý do gì mà lần sau cũng không thể thành công thì kết thúc.
        if (!deliveryFailure.isRetryable()
                || attempt.retryCount() >= attempt.maxRetries()) {
            return markFailed(attempt, error, now);
        }

        // Nhánh 3: còn lượt. Lần thất bại này là lần thứ (retryCount + 1), dùng số đó để chọn
        // bậc backoff cấu hình (30s, 1m, 2m, 5m...). Bậc cuối được lặp lại nếu danh sách hết.
        int failedAttemptNumber = attempt.retryCount() + 1;
        Duration delay = properties.retryDelayFor(failedAttemptNumber);

        // Provider có quyền đòi chờ lâu hơn cấu hình (Brevo 429 kèm Retry-After). Lấy mốc lớn hơn
        // trong hai mốc để không thử lại sớm hơn điều provider yêu cầu.
        if (deliveryFailure.retryAfter() != null
                && deliveryFailure.retryAfter().compareTo(delay) > 0) {
            delay = deliveryFailure.retryAfter();
        }

        Instant nextRetryAt = now.plus(delay);

        // OTP chỉ còn giá trị tới expiresAt. Nếu mốc thử lại rơi vào hoặc sau mốc đó thì gửi lại
        // cũng vô nghĩa (người dùng nhận mã đã hết hạn), nên đóng row FAILED thay vì hẹn retry.
        if (otpExpiresBeforeRetry(attempt.payload(), nextRetryAt)) {
            return markFailed(
                    attempt,
                    "OTP_EXPIRES_BEFORE_RETRY: OTP would expire before the next attempt",
                    now
            );
        }

        // Ghi PENDING + retry_count + 1 + next_retry_at. Câu update có guard token và
        // "retry_count < max_retries" ở phía DB, nên kể cả snapshot đã cũ cũng không vượt trần
        // retry. Trả 0 = token đã mất quyền, consumer không ACK entry.
        return repository.scheduleProcessingEmailForRetry(
                attempt.outboxId(),
                attempt.processingToken(),
                nextRetryAt,
                error,
                now
        ) == 1;
    }

    /**
     * Quy mọi lỗi về {@link MailDeliveryException}.
     *
     * <p>Lỗi đã được provider phân loại (retryable/permanent) thì giữ nguyên. Lỗi không rõ nguồn
     * gốc — thường là bug trong handler: thiếu biến template, dữ liệu sai kiểu, NPE — được coi
     * là permanent, vì gửi lại cùng payload sẽ hỏng y hệt. Nếu coi là retryable, một bug sẽ bị
     * retry đủ số lượt và tạo ra hàng loạt lần gửi vô ích.</p>
     */
    private static MailDeliveryException normalize(RuntimeException failure) {
        if (failure instanceof MailDeliveryException deliveryFailure) {
            return deliveryFailure;
        }
        return MailDeliveryException.permanent(
                "EMAIL_HANDLER_ERROR",
                failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage(),
                failure
        );
    }

    /**
     * Kiểm tra mốc thử lại có rơi vào lúc OTP đã hết giá trị hay không.
     *
     * <p>{@code !nextRetryAt.isBefore(expiresAt)} đọc là "thời điểm thử lại không sớm hơn thời
     * điểm hết hạn", tức bằng hoặc sau mốc hết hạn — cả hai đều quá muộn. Chỉ khi thử lại còn
     * TRƯỚC lúc hết hạn thì mới đáng giữ row để gửi lại.</p>
     *
     * <p>Chỉ áp dụng cho template OTP; template khác không có {@code expiresAt} nên bỏ qua.</p>
     */
    private static boolean otpExpiresBeforeRetry(
            EmailOutboxPayload payload,
            Instant nextRetryAt
    ) {
        return "otp".equals(payload.templateName())
                && payload.expiresAt() != null
                && !nextRetryAt.isBefore(payload.expiresAt());
    }

    /**
     * Kết thúc row ở trạng thái {@code FAILED}, vẫn bằng đúng processing token.
     *
     * <p>Trả {@code false} khi token đã mất quyền: kết quả thất bại của worker này không được ghi
     * và consumer giữ nguyên Redis entry để Reclaimer xử lý tiếp.</p>
     */
    private boolean markFailed(ClaimedEmailTask attempt, String error, Instant now) {
        return repository.markProcessingEmailAsFailed(
                attempt.outboxId(),
                attempt.processingToken(),
                error,
                now
        ) == 1;
    }

    /**
     * Chuyển cột JSONB {@code outbox.payload} thành record có kiểu để handler dùng.
     *
     * <p>Payload coi như bất biến: mỗi attempt đọc lại từ DB chứ không giữ trong bộ nhớ giữa các
     * lần retry, và {@code idempotencyKey} bên trong phải y nguyên để Brevo nhận ra đây là cùng
     * một email.</p>
     *
     * @param outbox row vừa claim, còn nằm trong transaction hiện tại
     * @return payload đã deserialize
     * @throws IllegalStateException khi payload không khớp schema — dữ liệu hỏng thì lỗi ngay
     *         thay vì để handler nhận object rỗng
     */
    private EmailOutboxPayload readPayload(EmailOutbox outbox) {
        try {
            return objectMapper.treeToValue(outbox.getPayload(), EmailOutboxPayload.class);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException(
                    "Cannot deserialize payload for outboxId=" + outbox.getId(),
                    exception
            );
        }
    }

    /**
     * Tạo chuỗi lưu vào cột {@code last_error}.
     *
     * <p>Dạng {@code CODE: message}. Mã đứng trước để có thể group và thống kê lỗi theo mã ổn
     * định; phần message chỉ để đọc khi debug.</p>
     */
    private static String describe(MailDeliveryException failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank()
                ? failure.code()
                : failure.code() + ": " + message;
    }
}
```

Không gọi `Thread.sleep()` ở đây. Method chỉ tính `nextRetryAt`, commit DB rồi trả worker về vòng đọc
Redis tiếp theo.

## 56. Bước 8 — Chặn OTP hết hạn trước khi gọi Brevo

Thay `EmailOutboxMailHandler.java` bằng:

```java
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
```

Không đọc TTL OTP hiện tại từ Redis trong handler. `expiresAt` là snapshot đã được ghi cùng outbox row;
nhờ vậy việc gửi không phụ thuộc key OTP còn tồn tại đúng lúc worker chạy hay không.

## 57. Bước 9 — Consumer không cần biết HTTP status

`EmailOutboxStreamConsumer` không cần thêm `if (status == ...)`. Giữ nguyên nhánh:

```java
        try {
            mailHandler.send(attempt);
        } catch (RuntimeException sendFailure) {
            if (attemptService.recordEmailFailure(attempt, sendFailure)) {
                acknowledge(record);
            }
            return;
        }
```

Phân trách nhiệm:

```text
HttpMailSender             hiểu HTTP/Brevo và ném typed failure
EmailOutboxMailHandler     hiểu template/payload/OTP expiry
EmailOutboxAttemptService  quyết định FAILED hay PENDING + nextRetryAt
EmailOutboxStreamConsumer  chỉ điều phối và ACK sau DB commit
```

## 58. Bước 10 — Sửa các constructor ClaimedEmailTask trong test cũ

Mọi constructor cũ:

```java
new ClaimedEmailTask(42L, "EMAIL", payload, token)
```

đổi thành:

```java
new ClaimedEmailTask(
        42L,
        "EMAIL",
        payload,
        token,
        0,  // chưa có attempt thất bại trước đó
        2   // cho phép tối đa hai lần retry
)
```

Đặc biệt phải sửa `EmailOutboxStreamConsumerTest` và đoạn tạo `staleWorker` trong
`EmailOutboxAttemptServiceIntegrationTest`.

Trong annotation của `EmailOutboxAttemptServiceIntegrationTest`, thay property cũ bằng:

```java
"app.email-outbox.retry-delays[0]=10ms"
```

Trong test retry, thay `new RuntimeException(...)` bằng typed retryable failure:

```java
MailDeliveryException.retryable(
        "BREVO_HTTP_503",
        "Brevo unavailable",
        null,
        null
)
```

Thêm test permanent failure vào cùng class:

```java
    @Test
    void permanentFailureMarksEmailFailedWithoutSchedulingRetry() {
        Long outboxId = createQueuedEmail(5);
        ClaimedEmailTask claimed = attemptService.claimEmail(outboxId).orElseThrow();

        assertThat(attemptService.recordEmailFailure(
                claimed,
                MailDeliveryException.permanent(
                        "BREVO_HTTP_400",
                        "invalid recipient",
                        null
                )
        )).isTrue();

        EmailOutbox failed = repository.findById(outboxId).orElseThrow();
        assertThat(failed.getStatus()).isEqualTo(EmailOutboxStatus.FAILED);
        assertThat(failed.getRetryCount()).isEqualTo(1);
        assertThat(failed.getNextRetryAt()).isNull();
        assertThat(failed.getLastError()).startsWith("BREVO_HTTP_400:");
    }
```

## 59. Bước 11 — Unit test bảng backoff

Tạo `config/EmailOutboxPropertiesTest.java`:

```java
package com.example.boilerplate.features.email.outbox.config;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/** Kiểm tra ánh xạ số lần thất bại sang business backoff. */
class EmailOutboxPropertiesTest {

    @Test
    void retryDelayUsesConfiguredOrderThenKeepsLastValue() {
        EmailOutboxProperties properties = new EmailOutboxProperties();

        assertThat(properties.retryDelayFor(1)).isEqualTo(Duration.ofSeconds(30));
        assertThat(properties.retryDelayFor(2)).isEqualTo(Duration.ofMinutes(1));
        assertThat(properties.retryDelayFor(3)).isEqualTo(Duration.ofMinutes(2));
        assertThat(properties.retryDelayFor(4)).isEqualTo(Duration.ofMinutes(5));
        assertThat(properties.retryDelayFor(5)).isEqualTo(Duration.ofMinutes(5));
    }
}
```

## 60. Bước 12 — Unit test OTP expiry

Tạo `handler/EmailOutboxMailHandlerTest.java`:

```java
package com.example.boilerplate.features.email.outbox.handler;

import com.example.boilerplate.features.email.outbox.model.ClaimedEmailTask;
import com.example.boilerplate.features.email.outbox.model.EmailOutboxPayload;
import com.example.boilerplate.infrastructure.mail.EmailService;
import com.example.boilerplate.infrastructure.mail.MailDeliveryException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** Kiểm tra OTP hết hạn không bao giờ được gửi tới provider. */
@ExtendWith(MockitoExtension.class)
class EmailOutboxMailHandlerTest {

    @Mock
    private EmailService emailService;

    private EmailOutboxMailHandler handler;

    @BeforeEach
    void setUp() {
        handler = new EmailOutboxMailHandler(emailService);
    }

    @Test
    void expiredOtpIsRejectedBeforeCallingEmailService() {
        ClaimedEmailTask task = otpTask(Instant.now().minusSeconds(1));

        assertThatThrownBy(() -> handler.send(task))
                .isInstanceOf(MailDeliveryException.class)
                .satisfies(error -> {
                    MailDeliveryException failure = (MailDeliveryException) error;
                    org.assertj.core.api.Assertions.assertThat(failure.code())
                            .isEqualTo("OTP_EXPIRED");
                    org.assertj.core.api.Assertions.assertThat(failure.isRetryable())
                            .isFalse();
                });
        verifyNoInteractions(emailService);
    }

    @Test
    void validOtpKeepsIdempotencyKeyWhenSending() {
        ClaimedEmailTask task = otpTask(Instant.now().plusSeconds(60));

        handler.send(task);

        verify(emailService).sendOtpEmail(
                "alice@example.com",
                "Alice",
                "123456",
                task.payload().idempotencyKey().toString()
        );
    }

    private static ClaimedEmailTask otpTask(Instant expiresAt) {
        EmailOutboxPayload payload = new EmailOutboxPayload(
                "alice@example.com",
                "otp",
                Map.of("username", "Alice", "otp", "123456"),
                UUID.randomUUID(),
                expiresAt
        );
        return new ClaimedEmailTask(
                42L,
                "EMAIL",
                payload,
                UUID.randomUUID(),
                0,
                2
        );
    }
}
```

## 61. Bước 13 — Unit test HTTP classification của Brevo

Tạo `infrastructure/mail/HttpMailSenderTest.java`:

```java
package com.example.boilerplate.infrastructure.mail;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

/** Kiểm tra Brevo response được đổi thành typed failure đúng nhóm. */
class HttpMailSenderTest {

    private MailHttpProperties properties;
    private MockRestServiceServer server;
    private HttpMailSender sender;

    @BeforeEach
    void setUp() {
        properties = new MailHttpProperties();
        properties.setApiUrl("https://brevo.test/v3/smtp/email");
        properties.setApiKey("test-key");
        properties.setSenderEmail("sender@example.com");
        properties.setSenderName("FindJob");

        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        RestClient client = builder
                .baseUrl(properties.getApiUrl())
                .defaultHeader("api-key", properties.getApiKey())
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .build();
        sender = new HttpMailSender(properties, new ObjectMapper(), client);
    }

    @Test
    void duplicateIdempotencyKeyIsTreatedAsSuccess() {
        server.expect(requestTo(properties.getApiUrl()))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("""
                                {"code":"duplicate_parameter","message":"duplicate key"}
                                """));

        assertThatCode(() -> send("same-key")).doesNotThrowAnyException();
        server.verify();
    }

    @Test
    void rateLimitIsRetryableAndCarriesProviderDelay() {
        server.expect(requestTo(properties.getApiUrl()))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS)
                        .header("x-sib-ratelimit-reset", "45")
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("""
                                {"code":"too_many_requests","message":"rate limited"}
                                """));

        MailDeliveryException failure = catchThrowableOfType(
                () -> send("rate-limit-key"),
                MailDeliveryException.class
        );

        assertThat(failure.code()).isEqualTo("BREVO_HTTP_429");
        assertThat(failure.isRetryable()).isTrue();
        assertThat(failure.retryAfter()).isEqualTo(Duration.ofSeconds(45));
        server.verify();
    }

    @Test
    void badRequestOtherThanDuplicateIsPermanent() {
        server.expect(requestTo(properties.getApiUrl()))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("""
                                {"code":"invalid_parameter","message":"invalid recipient"}
                                """));

        MailDeliveryException failure = catchThrowableOfType(
                () -> send("bad-request-key"),
                MailDeliveryException.class
        );

        assertThat(failure.code()).isEqualTo("BREVO_HTTP_400");
        assertThat(failure.isRetryable()).isFalse();
        server.verify();
    }

    private void send(String idempotencyKey) {
        sender.sendHtmlEmail(
                "alice@example.com",
                "Welcome",
                "<p>Hello</p>",
                idempotencyKey
        );
    }
}
```

## 62. Failure matrix sau Đợt 4

| Tình huống | Kết quả |
|---|---|
| HTTP 2xx | `SENT`, sau đó XACK |
| HTTP 400 `duplicate_parameter` | Coi là thành công, `SENT`, sau đó XACK |
| HTTP 408 | `PENDING` nếu còn retry; nếu hết lượt thì `FAILED` |
| HTTP 429 | Retryable; delay là max của DB backoff và header Brevo |
| HTTP 5xx | Retryable theo DB backoff |
| Connect/read timeout | Retryable theo DB backoff |
| HTTP 400 khác | `FAILED` ngay |
| HTTP 401/403/404/422 | `FAILED` ngay |
| Template hoặc variables sai | `FAILED` ngay với `EMAIL_HANDLER_ERROR` |
| OTP thiếu expiresAt | `FAILED` với `OTP_EXPIRY_MISSING`, không gọi Brevo |
| OTP đã hết hạn | `FAILED` với `OTP_EXPIRED`, không gọi Brevo |
| OTP sẽ hết hạn trước nextRetryAt | `FAILED` với `OTP_EXPIRES_BEFORE_RETRY` |
| Ghi PENDING/FAILED vào DB lỗi | Không XACK; entry giữ trong PEL cho Đợt 5 |
| Brevo success nhưng ghi SENT lỗi | Không XACK; entry giữ trong PEL cho Đợt 5 |

## 63. Tự kiểm tra sau khi code

Chạy:

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-21'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
./mvnw.cmd -DskipTests compile
./mvnw.cmd "-Dtest=EmailOutboxPersistenceTest,EmailOutboxRelayServiceTest,EmailOutboxRelayIntegrationTest,EmailOutboxAttemptServiceIntegrationTest,EmailOutboxStreamConsumerTest,EmailOutboxConsumerIntegrationTest,EmailOutboxPropertiesTest,EmailOutboxMailHandlerTest,HttpMailSenderTest" test
```

Nếu giữ nguyên số test của các class cũ và thêm đúng test trong hướng dẫn:

```text
Tests run: 22, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

Quét để chắc không còn HTTP retry lồng:

```powershell
rg -n "Thread\.sleep|maxRetries|retryBaseMs|while \(true\)" `
  src/main/java/com/example/boilerplate/infrastructure/mail
```

Kết quả mong đợi: không còn vòng retry hoặc sleep trong `HttpMailSender`.

Quét để chắc consumer không hiểu chi tiết Brevo:

```powershell
rg -n "429|duplicate_parameter|BREVO_HTTP" `
  src/main/java/com/example/boilerplate/features/email/outbox/consumer
```

Kết quả mong đợi: không có kết quả.

## 64. Tiêu chí hoàn thành Đợt 4

- [ ] `HttpMailSender` gọi đúng một HTTP request cho mỗi lần được gọi.
- [ ] Không còn `Thread.sleep()` hoặc retry loop trong HTTP mail sender.
- [ ] HTTP 408/429/5xx và network failure được đánh dấu retryable.
- [ ] HTTP 4xx khác được đánh dấu permanent.
- [ ] `duplicate_parameter` được coi là thành công.
- [ ] Consumer không parse HTTP status hoặc response text.
- [ ] PostgreSQL là nơi duy nhất lưu `next_retry_at`.
- [ ] Backoff mặc định là `30s, 1m, 2m, 5m` và giữ 5m cho các lần sau.
- [ ] Provider retry-after lớn hơn DB backoff được tôn trọng nhưng có cap.
- [ ] Lỗi permanent chuyển thẳng sang `FAILED` dù vẫn còn retry.
- [ ] OTP thiếu/hết hạn không gọi `EmailService` hoặc Brevo.
- [ ] OTP không được schedule tới sau `expiresAt`.
- [ ] Mọi update kết quả vẫn có processing token guard.
- [ ] Chưa có PEL reclaimer hoặc transport DLQ.
- [ ] Compile thành công và toàn bộ 22 test của module Email Outbox pass.

## 65. Khi code xong cần gửi gì để review

Gửi yêu cầu: **“Review Đợt 4”**.

Mình sẽ kiểm tra:

- còn HTTP retry lồng hoặc sleep giữ worker hay không;
- bảng phân loại 408/429/5xx/4xx có đúng hay không;
- duplicate idempotency key có thật sự đi vào nhánh success hay không;
- permanent failure có bỏ qua retry còn dư hay không;
- backoff có dùng `retryCount` đúng off-by-one hay không;
- OTP hết hạn có bị gọi Brevo hay không;
- mọi nhánh ACK có tiếp tục xảy ra sau DB commit hay không.

### Tài liệu Brevo dùng để chốt policy

- Idempotency key và TTL 30 phút: <https://developers.brevo.com/docs/heterogenous-versions-batch-emails>
- Rate-limit headers: <https://developers.brevo.com/docs/limit-headers>
- Transactional email request headers: <https://developers.brevo.com/reference/send-transac-email>

---

# Đợt 5 — PEL recovery, lease reclaimer và transport DLQ

## 66. Mục tiêu của đợt này

Đợt 3 chỉ đọc entry mới bằng `XREADGROUP ... >`. Nếu application chết sau khi Redis giao entry
nhưng trước khi `XACK`, entry sẽ nằm trong Pending Entries List (PEL) và consumer bình thường không
đọc lại nó. Đợt 5 bổ sung một reclaimer để thu hồi những entry đã bị bỏ rơi.

Luồng recovery phải giữ đúng nguyên tắc:

```text
Mỗi chu kỳ (fixedDelay 5s), reclaimer làm đúng 4 bước trên Redis:

  (1) XPENDING  lấy 1 trang PEL theo cursor
        |
  (2) lọc entry có idle >= processingLease        ← chưa đủ idle: bỏ qua, không XCLAIM
        |
  (3) XCLAIM các entry đó sang consumer riêng của reclaimer
        |
  (4) với từng entry đã XCLAIM, đi 2 bước dưới đây:

  ── Bước 4a: parse entry ─────────────────────────────────────────────
     không đọc được outboxId  ──→ XADD DLQ (MALFORMED_OUTBOX_ID) ──→ XACK

  ── Bước 4b: reconcile(outboxId) với PostgreSQL, mỗi entry 1 transaction ──
     không có row              ──→ XADD DLQ (OUTBOX_ROW_NOT_FOUND) ──→ XACK
     SENT / FAILED / PENDING   ───────────────────────────────────────→ XACK
     QUEUED                    ──→ UPDATE về PENDING ──────────────────→ XACK
     PROCESSING, lease hết hạn ──→ UPDATE về PENDING, clear token/lease ─→ XACK
     PROCESSING, lease còn hạn ──→ không đổi gì ────────────────────→ giữ PEL
```

Reclaimer **không gọi `EmailOutboxMailHandler`, `EmailService` hoặc Brevo**. Nó chỉ hòa giải Redis
với PostgreSQL; relay và consumer bình thường sẽ tạo attempt gửi mail tiếp theo.

## 67. Giới hạn có chủ ý của Đợt 5

- Chưa làm API replay thủ công cho row `FAILED`.
- Chưa làm retention bằng `XTRIM` hoặc xóa row terminal.
- Chưa thêm metrics/alert.
- Transport DLQ chấp nhận at-least-once: nếu `XADD` DLQ thành công nhưng `XACK` lỗi, lần recovery sau
  có thể tạo thêm một DLQ entry. Không được đảo thứ tự thành ACK trước XADD vì có thể mất message.
- Dùng `XPENDING` có cursor và `XCLAIM` vì Spring Data Redis 3.5.13 chưa expose high-level
  `XAUTOCLAIM`. Không nâng dependency chỉ để dùng một command khác.

## 68. File cần tạo và file cần sửa

Tạo mới:

```text
src/main/java/com/example/boilerplate/features/email/outbox/model/EmailRecoveryAction.java
src/main/java/com/example/boilerplate/features/email/outbox/consumer/EmailOutboxRecordParser.java
src/main/java/com/example/boilerplate/features/email/outbox/recovery/EmailOutboxRecoveryService.java
src/main/java/com/example/boilerplate/features/email/outbox/recovery/EmailOutboxPendingReclaimer.java
src/test/java/com/example/boilerplate/features/email/outbox/recovery/EmailOutboxRecoveryIntegrationTest.java
```

Sửa:

```text
src/main/java/com/example/boilerplate/features/email/outbox/config/EmailOutboxProperties.java
src/main/java/com/example/boilerplate/features/email/outbox/repository/EmailOutboxRepository.java
src/main/java/com/example/boilerplate/features/email/outbox/producer/EmailOutboxStreamProducer.java
src/main/java/com/example/boilerplate/features/email/outbox/consumer/EmailOutboxStreamConsumer.java
src/main/resources/application.yml
```

Đợt này không cần migration mới: `processing_token`, `lease_until` và index lease đã có từ V18.

## 69. Bước 1 — Khai báo kết quả hòa giải

Tạo `EmailRecoveryAction.java`:

```java
package com.example.boilerplate.features.email.outbox.model;

/**
 * Việc phải làm với một Redis PEL entry, sau khi đã đối chiếu xong với PostgreSQL.
 *
 * <p>Recovery phải trả lời hai câu hỏi cho mỗi entry: <i>row trong DB ra sao</i> và <i>entry Redis
 * nên bị xử lý thế nào</i>. Enum này là câu trả lời thứ hai. Service DB quyết định giá trị, còn
 * reclaimer là nơi duy nhất thực thi lệnh Redis tương ứng.</p>
 *
 * <p>Tách riêng khỏi {@code boolean} vì kết quả có ba khả năng, và hai trong số đó đều "không phải
 * lỗi": giữ entry lại để chờ và đẩy sang DLQ là hai hành động khác hẳn nhau. Nếu chỉ dùng
 * {@code true}/{@code false} thì người đọc rất dễ nhầm {@code false} là "thất bại, bỏ qua", và
 * entry có thể bị ACK mất trong khi DB chưa an toàn.</p>
 */
public enum EmailRecoveryAction {

    /**
     * DB đã ở trạng thái an toàn cho entry này, không còn kết quả nào cần ghi nhận.
     *
     * <p>ACK xảy ra ở hai nhóm tình huống, phân biệt theo việc row đã an toàn từ trước hay vừa
     * được reclaimer đưa về trạng thái an toàn:</p>
     *
     * <ul>
     *   <li><b>Row đã ở trạng thái an toàn khi đọc:</b> {@code SENT}/{@code FAILED} (kết thúc),
     *       hoặc {@code PENDING} (relay sẽ publish một entry mới khi tới {@code next_retry_at}).
     *       </li>
     *   <li><b>Reclaimer vừa requeue thành công:</b> row {@code QUEUED} (worker chết trước khi
     *       claim) hoặc {@code PROCESSING} đã hết lease, cả hai đều được đưa về {@code PENDING} —
     *       entry tiếp theo cũng do relay tạo.</li>
     * </ul>
     *
     * <p>Cả hai nhóm dẫn tới cùng kết luận: entry đang cầm không còn attempt nào cần ghi nhận kết
     * quả, nên ACK được. Lưu ý ACK chỉ xoá entry khỏi PEL, không {@code XDEL} khỏi stream.</p>
     */
    ACK,

    /**
     * Chưa quyết định được, phải giữ entry trong PEL và xét lại ở lần quét sau.
     *
     * <p>Trả về khi câu UPDATE của recovery sửa 0 dòng, vì một trong hai lý do khác nhau về bản
     * chất:</p>
     *
     * <ul>
     *   <li><b>Lease còn hạn</b> (chỉ với row {@code PROCESSING}): đây là trạng thái hợp lệ, không
     *       phải lỗi. Worker thật vẫn đang trong thời gian được phép xử lý — rất có thể đang gọi
     *       Brevo. Thu hồi lúc này sẽ khiến hai worker cùng gửi một email, nên phải chờ.</li>
     *   <li><b>Row vừa bị đổi trạng thái</b> (row {@code QUEUED} hoặc {@code PROCESSING}): một
     *       worker khác vừa claim hoặc vừa hoàn tất row trong khoảng giữa lúc {@code findById} và
     *       lúc chạy UPDATE, nên điều kiện {@code WHERE} không còn khớp. Lần quét sau đọc lại sẽ
     *       thấy trạng thái mới và quyết định đúng.</li>
     * </ul>
     *
     * <p><b>Lần quét sau không nhất thiết là chu kỳ kế tiếp.</b> Reclaimer chạy theo cursor: nếu
     * PEL còn nhiều entry hơn một batch, entry bị giữ lại phải chờ quét hết phần còn lại rồi quay
     * về đầu PEL mới được xét lại. Vì nó chưa bị ACK nên chắc chắn vẫn còn trong PEL để gặp lại.
     * </p>
     */
    KEEP_IN_PEL,

    /**
     * Entry trỏ tới một {@code outboxId} không có row trong PostgreSQL.
     *
     * <p>Không có gì để sửa trong DB, nhưng cũng không nên ACK im lặng: entry phải được chép sang
     * transport DLQ để còn dấu vết điều tra, rồi mới ACK bản gốc đúng thứ tự đó — XADD DLQ lỗi
     * thì giữ nguyên entry trong PEL.</p>
     *
     * <p><b>Đây là nhánh phòng ngừa, không phải đường đi bình thường.</b> Trong một môi trường,
     * code hiện tại không bao giờ xoá row {@code outbox} và bảng cũng không có FK để cascade, nên
     * hễ relay {@code XADD} được thì row chắc chắn còn. Nhánh này chỉ chạy khi entry và DB không
     * cùng nguồn gốc:</p>
     *
     * <ul>
     *   <li><b>Stream dùng chung giữa nhiều môi trường.</b> {@code app.email-outbox.stream-key}
     *       không kèm tên môi trường, nên một instance trỏ nhầm Redis của môi trường khác sẽ đọc
     *       entry trỏ tới {@code outboxId} chỉ tồn tại trong DB bên kia. Đây là nguyên nhân chính
     *       khiến nhánh này cần tồn tại.</li>
     *   <li><b>Entry được tạo ngoài relay</b> — XADD tay khi debug, hoặc test cố ý dùng
     *       {@code outboxId} không tồn tại để luyện chính nhánh này.</li>
     *   <li><b>DB được restore/PITR về mốc trước khi row tồn tại</b>, còn Redis giữ entry cũ; hoặc
     *       row bị xoá tay trên DB.</li>
     *   <li><b>Tương lai:</b> khi retention xoá row terminal theo tuổi (dự kiến Đợt 8, dùng index
     *       {@code idx_outbox_status_sent_created}), entry mồ côi sẽ trở thành trường hợp bình
     *       thường thay vì ngoại lệ.</li>
     * </ul>
     *
     * <p>Trường hợp "XADD thành công nhưng transaction tạo outbox rollback" <b>không</b> dẫn tới
     * đây: relay chỉ publish row đã đọc được, tức đã commit. Nếu lần XADD trước thành công mà
     * transaction đánh dấu {@code QUEUED} rollback thì row vẫn còn ở {@code PENDING} và rơi vào
     * nhánh {@link #ACK}.</p>
     */
    MOVE_TO_TRANSPORT_DLQ
}
```

Không dùng `boolean` vì recovery có ba kết quả khác nhau. Enum giúp caller không nhầm `false` là
“giữ PEL” hay “đưa DLQ”.

## 70. Bước 2 — Thêm cấu hình reclaimer và DLQ

Thêm các field sau vào `EmailOutboxProperties`:

```java
/**
 * Stream lưu các entry không thể xử lý ở lớp vận chuyển.
 *
 * <p>Ba loại entry vào đây: {@code outboxId} thiếu/không phải số/không dương, và entry trỏ tới
 * một {@code outboxId} không còn row trong PostgreSQL. Đây là nơi lưu bằng chứng, không phải hàng
 * đợi để retry tự động — muốn gửi lại thì phải tạo outbox row mới hoặc thao tác tay.</p>
 *
 * <p>Tách khỏi stream chính để một entry hỏng không bị worker đọc lại vô hạn, và để việc đếm/giám
 * sát DLQ không lẫn với lưu lượng mail bình thường.</p>
 */
@NotBlank
private String transportDlqStreamKey = "findjob:email:outbox:dlq";

/**
 * Tên consumer mà reclaimer dùng khi {@code XCLAIM} entry về mình.
 *
 * <p>Phải khác tên của các worker gửi mail. Nếu trùng, entry bị thu hồi sẽ đội lốt entry do một
 * worker bình thường giữ, và mọi số liệu "consumer nào đang ôm entry" trở nên vô nghĩa khi điều
 * tra sự cố.</p>
 *
 * <p>Không cần duy nhất toàn hệ thống như tên worker: reclaimer chỉ claim rồi ACK ngay trong cùng
 * một vòng xử lý, không giữ entry lâu dài.</p>
 */
@NotBlank
private String reclaimerConsumerName = "email-reclaimer-local";

/**
 * Số entry PEL tối đa đọc trong một trang {@code XPENDING}.
 *
 * <p>Đây cũng là kích thước trang của cursor: đọc xong một trang thì lần sau bắt đầu sau ID cuối
 * của trang đó. Giá trị nhỏ làm mỗi chu kỳ chạy nhanh nhưng cần nhiều chu kỳ mới quét hết PEL lớn;
 * giá trị lớn quét nhanh hơn nhưng giữ thread lâu và tốn bộ nhớ cho danh sách ID.</p>
 */
@Min(1)
private int reclaimerBatchSize = 50;

/**
 * Khoảng nghỉ giữa hai lần reclaimer chạy.
 *
 * <p>Đây là {@code fixedDelay}: khoảng nghỉ tính từ lúc lượt trước kết thúc, nên các lượt không
 * bao giờ chồng lên nhau dù một lượt chạy lâu hơn dự kiến. Không cần đặt quá nhỏ — entry chỉ đáng
 * thu hồi sau khi {@code processingLease} trôi qua, thường tính bằng phút.</p>
 */
@Min(100)
private long reclaimerIntervalMs = 5_000;
```

Thêm vào `application.yml`, cùng cấp với `processing-lease` và `retry-delays`:

```yaml
# Stream hứng entry rác/mồ côi trước khi entry gốc bị XACK. Không phải hàng đợi retry tự động.
transport-dlq-stream-key: ${EMAIL_OUTBOX_DLQ_STREAM_KEY:findjob:email:outbox:dlq}
# Tên consumer riêng khi reclaimer XCLAIM entry về mình; phải khác tên worker gửi mail.
reclaimer-consumer-name: ${EMAIL_OUTBOX_RECLAIMER_NAME:email-reclaimer-local}
# Số entry PEL đọc mỗi trang XPENDING, cũng là kích thước một bước của cursor.
reclaimer-batch-size: ${EMAIL_OUTBOX_RECLAIMER_BATCH_SIZE:50}
# fixedDelay giữa hai lượt quét; không tính từ lúc bắt đầu nên các lượt không chồng nhau.
reclaimer-interval-ms: ${EMAIL_OUTBOX_RECLAIMER_INTERVAL_MS:5000}
```

Không thêm một cấu hình `reclaimer-min-idle` riêng. Reclaimer dùng luôn `processingLease` làm
`minIdle` cho `XCLAIM`. Như vậy một entry không bị thu hồi sớm hơn khoảng thời gian worker được quyền
xử lý attempt.

## 71. Bước 3 — Thêm atomic query đưa row bị bỏ rơi về PENDING

Thêm hai method sau vào `EmailOutboxRepository`:

```java
/**
 * Thu hồi row {@code QUEUED} bị bỏ rơi: đưa về {@code PENDING} để relay publish lại.
 *
 * <p><b>Tình huống xảy ra lỗi:</b> relay đã {@code XADD} entry vào Redis và set row thành
 * {@code QUEUED}; một worker đã đọc entry đó bằng {@code XREADGROUP >} nên entry đã vào PEL;
 * rồi instance chết trước khi worker kịp claim row trong PostgreSQL. Row kẹt ở {@code QUEUED},
 * entry kẹt trong PEL — và không ai xử lý tiếp, vì cả hai phía đều không nhìn thấy nó nữa:
 * relay chỉ lấy row {@code PENDING}, còn {@code XREADGROUP >} chỉ giao entry chưa từng được
 * giao.</p>
 *
 * <p><b>Phân biệt với trường hợp tự lành.</b> Nếu instance chết khi <i>chưa worker nào đọc</i>
 * entry, entry vẫn ở trạng thái undelivered trong stream và <b>không</b> nằm trong PEL. Khi
 * instance mới khởi động, {@code XREADGROUP >} giao lại entry đó bình thường, worker claim
 * được row {@code QUEUED} và gửi mail — không cần reclaimer can thiệp. {@code XREADGROUP}
 * ghi entry vào PEL <i>ngay tại thời điểm giao</i>, nên khoảng nguy hiểm chỉ bắt đầu từ lúc
 * entry đã thuộc về một worker cụ thể.</p>
 *
 * <p><b>Vì sao không tăng {@code retry_count}:</b> chưa có bằng chứng Brevo từng được gọi. Tăng
 * bộ đếm ở đây sẽ khiến một sự cố hạ tầng (pod bị kill) ăn mất lượt retry nghiệp vụ của khách.</p>
 *
 * <p><b>Vì sao vẫn cần điều kiện {@code status = 'QUEUED'}:</b> giữa lúc reclaimer đọc trạng thái
 * và lúc chạy câu update, một worker có thể vừa claim row (thành {@code PROCESSING}) hoặc đã xử
 * lý xong (thành {@code SENT}). Trả 0 trong trường hợp đó là tín hiệu đúng — reclaimer hiểu là
 * "không phải mình giành được" và giữ entry lại, không ACK.</p>
 *
 * <p>{@code next_retry_at = :now} để relay thấy row này ngay ở lượt quét kế tiếp, không phải chờ
 * hết một khoảng backoff nào.</p>
 *
 * @param outboxId ID row lấy từ PEL entry
 * @param now thời điểm hòa giải
 * @return 1 nếu row được đưa về PENDING; 0 nếu row không còn ở trạng thái QUEUED
 */
@Modifying(clearAutomatically = true, flushAutomatically = true)
@Query(value = """
        UPDATE outbox
        SET status = 'PENDING',
            next_retry_at = :now,
            last_error = 'REDIS_ENTRY_ABANDONED_BEFORE_DB_CLAIM',
            processing_token = NULL,
            lease_until = NULL,
            updated_at = :now
        WHERE id = :outboxId
          AND status = 'QUEUED'
        """, nativeQuery = true)
int requeueAbandonedQueuedEmail(
        @Param("outboxId") Long outboxId,
        @Param("now") Instant now
);

/**
 * Thu hồi row {@code PROCESSING} khi quyền xử lý (lease) đã hết hạn.
 *
 * <p><b>Tình huống xảy ra lỗi:</b> worker đã claim row và đang gọi Brevo thì bị kill hoặc treo.
 * Row kẹt ở {@code PROCESSING}, token vẫn còn đó nhưng không ai dùng. Đây là trạng thái nguy hiểm
 * nhất vì nó trông giống "đang xử lý bình thường" với mọi câu query khác.</p>
 *
 * <p><b>Điều kiện {@code lease_until <= :now} là chốt an toàn:</b> chỉ thu hồi khi worker đã thực
 * sự quá hạn. Lease còn hạn trả 0, nghĩa là "có thể worker thật vẫn đang gửi", và reclaimer giữ
 * entry lại. Thu hồi quá sớm sẽ khiến hai worker gửi cùng một email.</p>
 *
 * <p>{@code processing_token = NULL} là điểm mấu chốt chống ghi đè: worker cũ khi quay lại gọi
 * {@code markProcessingEmailAsSent} với token cũ sẽ sửa 0 dòng (vì row không còn token đó nữa), nên
 * nó không thể ghi {@code SENT} chồng lên attempt mới.</p>
 *
 * <p>Giống {@code requeueAbandonedQueuedEmail}, method không tăng {@code retry_count} vì không biết
 * worker cũ đã kịp gọi Brevo hay chưa. Lần gửi lại dùng lại đúng {@code idempotencyKey} của row,
 * nên Brevo có thể nhận ra và bỏ qua nếu mail đã được nhận trước đó.</p>
 *
 * @param outboxId ID row lấy từ PEL entry
 * @param now thời điểm hòa giải
 * @return 1 nếu lease đã hết và row được đưa về PENDING; 0 nếu lease còn hạn hoặc row đã đổi trạng
 *         thái
 */
@Modifying(clearAutomatically = true, flushAutomatically = true)
@Query(value = """
        UPDATE outbox
        SET status = 'PENDING',
            next_retry_at = :now,
            last_error = 'PROCESSING_LEASE_EXPIRED',
            processing_token = NULL,
            lease_until = NULL,
            updated_at = :now
        WHERE id = :outboxId
          AND status = 'PROCESSING'
          AND (lease_until IS NULL OR lease_until <= :now)
        """, nativeQuery = true)
int requeueExpiredProcessingEmail(
        @Param("outboxId") Long outboxId,
        @Param("now") Instant now
);
```

Hai query đều giữ điều kiện trạng thái trong SQL. Không đọc entity rồi gọi setter vì worker và
reclaimer có thể cùng chạy. `retry_count` không tăng: recovery không biết worker cũ đã gọi Brevo hay
chưa; lần gửi sau vẫn reuse `idempotencyKey` của row.

## 72. Bước 4 — Service quyết định hành động dựa trên DB

Tạo `EmailOutboxRecoveryService.java`:

```java
package com.example.boilerplate.features.email.outbox.recovery;

import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import com.example.boilerplate.features.email.outbox.model.EmailRecoveryAction;
import com.example.boilerplate.features.email.outbox.repository.EmailOutboxRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;

/**
 * Đối chiếu một Redis PEL entry với trạng thái thật của row trong PostgreSQL.
 *
 * <p><b>Vì sao cần lớp này.</b> Redis không biết row đang ở trạng thái nào. Khi một entry nằm quá
 * lâu trong PEL, chỉ PostgreSQL mới trả lời được câu hỏi "attempt này đã xong chưa, hay thực sự bị
 * bỏ rơi?". Nếu đoán theo thời gian chờ thì sẽ có hai kiểu sai:</p>
 *
 * <ul>
 *   <li>ACK khi worker thật vẫn đang gọi Brevo → mất dấu entry, mail có thể không bao giờ được ghi
 *       nhận;</li>
 *   <li>requeue row đang được worker khác xử lý → hai worker cùng gửi một email.</li>
 * </ul>
 *
 * <p>Service này chỉ <b>quyết định</b>: đọc trạng thái, thực hiện transition có điều kiện nếu hợp
 * lệ, rồi trả về {@link EmailRecoveryAction}. Nó cố tình không inject producer hay handler — không
 * XADD, không XACK, không gửi mail. Nhờ vậy toàn bộ thao tác Redis nằm ở một chỗ duy nhất
 * ({@code EmailOutboxPendingReclaimer}), và có thể test phần quyết định bằng PostgreSQL thuần.</p>
 */
@Service
@RequiredArgsConstructor
public class EmailOutboxRecoveryService {

    private final EmailOutboxRepository repository;

    /**
     * Hòa giải một entry: kiểm tra row rồi trả về hành động Redis được phép làm.
     *
     * <p><b>Bảng quyết định theo trạng thái row:</b></p>
     *
     * <table border="1">
     *   <caption>Trạng thái row và hành động tương ứng</caption>
     *   <tr><th>Row</th><th>Ý nghĩa</th><th>Hành động</th></tr>
     *   <tr><td>không tồn tại</td><td>entry mồ côi</td><td>DLQ</td></tr>
     *   <tr><td>SENT / FAILED</td><td>đã kết thúc</td><td>ACK</td></tr>
     *   <tr><td>PENDING</td><td>đang chờ backoff, relay sẽ đẩy lại</td><td>ACK</td></tr>
     *   <tr><td>QUEUED</td><td>worker chết trước khi claim DB</td><td>requeue về PENDING → ACK</td></tr>
     *   <tr><td>PROCESSING</td><td>lease hết thì mới thu hồi được</td><td>requeue nếu lease hết</td></tr>
     * </table>
     *
     * <p>Ba trạng thái đầu không cần update gì: entry cũ đã hết giá trị. Chỉ {@code QUEUED} và
     * {@code PROCESSING} mới là "bị bỏ rơi", và cả hai đều đi qua câu UPDATE có điều kiện — nếu
     * worker khác vừa đổi trạng thái thì câu UPDATE sửa 0 dòng và ta giữ entry lại chờ xét tiếp.</p>
     *
     * <p>Mỗi entry một transaction ({@link Propagation#REQUIRES_NEW}) để một row lỗi không làm
     * rollback cả batch recovery; reclaimer gọi method này trong vòng lặp qua nhiều entry.</p>
     *
     * @param outboxId ID đọc được từ PEL entry
     * @return hành động reclaimer phải thực hiện trên Redis
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public EmailRecoveryAction reconcile(Long outboxId) {
        Instant now = Instant.now();

        // Đọc trạng thái hiện tại. Không khoá row: các câu UPDATE bên dưới đã tự kiểm tra trạng
        // thái trong mệnh đề WHERE nên không cần SELECT ... FOR UPDATE giữ lock qua lời gọi Redis.
        Optional<EmailOutbox> found = repository.findById(outboxId);

        // Không có row nghĩa là entry không thể dẫn tới việc gửi mail nào nữa, và cũng không có gì
        // để sửa trong DB. Trả DLQ thay vì ACK để entry còn được giữ lại làm bằng chứng điều tra.
        // Đây là nhánh phòng ngừa: trong một môi trường, relay chỉ XADD row đã đọc được (tức đã
        // commit) và code hiện tại không xoá row outbox, nên nó chỉ xảy ra khi entry và DB không
        // cùng nguồn gốc — ví dụ stream dùng chung giữa nhiều môi trường, hoặc XADD tay khi debug.
        if (found.isEmpty()) {
            return EmailRecoveryAction.MOVE_TO_TRANSPORT_DLQ;
        }

        EmailOutbox outbox = found.orElseThrow();
        return switch (outbox.getStatus()) {
            // Ba trạng thái này đều an toàn: SENT/FAILED là điểm kết thúc, PENDING đã có lịch riêng
            // do relay scheduler quản lý. Entry PEL hiện tại chỉ là attempt đã chết, ACK được.
            case SENT, FAILED, PENDING -> EmailRecoveryAction.ACK;

            // QUEUED = relay đã XADD và set QUEUED; một worker đã đọc entry (nên entry vào PEL) rồi
            // chết trước khi kịp claim row. Đưa về PENDING để relay publish lại. == 1 là update
            // thắng; 0 nghĩa là worker khác vừa claim mất rồi (row không còn QUEUED nữa), nên giữ
            // entry để lần quét sau đọc trạng thái mới.
            case QUEUED -> repository.requeueAbandonedQueuedEmail(outboxId, now) == 1
                    ? EmailRecoveryAction.ACK
                    : EmailRecoveryAction.KEEP_IN_PEL;

            // PROCESSING: câu UPDATE chỉ sửa khi lease_until <= now. Lease còn hạn thì trả 0 và ta
            // giữ nguyên PEL — worker thật có thể vẫn đang trong lời gọi Brevo.
            case PROCESSING -> repository.requeueExpiredProcessingEmail(outboxId, now) == 1
                    ? EmailRecoveryAction.ACK
                    : EmailRecoveryAction.KEEP_IN_PEL;
        };
    }
}
```

Service này cố ý không inject handler hoặc producer. Nó chỉ quyết định dựa trên PostgreSQL và thực
hiện hai transition recovery có điều kiện.

## 73. Bước 5 — Dùng chung parser cho outboxId

Tạo `EmailOutboxRecordParser.java`:

```java
package com.example.boilerplate.features.email.outbox.consumer;

import org.springframework.data.redis.connection.stream.MapRecord;

import java.util.OptionalLong;

/**
 * Đọc {@code outboxId} từ một Redis Stream entry của Email Outbox.
 *
 * <p><b>Vì sao là class riêng chứ không phải method trong consumer.</b> Có hai nơi phải đọc cùng
 * một entry với hai cách xử lý khác nhau:</p>
 *
 * <ul>
 *   <li>{@code EmailOutboxStreamConsumer}: entry hỏng thì giữ nguyên trong PEL, để reclaimer xử lý;</li>
 *   <li>{@code EmailOutboxPendingReclaimer}: entry hỏng thì chép sang transport DLQ rồi ACK.</li>
 * </ul>
 *
 * <p>Nếu parser tự log hoặc tự ACK, nó sẽ áp đặt một policy cho cả hai nơi. Vì vậy parser chỉ làm
 * đúng một việc: đổi field chuỗi thành số, hoặc báo "không đọc được". Việc quyết định số phận entry
 * thuộc về caller.</p>
 *
 * <p>Class tiện ích thuần, không giữ state: constructor private để không ai khởi tạo nhầm, mọi method
 * là {@code static}.</p>
 */
public final class EmailOutboxRecordParser {

    private EmailOutboxRecordParser() {
    }

    /**
     * Lấy {@code outboxId} hợp lệ từ entry.
     *
     * <p>Ba trường hợp bị coi là không đọc được và trả {@link OptionalLong#empty()}:</p>
     *
     * <ol>
     *   <li>entry không có field {@code outboxId} — entry được tạo sai, hoặc do hệ thống khác ghi
     *       vào cùng stream;</li>
     *   <li>giá trị không phải số — dữ liệu bị hỏng hoặc bị ghi tay;</li>
     *   <li>số nhỏ hơn hoặc bằng 0 — ID PostgreSQL luôn dương, nên giá trị này chắc chắn không
     *       trỏ tới row nào và không nên đem đi query DB.</li>
     * </ol>
     *
     * <p>Dùng {@link OptionalLong} thay vì {@code Long} trả {@code null} để caller buộc phải xử lý
     * nhánh "không parse được" trước khi dùng giá trị, tránh NullPointerException ở tận nơi khác.</p>
     *
     * <p>{@link NumberFormatException} bị nuốt có chủ đích: một entry rác không phải sự cố cần
     * stack trace ngay tại đây. Nơi gọi đã biết phải làm gì với entry rác (log + DLQ hoặc log + giữ
     * PEL), và log ở đó mới có ngữ cảnh record ID.</p>
     *
     * @param record entry đọc từ Redis Stream
     * @return ID dương nếu đọc được; {@link OptionalLong#empty()} nếu entry không dùng được
     */
    public static OptionalLong parseOutboxId(
            MapRecord<String, String, String> record
    ) {
        // Field chỉ chứa định danh; payload và trạng thái vẫn nằm trong PostgreSQL. Nhờ vậy entry
        // nhỏ, và một lần retry luôn đọc lại dữ liệu mới nhất thay vì bản sao cũ trên Redis.
        String rawId = record.getValue().get("outboxId");
        if (rawId == null) {
            return OptionalLong.empty();
        }

        try {
            long outboxId = Long.parseLong(rawId);
            return outboxId > 0
                    ? OptionalLong.of(outboxId)
                    : OptionalLong.empty();
        } catch (NumberFormatException ignored) {
            return OptionalLong.empty();
        }
    }
}
```

Sửa đầu `processRecord(...)` trong `EmailOutboxStreamConsumer`:

```java
private void processRecord(MapRecord<String, String, String> record) {

    // Dùng chung parser với reclaimer để hai bên hiểu "entry hợp lệ" theo cùng một định nghĩa.
    // Parser không log, không ACK: nó chỉ đổi field chuỗi thành số, còn policy xử lý entry rác
    // do từng caller tự quyết (ở đây là giữ PEL, ở reclaimer là DLQ rồi ACK).
    OptionalLong parsedOutboxId = EmailOutboxRecordParser.parseOutboxId(record);

    // Không xác định được outboxId: entry rác, không thể query DB nên cũng không có gì để ghi.
    if (parsedOutboxId.isEmpty()) {

        // Cố ý KHÔNG ACK. Entry nằm lại PEL; reclaimer sẽ thấy nó quá hạn, chép nguyên dữ liệu
        // gốc sang transport DLQ (kèm lý do MALFORMED_OUTBOX_ID) rồi mới ACK bản gốc. Nếu ACK
        // ngay tại đây thì entry rác biến mất không dấu vết, không còn gì để điều tra.
        log.error("Malformed outboxId in Redis entry {}", record.getId());
        return;
    }

    // Đã có ID dương và hợp lệ kiểu số, giờ mới được dùng để chạm vào PostgreSQL.
    Long outboxId = parsedOutboxId.getAsLong();

    // Claim email trong Database để xác lập quyền xử lý cho worker hiện tại
    Optional<ClaimedEmailTask> claimed = attemptService.claimEmail(outboxId);

    // Phần còn lại giữ nguyên.
}
```

Thêm import:

```java
import java.util.OptionalLong;
```

Block mục 38 đã là bản cuối dùng `EmailOutboxRecordParser`, nên consumer **không còn** method `parseOutboxId(...)`
để xóa; nếu bản trong repo vẫn còn thì xóa nó. Parser không log và không ACK vì hai caller
có policy khác nhau: normal consumer giữ entry trong PEL, còn reclaimer chuyển entry sang DLQ.

## 74. Bước 6 — Thêm transport DLQ producer

Thêm method sau vào `EmailOutboxStreamProducer`:

```java
/**
 * Chép một entry không thể xử lý sang transport DLQ.
 *
 * <p>"Transport DLQ" là nơi chứa lỗi thuộc lớp vận chuyển: entry không đọc được
 * {@code outboxId}, hoặc đọc được nhưng không còn row PostgreSQL nào để đối chiếu. Nó <b>không</b>
 * phải nơi chứa lỗi gửi mail của Brevo — lỗi gửi đã có trạng thái {@code FAILED} trong DB và
 * không phải việc của Redis.</p>
 *
 * <p><b>Caller chỉ được ACK entry gốc sau khi method này trả về bình thường.</b> Nếu XADD DLQ
 * ném lỗi mà caller vẫn ACK thì entry biến mất khỏi PEL và không còn dấu vết ở bất kỳ đâu.</p>
 *
 * <p>Entry DLQ giữ cả định danh nguồn lẫn toàn bộ field gốc, nên khi điều tra chỉ cần đọc DLQ là
 * đủ — không phải đi tìm lại stream gốc, vốn có thể đã bị trim mất.</p>
 *
 * @param original entry PEL đang bị coi là không xử lý được
 * @param reason mã lý do ngắn, ghi vào field {@code reason} để lọc và thống kê
 * @return ID của record DLQ vừa tạo
 * @throws IllegalArgumentException nếu {@code reason} rỗng
 * @throws IllegalStateException nếu Redis không trả về record ID
 */
public RecordId pushToTransportDlq(
        MapRecord<String, String, String> original,
        String reason
) {
    Objects.requireNonNull(original, "original must not be null");
    if (reason == null || reason.isBlank()) {
        throw new IllegalArgumentException("reason must not be blank");
    }

    // LinkedHashMap giữ thứ tự field: metadata trước, dữ liệu gốc sau. Thứ tự không ảnh hưởng
    // logic nhưng làm entry dễ đọc khi soi bằng redis-cli hoặc XRANGE.
    Map<String, String> fields = new LinkedHashMap<>();
    fields.put("originalStream", original.getRequiredStream());
    fields.put("originalRecordId", original.getId().getValue());
    fields.put("reason", reason);
    fields.put("failedAt", Instant.now().toString());

    // Chép field gốc với tiền tố "original." để không đè lên metadata phía trên (nếu entry gốc
    // cũng có field "reason" thì ở đây thành "original.reason").
    original.getValue().forEach(
            (name, value) -> fields.put("original." + name, value)
    );

    StringRecord dlqRecord = StringRecord.of(fields)
            .withStreamKey(properties.getTransportDlqStreamKey());
    RecordId dlqRecordId = redisTemplate.opsForStream().add(dlqRecord);
    // XADD không cấp được ID là lỗi thật: caller sẽ không ACK, và entry gốc vẫn nằm trong PEL.
    if (dlqRecordId == null) {
        throw new IllegalStateException("Redis DLQ XADD returned no record ID");
    }
    return dlqRecordId;
}
```

Thêm import:

```java
import org.springframework.data.redis.connection.stream.MapRecord;

import java.time.Instant;
import java.util.LinkedHashMap;
```

Không XACK trong producer. Producer chỉ chịu trách nhiệm XADD; reclaimer phải giữ thứ tự
`XADD DLQ thành công -> XACK original`.

## 75. Bước 7 — Viết PEL reclaimer có cursor

Tạo package `recovery` và file `EmailOutboxPendingReclaimer.java`:

```java
package com.example.boilerplate.features.email.outbox.recovery;

import com.example.boilerplate.features.email.outbox.config.EmailOutboxProperties;
import com.example.boilerplate.features.email.outbox.consumer.EmailOutboxRecordParser;
import com.example.boilerplate.features.email.outbox.model.EmailRecoveryAction;
import com.example.boilerplate.features.email.outbox.producer.EmailOutboxStreamProducer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;

/**
 * Quét PEL (Pending Entries List) của consumer group và thu hồi những entry bị bỏ rơi.
 *
 * <p><b>Vì sao phải có.</b> Trong Redis Stream, khi một worker đọc entry bằng {@code XREADGROUP >},
 * entry chuyển vào PEL của group chứ chưa biến mất. Nó chỉ rời PEL khi worker đó {@code XACK} hoặc
 * khi bị process khác {@code XCLAIM} về. Nếu worker chết giữa chừng — JVM bị kill, mất mạng, pod bị
 * evict — entry nằm lại PEL vĩnh viễn và không worker nào đọc lại, vì {@code >} chỉ giao entry mới.
 * Đây chính là kiểu mất mail âm thầm: DB còn row {@code PROCESSING} hoặc {@code QUEUED} nhưng không
 * ai gửi tiếp.</p>
 *
 * <p>Reclaimer giải quyết bằng cách định kỳ đọc PEL theo từng trang, tìm entry có thời gian chờ đủ
 * lâu, {@code XCLAIM} về tên consumer riêng của nó, rồi hỏi PostgreSQL phải làm gì tiếp.</p>
 *
 * <p><b>Vì sao không gửi mail trực tiếp ở đây.</b> Reclaimer chạy như một scheduler độc lập; nếu nó
 * gọi Brevo thì sẽ có thêm một luồng gửi song song, phải tự lo lease, token, backoff — trùng lặp
 * toàn bộ logic của attempt. Thay vào đó nó chỉ trả row về {@code PENDING}; relay scheduler thấy row
 * tới hạn thì publish lại, và worker bình thường xử lý tiếp với đầy đủ retry policy.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EmailOutboxPendingReclaimer {

    private final StringRedisTemplate redisTemplate;
    private final EmailOutboxProperties properties;
    private final EmailOutboxRecoveryService recoveryService;
    private final EmailOutboxStreamProducer streamProducer;

    /**
     * ID cuối của trang {@code XPENDING} vừa đọc, dùng làm mốc cho trang kế tiếp.
     *
     * <p>Nếu luôn gọi {@code XPENDING - + COUNT batch}, mỗi chu kỳ lại đọc đúng
     * {@code batch} entry đầu tiên. Khi số entry kẹt nhiều hơn một batch, các entry phía sau không
     * bao giờ được nhìn tới — PEL "mắc kẹt ở trang đầu". Cursor buộc lần quét sau bắt đầu sau ID
     * cuối của lần trước.</p>
     *
     * <p>Chỉ giữ trong bộ nhớ: mất khi restart. Điều đó chấp nhận được vì quét lại từ đầu chỉ tốn
     * thêm vài vòng lặp, còn tính đúng đắn vẫn được bảo đảm bởi điều kiện trong câu UPDATE
     * PostgreSQL và bởi {@code XACK}. Cursor {@code null} nghĩa là "bắt đầu một vòng mới".</p>
     */
    private String pendingCursor;

    /**
     * Điểm vào của scheduler: mỗi lần chạy quét đúng một trang PEL.
     *
     * <p>Chạy một trang mỗi chu kỳ thay vì quét sạch cả PEL trong một lần để mỗi lượt giữ thời gian
     * chạy ngắn — scheduler không bị chiếm thread quá lâu khi PEL đang tồn đọng lớn, và các scheduler
     * khác (relay) vẫn có cơ hội chạy.</p>
     *
     * <p>{@code try/catch} bao quanh cả lượt quét là cố ý: Redis hoặc PostgreSQL có thể tạm thời
     * không truy cập được. Nếu để exception thoát ra, Spring sẽ log lỗi nhưng chu kỳ sau vẫn chạy;
     * điều quan trọng là <b>không</b> ACK gì trong trường hợp đó — entry còn trong PEL nên lần sau
     * vẫn được thấy. Bắt lỗi ở đây chỉ để log có ngữ cảnh và tránh stack trace lặp lại quá dày.</p>
     */
    @Scheduled(fixedDelayString = "${app.email-outbox.reclaimer-interval-ms:5000}")
    public void runRecoveryTask() {
        try {
            int recovered = recoverOnePage();
            if (recovered > 0) {
                log.info("Recovered {} abandoned Email Outbox entry(s)", recovered);
            }
        } catch (RuntimeException exception) {
            // Không ACK gì ở nhánh này: entry vẫn nằm trong PEL và sẽ được xét lại ở chu kỳ sau.
            log.error("Cannot scan Email Outbox pending entries", exception);
        }
    }

    /**
     * Đọc page PEL kế tiếp, XCLAIM các entry đủ idle rồi hòa giải từng entry.
     *
     * @return số entry đã được hòa giải và ACK thành công
     */
    int recoverOnePage() {
        // XPENDING trả về metadata (ID, consumer đang giữ, thời gian chờ) chứ không trả payload.
        // Nhờ vậy bước lọc "entry nào đủ lâu để thu hồi" rẻ, chưa cần XCLAIM.
        PendingMessages page = streamOperations().pending(
                properties.getStreamKey(),
                properties.getConsumerGroup(),
                pendingRange(),
                properties.getReclaimerBatchSize()
        );

        // Hết PEL: đóng vòng quét, chu kỳ sau bắt đầu lại từ đầu.
        if (page.isEmpty()) {
            pendingCursor = null;
            return 0;
        }

        // Ghi cursor TRƯỚC khi xử lý từng entry: một entry lỗi không được làm cả trang bị xét lại
        // mãi (page sau vẫn đi tiếp). Entry lỗi sẽ gặp lại khi cursor quay về đầu PEL, vì nó chưa
        // được ACK nên vẫn còn đó.
        pendingCursor = page.get(page.size() - 1).getIdAsString();

        // Trang ngắn hơn batch = đã tới cuối PEL; vòng sau quay lại từ đầu.
        if (page.size() < properties.getReclaimerBatchSize()) {
            pendingCursor = null;
        }

        // Chỉ entry đã chờ ít nhất bằng processingLease mới bị coi là bỏ rơi. Dùng chính lease của
        // business thay vì một ngưỡng riêng: worker vẫn còn quyền xử lý trong khoảng đó, thu hồi
        // sớm hơn sẽ khiến hai worker cùng gửi một email.
        List<RecordId> idleIds = new ArrayList<>();
        for (PendingMessage pending : page) {
            if (pending.getElapsedTimeSinceLastDelivery()
                    .compareTo(properties.getProcessingLease()) >= 0) {
                idleIds.add(pending.getId());
            }
        }

        // Cả trang còn quá mới: không XCLAIM, không đụng gì tới Redis ngoài lần XPENDING ở trên.
        if (idleIds.isEmpty()) {
            return 0;
        }

        // XCLAIM chuyển quyền giữ entry sang consumer riêng của reclaimer. minIdle truyền lại lease
        // để Redis tự kiểm tra lần nữa — phòng trường hợp entry vừa được worker thật ACK hoặc
        // redeliver ngay giữa lúc ta đọc XPENDING và lúc gọi XCLAIM.
        List<MapRecord<String, String, String>> claimed = streamOperations().claim(
                properties.getStreamKey(),
                properties.getConsumerGroup(),
                properties.getReclaimerConsumerName(),
                properties.getProcessingLease(),
                idleIds.toArray(RecordId[]::new)
        );

        // XCLAIM chỉ trả về những entry thực sự lấy được, nên danh sách có thể ngắn hơn idleIds.
        // Xử lý từng entry độc lập: một entry lỗi không chặn các entry còn lại.
        int recovered = 0;
        for (MapRecord<String, String, String> record : claimed) {
            if (recoverSafely(record)) {
                recovered++;
            }
        }
        return recovered;
    }

    /**
     * Dựng khoảng ID cho lần {@code XPENDING} kế tiếp.
     *
     * <p>Trang đầu dùng {@link Range#unbounded()} (ID {@code -} đến {@code +}). Các trang sau dùng
     * {@link Range#leftOpen} — mở bên trái nghĩa là <b>không</b> bao gồm mốc, nên ID cuối của trang
     * trước không bị đọc lại. Nếu dùng {@code leftClosed} thì mỗi trang sẽ lặp lại một entry và cứ
     * thế trôi chậm dần.</p>
     */
    private Range<String> pendingRange() {
        return pendingCursor == null
                ? Range.unbounded()
                : Range.leftOpen(pendingCursor, "+");
    }

    /**
     * Chạy recovery cho một entry, nuốt lỗi để các entry còn lại trong trang vẫn được xử lý.
     *
     * <p>Trả {@code false} khi có exception: entry chưa được ACK nên vẫn nằm trong PEL và sẽ gặp
     * lại ở vòng quét sau (cursor sẽ quay về đầu PEL khi tới cuối trang).</p>
     */
    private boolean recoverSafely(MapRecord<String, String, String> record) {
        try {
            return recover(record);
        } catch (RuntimeException exception) {
            // Không ACK: entry vẫn nằm trong PEL và sẽ được gặp lại sau khi cursor quay vòng.
            log.error("Cannot recover Email Outbox entry {}", record.getId(), exception);
            return false;
        }
    }

    /**
     * Xử lý một entry: đọc ID, hỏi PostgreSQL, rồi thực hiện đúng một hành động Redis.
     *
     * <p>Entry không đọc được ID bị coi là entry rác: không thể hỏi DB, cũng không nên ACK im lặng.
     * Nó được chép sang DLQ để còn bằng chứng, sau đó mới ACK bản gốc.</p>
     *
     * @return {@code true} nếu entry đã được ACK (dù qua DLQ hay không); {@code false} nếu phải giữ
     *         lại PEL
     */
    private boolean recover(MapRecord<String, String, String> record) {
        OptionalLong parsedOutboxId = EmailOutboxRecordParser.parseOutboxId(record);
        if (parsedOutboxId.isEmpty()) {
            moveToDlqThenAcknowledge(record, "MALFORMED_OUTBOX_ID");
            return true;
        }

        EmailRecoveryAction action = recoveryService.reconcile(
                parsedOutboxId.getAsLong()
        );
        return switch (action) {
            case ACK -> {
                // DB đã ở trạng thái an toàn; entry cũ hết giá trị.
                acknowledge(record);
                yield true;
            }
            case KEEP_IN_PEL -> {
                // Chưa quyết định được: lease còn hạn, hoặc row vừa bị worker khác đổi trạng thái
                // nên UPDATE sửa 0 dòng. Không ACK; entry vẫn trong PEL và gặp lại ở lần quét sau.
                // Chi tiết hai lý do: xem EmailRecoveryAction#KEEP_IN_PEL.
                yield false;
            }
            case MOVE_TO_TRANSPORT_DLQ -> {
                // Không có row để đối chiếu: giữ dấu vết entry rồi mới bỏ khỏi PEL.
                moveToDlqThenAcknowledge(record, "OUTBOX_ROW_NOT_FOUND");
                yield true;
            }
        };
    }

    /**
     * Chép entry sang transport DLQ rồi ACK bản gốc — đúng thứ tự này.
     *
     * <p>Nếu ACK trước rồi XADD sau mà XADD lỗi, entry đã rời PEL và dữ liệu mất hẳn. Làm ngược lại
     * thì trường hợp xấu nhất chỉ là entry bị chép hai lần vào DLQ (khi XADD thành công nhưng
     * XACK lỗi) — thừa dữ liệu, không mất dữ liệu.</p>
     */
    private void moveToDlqThenAcknowledge(
            MapRecord<String, String, String> record,
            String reason
    ) {
        streamProducer.pushToTransportDlq(record, reason);
        acknowledge(record);
    }

    /**
     * XACK entry khỏi PEL của consumer group hiện tại.
     *
     * <p>Cố ý không gọi {@code XDEL}: entry vẫn nằm trong stream gốc cho tới khi có ai đó trim
     * {@code MAXLEN}. Xoá entry khỏi stream sẽ làm mất khả năng điều tra và khiến các consumer khác
     * trong group đọc lại lịch sử bị hụt dữ liệu.</p>
     */
    private void acknowledge(MapRecord<String, String, String> record) {
        streamOperations().acknowledge(
                properties.getStreamKey(),
                properties.getConsumerGroup(),
                record.getId()
        );
    }

    /** Gom một chỗ tạo thao tác stream để các method trên không phải lặp lại. */
    private StreamOperations<String, String, String> streamOperations() {
        return redisTemplate.opsForStream();
    }
}
```

Điểm quan trọng:

1. `XPENDING` dùng `Range.leftOpen(cursor, "+")`, không quét `Range.unbounded()` page đầu mãi mãi.
2. Chỉ entry idle ít nhất bằng `processingLease` mới được `XCLAIM`.
3. `PROCESSING` còn lease không bị ACK.
4. Reclaimer không gọi handler.
5. DB hoặc DLQ lỗi thì entry vẫn ở PEL.

## 76. Bảng hành vi recovery cần đọc lại trước khi test

> Sơ đồ thứ tự các bước reclaimer chạy trên Redis: xem mục 66. Bảng dưới đây chỉ là bảng tra
> cứu trạng thái → hành động.

| PostgreSQL / Redis entry | DB transition | Redis action |
|---|---|---|
| `SENT` | Không đổi | ACK |
| `FAILED` | Không đổi | ACK |
| `PENDING` | Không đổi; relay chịu trách nhiệm | ACK |
| `QUEUED` | Về `PENDING`, `next_retry_at=now` | ACK |
| `PROCESSING`, lease còn hạn | Không đổi | Giữ PEL |
| `PROCESSING`, lease hết hạn | Về `PENDING`, clear token/lease | ACK |
| Không có DB row | Không đổi DB | XADD DLQ rồi ACK |
| `outboxId` malformed | Không gọi DB | XADD DLQ rồi ACK |

`QUEUED` có thể đang tương ứng với một Redis entry mới khác chứ không phải entry cũ vừa reclaim.
Đưa row về `PENDING` có thể tạo thêm duplicate entry, nhưng DB claim sẽ chặn gửi song song. Đây là lựa
chọn an toàn hơn việc ACK nhầm entry duy nhất rồi để row kẹt `QUEUED` vĩnh viễn.

## 77. Bước 8 — Integration test recovery bằng PostgreSQL và Redis thật

Tạo file:

```text
src/test/java/com/example/boilerplate/features/email/outbox/recovery/EmailOutboxRecoveryIntegrationTest.java
```

Nội dung:

```java
package com.example.boilerplate.features.email.outbox.recovery;

import com.example.boilerplate.features.email.outbox.config.EmailOutboxProperties;
import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import com.example.boilerplate.features.email.outbox.entity.EmailOutboxStatus;
import com.example.boilerplate.features.email.outbox.model.ClaimedEmailTask;
import com.example.boilerplate.features.email.outbox.model.CreateEmailOutboxCommand;
import com.example.boilerplate.features.email.outbox.model.EmailRecoveryAction;
import com.example.boilerplate.features.email.outbox.producer.EmailOutboxStreamProducer;
import com.example.boilerplate.features.email.outbox.repository.EmailOutboxRepository;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxAttemptService;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxRelayService;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessagesSummary;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.connection.stream.StringRecord;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/** Kiểm tra recovery thật từ Redis PEL sang PostgreSQL hoặc transport DLQ. */
@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "app.email-outbox.stream-key=test:email:outbox:recovery",
        "app.email-outbox.transport-dlq-stream-key=test:email:outbox:dlq",
        "app.email-outbox.consumer-group=test-email-workers",
        "app.email-outbox.reclaimer-consumer-name=test-email-reclaimer",
        "app.email-outbox.reclaimer-batch-size=10",
        "app.email-outbox.processing-lease=100ms",
        "app.email-outbox.retry-delays[0]=10ms"
})
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ImportAutoConfiguration(RedisAutoConfiguration.class)
@EnableConfigurationProperties(EmailOutboxProperties.class)
@Import({
        EmailOutboxService.class,
        EmailOutboxStreamProducer.class,
        EmailOutboxRelayService.class,
        EmailOutboxAttemptService.class,
        EmailOutboxRecoveryService.class,
        EmailOutboxRecoveryIntegrationTest.JacksonTestConfiguration.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class EmailOutboxRecoveryIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("findjob_outbox_recovery_test")
                    .withUsername("test")
                    .withPassword("test")
                    .withUrlParam("currentSchema", "find-job");

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
                    .withExposedPorts(6379);

    @DynamicPropertySource
    static void configureContainers(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", REDIS::getFirstMappedPort);
        registry.add("spring.data.redis.password", () -> "");
        registry.add("spring.data.redis.database", () -> 0);
    }

    @Autowired
    private EmailOutboxService outboxService;

    @Autowired
    private EmailOutboxRelayService relayService;

    @Autowired
    private EmailOutboxAttemptService attemptService;

    @Autowired
    private EmailOutboxRecoveryService recoveryService;

    @Autowired
    private EmailOutboxStreamProducer streamProducer;

    @Autowired
    private EmailOutboxRepository repository;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private EmailOutboxProperties properties;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private EmailOutboxPendingReclaimer reclaimer;

    @BeforeEach
    void setUp() {
        repository.deleteAll();
        redisTemplate.delete(List.of(
                properties.getStreamKey(),
                properties.getTransportDlqStreamKey()
        ));
        reclaimer = new EmailOutboxPendingReclaimer(
                redisTemplate,
                properties,
                recoveryService,
                streamProducer
        );
    }

    @Test
    void abandonedQueuedEntryReturnsToPendingAndIsAcked() {
        Long outboxId = createPendingEmail();
        assertThat(relayService.pushPendingEmailBatchToRedis()).isEqualTo(1);
        deliverOneEntryToDeadWorker();
        waitUntilRecoverable();

        assertThat(reclaimer.recoverOnePage()).isEqualTo(1);

        EmailOutbox recovered = repository.findById(outboxId).orElseThrow();
        assertThat(recovered.getStatus()).isEqualTo(EmailOutboxStatus.PENDING);
        assertThat(recovered.getRetryCount()).isZero();
        assertThat(recovered.getNextRetryAt()).isNotNull();
        assertThat(pendingCount()).isZero();
    }

    @Test
    void expiredProcessingLeaseReturnsToPendingAndClearsOwnership() {
        Long outboxId = createPendingEmail();
        assertThat(relayService.pushPendingEmailBatchToRedis()).isEqualTo(1);
        deliverOneEntryToDeadWorker();

        ClaimedEmailTask attempt = attemptService.claimEmail(outboxId).orElseThrow();
        assertThat(attempt.processingToken()).isNotNull();
        waitUntilRecoverable();

        assertThat(reclaimer.recoverOnePage()).isEqualTo(1);

        EmailOutbox recovered = repository.findById(outboxId).orElseThrow();
        assertThat(recovered.getStatus()).isEqualTo(EmailOutboxStatus.PENDING);
        assertThat(recovered.getProcessingToken()).isNull();
        assertThat(recovered.getLeaseUntil()).isNull();
        assertThat(recovered.getRetryCount()).isZero();
        assertThat(pendingCount()).isZero();
    }

    @Test
    void processingWithActiveLeaseStaysOwnedByCurrentWorker() {
        Long outboxId = createPendingEmail();
        assertThat(relayService.pushPendingEmailBatchToRedis()).isEqualTo(1);
        deliverOneEntryToDeadWorker();

        ClaimedEmailTask attempt = attemptService.claimEmail(outboxId).orElseThrow();

        assertThat(recoveryService.reconcile(outboxId))
                .isEqualTo(EmailRecoveryAction.KEEP_IN_PEL);

        EmailOutbox processing = repository.findById(outboxId).orElseThrow();
        assertThat(processing.getStatus()).isEqualTo(EmailOutboxStatus.PROCESSING);
        assertThat(processing.getProcessingToken())
                .isEqualTo(attempt.processingToken());
        assertThat(pendingCount()).isEqualTo(1);
    }

    @Test
    void terminalEmailOnlyAcksOldEntry() {
        Long outboxId = createPendingEmail();
        assertThat(relayService.pushPendingEmailBatchToRedis()).isEqualTo(1);
        deliverOneEntryToDeadWorker();

        ClaimedEmailTask attempt = attemptService.claimEmail(outboxId).orElseThrow();
        assertThat(attemptService.markEmailAsSent(attempt)).isTrue();
        waitUntilRecoverable();

        assertThat(reclaimer.recoverOnePage()).isEqualTo(1);

        assertThat(repository.findById(outboxId).orElseThrow().getStatus())
                .isEqualTo(EmailOutboxStatus.SENT);
        assertThat(pendingCount()).isZero();
        assertThat(dlqEntries()).isEmpty();
    }

    @Test
    void malformedEntryMovesToTransportDlqBeforeAck() {
        addRawEntry(Map.of("outboxId", "not-a-number", "eventType", "EMAIL"));
        deliverOneEntryToDeadWorker();
        waitUntilRecoverable();

        assertThat(reclaimer.recoverOnePage()).isEqualTo(1);

        assertThat(pendingCount()).isZero();
        assertThat(dlqEntries()).singleElement().satisfies(record -> {
            assertThat(record.getValue().get("reason"))
                    .isEqualTo("MALFORMED_OUTBOX_ID");
            assertThat(record.getValue().get("original.outboxId"))
                    .isEqualTo("not-a-number");
        });
    }

    @Test
    void missingDatabaseRowMovesToTransportDlqBeforeAck() {
        addRawEntry(Map.of("outboxId", "999999", "eventType", "EMAIL"));
        deliverOneEntryToDeadWorker();
        waitUntilRecoverable();

        assertThat(reclaimer.recoverOnePage()).isEqualTo(1);

        assertThat(pendingCount()).isZero();
        assertThat(dlqEntries()).singleElement().satisfies(record ->
                assertThat(record.getValue().get("reason"))
                        .isEqualTo("OUTBOX_ROW_NOT_FOUND")
        );
    }

    @Test
    void dlqWriteFailureLeavesOriginalEntryPending() {
        addRawEntry(Map.of("outboxId", "broken", "eventType", "EMAIL"));
        deliverOneEntryToDeadWorker();
        waitUntilRecoverable();

        EmailOutboxStreamProducer failingProducer = mock(EmailOutboxStreamProducer.class);
        doThrow(new IllegalStateException("DLQ unavailable"))
                .when(failingProducer)
                .pushToTransportDlq(any(), eq("MALFORMED_OUTBOX_ID"));
        EmailOutboxPendingReclaimer failingReclaimer = new EmailOutboxPendingReclaimer(
                redisTemplate,
                properties,
                recoveryService,
                failingProducer
        );

        assertThat(failingReclaimer.recoverOnePage()).isZero();

        assertThat(pendingCount()).isEqualTo(1);
        assertThat(dlqEntries()).isEmpty();
    }

    /** Insert PENDING trong transaction đã commit để relay có thể lấy row. */
    private Long createPendingEmail() {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        return transaction.execute(ignored -> outboxService.enqueue(
                new CreateEmailOutboxCommand(
                        "EMAIL",
                        "USER",
                        42L,
                        "alice@example.com",
                        "welcome",
                        Map.of("username", "Alice"),
                        null,
                        2
                )
        ).getId());
    }

    /** XADD entry tùy ý để tạo malformed hoặc missing-row scenario. */
    private void addRawEntry(Map<String, String> fields) {
        redisTemplate.opsForStream().add(
                StringRecord.of(fields).withStreamKey(properties.getStreamKey())
        );
    }

    /**
     * Tạo group từ đầu stream rồi giao một entry cho worker không bao giờ ACK.
     * Sau lời gọi này entry nằm trong PEL đúng như lúc process bị kill.
     */
    private MapRecord<String, String, String> deliverOneEntryToDeadWorker() {
        streamOperations().createGroup(
                properties.getStreamKey(),
                ReadOffset.from("0-0"),
                properties.getConsumerGroup()
        );

        List<MapRecord<String, String, String>> records = streamOperations().read(
                Consumer.from(properties.getConsumerGroup(), "dead-worker"),
                StreamReadOptions.empty().count(1),
                StreamOffset.create(
                        properties.getStreamKey(),
                        ReadOffset.lastConsumed()
                )
        );
        assertThat(records).hasSize(1);
        assertThat(pendingCount()).isEqualTo(1);
        return records.getFirst();
    }

    /** Đợi quá processingLease để XPENDING/XCLAIM coi entry là bị bỏ rơi. */
    private void waitUntilRecoverable() {
        try {
            Thread.sleep(properties.getProcessingLease().plusMillis(100).toMillis());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting for PEL idle time", exception);
        }
    }

    private long pendingCount() {
        PendingMessagesSummary pending = streamOperations().pending(
                properties.getStreamKey(),
                properties.getConsumerGroup()
        );
        return pending.getTotalPendingMessages();
    }

    private List<MapRecord<String, String, String>> dlqEntries() {
        return streamOperations().range(
                properties.getTransportDlqStreamKey(),
                Range.unbounded()
        );
    }

    private StreamOperations<String, String, String> streamOperations() {
        return redisTemplate.opsForStream();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class JacksonTestConfiguration {

        @Bean
        ObjectMapper testObjectMapper() {
            return JsonMapper.builder().findAndAddModules().build();
        }
    }
}
```

Test không import `EmailOutboxPendingReclaimer` vào Spring context mà tự tạo instance trong
`setUp()`. Nhờ vậy `@Scheduled` không tự chạy và tranh entry với chính test.

## 78. Bước 9 — Test cursor không mắc kẹt ở page đầu

Thêm test này vào `EmailOutboxRecoveryIntegrationTest`. Nó tạo nhiều entry hơn batch size, gọi
reclaimer hai lần và chứng minh cursor đi sang page tiếp theo:

```java
@Test
void pendingCursorContinuesToTheNextPage() {
    int total = properties.getReclaimerBatchSize() + 3;
    for (int index = 1; index <= total; index++) {
        addRawEntry(Map.of(
                "outboxId", "bad-" + index,
                "eventType", "EMAIL"
        ));
    }

    streamOperations().createGroup(
            properties.getStreamKey(),
            ReadOffset.from("0-0"),
            properties.getConsumerGroup()
    );
    streamOperations().read(
            Consumer.from(properties.getConsumerGroup(), "dead-worker"),
            StreamReadOptions.empty().count(total),
            StreamOffset.create(
                    properties.getStreamKey(),
                    ReadOffset.lastConsumed()
            )
    );
    waitUntilRecoverable();

    assertThat(reclaimer.recoverOnePage())
            .isEqualTo(properties.getReclaimerBatchSize());
    assertThat(reclaimer.recoverOnePage()).isEqualTo(3);

    assertThat(pendingCount()).isZero();
    assertThat(dlqEntries()).hasSize(total);
}
```

Đây là test quan trọng nhất cho lỗi của cách cũ: nếu mỗi chu kỳ luôn dùng `Range.unbounded()` và chỉ
lấy page đầu, entry ở sau page đầu có thể bị bỏ đói vô thời hạn.

## 79. Failure matrix sau Đợt 5

| Tình huống | Kết quả |
|---|---|
| Worker chết sau XREAD, trước DB claim | `QUEUED -> PENDING`, ACK entry cũ, relay tạo entry mới |
| Worker chết sau DB claim | Chờ lease hết; `PROCESSING -> PENDING`, clear token/lease, ACK |
| Worker vẫn chạy và lease còn hạn | Không đổi DB, không ACK |
| Brevo success, DB đã `SENT`, ACK cũ lỗi | Reclaimer thấy `SENT` và ACK; không gọi Brevo lại |
| Failure đã ghi `PENDING`, ACK cũ lỗi | Reclaimer ACK; relay chịu trách nhiệm retry đúng hạn |
| Row đã `FAILED` | Reclaimer ACK; không tạo transport DLQ |
| Entry thiếu/sai `outboxId` | XADD transport DLQ thành công rồi ACK original |
| `outboxId` không có DB row | XADD transport DLQ thành công rồi ACK original |
| XADD transport DLQ lỗi | Không ACK; entry giữ trong PEL |
| DB lỗi khi reconcile | Không ACK; entry giữ trong PEL |
| Reclaimer chạy UPDATE khi lease còn hạn | Update trả 0; giữ PEL, đọc lại ở lần quét sau |
| Reclaimer chạy UPDATE khi row vừa bị worker khác đổi trạng thái | Update trả 0; giữ PEL, lần quét sau thấy trạng thái mới |

Business DLQ và transport DLQ vẫn là hai thứ khác nhau:

- `outbox.status = FAILED`: email thật có payload nhưng lỗi permanent hoặc hết business retry.
- Redis transport DLQ: bản thân entry Redis hỏng hoặc trỏ tới DB row không tồn tại.

## 80. Tự kiểm tra sau khi code

Chạy compile và toàn bộ test Email Outbox:

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-21'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
./mvnw.cmd -DskipTests compile
./mvnw.cmd "-Dtest=EmailOutboxPersistenceTest,EmailOutboxRelayServiceTest,EmailOutboxRelayIntegrationTest,EmailOutboxAttemptServiceIntegrationTest,EmailOutboxStreamConsumerTest,EmailOutboxConsumerIntegrationTest,EmailOutboxPropertiesTest,EmailOutboxMailHandlerTest,HttpMailSenderTest,EmailOutboxRecoveryIntegrationTest" test
```

Nếu giữ nguyên 22 test Email Outbox của Đợt 4 và thêm đủ 8 test recovery:

```text
Tests run: 30, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

Sau đó chạy toàn suite. Smoke test đã được cô lập bằng Testcontainers nên không được chạm DB local:

```powershell
./mvnw.cmd test
```

Kết quả toàn suite dự kiến:

```text
Tests run: 31, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

Quét để chắc reclaimer không gửi mail:

```powershell
rg -n "EmailOutboxMailHandler|EmailService|MailSender|send\(" `
  src/main/java/com/example/boilerplate/features/email/outbox/recovery
```

Kết quả mong đợi: không có kết quả.

Quét để chắc không còn parser `outboxId` thứ hai trong normal consumer:

```powershell
rg -n "Long\.parseLong|parseOutboxId" `
  src/main/java/com/example/boilerplate/features/email/outbox
```

Kết quả mong đợi: `Long.parseLong` chỉ nằm trong `EmailOutboxRecordParser`; consumer và reclaimer chỉ
gọi parser này.

## 81. Tiêu chí hoàn thành Đợt 5

- [x] Reclaimer dùng cursor và không quét page đầu vô hạn.
- [x] Chỉ XCLAIM entry đã idle ít nhất bằng `processingLease`.
- [x] Reclaimer không gọi handler, EmailService hoặc Brevo.
- [x] `SENT`, `FAILED` và `PENDING` chỉ ACK entry cũ.
- [x] `QUEUED` bị bỏ rơi được đưa về `PENDING` mà không tăng `retryCount`.
- [x] `PROCESSING` còn lease được giữ nguyên và không ACK.
- [x] `PROCESSING` hết lease được đưa về `PENDING`, clear token/lease, không tăng retry.
- [x] Malformed và missing-row entry đi transport DLQ trước khi ACK.
- [x] Lỗi DB hoặc lỗi XADD DLQ không làm ACK original entry.
- [x] Mọi recovery transition cạnh tranh đều có điều kiện trong SQL.
- [x] Integration test thật chứng minh PEL về 0 ở các nhánh đã xử lý.
- [x] 30 test Email Outbox và 31 test toàn suite pass.

## 82. Khi code xong cần gửi gì để review

Gửi yêu cầu: **“Review Đợt 5”**.

Mình sẽ kiểm tra:

- cursor có thật sự đi tiếp hay vẫn đọc page đầu;
- reclaimer có vô tình gọi handler và gửi mail hay không;
- lease còn hạn có bị thu hồi nhầm hay không;
- retryCount có bị tăng bởi transport recovery hay không;
- thứ tự DLQ có đúng `XADD trước, XACK sau` hay không;
- DB/DLQ failure có giữ original entry trong PEL hay không;
- processing token cũ có bị vô hiệu sau khi lease hết hay không;
- integration test có dùng container thay vì Redis/PostgreSQL local hay không.

# Đợt 6 — API test end-to-end và failure tests

## 83. Mục tiêu của đợt này

Đợt 6 thêm một API chỉ dành cho dev/test để tạo Email Outbox rồi kiểm tra đúng đường đi thật:

```text
HTTP API
   -> transaction ghi PostgreSQL PENDING
   -> relay XADD Redis Stream
   -> consumer claim PROCESSING
   -> handler render template
   -> MailSender
   -> PostgreSQL SENT / PENDING / FAILED
```

Test dùng PostgreSQL và Redis container thật. `MailSender` là ranh giới duy nhất được mock để không gọi
Brevo thật và không gửi email trong lúc chạy Maven test.

## 84. Giới hạn có chủ ý của Đợt 6

- Chưa đổi caller nghiệp vụ thật; đó là Đợt 7.
- Không public endpoint test. Endpoint vẫn cần authentication.
- Endpoint mặc định tắt và bean không tồn tại nếu chưa bật config.
- Endpoint chỉ xác nhận row đã commit, không chờ email gửi xong trong HTTP request.
- Không thêm endpoint đọc trạng thái riêng; response trả `outboxIds` để kiểm tra DB/log khi cần.
- Không gọi Brevo thật trong automated test.

## 85. File cần tạo và file cần sửa

```text
src/main/java/com/example/boilerplate/features/test/outbox/
├── OutboxTestController.java                 # tạo row qua HTTP
└── OutboxTestService.java                    # transaction ghi PENDING

src/test/java/com/example/boilerplate/features/email/outbox/
└── EmailOutboxApiEndToEndTest.java           # HTTP -> DB -> Redis -> consumer -> MailSender

Sửa:
├── EmailOutboxProperties.java                # cờ bật endpoint
├── application.yml                           # mặc định false
└── BoilerplateApplicationTests.java          # chứng minh mặc định không có endpoint
```

Không cần migration mới vì Đợt 6 không đổi schema.

## 86. Bước 1 — Thêm cờ bật endpoint test

Trong `EmailOutboxProperties`:

```java
/** Bật API tạo email thử; mặc định tắt để production không lộ endpoint test. */
private boolean testEndpointEnabled;
```

Trong `application.yml`:

```yaml
app:
  email-outbox:
    # Endpoint /api/test/outbox/send chỉ tồn tại khi cờ này được bật rõ ràng.
    test-endpoint-enabled: ${EMAIL_OUTBOX_TEST_ENDPOINT_ENABLED:false}
```

Không dùng `matchIfMissing = true`. Nếu quên cấu hình, hành vi an toàn phải là endpoint không tồn tại.

## 87. Bước 2 — Service tạo email test trong một transaction

Tạo `OutboxTestService.java`:

```java
package com.example.boilerplate.features.test.outbox;

import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import com.example.boilerplate.features.email.outbox.model.CreateEmailOutboxCommand;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxService;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Tạo Email Outbox thử để kiểm tra toàn bộ pipeline trong môi trường dev/test. */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(
        prefix = "app.email-outbox",
        name = "test-endpoint-enabled",
        havingValue = "true"
)
public class OutboxTestService {

    private static final int MAX_RETRIES = 3;

    private final EmailOutboxService emailOutboxService;

    /**
     * Tạo các welcome email PENDING trong cùng một transaction.
     *
     * <p>Method không gọi Redis hoặc gửi mail. Relay và consumer đang chạy sẽ tiếp tục
     * xử lý các row sau khi transaction này commit.</p>
     */
    @Transactional
    public List<Long> enqueueWelcomeEmails(String to, int count) {
        List<Long> outboxIds = new ArrayList<>(count);
        for (int index = 1; index <= count; index++) {
            EmailOutbox outbox = emailOutboxService.enqueue(new CreateEmailOutboxCommand(
                    "EMAIL",
                    "OUTBOX_TEST",
                    null,
                    to,
                    "welcome",
                    Map.of("username", "Outbox test " + index),
                    null,
                    MAX_RETRIES
            ));
            outboxIds.add(outbox.getId());
        }
        return List.copyOf(outboxIds);
    }
}
```

`@Transactional` ở method này là transaction ngoài. Vì `EmailOutboxService.enqueue()` dùng
`Propagation.MANDATORY`, toàn bộ row cùng tham gia transaction đó. Nếu lần insert thứ 3 lỗi thì các row
trước cũng rollback; service không publish event và không chạm Redis.

## 88. Bước 3 — Controller có validation và conditional bean

Tạo `OutboxTestController.java`:

```java
package com.example.boilerplate.features.test.outbox;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** API thủ công để tạo Email Outbox thử; bean không tồn tại khi cấu hình đang tắt. */
@Slf4j
@Validated
@RestController
@RequestMapping("/api/test/outbox")
@RequiredArgsConstructor
@ConditionalOnProperty(
        prefix = "app.email-outbox",
        name = "test-endpoint-enabled",
        havingValue = "true"
)
public class OutboxTestController {

    private final OutboxTestService outboxTestService;

    /**
     * Tạo từ 1 đến 100 welcome email để theo dõi end-to-end.
     * Response chỉ xác nhận row đã commit; việc gửi mail diễn ra bất đồng bộ sau đó.
     */
    @PostMapping("/send")
    public Map<String, Object> send(
            @RequestParam @NotBlank @Email String to,
            @RequestParam(defaultValue = "1") @Min(1) @Max(100) int count
    ) {
        List<Long> outboxIds = outboxTestService.enqueueWelcomeEmails(to, count);
        log.info("Created {} Email Outbox test row(s)", outboxIds.size());
        return Map.of(
                "created", outboxIds.size(),
                "outboxIds", outboxIds
        );
    }
}
```

Không thêm `/api/test/outbox/**` vào `SecurityConfig.PUBLIC_PATTERNS`. Conditional property giảm nguy cơ
bật nhầm, còn authentication là lớp bảo vệ thứ hai.

## 89. Bước 4 — Chứng minh endpoint mặc định tắt

Trong smoke test đang chạy với config mặc định:

```java
@Autowired
private ApplicationContext applicationContext;

@Test
void contextLoads() {
    assertThat(applicationContext.getBeansOfType(OutboxTestController.class)).isEmpty();
}
```

Assertion kiểm tra bean thật, không chỉ đọc giá trị property. Nếu ai đó vô tình thêm `matchIfMissing=true`,
test này sẽ fail.

## 90. Bước 5 — Cấu hình integration test end-to-end

Tạo `EmailOutboxApiEndToEndTest.java`. Phần khai báo quan trọng:

```java
@SpringBootTest(properties = {
        "app.seed-jobs.enabled=false",
        "app.email-outbox.test-endpoint-enabled=true",
        "app.email-outbox.stream-key=test:email:outbox:api-e2e",
        "app.email-outbox.transport-dlq-stream-key=test:email:outbox:api-e2e:dlq",
        "app.email-outbox.consumer-group=test-email-api-workers",
        "app.email-outbox.consumer-name-prefix=test-email-api-worker",
        "app.email-outbox.consumer-worker-count=2",
        "app.email-outbox.consumer-block-timeout=100ms",
        "app.email-outbox.consumer-reconnect-delay=50ms",
        "app.email-outbox.processing-lease=5s",
        "app.email-outbox.retry-delays=100ms",
        "app.email-outbox.relay-interval-ms=100",
        "app.email-outbox.reclaimer-interval-ms=1000",
        "spring.jpa.show-sql=false"
})
@AutoConfigureMockMvc
@Testcontainers
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class EmailOutboxApiEndToEndTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("findjob_outbox_api_test")
                    .withUsername("test")
                    .withPassword("test")
                    .withUrlParam("currentSchema", "find-job");

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
                    .withExposedPorts(6379);

    @MockitoBean
    private MailSender mailSender;
}
```

Không mock relay, consumer, repository, handler hoặc `EmailService`. Chỉ mock `MailSender`, vì đó là
đường biên trước HTTP Brevo. Như vậy test vẫn kiểm tra transaction, Redis Stream, state machine, render
Thymeleaf và idempotency key.

## 91. Bước 6 — Happy-path test qua HTTP

```java
@Test
void apiCreatesThreeRowsAndPipelineSendsAllOfThem() throws Exception {
    List<Long> outboxIds = createEmailsThroughApi(3);

    awaitUntil(() -> allRowsHaveStatus(outboxIds, EmailOutboxStatus.SENT));

    assertThat(repository.findAllById(outboxIds))
            .hasSize(3)
            .allSatisfy(outbox -> assertThat(outbox.getRetryCount()).isZero());
    verify(mailSender, times(3)).sendHtmlEmail(
            eq(TEST_EMAIL),
            eq("Welcome to Boilerplate!"),
            anyString(),
            anyString()
    );
}
```

Test này chỉ pass khi đường đi `HTTP -> DB -> Redis -> consumer -> MailSender -> SENT` hoàn tất.

## 92. Bước 7 — Failure test cho lỗi retryable

```java
@Test
void retryableMailFailureIsRetriedThenBecomesSent() throws Exception {
    doThrow(MailDeliveryException.retryable(
            "BREVO_UNAVAILABLE",
            "temporary provider failure",
            null,
            null
    )).doNothing().when(mailSender).sendHtmlEmail(
            eq(TEST_EMAIL),
            eq("Welcome to Boilerplate!"),
            anyString(),
            anyString()
    );

    Long outboxId = createEmailsThroughApi(1).getFirst();
    awaitUntil(() -> rowHasStatus(outboxId, EmailOutboxStatus.SENT));

    EmailOutbox persisted = repository.findById(outboxId).orElseThrow();
    assertThat(persisted.getRetryCount()).isEqualTo(1);
    assertThat(persisted.getLastError()).isNull();
    verify(mailSender, times(2)).sendHtmlEmail(
            eq(TEST_EMAIL),
            eq("Welcome to Boilerplate!"),
            anyString(),
            anyString()
    );
}
```

Lần đầu MailSender ném lỗi tạm thời, DB chuyển về `PENDING` và hẹn retry. Relay tạo Redis attempt mới;
lần hai thành công thì row chuyển `SENT`.

## 93. Bước 8 — Failure test cho lỗi permanent

```java
@Test
void permanentMailFailureBecomesFailedWithoutRetry() throws Exception {
    doThrow(MailDeliveryException.permanent(
            "BREVO_BAD_REQUEST",
            "provider rejected payload",
            null
    )).when(mailSender).sendHtmlEmail(
            eq(TEST_EMAIL),
            eq("Welcome to Boilerplate!"),
            anyString(),
            anyString()
    );

    Long outboxId = createEmailsThroughApi(1).getFirst();
    awaitUntil(() -> rowHasStatus(outboxId, EmailOutboxStatus.FAILED));

    EmailOutbox persisted = repository.findById(outboxId).orElseThrow();
    assertThat(persisted.getRetryCount()).isEqualTo(1);
    assertThat(persisted.getLastError()).contains("BREVO_BAD_REQUEST");
    verify(mailSender, times(1)).sendHtmlEmail(
            eq(TEST_EMAIL),
            eq("Welcome to Boilerplate!"),
            anyString(),
            anyString()
    );
}
```

Lỗi permanent phải dừng ở đúng một provider attempt, không quay lại `PENDING`.

## 94. Bước 9 — Test validation và authentication

```java
@Test
void invalidCountIsRejectedBeforeCreatingOutboxRows() throws Exception {
    mockMvc.perform(post("/api/test/outbox/send")
                    .with(user("developer"))
                    .param("to", TEST_EMAIL)
                    .param("count", "101"))
            .andExpect(status().isBadRequest());

    assertThat(repository.count()).isZero();
}

@Test
void endpointStillRequiresAuthentication() throws Exception {
    mockMvc.perform(post("/api/test/outbox/send")
                    .param("to", TEST_EMAIL)
                    .param("count", "1"))
            .andExpect(status().isUnauthorized());

    assertThat(repository.count()).isZero();
}
```

Hai test đều kiểm tra DB vẫn rỗng để chứng minh request bị chặn trước transaction tạo outbox.

## 95. Bước 10 — Chạy thử thủ công

Bật endpoint trong môi trường local:

```properties
EMAIL_OUTBOX_TEST_ENDPOINT_ENABLED=true
```

Sau khi đăng nhập và lấy access token:

```powershell
curl.exe -X POST `
  "http://localhost:8080/api/test/outbox/send?to=your-email@example.com&count=3" `
  -H "Authorization: Bearer YOUR_ACCESS_TOKEN"
```

Response ví dụ:

```json
{
  "created": 3,
  "outboxIds": [101, 102, 103]
}
```

HTTP 200 chỉ có nghĩa ba row đã commit. Muốn xác nhận pipeline hoàn tất, kiểm tra các ID chuyển sang
`SENT` hoặc xem log consumer. Không đổi endpoint thành request đồng bộ chờ gửi xong.

## 96. Failure matrix sau Đợt 6

| Tình huống | HTTP | PostgreSQL cuối cùng | Provider attempt |
|---|---:|---|---:|
| Endpoint chưa bật | 404 | Không tạo row | 0 |
| Chưa đăng nhập | 401 | Không tạo row | 0 |
| `to` sai hoặc `count` ngoài `1..100` | 400 | Không tạo row | 0 |
| Happy path | 200 | `SENT` | 1 |
| Lỗi retryable rồi thành công | 200 | `SENT`, `retryCount=1` | 2 |
| Lỗi permanent | 200 | `FAILED`, `retryCount=1` | 1 |
| Redis tạm lỗi sau HTTP 200 | 200 | giữ `PENDING` | 0 cho tới khi Redis phục hồi |

HTTP response không đổi theo lỗi bất đồng bộ xảy ra sau commit. Trạng thái DB mới là kết quả cuối của
việc gửi email.

## 97. Lệnh test Đợt 6

```powershell
$env:JAVA_HOME='C:\Program Files\Java\jdk-21'
$env:Path="$env:JAVA_HOME\bin;$env:Path"

.\mvnw.cmd '-Dtest=EmailOutboxApiEndToEndTest' test
.\mvnw.cmd test
```

Kết quả sau khi hoàn thành Đợt 6:

- `EmailOutboxApiEndToEndTest`: 5/5 pass.
- Toàn suite: 36/36 pass.
- Không có HTTP call tới Brevo trong test.

## 98. Tiêu chí hoàn thành Đợt 6

- [x] Endpoint mặc định tắt và controller bean không tồn tại khi chưa bật.
- [x] Endpoint yêu cầu authentication.
- [x] `to` hợp lệ và `count` chỉ từ 1 đến 100.
- [x] Service chỉ ghi PostgreSQL trong transaction; không gọi Redis hoặc provider.
- [x] Response trả đúng số row và danh sách ID để truy vết.
- [x] Happy path đi qua HTTP, PostgreSQL, Redis Stream, consumer và MailSender.
- [x] Test lỗi retryable chứng minh row được retry rồi `SENT`.
- [x] Test lỗi permanent chứng minh row `FAILED` mà không retry.
- [x] Test dùng PostgreSQL/Redis container và không gọi Brevo thật.
- [x] 5 test Đợt 6 và 36 test toàn suite pass.

# Các đợt sau — ĐANG KHÓA

- **Đợt 7:** Di chuyển từng business caller thật.
- **Đợt 8:** Retention, metrics và vận hành tối thiểu.

Không code các đợt trên trước khi Đợt 6 được review đạt.
