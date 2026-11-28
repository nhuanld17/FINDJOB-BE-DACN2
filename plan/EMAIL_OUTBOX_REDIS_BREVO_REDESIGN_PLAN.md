# Kế hoạch triển khai Email Outbox + Redis Stream + Brevo

**Dự án:** FINDJOB-BE  
**Mốc source dùng để lập kế hoạch:** `c1b117d`  
**Ngày:** 2026-11-01  
**Trạng thái:** Đề xuất để review — chưa triển khai  

## 1. Mục tiêu

Giữ Redis Stream để học và vận hành consumer group, ACK, PEL, reclaim, DLQ; đồng thời làm rõ
trách nhiệm để hệ thống không có hai cơ chế retry giẫm lên nhau.

Kết quả cần đạt:

- Business data và yêu cầu gửi mail được ghi cùng transaction trong PostgreSQL.
- PostgreSQL là nguồn sự thật duy nhất cho payload, retry, trạng thái và kết quả cuối.
- Redis Stream chỉ phân phối từng lần thử gửi mail và cứu consumer bị crash.
- Brevo nhận một `idempotencyKey` ổn định xuyên suốt mọi lần retry của cùng outbox event.
- Có thể chạy nhiều application instance; duplicate transport được chấp nhận và loại bằng DB claim.
- Redis mất dữ liệu hoặc tạm thời down không làm mất outbox event.
- API test hiện có vẫn dùng được để kiểm tra end-to-end.

## 2. Không làm trong đợt này

- Không theo đuổi exactly-once; hệ thống giữ at-least-once và chấp nhận khả năng mail trùng hiếm.
- Không thêm Kafka, RabbitMQ, Debezium hoặc distributed lock.
- Không xây UI replay/DLQ.
- Không đổi provider khỏi Brevo.
- Không đưa trạng thái `delivered/opened/click` vào state machine của outbox.
- Chưa chuyển toàn bộ nghiệp vụ thật sang outbox trước khi core flow và failure tests chạy ổn.

## 3. Quyết định kiến trúc

### 3.1 Một nguồn retry duy nhất

PostgreSQL quyết định:

- `retry_count`
- `max_retries`
- `next_retry_at`
- `PENDING / QUEUED / PROCESSING / SENT / FAILED`

Redis `deliveryCount` chỉ dùng để quan sát poison/crash transport; không được tự chuyển một business
mail sang `FAILED`.

### 3.2 Một Redis entry là một attempt

Khi handler thất bại nhưng đã ghi được kết quả vào PostgreSQL:

```text
PROCESSING
   ↓ handler/Brevo lỗi
PENDING + retry_count + next_retry_at
   ↓
XACK Redis entry hiện tại
   ↓ đến hạn
relay XADD một entry mới cho attempt tiếp theo
```

Không giữ entry lỗi cũ trong PEL đồng thời tạo entry retry mới.

Chỉ không ACK khi không thể ghi kết quả attempt vào PostgreSQL; lúc đó PEL giữ entry để recovery.

### 3.3 Reclaimer không gửi mail

`PendingReclaimer` chỉ hòa giải Redis PEL với PostgreSQL:

- Không gọi `EmailHandler`.
- Không tự quyết định business retry.
- Không dùng Redis delivery count để mark business `FAILED`.
- Chỉ requeue lease hết hạn, ACK entry cũ và để relay tạo attempt mới.

Như vậy toàn hệ thống có đúng một đường gọi handler: `EventStreamConsumer` đọc new entry bằng
`XREADGROUP ... >`.

### 3.4 Bỏ fast-path listener

Chỉ dùng `OutboxPollingScheduler` làm outbox relay. Chu kỳ dự kiến 500 ms–1 giây.

Lý do:

- Loại race giữa `OutboxEventListener` và polling scheduler.
- Dễ hiểu: DB commit trước, relay đọc sau.
- Mail qua provider vốn có độ trễ mạng; thêm dưới một giây không đáng đổi lấy một đường push thứ hai.
- Vẫn học đầy đủ Redis Stream; chỉ bỏ một tối ưu latency không cần thiết.

`OutboxSavedEvent` và `OutboxEventListener` được xóa sau khi xác nhận không còn caller.

### 3.5 Redis entry tối giản

Stream entry chỉ cần:

```text
outboxId
eventType        # tùy chọn, phục vụ Redis Insight/log
```

Không copy vào Redis:

- payload
- maxRetries
- aggregate data

Consumer claim row rồi đọc payload hiện tại từ PostgreSQL. Redis mất toàn bộ Stream vẫn có thể dựng
lại từ các row chưa terminal.

## 4. Luồng mục tiêu

```mermaid
flowchart TD
    A[Business Service] -->|cùng transaction| B[(PostgreSQL outbox PENDING)]
    R[Outbox Relay 500ms-1s] -->|đọc PENDING đã tới hạn| B
    R -->|XADD outboxId| S{{Redis Stream}}
    R -->|XADD thành công: QUEUED| B
    S -->|XREADGROUP >| C[EventStreamConsumer]
    C -->|claim + processingToken + leaseUntil| B
    C --> H[EmailHandler]
    H --> M[Brevo API]
    M -->|accepted| C
    C -->|SENT theo token| B
    C -->|XACK| S
    M -. webhook .-> W[BrevoWebhookController]
    W --> E[(email_webhook_event)]
    P[PendingReclaimer] -->|scan/claim idle PEL| S
    P -->|lease hết hạn: PENDING| B
    P -->|ACK entry cũ| S
```

### 4.1 Tạo mail

Trong cùng transaction nghiệp vụ:

1. Cập nhật business data.
2. Insert `outbox` với `PENDING`.
3. Sinh một UUID `idempotencyKey` duy nhất và giữ nguyên trong payload của row.
4. Commit cả hai hoặc rollback cả hai.

Không gọi Redis trong transaction này.

### 4.2 Relay DB → Redis

`OutboxPollingScheduler`:

1. Lấy batch `PENDING` đã tới `next_retry_at` bằng `FOR UPDATE SKIP LOCKED`.
2. `XADD` entry chỉ chứa `outboxId` và `eventType`.
3. XADD thành công: `PENDING → QUEUED`.
4. Redis lỗi: giữ `PENDING`, ghi `last_error`, hẹn thử transport lại.

Lỗi đẩy Redis không tăng business `retry_count`, vì chưa có lần gửi Brevo nào xảy ra. Redis outage
không được phép làm email hết lượt và `FAILED`.

Khoảng hở `XADD` thành công nhưng `markQueued` lỗi có thể tạo duplicate entry. Đây là at-least-once
được chấp nhận; DB claim xử lý duplicate.

### 4.3 Consumer

Với mỗi entry:

1. Validate `outboxId`; malformed entry đi Redis transport DLQ và được ACK.
2. Sinh `processingToken` UUID cho attempt.
3. Atomic claim DB:
   - nhận `QUEUED`; hoặc
   - nhận `PENDING` chỉ khi đã tới `next_retry_at`.
4. Claim thành công đặt `PROCESSING`, `processing_token`, `lease_until`, `updated_at`.
5. Claim thất bại: ACK duplicate entry, không gọi handler.
6. Đọc `event_type`, payload, idempotency key từ DB.
7. Gọi đúng handler và Brevo.
8. Thành công: `PROCESSING → SENT` với guard `id + processing_token`, rồi XACK.
9. Lỗi retryable: ghi `PENDING + retry_count + next_retry_at`, clear lease/token, rồi XACK.
10. Lỗi permanent hoặc hết lượt: ghi `FAILED`, clear lease/token, rồi XACK.
11. Nếu bước ghi DB ném exception: không XACK để reclaimer xử lý lại.

### 4.4 Ownership lease

Thêm hai cột nullable:

```sql
processing_token UUID
lease_until      TIMESTAMPTZ
```

Mọi completion update phải có guard:

```sql
WHERE id = :id
  AND status = 'PROCESSING'
  AND processing_token = :processingToken
```

Worker cũ không thể ghi `SENT/PENDING/FAILED` lên attempt mới của worker khác.

Lease mặc định phải lớn hơn thời gian xử lý handler xấu nhất. Giá trị khởi đầu đề xuất: 5 phút sau
khi rút HTTP retry nội bộ xuống ngắn; nếu vẫn giữ HTTP retry hiện tại thì dùng 10 phút.

### 4.5 Reclaimer

Ưu tiên `XAUTOCLAIM` nếu Redis client expose API phù hợp. Spring Data Redis hiện tại không có high-level
API thuận tiện thì dùng cursor `XPENDING + XCLAIM`; không nâng dependency chỉ để đổi một lệnh.

Không dùng lại `Range.unbounded() LIMIT 50` từ đầu ở mọi chu kỳ. Cursor phải đi tiếp qua toàn bộ PEL.

Sau khi claim idle entry:

| DB state | Hành động |
|---|---|
| `SENT` / `FAILED` | ACK entry thừa |
| `PENDING` | ACK attempt cũ; relay chịu trách nhiệm retry đúng hạn |
| `QUEUED` | Đưa về `PENDING`, ACK entry cũ; relay tạo entry mới |
| `PROCESSING`, lease còn hạn | Không đổi DB; để worker sống hoàn tất |
| `PROCESSING`, lease hết hạn | Đưa về `PENDING`, clear token/lease, ACK entry cũ |
| Không có DB row | Đưa entry vào Redis transport DLQ rồi ACK |
| Malformed entry | Đưa entry vào Redis transport DLQ rồi ACK |

### 4.6 Hai loại DLQ

**Business DLQ:** row `outbox.status = FAILED`.

- Provider từ chối permanent.
- Template/payload sai.
- Hết business retry.
- Đây là nguồn chính khi sau này làm replay thủ công.

**Redis transport DLQ:** `findjob:event-dlq`.

- Entry malformed.
- Thiếu/sai `outboxId`.
- DB row không tồn tại.
- Chứa thêm `originalRecordId`, `reason`, `failedAt`, original fields.

Không yêu cầu mọi row `FAILED` phải có Redis DLQ entry.

## 5. Brevo policy

### 5.1 Idempotency

- Mỗi outbox event sinh một UUID duy nhất.
- Gửi UUID đó trong body `headers.idempotencyKey`.
- Đồng thời gửi `X-Mailin-custom` cùng giá trị để correlate webhook.
- Retry cùng outbox event bắt buộc reuse cùng key.
- Brevo trả `duplicate_parameter` trong TTL thì coi attempt là thành công.

Brevo hiện tài liệu hóa TTL của key là 30 phút. Ngoài cửa sổ đó hệ thống vẫn là at-least-once; webhook
guard chỉ là lớp giảm duplicate, không phải exactly-once.

### 5.2 Phân loại lỗi

Tạo exception có thuộc tính `retryable`, không parse chuỗi lỗi ở consumer.

| Trường hợp | Kết quả |
|---|---|
| HTTP 2xx | success |
| `400 duplicate_parameter` | success |
| HTTP 429 | retryable |
| HTTP 5xx | retryable |
| timeout / connection error | retryable |
| HTTP 400 payload khác | permanent |
| HTTP 401 / 403 | permanent + log/alert cấu hình |
| template/payload invalid | permanent |

`HttpMailSender` chỉ gửi một request cho mỗi outbox attempt, hoặc tối đa một immediate retry rất ngắn.
Backoff dài thuộc PostgreSQL để không giữ worker/lease trong lúc sleep.

### 5.3 Backoff business

Giá trị khởi đầu cho mail thông thường:

```text
30 giây → 1 phút → 2 phút → 5 phút → FAILED
```

Không dùng cùng policy cho OTP và email thông báo.

### 5.4 OTP expiry

Payload OTP cần `expiresAt`. Trước khi gửi:

- Nếu đã hết hạn: mark `FAILED` với reason `OTP_EXPIRED`, không gọi Brevo.
- OTP chỉ retry ngắn; không gửi một OTP đã gần hoặc đã hết hạn.
- Một yêu cầu OTP mới là outbox event mới và idempotency key mới.

## 6. Webhook

Webhook không điều khiển state machine của outbox. Nó lưu trạng thái hậu giao nhận:

- `delivered`
- `hard_bounce`
- `soft_bounce`
- `invalid_email`
- `opened`
- `click`
- các event khác của Brevo

Các việc cần làm:

- Giữ bearer token verification.
- Giữ raw JSON để debug.
- Thêm index expression cho `raw->>'X-Mailin-custom'`, hoặc tách thành cột
  `idempotency_key` nếu query này trở thành đường nóng.
- Thêm index `created_at` cho retention.
- Ghi rõ UNIQUE `(message_id, event)` chỉ lưu event đầu tiên của mỗi loại, không phải full history
  cho nhiều lần opened/click. Chỉ đổi schema nếu sản phẩm cần lịch sử đầy đủ.

Webhook DB guard được kiểm tra trước resend để giảm duplicate ngoài TTL Brevo. Nếu volume lớn, chỉ chạy
guard cho event cũ gần/vượt 30 phút; giai đoạn đầu có thể query mọi attempt sau khi đã có index.

## 7. Migration và index

Tạo migration mới, không sửa V16/V17 đã chạy.

Migration dự kiến:

```sql
ALTER TABLE outbox
    ADD COLUMN processing_token UUID,
    ADD COLUMN lease_until TIMESTAMPTZ;

CREATE INDEX idx_outbox_queued_updated
    ON outbox (updated_at)
    WHERE status = 'QUEUED';

CREATE INDEX idx_outbox_processing_lease
    ON outbox (lease_until)
    WHERE status = 'PROCESSING';

CREATE INDEX idx_email_webhook_custom_header
    ON email_webhook_event ((raw->>'X-Mailin-custom'));

CREATE INDEX idx_email_webhook_created_at
    ON email_webhook_event (created_at);
```

Hai cột mới nullable để rollback application về commit cũ vẫn chạy được. Không drop column/index khi
rollback code.

## 8. Thay đổi theo file

### Xóa sau khi đã bỏ caller

- `common/outbox/event/OutboxSavedEvent.java`
- `common/outbox/event/OutboxEventListener.java`

### Sửa core outbox

- `Outbox.java`: map `processingToken`, `leaseUntil`.
- `OutboxRepository.java`: claim theo due-time + token; completion theo token; requeue expired lease.
- `OutboxService.java`: bỏ batch claim không token; expose claim/result methods theo attempt.
- `EventStreamProducer.java`: chỉ XADD định danh; thêm helper transport DLQ.
- `OutboxPollingScheduler.java`: trở thành relay duy nhất; Redis push failure không tăng business retry.
- `EventStreamConsumer.java`: đọc DB payload; ACK attempt lỗi sau khi persist DB; bỏ deliveryCount business logic.
- `PendingReclaimer.java`: không gọi handler; cursor toàn PEL; chỉ reconcile DB và ACK.
- `OutboxStreamProperties.java`: thêm lease/reclaimer batch nếu thực sự cần config; sửa comment/default lệch nhau.
- `OutboxStreamConfig.java`: app không fail startup chỉ vì Redis tạm down; retry tạo group rồi mới start worker.
- `OutboxStatus.java`: cập nhật tài liệu transition.

### Sửa mail/Brevo

- `HttpMailSender.java`: trả typed failure retryable/permanent; giảm nested retry.
- `MailHttpProperties.java`: thời gian timeout/retry ngắn, externalized.
- `EmailHandler.java`: validate payload, kiểm tra OTP expiry, giữ idempotency key ổn định.
- `EmailWebhookEventRepository.java`: dùng index mới; giữ insert idempotent.

### Test endpoint

- Giữ `/api/test/outbox/send` để kiểm tra end-to-end.
- Validate `count` trong khoảng `1..100`.
- Thêm config `app.outbox.test-endpoint-enabled` và chỉ bật ở dev/test.
- Test service chỉ insert outbox; không publish `OutboxSavedEvent` nữa.

### Business callers — làm sau core

- OTP registration/login/reset.
- Welcome mail.
- Application accepted/rejected.

Mỗi caller phải có transaction bao cả business update và `savePending`. Không thay tất cả caller trong
cùng commit với core state-machine refactor.

## 9. Các phase triển khai

### Phase 0 — Baseline và safety net

- Chốt commit hiện tại.
- Thêm integration test profile riêng.
- Dùng Testcontainers PostgreSQL + Redis hoặc môi trường test cô lập.
- Tắt scheduler/seeder không liên quan trong context test.
- Không cho test dùng DB local thật.

**Exit criteria:** test có thể chạy lặp lại mà không đụng dữ liệu dev.

### Phase 1 — DB attempt ownership

- Migration thêm token/lease/index.
- Repository/service claim và complete theo token.
- Claim `PENDING` phải tôn trọng `next_retry_at`.
- Viết repository integration tests cho toàn bộ transition.

**Exit criteria:** worker cũ không thể ghi đè attempt mới; duplicate entry chỉ một attempt claim được.

### Phase 2 — Một relay, Redis entry tối giản

- Bỏ event listener fast path.
- Scheduler là relay duy nhất.
- Stream chỉ chứa ID.
- Redis push failure không tiêu business retry.
- Poll interval 500 ms–1 giây.

**Exit criteria:** tạo test mail chỉ insert PENDING; relay tự đưa tới Redis và chuyển QUEUED.

### Phase 3 — Consumer single-attempt semantics

- Consumer load payload từ DB.
- Handler fail persist DB rồi ACK current entry.
- Success complete theo token rồi ACK.
- DB write result fail thì không ACK.
- Bỏ `deliveryCount → business FAILED`.

**Exit criteria:** một handler failure chỉ để lại row PENDING/FAILED, không để entry cũ tồn tại trong PEL.

### Phase 4 — Brevo policy và OTP expiry

- Typed retryable/permanent errors.
- Giảm nested HTTP retry.
- Giữ idempotency key xuyên attempt.
- Thêm payload validation.
- OTP expiry policy.

**Exit criteria:** 400 permanent không retry năm lần; 429/5xx/network được backoff bằng DB; duplicate key
được coi là success.

### Phase 5 — Reclaimer transport-only

- Bỏ dependency từ reclaimer sang consumer/handler.
- Thay fixed first-50 scan bằng cursor.
- Reconcile theo bảng ở mục 4.5.
- Poison/missing row vào Redis DLQ với metadata.

**Exit criteria:** kill consumer giữa attempt → lease hết hạn → row trở lại PENDING → relay tạo attempt mới.

### Phase 6 — Tích hợp nghiệp vụ thật

Di chuyển từng use case, mỗi use case một commit nhỏ:

1. Welcome hoặc generic mail trước.
2. Application accepted/rejected.
3. OTP cuối cùng vì có expiry và UX nhạy thời gian.

**Exit criteria:** không còn caller cần thiết gọi `EmailService` trực tiếp trong request path.

### Phase 7 — Vận hành tối thiểu

Thêm Micrometer/Actuator metrics, không thêm monitoring framework mới:

- Số row theo status.
- Tuổi của PENDING lâu nhất.
- Số row FAILED.
- Stream length.
- Consumer-group pending count.
- Số reclaim.
- Brevo latency/error theo nhóm status.

Alert tối thiểu:

- `FAILED > 0` tăng liên tục.
- oldest PENDING vượt ngưỡng.
- PEL tăng nhưng không giảm.
- Redis group init thất bại kéo dài.

## 10. Failure matrix bắt buộc phải test

| Tình huống | Kết quả mong đợi |
|---|---|
| Business TX rollback | Không có outbox row, không có Redis entry |
| Redis down khi relay | Row giữ PENDING, không tăng business retry |
| XADD thành công, markQueued lỗi | Có thể duplicate entry; chỉ một DB claim gửi mail |
| Hai consumer nhận duplicate | Một token claim được; entry thừa ACK |
| Handler/Brevo timeout | DB PENDING + next_retry_at; current entry ACK |
| Brevo 400 permanent | DB FAILED; current entry ACK |
| Brevo duplicate_parameter | DB SENT; current entry ACK |
| App chết sau XREAD trước DB claim | PEL reclaim → QUEUED về PENDING → relay lại |
| App chết sau DB claim trước Brevo | Lease hết → PENDING → relay lại |
| App chết sau Brevo accept trước markSent | Có thể retry; cùng idempotency key giảm duplicate |
| App chết sau markSent trước XACK | Reclaimer thấy SENT và ACK, không gửi lại |
| Worker A quá lease, worker B claim lại | A không complete được vì token cũ |
| Malformed Redis entry | Redis DLQ + ACK, không chặn PEL cursor |
| DB down khi ghi kết quả | Không ACK; PEL giữ attempt |
| OTP đã hết hạn | Không gọi Brevo; FAILED với reason OTP_EXPIRED |

## 11. Acceptance criteria toàn hệ thống

- Có đúng một nơi quyết định business retry: PostgreSQL outbox.
- Có đúng một đường gọi handler: normal consumer.
- Handler failure đã persist DB thì Redis entry hiện tại được ACK.
- PEL không còn giữ entry của mọi business failure bình thường.
- Reclaimer không gọi handler và không mark business FAILED theo deliveryCount.
- Claim PENDING không bỏ qua `next_retry_at`.
- Mọi completion update có processing token.
- Redis down không làm app mất business event; chính sách startup được test rõ.
- API test tạo 1–100 mail chạy end-to-end.
- Full test không kết nối DB dev và không yêu cầu service ngoài không được khai báo.

## 12. Rollback

- Migration chỉ thêm nullable columns/index nên code cũ vẫn chạy.
- Mỗi phase là một commit riêng.
- Nếu Phase 3 có lỗi, rollback application về Phase 2/commit cũ; không drop DB columns.
- Không xóa event listener files cho tới khi Phase 2 test và caller search xác nhận không còn sử dụng.
- Không migrate business callers cho tới khi failure matrix core đã pass.

## 13. Tài liệu tham khảo chính

- Redis `XAUTOCLAIM`: https://redis.io/docs/latest/commands/xautoclaim/
- AWS Transactional Outbox: https://docs.aws.amazon.com/prescriptive-guidance/latest/cloud-design-patterns/transactional-outbox.html
- Brevo idempotency: https://developers.brevo.com/docs/heterogenous-versions-batch-emails
- Brevo webhook retry: https://developers.brevo.com/docs/retry-mechanism

