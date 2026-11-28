# Mô tả cơ chế: Email đi qua FINDJOB-BE bằng 2 con đường

**Dự án:** FINDJOB-BE | **Ngày:** 2026-09-17 | **Loại:** tài liệu mô tả (không phải plan triển khai)

Một email trong hệ thống này đi **2 chiều**:

| Chiều | Cơ chế | Trạng thái |
|---|---|---|
| **Đi** — hệ thống gửi mail ra ngoài (OTP, welcome, duyệt hồ sơ...) | **Transactional Outbox + Redis Stream** | ✅ Đã triển khai (`common/outbox/` — 15 file Java, bảng `outbox` V16) |
| **Về** — Brevo báo lại kết quả (đã đến / bị trả lại / bị hoãn) | **Webhook Brevo** | ⏳ Đã có plan duyệt, chờ code (`EMAIL_WEBHOOK_PLAN.md`) |

Hai cơ chế nhìn thì khác nhau, nhưng thực ra đang giải **cùng một dạng bài toán** — mục 4 giải thích vì sao.

---

## 1. Chiều ĐI — Transactional Outbox + Redis Stream

### 1.1. Bài toán gốc: gửi 2 việc ở 2 hệ thống, chết giữa chừng thì sao?

Khi bạn đăng ký tài khoản, backend phải làm **2 việc nằm ở 2 hệ thống khác nhau**:

1. `INSERT` user vào **PostgreSQL**
2. Gửi mail OTP qua **SMTP/Brevo**

Không có cách nào gói cả 2 việc vào một transaction — database không rollback được email đã bay ra ngoài. Hai kiểu hỏng kinh điển:

- Commit DB xong → server chết trước khi gửi mail → **user không bao giờ nhận OTP** → đăng ký dở dang.
- Gửi mail xong → transaction rollback (user không được tạo) → **người lạ nhận OTP** của một tài khoản không tồn tại.

### 1.2. Giải pháp: ghi "việc cần làm" vào DB CÙNG transaction

Thay vì gửi mail trực tiếp, service nghiệp vụ ghi **1 row vào bảng `outbox` trong cùng transaction** với nghiệp vụ:

```
BEGIN TRANSACTION
   INSERT users (...)
   INSERT outbox { eventType: EMAIL_OTP, payload: {to, otp}, status: PENDING }
COMMIT            ← cả hai cùng tồn tại, hoặc cùng biến mất
```

Commit xong, việc gửi mail **không thể bị quên** — nó nằm ngay trong DB, cùng số phận với nghiệp vụ. DB là **nguồn sự thật (source of truth)**; phần còn lại của hệ thống chỉ là băng chuyền vận chuyển row này đến tay người gửi thật.

### 1.3. Hành trình của một row `outbox`

```
AuthService (đăng ký)
   │  cùng 1 TRANSACTION
   ▼
PostgreSQL: outbox status=PENDING          ← nguồn sự thật
   │
   ├─ đường NHANH: OutboxEventListener chạy NGAY SAU COMMIT → XADD vào Redis
   └─ đường CHẬM: PollingScheduler quét PENDING quá hạn mỗi 10s → XADD
        (2 đường có thể đẩy trùng nhau — CỐ Ý, consumer tự lọc)
   ▼
Redis Stream (findjob:event-queue)         ← băng chuyền, KHÔNG phải nguồn sự thật
   │  consumer group, 8 worker, manual ACK
   ▼
EventStreamConsumer → EventHandlerRegistry → EmailHandler → gửi SMTP thật
   │
   ├─ gửi OK  → XACK + status=SENT
   └─ gửi fail → status=PENDING lại (để retry, backoff càng lúc càng xa)
                 thử quá số lần → status=FAILED + đẩy vào DLQ (findjob:event-dlq)
```

**Các thành phần bảo vệ trên đường đi:**

| Thành phần | Chống cái gì |
|---|---|
| **2 trạng thái trung gian `QUEUED` → `PROCESSING`** với `claimProcessing()` atomic | 2 worker cùng nhặt 1 message → **gửi mail trùng** (ai claim trước người đó được gửi) |
| **Polling đường chậm** | Redis chết ngay lúc sau commit → row vẫn nằm `PENDING` trong DB, 10s sau được quét lại |
| **PendingReclaimer** (XCLAIM message treo > 60s) | Worker nhận message rồi chết giữa chừng → message không ai ACK, bị bỏ hoang |
| **DLQ** | Message hỏng cứng, retry mãi không xong — không được lặp vô hạn, đưa vào sọt chờ người xử lý |
| **Janitor** (rà row kẹt `QUEUED` > 15 phút) | Entry trong Redis bị mất (flush/trim) nhưng row DB còn — đẩy lại |

### 1.4. Ký kết delivery: at-least-once + idempotent

Hệ thống phân tán không làm được "đúng đúng 1 lần" (exactly-once) với cái giá hợp lý. Chọn: **không mất + chấp nhận có thể trùng** (at-least-once), rồi xử lý phần trùng ở phía nhận:

- Mail OTP đi kèm header `Idempotency-Key` (UUID sinh lúc ghi outbox — `OutboxService`).
- Brevo nhận trùng key → chỉ gửi 1 lần (replay trả lại kết quả cũ).
- Tầng outbox tự gửi trùng (reclaimer đẩy lại, janitor đẩy lại) → vô hại vì cùng cơ chế.

**Bản chất: bên GỬI chịu trách nhiệm bảo đảm giao đến (bằng retry), bên NHẬN chịu trách nhiệm chịu đòn trùng lặp (bằng idempotency).**

---

## 2. Chiều VỀ — Webhook Brevo

### 2.1. Bài toán gốc: mail đi rồi, biết nó sống hay chết thế nào?

Outbox chỉ chứng minh được "mail đã **handed off** cho Brevo" (status=SENT). Còn mail sau đó **đến tay người nhận thật chưa**? Bị trả lại vì địa chỉ sai? Bị server bên kia tạm hoãn? Hệ thống mình không biết — dữ liệu đó nằm ở phía Brevo.

Webhook = Brevo **đăng ký** gọi ngược về server mình mỗi khi có sự kiện. Hai pha:

**Pha 1 — Đăng ký (làm 1 lần):** gửi cho Brevo một bản ghi: `{ url, events, token }`. Đây chính là câu trả lời cho câu hỏi "Brevo biết đường gọi về đâu?": **địa chỉ là dữ liệu cấu hình nằm trong DB của Brevo từ trước**, không phải dữ liệu suy đoán lúc event xảy ra. Event thuộc về account nào → chỉ routing trong account đó.

**Pha 2 — Nhận event (runtime):** email được giao / bounce / hoãn → Brevo `POST` payload JSON về URL đã đăng ký:

```
Brevo ── POST /api/v1/webhooks/brevo?token=xxx ──▶ endpoint
         body: {event:"delivered", email, message-id, ts_event, ...}
                    │
                    ├─ token sai/thiếu ──▶ 401 (hủy vĩnh viễn, đúng chủ đích)
                    ├─ body parse lỗi ───▶ 400 (như trên)
                    └─ hợp lệ:
                         INSERT ... ON CONFLICT (message_id, event) DO NOTHING
                         └─ DB chết? → log ERROR, VẪN trả 200
```

**Quy tắc status code (quan trọng nhất của bên nhận):** trả `5xx` = Brevo **hủy event vĩnh viễn không retry**; không có response (server chết) = Brevo tự retry (10m/1h/2h/8h). Nên endpoint hợp lệ thì luôn trả `200` — kể cả khi DB vừa chết (log để xử lý tay sau); trả 5xx còn giết event nhanh hơn cả server sập.

### 2.2. Ký kết delivery: y hệt chiều đi

Brevo cũng cam kết **at-least-once** — hứa không mất event, chấp nhận gửi lại (retry do mất response, resend tay). Phía nhận phải tự lọc trùng (**dedupe** — nhận ra "event này đã nhận rồi" và bỏ qua bản sao):

- Bảng `email_webhook_event` có `UNIQUE (message_id, event)` — luật: không được có 2 row cùng cặp này.
- `INSERT ... ON CONFLICT (message_id, event) DO NOTHING` — vi phạm luật thì bỏ qua im lặng.
- Gộp kiểm tra + ghi vào **một transaction duy nhất**: 2 request Brevo gửi lặp gần như đồng thời cũng chỉ sinh đúng 1 row (request sau đợi lock unique index → thấy conflict → bỏ qua).

---

## 3. Hai cơ chế đặt cạnh nhau

| | Chiều ĐI (Outbox) | Chiều VỀ (Webhook) |
|---|---|---|
| Ai là người giao hàng? | **Ta** (gửi mail cho Brevo/SMTP) | **Brevo** (POST event về cho ta) |
| Nguồn sự thật | Row `outbox` trong PostgreSQL của ta | DB subscription của Brevo + bảng `email_webhook_event` của ta |
| Hàng đợi vận chuyển | Redis Stream (băng chuyền tạm) | Không có — HTTP POST trực tiếp |
| Khi nào retry? | Polling + Reclaimer + Janitor | Brevo tự retry khi không nhận được response |
| Chống gửi/nhận trùng | `Idempotency-Key` header + `claimProcessing()` atomic | `UNIQUE (message_id, event)` + `ON CONFLICT DO NOTHING` |
| Chống mất | DB row là nguồn sự thật — Redis chết vẫn cứu được từ DB | Ta không kiểm soát được — mất event khi DB chết đúng lúc (giới hạn của push thuần; đường vá là job pull đối soát) |
| Ký kết delivery | at-least-once | at-least-once |

**Nhận xét mấu chốt:** cả hai phía cùng ký một hợp đồng — *"giao ít nhất 1 lần, bên nhận tự lọc trùng"*. Khác nhau duy nhất ở chỗ: chiều đi, ta là bên **kiểm soát toàn bộ cả hai đầu** (DB + queue của ta, Brevo là đầu cuối); chiều về, ta chỉ kiểm soát được **đầu nhận** — đầu giao (Brevo) là hộp đen, nên mất event khi DB chết là rủi ro tồn tại sẵn mà không có cơ chế nào phía ta vá được hoàn toàn.

---

## 4. Thuật ngữ

| Thuật ngữ | Nghĩa |
|---|---|
| **Outbox** | Bảng "việc cần làm" ghi cùng transaction với nghiệp vụ — commit cùng sống, rollback cùng chết |
| **Redis Stream / XADD / XACK** | Băng chuyền message / đưa việc vào / ký nhận xong |
| **Consumer group** | Tổ nhân viên đọc chung bảng tin; mỗi message đúng 1 người nhận |
| **DLQ** | Dead Letter Queue — sọt message chết, chờ xử lý tay |
| **Webhook** | Cơ chế provider chủ động POST về URL của ta khi có sự kiện |
| **Dedupe** | Chống trùng lặp — nhận ra event đã nhận rồi và bỏ qua bản sao |
| **Idempotent** | Thao tác chạy 2 lần cho kết quả như chạy 1 lần |
| **At-least-once** | Cam kết giao ÍT NHẤT 1 LẦN: không mất, nhưng chấp nhận thừa |
| **Fan-out** | Một event được sao chép tới N endpoint cùng đăng ký (trong cùng account) |
| **Payload** | Nội dung JSON mà bên kia gửi kèm request |

---

## 5. Nguồn

- Chiều đi: `EMAIL_REDIS_STREAM_OUTBOX_PLAN.md` (plan triển khai đã hoàn tất giai đoạn 1) + code thật `common/outbox/` (15 file: OutboxService, EventStreamConsumer, OutboxEventListener, OutboxPollingScheduler, PendingReclaimer, EmailHandler...)
- Chiều về: `EMAIL_WEBHOOK_PLAN.md` (đã duyệt) + schema payload/API đã kiểm chứng từ developers.brevo.com (fetch 2026-09-17)
- Lý thuyết nền: `learn/80. Webhook.md`
