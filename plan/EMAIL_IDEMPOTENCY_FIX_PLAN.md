---
title: Email Idempotency Fix Plan
date: 2026-09-13
tags:
  - outbox
  - email
  - idempotency
  - brevo
status: approved-chua-trien-khai
aliases:
  - Fix email gửi 2 lần
---

# EMAIL_IDEMPOTENCY_FIX_PLAN

> [!bug] Vấn đề 1
> At-least-once do thiết kế, **không có dedup lúc gửi** — `EventStreamConsumer.processRecord` gọi handler trước, rồi mới `markSent()`. Nếu app crash sau khi Brevo đã nhận mail nhưng trước khi `markSent` commit → row quay về `PENDING`, bị đẩy lại vào stream → **email gửi lần 2**.

## 1. Nguyên nhân gốc

Chống trùng hiện tại dựa hoàn toàn vào trạng thái DB (`claimProcessing` chỉ thắng từ `PENDING/QUEUED`, `markSent` chốt `SENT`) — chỉ bảo vệ được **trước khi** gửi. Có **2 cửa sổ gửi trùng** mà DB không nhìn thấy:

| # | Cửa sổ | Diễn biến |
|---|--------|-----------|
| 1 | Crash sau khi Brevo nhận mail, trước khi `markSent` commit | Row kẹt `PROCESSING`/quay về `PENDING` → bị đẩy lại stream → handler chạy lại → mail gửi lần 2 |
| 2 | Retry nội bộ trong `HttpMailSender` khi timeout/5xx | Timeout ≠ không gửi được — Brevo có thể đã nhận attempt 1, attempt retry gửi thêm 1 lần nữa |

> [!important]
> Trạng thái DB không thấy được 2 trường hợp này — **chỉ Brevo mới biết mail đã gửi chưa**. Fix phải đặt tại biên giới Brevo.

Liên quan: [[EMAIL_REDIS_STREAM_OUTBOX_PLAN]] (mục 6 — failure mode), [[EMAIL_PERFORMANCE_OPTIMIZATION_PLAN]] (mục 4b — "Đánh đổi phải ký trước", nhánh `CHƯA XÁC MINH` về Idempotency-Key → mục 2 dưới đây đã xác minh xong).

## 2. Nghiên cứu — đã verify với nguồn chính thức (developers.brevo.com, 2026-09-13)

- `POST /v3/smtp/email` chấp nhận `"Idempotency-Key": "<uuid>"` trong map `headers` của **request body** (không phải HTTP header).
- TTL = **30 phút**; gửi lại cùng key trong TTL → API trả lỗi `duplicate_parameter` và **không xử lý request** → không gửi mail.
- Hoạt động cả với gửi đơn lẻ (ví dụ trong docs là request 1 người nhận).
- Nguồn:
  - https://developers.brevo.com/docs/heterogenous-versions-batch-emails
  - https://developers.brevo.com/reference/send-transac-email

## 3. Thay đổi (5 file, diff nhỏ — không đổi schema, không thêm dependency)

> [!tip] Thứ tự gõ code: 1 → 2 → 3 → 4 → 5, xong chạy `mvnw compile`. Caller ngoài outbox (`AuthServiceImplement`, `ApplicationService`) KHÔNG phải sửa gì.

### 3.1. `OutboxService.savePending` — sinh key lúc INSERT

Thêm import `java.util.UUID` ở đầu file. Signature **giữ nguyên** — chỉ đổi thân method:

```java
public Outbox savePending(String eventType, String aggregateType,
                          Long aggregateId, Map<String, Object> payload) {
    try {
        // Map.of(...) từ caller là immutable → copy sang map mới rồi mới put,
        // không thì ném UnsupportedOperationException ngay runtime
        var fullPayload = new java.util.HashMap<>(payload);
        fullPayload.put("idempotencyKey", UUID.randomUUID().toString());

        return outboxRepository.save(Outbox.builder()
                .eventType(eventType)
                .aggregateType(aggregateType)
                .aggregateId(aggregateId)
                .payload(objectMapper.writeValueAsString(fullPayload))  // ← fullPayload thay payload
                .status(OutboxStatus.PENDING)
                .retryCount(0)
                .maxRetries(5)
                .build());
    } catch (JsonProcessingException e) {
        throw new IllegalStateException("Serial payload failed: " + eventType, e);
    }
}
```

Key nằm trong JSONB payload → **ổn định qua mọi lần redelivery/retry** của cùng event. Key phải sinh 1 lần lúc insert, không phải lúc gửi.

### 3.2. `MailSender` (interface) — thêm overload

```java
void sendHtmlEmail(String to, String subject, String htmlContent);                          // giữ nguyên

void sendHtmlEmail(String to, String subject, String htmlContent, String idempotencyKey);   // thêm
```

### 3.3. `HttpMailSender` — thêm header + bẫy `duplicate_parameter`

```java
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

            long wait = e.getResponseHeaders().getFirst("x-sib-ratelimit-reset") != null
                    ? Long.parseLong(e.getResponseHeaders().getFirst("x-sib-ratelimit-reset")) * 1000L
                    : backoff;
            log.warn("Brevo HTTP {} — retry {}/{} sau {}ms, to={}", status, attempts,
                    props.getMaxRetries(), wait, to);
            sleep(wait);
            backoff *= 2;
        }
    }
}
```

Bonus: các lần retry 429/5xx trong vòng `while` tự dùng lại `body` → cùng key → Brevo tự dedup giúp (tắt cửa sổ trùng số 2).

### 3.4. `EmailService` — 5 method nhận thêm key

```java
public void sendHtmlEmail(String to, String subject, String htmlContent) {
    mailSender.sendHtmlEmail(to, subject, htmlContent);
}

public void sendHtmlEmail(String to, String subject, String htmlContent, String idempotencyKey) {
    mailSender.sendHtmlEmail(to, subject, htmlContent, idempotencyKey);
}

public void sendOtpEmail(String to, String username, String otp, String idempotencyKey) {
    // ... render template "email/otp" GIỮ NGUYÊN ...
    sendHtmlEmail(to, "Your OTP Code", content, idempotencyKey);
}

public void sendWelcomeEmail(String to, String username, String idempotencyKey) {
    // ... render template "email/welcome" GIỮ NGUYÊN ...
    sendHtmlEmail(to, "Welcome to Boilerplate!", content, idempotencyKey);
}

public void sendApplicationAcceptedEmail(String to, String fullName,
                                         String jobTitle, String companyName, String idempotencyKey) {
    // ... render template "email/application-accepted" GIỮ NGUYÊN ...
    sendHtmlEmail(to, "Hồ sơ của bạn đã được duyệt - " + companyName, content, idempotencyKey);
}

public void sendApplicationRejectedEmail(String to, String fullName, String jobTitle,
                                         String companyName, String rejectedReason, String idempotencyKey) {
    // ... render template "email/application-rejected" GIỮ NGUYÊN ...
    sendHtmlEmail(to, "Hồ sơ của bạn bị từ chối - " + companyName, content, idempotencyKey);
}
```

Overload cũ không-key giữ nguyên → `AuthServiceImplement` và các caller trực tiếp không đổi.

### 3.5. `EmailHandler` — đọc key từ payload, truyền vào

```java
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
```

> [!abstract] Quyết định thiết kế: key nằm trong JSONB `payload`, KHÔNG làm cột riêng
> - Key là **write-only** với DB: không gì SELECT/JOIN/index nó — consumer đọc nguyên khối payload, Brevo nhận qua HTTP. Cột riêng = migration V17 + field entity... đổi lấy 0 câu query (YAGNI).
> - Payload vốn đi hết dòng đời event (INSERT → XADD → handler parse): key ở JSONB tự đi theo, **0 plumbing**. Key ở cột riêng thì phải thêm field thứ 2 vào message Redis → 2 kênh phải giữ đồng bộ.
> - `EmailHandler` đã parse JSON tree sẵn → lấy thêm 1 field rẻ hơn truyền tham số mới xuyên suốt `EmailService → MailSender → HttpMailSender`.
> - Vẫn query được khi debug: `SELECT * FROM outbox WHERE payload->>'idempotencyKey' = '...'` (JSONB, không index — trần chấp nhận được).
> - **Khi nào thêm cột:** chỉ khi cần DB-side dedup vượt TTL 30 phút (upgrade path bên dưới) — lúc đó key trở thành dữ liệu được so sánh, mới đủ tư cách làm cột.

> [!warning] Bẫy `duplicate_parameter`
> Nếu coi lỗi này là thất bại → replay sẽ đánh dấu mail *đã-gửi-thành-công* là `FAILED`, tạo bug ngược. Bắt buộc xử lý như success.

## 4. Ý nghĩa và giới hạn

- **Tương thích ngược:** event cũ không có key → `null` → không thêm header → hành vi như hiện tại, không cần migration.
- **Bonus:** retry nội bộ 429/5xx trong `HttpMailSender` dùng chung key → Brevo tự dedup, tắt luôn cửa sổ trùng số 2.
- **Trần giới hạn:** đường backoff DB tệ nhất ≈ 17,5 phút (30s → 1p → 2p → 4p, cap 10 phút) < TTL 30 phút → cửa sổ đã đóng. Retry vượt TTL vẫn có thể trùng (rất hiếm).

> [!note]- ponytail: ceiling + upgrade path
> Retry vượt TTL 30 phút (ví dụ app chết >30 phút rồi sống lại) vẫn có thể gửi trùng. Upgrade path nếu cần: lưu sent-id vào DB để tự check trước khi gửi.

## 5. Kiểm chứng

- [x] `mvnw compile` pass
- [ ] ~~1 unit test nhỏ~~ — bỏ theo quyết định 2026-09-13, test tay thay thế
- [ ] Thủ công: gửi qua `OutboxTestController`, kill app giữa lúc Brevo-accept và `markSent`, xác nhận không có mail lần 2

## 6. Trạng thái

| Bước | Việc | Trạng thái |
|---|---|---|
| 1 | Verify Brevo Idempotency-Key docs | ✅ xong (2026-09-13) |
| 2 | Implement 5 file (+ overload cũ cho caller trực tiếp) | ✅ xong (2026-09-13, `mvnw compile` pass) |
| 3 | Unit test | ⏭ bỏ qua — test tay thay thế |
| 4 | Kiểm chứng thủ công | ⏳ chờ |
