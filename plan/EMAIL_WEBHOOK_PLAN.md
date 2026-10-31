# PLAN — Webhook Brevo: nhận event delivery vào FINDJOB-BE

**Dự án:** FINDJOB-BE | **Ngày:** 2026-09-17 | **Trạng thái:** ĐÃ DUYỆT — chờ thực hiện
**Tài liệu lý thuyết:** [`learn/80. Webhook.md`](../learn/80.%20Webhook.md) — plan này là bản thực hành của mục 3.1/4/5 trong tài liệu đó.

---

## 1. Mục tiêu và phạm vi

Nhận webhook từ Brevo (provider email mà dự án đang dùng để gửi mail) khi email được giao thành công (`delivered`) / thất bại vĩnh viễn (`hard_bounce`) / bị tạm hoãn (`deferred`), lưu lại để đối soát.

**Thuật ngữ dùng trong plan này:** *payload* = nội dung JSON mà Brevo gửi kèm request; *event* = một sự kiện (một email được giao / bị trả lại / bị hoãn); *retry* = Brevo tự gửi lại event khi lần trước không nhận được phản hồi; *row* = một dòng dữ liệu trong bảng.

**Phạm vi v1:**
- 1 endpoint public `POST /api/v1/webhooks/brevo` — xác thực bằng token, chặn trùng lặp (dedupe: nhận ra "event này đã nhận rồi" và bỏ qua bản sao), lưu DB.
- Đăng ký với Brevo 3 event: `delivered`, `hardBounce`, `deferred`.
- V1 chỉ **lưu trữ** — chưa có nghiệp vụ nào tiêu thụ event (mục 10 giải thích vì sao).

**Không thuộc phạm vi:** ánh xạ (map) event về row outbox cụ thể, job pull đối soát, HMAC — xem mục 10.

---

## 2. Hiện trạng — phần nào đã có sẵn

Bài toán webhook gồm 3 pha (mục 3.1 của tài liệu lý thuyết). Đối chiếu với repo:

| Pha | Cần gì | Repo đã có? | Bằng chứng |
|---|---|---|---|
| Pha 1 — Đăng ký | URL public + thao tác đăng ký | ❌ Chưa có | — (bước 5 của plan này) |
| Pha 2 — Tiếp nhận | Endpoint public, xác thực, parse, lưu | ❌ Chưa có | — (bước 1–4) |
| Pha 3 — Hạ tầng gửi mail | Queue nội bộ, worker, idempotency (không gửi trùng) | ✅ **Có sẵn, không đụng** | Bảng `outbox` (V16), `EventStreamConsumer` (8 workers), `idempotencyKey` UUID (`OutboxService.java:36`) |

Kết luận: infrastructure đường **đi** (gửi mail) đã có; plan này chỉ xây đường **vào** (nhận event). Tổng thay đổi: **5 file mới + 2 file sửa 1 dòng + 1 bảng mới (`CREATE TABLE`, không `ALTER` bảng nào).**

---

## 3. Kiến trúc — flow một request

```
Brevo ── POST /api/v1/webhooks/brevo?token=xxx ──▶ Tomcat
         body: {event, email, message-id, ts_event, ...}
                    │
                    ▼
         SecurityFilterChain: PUBLIC_PATTERNS permitAll
         (webhook KHÔNG qua JWT — bảo mật do controller tự verify token)
                    │
                    ▼
         BrevoWebhookController
            ├─ token sai/thiếu ──────────▶ 401, dừng
            ├─ body parse không được ────▶ 400, dừng        (event không hợp lệ)
            └─ hợp lệ:
                 BrevoWebhookService.storeEvent()
                    │
                    ▼
         EmailWebhookEventRepository.insertIfAbsent()   ← chỉ insert nếu chưa có
            INSERT ... ON CONFLICT (message_id, event) DO NOTHING   ← chống trùng lặp
                    │
                    ├─ DB lỗi (exception) ──▶ log.error, VẪN trả 200
                    └─ OK ─────────────────▶ 200
```

Nguyên tắc mapping status (khớp mục 5.2 tài liệu lý thuyết + policy Brevo):

| Tình huống | Trả | Lý do |
|---|---|---|
| Token sai/thiếu | `401` | Event không hợp lệ — chủ đích hủy vĩnh viễn |
| Body sai định dạng | `400` | Như trên (4xx = Brevo hiểu là lỗi không đáng thử lại) |
| Event hợp lệ, DB lỗi | `200` + log ERROR | Brevo trả 5xx = hủy event **ngay lập tức không retry** — trả 5xx còn mất event nhanh hơn server crash. Log là dấu vết xử lý tay |
| Event hợp lệ, mọi thứ OK | `200` | Brevo đánh dấu delivered, không retry |

---

## 4. Bước 1 — Migration V17 (bảng mới)

File: `src/main/resources/db/migration/V17__create_email_webhook_event.sql`

```sql
-- Event webhook Brevo nhận về: chỉ thêm (append-only) — chỉ INSERT, không UPDATE/DELETE.
CREATE TABLE email_webhook_event (
    id          BIGSERIAL PRIMARY KEY,
    event       VARCHAR(50)  NOT NULL,   -- delivered / hard_bounce / deferred ... (giá trị payload Brevo)
    email       VARCHAR(255) NOT NULL,
    message_id  VARCHAR(255) NOT NULL,   -- trường "message-id" của payload Brevo
    ts_event    BIGINT,                  -- trường "ts_event": epoch GIÂY UTC (giây đếm từ 01/01/1970; chú ý: không phải mili-giây)
    raw         JSONB        NOT NULL,   -- payload gốc nguyên vẹn — debug / phát lại (replay) về sau
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),

    -- Khóa chống trùng lặp. "Idempotent" = cùng một event Brevo gửi lại bao nhiêu
    -- lần cũng chỉ ghi 1 row. Một email có NHIỀU event khác nhau (delivered +
    -- opened + ...) nên chặn trùng theo CẶP (message_id, event), không phải
    -- message_id một mình.
    CONSTRAINT uq_email_webhook_event UNIQUE (message_id, event)
);
```

**Giải thích từng quyết định:**

- **Tại sao bảng mới, không tái dùng `outbox`:** `outbox` là hàng *đi* (event ta phát ra để gửi mail — schema phục vụ retry đường gửi: `retry_count`, `next_retry_at`, `max_retries`); event webhook là hàng *vào* (Brevo tự retry, ta chỉ ghi nhận). Ghép chung = thêm cột null + nhánh if ở mọi nơi đọc bảng. Bảng riêng nhỏ hơn và không đụng code đang chạy.
- **Tại sao `raw` JSONB:** payload Brevo có ~15 trường và có thể thêm field mới bất cứ lúc nào. Lưu nguyên gốc = không bao giờ mất dữ liệu vì quên ánh xạ field; cột riêng chỉ giữ những field cần tra nhanh.
- **`UNIQUE (message_id, event)`** — lõi của cơ chế **chống trùng lặp (dedupe)**: cùng event bị Brevo gửi lại nhiều lần cũng chỉ giữ đúng 1 bản. Đây là hiện thân của "dedupe theo event_id" mục 5.1 tài liệu lý thuyết — khác ở chỗ Brevo không có `event_id` riêng cho mỗi event, nên cặp `(message_id, event)` là định danh gần nhất. `message_id` một mình là SAI: cùng một email phát nhiều event loại khác nhau.
- **Không index thêm nào:** `UNIQUE` tự tạo index phục vụ lọc trùng; v1 không có câu tra cứu nào khác.

---

## 5. Bước 2 — Code tiếp nhận (4 file mới)

Package đặt theo convention repo: `features/<tên>/controller|service|repository|dto`.

### 5.1. DTO — `features/webhook/dto/BrevoWebhookEvent.java`

```java
package com.example.boilerplate.features.webhook.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Ánh xạ payload webhook transactional email của Brevo.
 *
 * Tên field giữ nguyên wire-format của Brevo: "message-id" (kebab-case),
 * "ts_event" (snake_case) — dùng @JsonProperty để map, không đổi tên biến.
 *
 * @JsonIgnoreProperties: Brevo trả nhiều field hơn (id, date, ts, subject,
 * tags, sending_ip...) — bỏ qua field lạ để Brevo thêm field mới không làm vỡ endpoint.
 *
 * Nguồn schema: developers.brevo.com/docs/transactional-webhooks (Delivered event).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record BrevoWebhookEvent(
        String event,                       // "delivered" | "hard_bounce" | "deferred" | ...
        String email,                       // người nhận
        @JsonProperty("message-id") String messageId,
        @JsonProperty("ts_event") Long tsEvent   // epoch GIÂY UTC
) {}
```

### 5.2. Repository — `features/webhook/repository/EmailWebhookEventRepository.java`

```java
package com.example.boilerplate.features.webhook.repository;

import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

/**
 * ponytail: chỉ INSERT ... ON CONFLICT — không sinh JPA entity vì v1 không đọc
 * bảng bằng JPQL. Cần query phức tạp sau này thì mới viết entity.
 */
@Repository
@RequiredArgsConstructor
public class EmailWebhookEventRepository {

    private final EntityManager em;

    /**
     * insertIfAbsent = chỉ chèn khi cặp (message_id, event) CHƯA tồn tại —
     * đã có thì bỏ qua im lặng, trả 0. Tên hàm nói thẳng điều SQL làm:
     * "INSERT ... ON CONFLICT (message_id, event) DO NOTHING" của Postgres
     * (tương đương "INSERT IGNORE" của MySQL — cú pháp MySQL, không dùng ở đây).
     *
     * Idempotent = thao tác chạy 2 lần cho kết quả như chạy 1 lần; event trùng
     * (message_id, event) → DO NOTHING (bỏ qua, return 0).
     *
     * Vì sao MỘT câu lệnh mà không phải SELECT-check rồi INSERT?
     * Mỗi câu SQL đơn lẻ chạy trong đúng 1 transaction → tự nó nguyên tử
     * (hoàn toàn hoặc không gì cả). Nhưng tách 2 câu = 2 transaction, giữa
     * chúng có khoảng trống: request B đọc thấy "chưa có" trong lúc request A
     * chưa kịp commit → cả 2 cùng insert → một cái văng lỗi UNIQUE.
     * ON CONFLICT gộp KIỂM TRA + GHI vào cùng 1 transaction: B chỉ việc đợi
     * A (lock trên unique index) → A xong → B thấy conflict → bỏ qua im lặng.
     * Không còn khoảng trống để chen → không còn race condition.
     */
    public int insertIfAbsent(String event, String email, String messageId,
                            Long tsEvent, String raw) {
        return em.createNativeQuery("""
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

**Giải thích:** `ON CONFLICT DO NOTHING` (vi phạm khóa UNIQUE ở trên thì bỏ qua im lặng) thay cho 2 bước `existsBy...` + `save()`. Mỗi câu SQL đơn lẻ vốn tự nguyên tử, nhưng **2 câu = 2 transaction** — giữa chúng có khoảng trống để request khác chen vào: cả hai cùng thấy "chưa có" → cả hai insert → một cái văng `DataIntegrityViolationException` → trả 500 oan. Gộp kiểm tra + ghi vào **một transaction duy nhất** = khoảng trống biến mất; request đến sau chỉ việc đợi rồi bỏ qua, không còn đường lỗi nào cần xử lý.

### 5.3. Service — `features/webhook/service/BrevoWebhookService.java`

```java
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
            // Payload parse được nhưng thiếu định danh → không thể lọc trùng (dedupe) → bỏ qua,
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

### 5.4. Controller — `features/webhook/controller/BrevoWebhookController.java`

```java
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
 * Endpoint này PUBLIC (permitAll trong SecurityConfig) — bản chất của webhook:
 * bên thứ ba phải gọi VÀO được, nên không thể bắt JWT. Bảo mật = tự xác thực
 * token trong controller, mọi request được coi là không tin cậy cho đến khi
 * qua bước đó (mục 5.3 tài liệu lý thuyết).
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
        //     còn mất event nhanh hơn server crash (mục 5.2 tài liệu lý thuyết).
        //     Log ERROR đầy đủ là dấu vết để xử lý tay.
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

**Giải thích các quyết định trong controller:**

- **Đọc `rawBody` kiểu `String` rồi parse trong service** (thay vì `@RequestBody BrevoWebhookEvent`): một lần đọc body được cả payload gốc (lưu cột `raw`) lẫn DTO — không cần wrapper đọc lại stream.
- **Token so bằng `webhookToken.equals(token)` với token là query param:** khớp cách đăng ký ở bước 5. Nhược điểm đã biết: token xuất hiện trong access log của Nginx/proxy — chấp nhận ở v1 vì log access nằm trong hạ tầng mình kiểm soát; nâng cấp header-auth xem mục 10.
- **`webhookToken.isBlank()` → 401:** quên cấu hình `.env` thì endpoint từ chối tất cả — an toàn hơn mặc định mở cửa.

---

## 6. Bước 3 — Mở cổng bảo mật (sửa `SecurityConfig.java`, +1 dòng)

```java
public static final String[] PUBLIC_PATTERNS = {
        "/api/v1/auth/**",
        "/oauth2/**",
        "/login/oauth2/code/**",
        "/v3/api-docs/**",
        "/swagger-ui/**",
        "/actuator/health",
        "/api/test/outbox/send",
        "/api/v1/webhooks/**"      // ← THÊM: webhook public, tự xác thực bằng token trong controller
};
```

Không cần matcher riêng cho method POST: toàn bộ path `/api/v1/webhooks/**` chỉ có endpoint POST của ta (permitAll GET cùng path không tồn tại ở đây — đọc thêm DOC/PLAN_BE_FIXES.md mục lưu ý permitAll nếu cần).

---

## 7. Bước 4 — Config (sửa `application.yml`, +1 dòng, +1 biến .env)

```yaml
mail:
  http:
    api-url: ${BREVO_API_URL:https://api.brevo.com/v3/smtp/email}
    api-key: ${BREVO_API_KEY:}
    sender-email: ${MAIL_FROM_EMAIL:}
    sender-name: ${MAIL_FROM_NAME:FindJob}
  webhook-token: ${MAIL_WEBHOOK_TOKEN:}     # ← THÊM dòng này (cùng cấp với mail.http)
```

`.env` thêm (sinh giá trị bằng `openssl rand -hex 32`):

```
MAIL_WEBHOOK_TOKEN=<chuoi-bi-mat-64-ky-tu-hex>
```

---

## 8. Bước 5 — Đăng ký webhook với Brevo

**Cách A — Dashboard:** SMTP & API → Webhooks → Create a webhook → dán URL + tick events.

**Cách B — API (curl):**

```bash
curl -X POST https://api.brevo.com/v3/webhooks \
  -H "api-key: $BREVO_API_KEY" \
  -H "Content-Type: application/json" \
  -d '{
    "url": "https://<DOMAIN>/api/v1/webhooks/brevo?token=<MAIL_WEBHOOK_TOKEN>",
    "events": ["delivered", "hardBounce", "deferred"],
    "type": "transactional"
  }'
# Response 201: { "id": <webhook_id> }  — lưu lại id này
```

### Bẫy 1 — Tên event KHÁC NHAU giữa lúc đăng ký và lúc nhận

Đây là chỗ sai nhiều nhất (tài liệu lý thuyết ví dụ đang dùng một tên không đúng với Brevo):

| Đăng ký (camelCase) | Giá trị `event` trong payload nhận về (snake_case) |
|---|---|
| `delivered` | `delivered` |
| `hardBounce` | `hard_bounce` |
| `softBounce` | `soft_bounce` |
| `deferred` | `deferred` |
| `invalid` | `invalid_email` |
| `blocked` | `blocked` |
| `sent` | `request` |

Hệ quả: khi viết switch xử lý `event` (sau này), case phải dùng **snake_case** — giá trị payload.

### Bẫy 2 — Đừng bật `batched`

Body đăng ký có param `batched` (mặc định `false`). Bật lên = Brevo gộp nhiều event thành **một** payload dạng mảng → DTO `BrevoWebhookEvent` parse vỡ. V1 giữ mặc định `false`.

### Yêu cầu mạng

URL đăng ký phải là public HTTPS mà server Brevo gọi tới được. `localhost` không bao giờ được gọi — test local làm bằng curl (bước 6), đăng ký thật chỉ sau khi deploy domain thật (repo đã có Nginx/Cloudflare + `forward-headers-strategy: framework`).

---

## 9. Bước 6 — Test

### 9.1. Test curl local (TRƯỚC khi đăng ký thật)

```bash
# T1 — Token đúng, payload hợp lệ (giống schema "Delivered" của Brevo)
curl -i -X POST "http://localhost:8080/api/v1/webhooks/brevo?token=<TOKEN>" \
  -H "Content-Type: application/json" \
  -d '{"event":"delivered","email":"customer@example.com","id":5,"date":"2026-09-17 10:00:00","ts":1789473699,"message-id":"20260915.709@relay.mailservice.com","ts_event":1789473699}'
# Kỳ vọng: HTTP 200; SELECT ra 1 row

# T2 — Gửi LẠI y nguyên (giả lập Brevo tự gửi lại — retry)
# Kỳ vọng: HTTP 200, log "Trùng lặp — bỏ qua", VẪN 1 row

# T3 — Token sai
curl -i -X POST "http://localhost:8080/api/v1/webhooks/brevo?token=sai" -H "Content-Type: application/json" -d '{...}'
# Kỳ vọng: HTTP 401, 0 row mới

# T4 — Body rác
curl -i -X POST "http://localhost:8080/api/v1/webhooks/brevo?token=<TOKEN>" -H "Content-Type: application/json" -d 'not-json'
# Kỳ vọng: HTTP 400, 0 row mới

# T5 — Event KHÁC cùng message-id (1 email có 2 event)
curl -i -X POST "http://localhost:8080/api/v1/webhooks/brevo?token=<TOKEN>" \
  -H "Content-Type: application/json" \
  -d '{"event":"hard_bounce","email":"customer@example.com","message-id":"20260915.709@relay.mailservice.com","ts_event":1789473800}'
# Kỳ vọng: HTTP 200, +1 row (chặn trùng theo CẶP, không phải message_id một mình)
```

Câu SQL kiểm tra:

```sql
SELECT id, event, email, message_id, to_timestamp(ts_event) AS at, created_at
FROM email_webhook_event
ORDER BY id DESC;
```

### 9.2. Checklist trước khi đăng ký thật

- [ ] `mvn clean verify` pass (compile + test cũ không vỡ)
- [ ] Flyway đã chạy V17 (`SELECT * FROM flyway_schema_history WHERE version='17'`)
- [ ] T1–T5 cho kết quả đúng ở local
- [ ] `.env` production có `MAIL_WEBHOOK_TOKEN` khác token dev
- [ ] Domain production resolve được từ internet (Brevo gọi vào được)

---

## 10. Rủi ro đã biết và đánh đổi v1 (nói thẳng)

1. **DB chết đúng lúc event đến = mất event.** Trả 200+log hay 500 đều vậy: Brevo chỉ retry khi *không có response* (server chết/mạng đứt), còn 5xx là hủy vĩnh viễn — không có status nào bảo được Brevo "đợi DB tôi 5 phút". Đây là giới hạn của đường push thuần. Đường vá duy nhất là job pull — chủ động gọi API của Brevo lấy dữ liệu về để đối soát (mục 6 tài liệu lý thuyết) — chỉ làm khi event trở thành dữ liệu nghiệp vụ quan trọng.
2. **Token trong query string** nằm trong access log của Nginx/Cloudflare. Chấp nhận v1 vì log thuộc hạ tầng mình kiểm soát. Nâng cấp: đăng ký với object `auth` (basic auth — Brevo sẽ gửi header `Authorization`, controller verify) — hành vi gửi lại về phía Brevo chưa được kiểm chứng end-to-end, phải test thật rồi mới đổi.
3. **Không map được event về row outbox cụ thể** ("mail welcome cho user X đã bounce") — vì `HttpMailSender` hiện không lưu `message-id` mà Brevo trả về lúc gửi. Khi có nghiệp vụ cần: đọc `messageId` từ response của `POST /v3/smtp/email`, lưu vào `outbox` (thêm cột), rồi join với `email_webhook_event.message_id`.
4. **V1 không có nghiệp vụ tiêu thụ event** — chỉ lưu trữ. Điều này cố ý: xem trước, xây sau khi biết cần gì, tránh invent use case.

## 11. Cố tình KHÔNG làm ở v1 (YAGNI — *You Aren't Gonna Need It*: thứ chưa có người cần thì chưa xây) — và điều kiện thêm vào

| Không làm | Khi nào mới cần |
|---|---|
| Map event → row outbox | Khi muốn báo UI/nghiệp vụ "email đã bounce" theo đúng user |
| Job pull đối soát (mục 6) | Khi mất event có hậu quả nghiệp vụ thật |
| HMAC signature (chữ ký: provider băm payload bằng khóa bí mật gắn vào header để chứng minh request thật sự do nó gửi — cách Stripe làm) | Brevo không ký payload như Stripe — không làm được; thay bằng header-auth (mục 10.2) |
| JPA entity + query phức tạp | Khi cần đọc/aggregate bảng này bằng JPQL |
| Đăng ký thêm event (opened, click, ...) | Mỗi event là một luồng request — chỉ đăng ký khi có người tiêu thụ |

---

## 12. Phụ lục — nguồn kiểm chứng

| Khẳng định | Nguồn |
|---|---|
| API đăng ký: `POST /v3/webhooks`, body `{url, events, type, token, auth, batched, headers}`, response `201 {id}`, event names camelCase | developers.brevo.com/reference/create-webhook (fetch 2026-09-17) |
| Schema payload nhận về: `event` snake_case, `message-id`, `ts_event` (epoch giây GMT), ~15 field khác | developers.brevo.com/docs/transactional-webhooks (fetch 2026-09-17) |
| Retry: không response → pause 10 phút + 4 lần retry (10m/1h/2h/8h); `5xx` bất kỳ → hủy vĩnh viễn; `429` → retry | developers.brevo.com/docs/retry-mechanism (đối chiếu trong learn/80. Webhook.md mục 5.2) |
| Bảng `outbox`, workers, idempotencyKey hiện có | `V16__create_outbox_table.sql`, `OutboxService.java:36`, `HttpMailSender.java:54-56` |
| `PUBLIC_PATTERNS` permitAll | `SecurityConfig.java:33-41` |
| Event names đăng ký ≠ giá trị payload | Hai trang Brevo trên (so sánh trực tiếp) |
| Brevo có thực gửi header `Authorization` khi đăng ký `auth` object | CHƯA XÁC MINH — test bằng log header khi Brevo gọi thật trước khi dùng |
| Nút "gửi test event" trên dashboard Brevo | CHƯA XÁC MINH — chưa fetch trang docs đó; không phụ thuộc vào nó trong plan |
