---
title: Danh sách việc cần sửa — outbox (gửi ra) + webhook Brevo (nhận về)
date: 2026-09-19
tags:
  - email
  - outbox
  - webhook
  - brevo
  - fix-list
status: danh sách vấn đề + nguyên nhân + hướng sửa, xếp theo công sức tăng dần · chưa sửa gì
---

# Việc cần sửa — outbox + webhook

Phạm vi: `src/main/java/com/example/boilerplate/common/outbox/**` và
`src/main/java/com/example/boilerplate/features/webhook/**` (+ hai chỗ liên đới:
`infrastructure/mail/HttpMailSender.java`, `application.yml`).

Cách xếp: **dễ sửa trước** (Tier A → C), nhưng mỗi mục đều ghi rõ mức độ nguy hiểm.
Ba tier này là *công sức*, không phải *tầm quan trọng*: có mục Tier A nguy hiểm hơn
cả Tier C.

Bằng chứng ghi dạng `file:dòng`. Số dòng lấy đúng tại commit đang đọc (2026-09-19).
Không có dòng nào thì mục đó ghi rõ là **SUY LUẬN**.

## Bảng tổng

| ID | Vấn đề | Mức độ | Công sức | Vùng |
|----|--------|--------|----------|------|
| A1 | Exception trong `pollLoop` giết worker vĩnh viễn | Cao | ~5 dòng | consumer | ✅ **ĐÃ SỬA** |
| A2 | Entry rác (thiếu `outboxId`) → NFE giết worker + phá luôn reclaimer | Cao | ~15 dòng | consumer, reclaimer, config | ✅ ĐÃ SỬA (chỉ root fix; defense bị xóa theo yêu cầu — xem trạng thái ở mục A2) |
| A3 | `markQueued` lỗi DB bị tính là **lỗi đẩy** → `retry_count` sai, có thể `FAILED` dù XADD thành công → **mail có thể không bao giờ được gửi** | Cao | ~10 dòng | scheduler | ✅ **ĐÃ SỬA** |
| A4 | Webhook ghi DB lỗi vẫn trả 200 → mất event, trong khi 429 sẽ được Brevo retry | Cao | ~10 dòng | webhook | ✅ **ĐÃ SỬA** |
| A5 | `batch-parallelism=32` > `DB_POOL_SIZE=21` — vi phạm chính ràng buộc ghi trong yml | Vừa | 1 dòng config | config | ✅ **ĐÃ SỬA** |
| A6 | `push()` trả `false` không log, không đếm lỗi | Thấp | 1 dòng | scheduler | ✅ **ĐÃ SỬA** (scheduler + listener) |
| A7 | `templateName` lạ rơi vào `default` → gửi mail rỗng rồi `SENT` | Vừa | ~5 dòng | handler | ✅ **ĐÃ SỬA** |
| A8 | Tài liệu `EMAIL_SYSTEM_PLAN.md:979` (dòng 3.5) khẳng định sai rằng tầng SQL đã chống trùng | Cao (dẫn người sau xoá guard) | 1 dòng doc | doc |
| B1 | Hai đường đẩy nhưng **không có cơ chế chiếm quyền ở tầng SQL** (đúng như mục 3.5) | Vừa (không mất mail, chỉ sinh entry trùng) | nửa ngày + migration | scheduler, listener, repository |
| B2 | Dùng chung `updated_at` cho hai ngữ nghĩa (lease vs message mất) → crash giữa chừng mất 15 phút | Vừa | nửa ngày + migration | repository | ⏸ **ĐÌNH CHỈ** — chỉ kích hoạt khi làm B1 (xem trạng thái ở mục B2) |
| B3 | Reclaimer chỉ lấy 50 PEL cũ nhất, không lọc idle ở Redis | Thấp–Vừa | ~20 dòng | reclaimer | ⏸ **KỆ** (2026-09-20) — traffic hiện tại thấp; chỉ fix khi PEL thường xuyên > 50 hoặc tăng workers × consumer-batch-size vượt ~40 |
| C1 | Webhook là **ghi rồi để đó**: không ai đọc `email_webhook_event` → hard_bounce không chặn gửi lại | Cao (theo thời gian) | 1–2 ngày | webhook + handler |
| C2 | Không lưu `message-id` Brevo → không nối được row outbox với event webhook | Vừa | 1 ngày | mail + migration |
| C3 | Row `FAILED` và DLQ không có bước tiếp theo (không requeue, không cảnh báo) | Vừa | nửa ngày | vận hành |
| C4 | `outbox` / `email_webhook_event` không có retention | Thấp | nửa ngày | DB | ✅ **ĐÃ SỬA** |
| C5 | Không có test nào cho outbox (Testcontainers đã có trong `pom.xml`) | Vừa | 1 ngày | test |
| C6 | Token webhook nằm trong query string | Thấp | ~1 giờ (nginx) | vận hành |

---

# Tier A — sửa ngay (mỗi mục ≤ 1 hàm)

## A1. Exception trong `pollLoop` giết worker vĩnh viễn

**Bằng chứng.** `EventStreamConsumer.java:84` mở `while (running)`, gọi
`stringRedisTemplate.opsForStream().read(...)` ở `:87`, `claimProcessingBatch` ở `:125`,
`acknowledge(toAck)` ở `:194` — **không có `try` nào bao ba lời gọi này**. `try` duy nhất
trong hàm chỉ bọc `vtExecutor.invokeAll(...)` (bắt `InterruptedException` / `ExecutionException`).

Hệ quả kèm theo: `OutboxStreamConfig.java:154` ghi trong comment rằng
*"pollLoop đã tự try-catch bên trong — tới đây là bất khả kháng"* trong khi `catch (Throwable t)`
của `OutboxWorkerManager.start()` **chỉ log**. Comment này sai so với code.

**Nguyên nhân.** Vòng lặp được viết với giả định "chỉ thao tác với dữ liệu đã đọc được",
nhưng ba lời gọi I/O (`XREADGROUP`, `UPDATE ... RETURNING` của `claimProcessingBatch`,
`XACK`) đều có thể ném `RedisConnectionFailureException` / `CannotGetJdbcConnectionException`.

**Hệ quả.** Worker chết; `OutboxWorkerManager` chỉ chạy `executor.execute(...)` **một lần** lúc
`start()`, không nộp lại task → **không có worker nào được bù**. Một lần Redis chớp 1 giây là
mất vĩnh viễn 1/8 năng lực gửi, sau 8 lần là hệ thống email đứng hoàn toàn cho tới khi restart.
Đây là mục trong bảng chỉ mục của bản plan cũ (P11, `EMAIL_SYSTEM_PLAN.before-rewrite.md:3380`)
được ghi là "**Không có** (chỉ log)".

**Hướng sửa.** Bọc thân `while` trong `try { ... } catch (Exception e) { log.error(...); sleep ngắn }`.
Ngủ ngắn (1–2 giây, hoặc dùng `pollTimeoutMs`) để Redis chết không tạo vòng lặp log nóng.
Đặt `sleep` trong `try/catch (InterruptedException)` giữ cờ interrupt như `HttpMailSender.sleep()`.

**Kiểm chứng.** Chạy app, `docker stop` Redis 30 giây rồi `start` lại: log phải có
`[OUTBOX] worker ... read/claim lỗi` và sau khi Redis sống lại, mail vẫn gửi được **không cần restart**.

**Trạng thái: ✅ ĐÃ SỬA (2026-09-19).**

- `EventStreamConsumer.pollLoop` — bọc toàn bộ thân `while` trong `try`, thêm
  `catch (Exception e)` → `log.error` + `Thread.sleep(retryDelayMs)`; trong nhánh sleep có
  `catch (InterruptedException)` → khôi phục cờ interrupt rồi `break` (shutdown path, không chờ hết backoff).
- `retryDelayMs = max(1000, pollTimeoutMs)` — dùng lại key config có sẵn, không thêm key mới.
  Backoff cố định (`ponytail:` có ghi chú đổi sang exponential nếu log flood khi dependency down dài).
- Comment ở `OutboxStreamConfig` (`catch (Throwable t)` của worker) đã sửa lại cho đúng sự thật:
  giờ nó là lưới an toàn cuối, không phải bình thường.
- Test hồi quy: `EventStreamConsumerTest.pollLoop_vanPollTiepSauKhiRedisNemLoi` — lượt `read` đầu
  ném `RedisConnectionFailureException`, assert `read` được gọi ≥ 2 lần. Đây là test **đầu tiên**
  chạm `common/outbox/**` (trước đó repo chỉ có `BoilerplateApplicationTests`).
- Lệnh chạy: `JAVA_HOME=<jdk-21> ./mvnw -o -Dtest=EventStreamConsumerTest test` → BUILD SUCCESS, 1/1 pass.

## A2. Entry rác giết worker và phá luôn reclaimer

**Bằng chứng.** `OutboxStreamConfig.java:87-112`: khi stream chưa tồn tại, code `XADD` một entry
dummy `Map.of("_", "_")` (`:91`) rồi `XDEL` nó (`:112`). Hai lệnh này không nằm trong transaction —
app chết ở giữa là entry dummy nằm lại trong stream (đúng P13 của plan cũ).
Consumer đọc entry đó → `Long.parseLong(r.getValue().get("outboxId"))` (`EventStreamConsumer.java:125`)
với giá trị `null` → `NumberFormatException` → chết worker theo A1.
Reclaimer cũng gặp đúng entry đó ở `PendingReclaimer.java:137` → ném ra ngoài `reclaim()`
→ lượt reclaim của instance hỏng; entry vẫn nằm trong PEL → lặp lại mỗi 30 giây, vĩnh viễn.

**Nguyên nhân.** Không có bước validate record trước khi ép kiểu. `outboxId` được coi là
"luôn có", nhưng stream chứa cả entry do chính app sinh ra mà không qua schema.

**Hệ quả.** Một entry rác làm giảm năng lực consume và làm reclaimer của instance đó vô dụng
cho tới khi có người `XDEL` tay. Đây là lỗi "tự gây, tự chết", không phải dữ liệu bẩn từ ngoài.

**Hướng sửa.** Một hàm nhỏ `parseOutboxId(record)` trả `OptionalLong`/`null`; ở cả hai chỗ
(`EventStreamConsumer`, `PendingReclaimer`): thiếu/không parse được → `XADD` sang DLQ để điều tra
+ `XACK` để dọn PEL (nhất quán với cách xử lý `deliveryCount >= maxRetries` hiện có).
Sửa gốc kèm theo: đặt dummy có field `outboxId` hợp lệ (ví dụ `"0"`) — row 0 không tồn tại nên
`claimProcessingBatch` trả 0 → nhánh "không claim được" ACK luôn, an toàn.

**Kiểm chứng.** `XADD findjob:event-queue * foo bar` bằng redis-cli, chờ 1 vòng poll: log phải báo
DLQ + ACK, và `XINFO CONSUMERS` vẫn đủ 8 worker sống.

**Trạng thái: ✅ ĐÃ SỬA (2026-09-19) — sửa gốc bằng cách XÓA nhánh dummy, không vá dummy.**

Root cause là dummy entry, nên giải pháp lười nhất (ponytail) là **bỏ hẳn việc sinh nó**:

- **Root fix — `OutboxStreamConfig.onAppReady`:** xóa toàn bộ nhánh `XINFO STREAM` → `XADD dummy
  {_: _}` → `XGROUP` → `XDEL dummy`. Lý do được phép xóa: Spring Data Redis luôn gửi
  `MKSTREAM` khi tạo group — xác minh trên chính dependency của project (jar
  `spring-data-redis-3.5.13.jar` trong `~/.m2`): `LettuceStreamCommands.xGroupCreate(byte[], String,
  ReadOffset)` gọi `xGroupCreate(..., false→mkstream)` qua
  `XGroupCreateArgs.Builder.mkstream(true)`. Nghĩa là `XGROUP CREATE ... MKSTREAM` tự tạo stream
  rỗng khi key chưa tồn tại → không bao giờ cần entry giả. (Phương án vá trong bản plan cũ —
  dummy có field `outboxId="0"` — không cần nữa vì không còn dummy nào.)
- **Defense — KHÔNG làm (quyết định của chủ repo, 2026-09-19):** tầng phòng thủ `parseOutboxId` +
  `quarantine` (DLQ + XACK cho entry rác) đã được viết và test đầy đủ nhưng bị XÓA — workflow dev
  xóa stream mỗi lần chạy nên không có dữ liệu cũ, và stream được giữ sạch ngay từ nguồn (không còn
  nhánh dummy). Đánh đổi đã chấp nhận: nếu có entry thiếu `outboxId` (chỉ có thể do thao tác tay
  qua redis-cli), NFE sẽ hỏng 1 lượt poll/reclaim — pollLoop tự retry nhờ error boundary của A1,
  entry đó nằm lại PEL chờ reclaim và sẽ lặp lại cho tới khi bị XDEL tay. Log A1 sẽ hiện lên để
  nhận biết. Nếu sau này cần tái lập phòng thủ: phiên bản đã viết có trong lịch sử của plan này.
- **Test hồi quy** (`EventStreamConsumerTest`, 1 test, BUILD SUCCESS):
  1. `pollLoop_vanPollTiepSauKhiRedisNemLoi` — A1; hai test A2 đã xóa theo quyết định trên.
- Lệnh chạy: `JAVA_HOME=<jdk-21> ./mvnw -o -Dtest=EventStreamConsumerTest test` → 1/1 pass.

**Lưu ý dữ liệu cũ:** entry dummy `{_: _}` sót từ trước (nếu có) không còn đường tự dọn —
xóa stream thủ công khi app đang tắt là đủ cho workflow hiện tại.

## A3. `markQueued` lỗi DB bị tính là lỗi đẩy (mục 3.4 / P10)

**Bằng chứng.** `OutboxPollingScheduler.java:61-71`: một khối `try` duy nhất bọc cả
`eventStreamProducer.push(outbox)` và `outboxService.markQueued(outbox.getId())` (`:64`),
`catch` gọi `registerPushFailure` (`:70`). `registerPushFailure` cộng `retry_count`,
ghi `last_error`, hẹn `next_retry_at` xa dần và đặt `FAILED` khi đủ `max_retries`
(`OutboxRepository.registerPushFailure`). Dòng 3.4 của `EMAIL_SYSTEM_PLAN.md:978` mô tả đúng
hành vi này nhưng kết luận sai (chỉ nói "sinh message trùng").

**Nguyên nhân.** `push` (I/O Redis) và `markQueued` (I/O DB) là hai nguồn lỗi khác nhau nhưng
bị gộp vào một `catch` vì cùng nằm trong vòng lặp. Listener thì **đã tách đúng**
(`OutboxEventListener.onSaved`: `catch` chỉ log, `markQueuedWithRetry` có `try` riêng) —
nên đây là chỗ lệch giữa hai đường chứ không phải chủ ý thiết kế.

**Hệ quả.** Khi DB/pool chập chờn (Redis vẫn tốt): `retry_count` tăng dù message **đã** vào stream.
Đủ 5 lượt → row `FAILED`, và `claimProcessingBatch` chỉ nhận `status IN ('PENDING','QUEUED')`
(`OutboxService.claimProcessingBatch`) → các message trùng trong stream **không được claim**,
bị ACK ở nhánh `!claimed.contains(outboxId)` → **không ai gửi mail đó nữa**. Tức là: một lỗi
phân loại ở tầng đẩy có thể biến thành *mail không bao giờ được gửi*, chứ không chỉ thành mail trùng.
(A1 làm việc này nặng thêm: cùng cửa sổ lỗi DB đó, worker consume cũng chết.)

**Hướng sửa.** Tách hai `try`:

- `push` lỗi → giữ nguyên `registerPushFailure` (đúng ngữ nghĩa "chưa vào stream").
- `markQueued` lỗi → **không** đụng `retry_count`; log `WARN`; row để `PENDING` với
  `next_retry_at = NULL` để lượt poll kế đẩy lại (entry trùng được consumer hấp thụ).

Muốn chặt hơn: `markQueued` thất bại thì gọi `requeueStaleQueued` không cần thiết; nếu B1 đã làm
thì row đang ở trạng thái `claimed` nên nhánh này phải revert `QUEUED → PENDING` (xem B1).

**Kiểm chứng.** Unit test (không cần DB thật nếu dùng mock): `markQueued` ném exception →
`registerPushFailure` **không** được gọi; `push` ném exception → **có** được gọi.

**Trạng thái: ✅ ĐÃ SỬA (2026-09-19).**

`OutboxPollingScheduler.pollOutbox()`: thân vòng lặp tách thành 2 tầng try —

- **try ngoài** chỉ còn bọc `push()`: ném → `registerPushFailure` (đếm `retry_count`, backoff,
  `FAILED` khi đủ lượt) như thiết kế — chỉ lỗi REDIS mới đáng để đếm.
- **try trong** bọc `markQueued()`: lỗi → chỉ `log.warn("markQueued FAILED ... (push OK, mail đã
  trong stream)")`, không đụng `retry_count`. Row còn PENDING nên chu kỳ sau (10s) push +
  markQueued lại; giá phải trả tối đa 1 bản sao thừa trong stream — consumer đã có guard
  `dispatched` + `claimProcessingBatch` + `Idempotency-Key` nên không gửi 2 lần.
- `log.info("→ QUEUED")` chuyển vào trong try của `markQueued` — bản cũ log QUEUED kể cả khi
  markQueued chưa thành công (log nói dối trong đúng lúc đáng ngờ nhất).
- Listener (`OutboxEventListener.onSaved`) không đổi — nó đã tách đúng từ trước; giờ scheduler
  khớp hành vi với listener (mục tiêu của A3: hai đường cùng một semantics).
- Kiểm chứng: `mvnw -o -DskipTests compile` exit 0; `-Dtest=EventStreamConsumerTest` 1/1 pass.

## A4. Webhook ghi DB lỗi vẫn trả 200 → mất event

**Bằng chứng.** `BrevoWebhookController.java:63`: `try { service.storeEvent(...) } catch (Exception e) { log.error(...) }`
rồi `return ResponseEntity.ok()` ở cuối method. Comment tại chỗ lý giải: "policy Brevo = 5xx là huỷ event vĩnh viễn
không retry — trả 5xx còn mất event nhanh hơn server crash".

**Nguồn kiểm chứng (Brevo, tài liệu chính thức).** <https://developers.brevo.com/docs/retry-mechanism>:
*"`4xx` response codes, except for `429`, and any `5xx` response code stop all retry attempts and
discard the webhook"*; còn lại có **4 lần retry** sau 10 phút / 1 giờ / 2 giờ / 8 giờ.
Tài liệu Brevo **không** nói 200 bị coi là lỗi (200 = đã xử lý xong, không retry).

**Nguyên nhân.** Đọc đúng một nửa quy tắc: "5xx bị huỷ" là đúng, nhưng kết luận rằng lựa chọn chỉ
có 200 hoặc 5xx là **thiếu `429`** — mã duy nhất trong nhóm 4xx **không** bị huỷ và **được retry**.

**Hệ quả.** Với lỗi DB thoáng qua (pool cạn 1 giây, failover, restart), hệ thống **mất event vĩnh viễn**
trong khi Brevo sẵn sàng gửi lại tới 4 lần trong ~11 giờ. Lỗi này im lặng: chỉ có một dòng `ERROR`
trong log, không có bảng nào thiếu row để đối chiếu.

**Hướng sửa.** Đổi nhánh `catch`: lỗi khi ghi DB → `ResponseEntity.status(429)` (kèm
`Retry-After` nếu muốn). Giữ nguyên: 401 token sai, 400 body không parse được, 200 cho event trùng
(`inserted == 0`) hoặc payload thiếu `message-id` (event rác, không cho retry).
Điều kiện đủ: 429 chỉ dùng cho lỗi **có khả năng tự khỏi**; lỗi logic (schema sai) vẫn nên 200/400.

**Kiểm chứng.** Tắt Postgres (hoặc chặn pool), `curl -X POST '.../brevo?token=...'` → phải thấy **429**,
không phải 200. Bật lại DB rồi để Brevo gửi lại (hoặc tự curl lại) → row xuất hiện.

**Trạng thái: ✅ ĐÃ SỬA (2026-09-19).** Nhánh `catch` của `storeEvent` giờ trả
`ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)` sau khi `log.error`; comment tại bước (3)
được viết lại theo đúng policy trích từ docs (file nguồn: `plan/RESEARCH_BREVO_WEBHOOK_RETRY.md`,
fetch docs.brevo.com/docs/retry-mechanism + transactional-webhooks ngày 2026-09-19). Các nhánh
401/400/200 giữ nguyên đúng như hướng sửa đề xuất — `parse` lỗi vẫn 400 để Brevo không retry
payload rác 4 lần. Compile exit 0; `EventStreamConsumerTest` 1/1 pass (regression suite hiện có).
Schema docs xác nhận `message-id` + `tags` có trong mọi event → mở đường cho mục C2.

## A5. `batch-parallelism` vượt `DB_POOL_SIZE`

**Bằng chứng.** `application.yml:161`: `batch-parallelism: ${OUTBOX_BATCH_PARALLELISM:32}`;
`application.yml:33`: `maximum-pool-size: ${DB_POOL_SIZE:21}`. Comment cạnh field đó (`:162-164`) ghi ràng buộc
*"phải nhỏ hơn DB pool size"*, và `EMAIL_SYSTEM_PLAN.before-rewrite.md:3486,3587` ghi lại đúng ràng buộc đó
(`DB_POOL_SIZE > batch-parallelism`). Giá trị đo thật trong plan là **16** (15,3 mail/s).

**Nguyên nhân.** Giá trị float lên 32 khi tối ưu throughput, nhưng `DB_POOL_SIZE` mặc định vẫn 21.

**Hệ quả.** Tối đa 32 task cùng chạm DB/HTTP, pool chỉ 21 → 11 task chờ connection tới 30 giây
(`connection-timeout: 30000`), và web request phải tranh cùng pool → nguy cơ 500/timeout ở API
không liên quan gì tới email.

**Hướng sửa.** Đặt mặc định `OUTBOX_BATCH_PARALLELISM` về 16, **hoặc** nâng `DB_POOL_SIZE` ≥ 32+5;
thêm assertion lúc startup (`@PostConstruct` so `batchParallelism() < poolSize`) để cấu hình sai bị
chặn thay vì lặng lẽ làm chậm cả API.

**Kiểm chứng.** Log Hikari khi chạy: không được xuất hiện `Connection is not available, request timed out`
trong lúc bắn 200 mail test.

**Trạng thái: ✅ ĐÃ SỬA (2026-09-19) — chọn Hướng 1 (hạ về 16).**

`application.yml`: mặc định `OUTBOX_BATCH_PARALLELISM` 32 → 16. Comment dưới nó thêm một dòng
cảnh báo tường minh: *"16 < pool 21 thoả; nếu muốn tăng (vd 32) thì PHẢI nâng DB_POOL_SIZE >= 37 trước"*
— để lần sau muốn tăng throughput, người sửa thấy điều kiện ngay tại chỗ thay vì phải đọc plan.

- Assertion lúc startup (@PostConstruct so batchParallelism < poolSize) CHƯA làm — quyết định của
  chủ repo: env có thể override số này, assertion chỉ bắt được case dùng default. Đánh đổi đã
  ghi nhận: nếu set env OUTBOX_BATCH_PARALLELISM cao hơn pool, vấn đề quay lại mà không bị chặn.
- Giá trị đo trước đó giữ nguyên hiệu lực: 16 ≈ 15,3 mail/s — throughput giảm 50% so với mục tiêu
  32 nhưng đổi được sự an toàn của pool (web request không tranh connection với worker mail).

## A6. `push()` trả `false` không có dấu vết

**Bằng chứng.** `OutboxPollingScheduler.java:63-67`: chỉ có nhánh `if (push(...)) { markQueued; log }`
— nhánh `false` không log, không đếm. Đây là dòng 3.3 của `EMAIL_SYSTEM_PLAN.md:977` ("hành vi bất thường
của client không được ghi log nào").

**Nguyên nhân.** `EventStreamProducer.push` trả `add(...) != null`; trường hợp `null` được coi là
"không phải lỗi, chỉ là không thành công" nên bị bỏ qua im lặng.

**Hệ quả.** Row giữ `PENDING`, được đẩy lại ở lượt sau — tự khỏi. Nhưng nếu client Redis
bắt đầu trả `null` thường xuyên, hệ thống biểu hiện đúng như "mail chậm" và không có log nào để chẩn đoán.

**Hướng sửa.** Thêm nhánh `else { log.warn("[POLLING] push trả false outbox={}", id) }`.
Khi làm B1 (claim trước XADD) thì nhánh này trở thành điểm phải revert `QUEUED → PENDING`.

**Trạng thái: ✅ ĐÃ SỬA (2026-09-19) — ở CẢ HAI call site của push().**

- `OutboxPollingScheduler` (`:75-80` sau khi sửa): nhánh `else` log WARN
  `"push() trả false (XADD không xác nhận)"` — không đếm `retry_count` vì chưa xác định được
  đây là lỗi của Redis hay tầng pipeline; chỉ ghi dấu vết. Row giữ PENDING, chu kỳ sau đẩy lại.
- `OutboxEventListener.onSaved` (`:52-58`): cùng nhánh `else` với message phù hợp đường listener
  ("polling sẽ xử lí"). Mở rộng phạm vi so với plan gốc (plan chỉ ghi scheduler) — cùng một lỗi
  tồn tại ở cả hai caller của `push()`, fix một nơi là bỏ sót nơi kia.
- Kiểm chứng: compile exit 0; `EventStreamConsumerTest` 1/1 pass.

## A7. `templateName` lạ gửi mail rỗng rồi đánh `SENT`

**Bằng chứng.** `EmailHandler.handle` — `switch (templateName)` có `default` gọi
`emailService.sendHtmlEmail(to, root.path("subject").asText(), root.path("htmlContent").asText(), idempotencyKey)`
nhằm phục vụ `EMAIL_GENERIC`, nhưng `default` cũng bắt **mọi** `templateName` không khớp 4 case kia.
`eventType` đã được route đúng ở `EventHandlerRegistry`, nên `templateName` sai chính tả sẽ tới đây.

**Nguyên nhân.** `default` gánh hai nghĩa: "template generic" và "template không nhận diện được".

**Hệ quả.** Gửi một mail tiêu đề rỗng, nội dung rỗng, rồi `markSent` → **row SENT**, không retry,
không cảnh báo. Người dùng nhận mail rác; hệ thống báo thành công.

**Hướng sửa.** Chuyển `default` sang `case "email/generic"`, và nhánh còn lại `throw new IllegalArgumentException(...)`
để consumer đi đúng đường lỗi (revert + retry, rồi DLQ) thay vì báo thành công. Nếu muốn giữ tương thích
với payload `EMAIL_GENERIC` không có `templateName`, log rõ + gửi như hiện tại, nhưng phải **không** rơi vào
trường hợp "có `templateName` mà lạ".

**Trạng thái: ✅ ĐÃ SỬA (2026-09-19).**

`EmailHandler.handle`: `case "email/generic"` tách riêng (gọi `sendHtmlEmail` như cũ — đường này
phục vụ `OutboxTestService`, nơi duy nhất dùng EMAIL_GENERIC trong repo, đã xác minh bằng grep);
`default` giờ `throw new IllegalStateException("Unknown templateName: '...'")` — exception lan lên
`processRecord` → `revertToPendingWithError` (last_error ghi rõ templateName lạ) → hết lượt → DLQ.
Thay đổi hành vi: templateName lạ trước đây = mail rỗng + SENT im lặng; giờ = FAILED có last_error
+ entry DLQ, không gửi gì ra ngoài.
Kiểm chứng: compile exit 0; `EventStreamConsumerTest` 1/1 pass.

## A8. Sửa dòng 3.5 của tài liệu (claim SQL không tồn tại)

**Bằng chứng.** `EMAIL_SYSTEM_PLAN.md:979`: *"3.5 | Hai instance quét cùng lúc | Không trùng:
`FOR UPDATE SKIP LOCKED` chia batch cho mỗi instance một phần | **Không cần xử lý** | Bình thường"*.
Trong khi `:907` (cùng file) đã ghi đúng giới hạn: *"Khoá mở khi transaction kết thúc"*,
và `OutboxService.java:145-146` (`lockPendingBatch`) mở transaction riêng — khoá nhả **trước** khi
`push` và `markQueued` chạy (`OutboxPollingScheduler.java:61-71`). Bản `before-rewrite` (P9, `:855`)
đã ghi đúng: *"instance thứ hai có thể chọn lại row đó — `markQueued` khi đó trả `0`"*.

**Nguyên nhân.** Hai câu trong cùng tài liệu nói ngược nhau; dòng bảng kết luận "Không cần xử lý" là câu
được đọc nhiều nhất.

**Hệ quả (đây là lý do xếp mục này nghiêm trọng).** Một người đọc tin dòng 3.5 sẽ có căn cứ để xoá
`dispatched` trong `EventStreamConsumer.pollLoop` hoặc bỏ `Idempotency-Key` trong payload, vì "SQL lo rồi".
Thực tế lớp duy nhất đang chặn mail trùng là consumer (`claimProcessingBatch`) + Brevo.
Sửa một dòng ở đây rẻ hơn nhiều so với việc tìm lại một lớp guard bị xoá vì tin vào tài liệu.

**Hướng sửa.** Đổi dòng 3.5 thành: *"Khoá chỉ tồn tại trong transaction của `lockPendingBatch`; sau khi method
trả về khoá đã nhả, instance thứ hai có thể chọn lại cùng row → entry trùng trong stream. Xử lý hiện tại: nhánh 4
(`claimProcessingBatch`) + `Idempotency-Key` hấp thụ. Việc còn thiếu: claim ngay trong câu lấy batch (B1)."*

---

# Tier B — nửa ngày mỗi mục, cần migration

## B1. Claim-first ở tầng SQL (điểm 3.5 — đúng như đã nêu)

**Hiện tượng.** Hai đường đẩy (listener sau commit + poller 10 giây) đưa cùng một row vào stream khi
row vẫn còn `PENDING` ở giữa hai đường.

**Nguyên nhân.** Cơ chế chống tranh duy nhất hiện có là `SELECT ... FOR UPDATE SKIP LOCKED`
(`OutboxRepository.java:27-29`) nằm trong transaction của `lockPendingBatch`
(`OutboxService.java:145-146`). Khoá nhả lúc method trả về; `XADD` và `markQueued` chạy sau đó, ngoài khoá.
Listener (`OutboxEventListener.onSaved`) thậm chí không claim gì trước khi `XADD`.

**Hệ quả thật (không thổi phồng).** Entry trùng trong stream. Giá phải trả cho mỗi bản sao là
1 `claimProcessingBatch` (không claim được) + 1 `XACK`, **không** phải một mail thứ hai — vì
`claimProcessingBatch` chỉ trả id một lần, `dispatched` chặn record trùng trong cùng batch, và
`Idempotency-Key` chặn ở Brevo. Đổi lại: claim/XPENDING vô ích, log nhiễu, và lập luận trong tài liệu sai.
Mức nguy hiểm **thấp hơn A1/A3/A4** — đừng làm mục này trước chúng.

**Hướng sửa.** Ba phương án, chọn theo mức bạn muốn trả:

1. **Claim + `RETURNING` rồi `XADD`, revert khi lỗi.** `UPDATE outbox SET status='QUEUED'
   WHERE id IN (SELECT id FROM outbox WHERE status='PENDING' ... FOR UPDATE SKIP LOCKED LIMIT :n)
   RETURNING *` qua `NamedParameterJdbcTemplate` (đã có tiền lệ `claimProcessingBatch`).
   `XADD` lỗi → `UPDATE ... SET status='PENDING', retry_count = retry_count + 1, ...`.
   **Bắt buộc kèm:** (a) `registerPushFailure` đổi guard sang `QUEUED` và gộp revert + đếm lỗi trong **một**
   câu UPDATE, thứ tự revert **trước** đếm **sau** — nếu không sẽ thành vòng lặp không tăng `retry_count`;
   (b) listener cũng claim trước `XADD` (`UPDATE ... WHERE id=:id AND status='PENDING'`, 0 row = thôi);
   (c) nhánh failure của listener đổi từ "log rồi giữ PENDING" sang "revert `QUEUED`→`PENDING` + đếm lỗi".
   Nhược điểm: crash giữa claim và `XADD` để lại row `QUEUED` mà stream rỗng → chỉ `requeueStaleQueued`
   cứu được → **mất 15 phút** (đây là lý do cần B2).
2. **Claim + `XADD` trong cùng một transaction, từng row.** Row bị khoá từ lúc claim tới lúc commit,
   instance khác `SKIP LOCKED` bỏ qua → không còn cửa sổ trùng, **không cần lease, không mất 15 phút**;
   crash hay `XADD` lỗi đều rollback về `PENDING` → ngữ nghĩa y hệt hiện tại nên `registerPushFailure`
   không phải sửa. Đổi lại: giữ connection DB xuyên network call tới Redis; nếu Redis treo thì mỗi vòng poll
   giữ 1 connection từ HikariCP (tài nguyên dùng chung với web) → phải đặt timeout `XADD` ngắn.
3. **Chỉ sửa listener claim trước `XADD` (rẻ nhất).** Đóng được cửa sổ đang chạy nhiều nhất
   (listener ↔ poller), không cần migration.

**Điều kiện đủ để không tự tạo bug.** Thứ tự revert → đếm lỗi; và nếu chọn (1)/(3) thì listener cũng phải
claim, nếu không cửa sổ listener↔poller vẫn nguyên.

## B2. Một cột `updated_at` gánh hai ngữ nghĩa

**Trạng thái: ⏸ ĐÌNH CHỈ (2026-09-19) — phụ thuộc B1.**

B2 chỉ phát sinh hậu quả thật khi B1 được làm theo phương án (1) (claim `UPDATE...RETURNING`
trước XADD): khi đó thứ tự là claim (row → QUEUED) → nếu crash ở đây → row QUEUED mà không có
message trong stream → phải chờ `requeueStaleQueued` 15 phút mới được đẩy lại. Rút `stale-queued-minutes`
xuống 60s để cứu case đó thì backlog bình thường (row QUEUED chờ consumer) bị đẩy lại hàng loạt →
phải có cột `claimed_at` riêng để tách hai đồng hồ.

**Hiện tại B1 chưa làm (chủ repo quyết định "kệ" — rác trùng nhẹ, 3 tầng chặn phía sau gánh được),
nên cửa sổ "claim xong chưa XADD" không tồn tại: listener push rồi mới markQueued, crash giữa chừng
dể row PENDING — scheduler 10 giây sau đẩy lại bình thường. B2 không có triệu chứng để fix.**

Lưu ý thêm: `plan/EMAIL_RECLAIM_DB_CHECK_PLAN.md:145` đã có quyết định tường minh KHÔNG dùng
`claimed_at` riêng cho đường reclaimer (`requeueStaleProcessing`, 2 phút) — vì `updated_at` đủ đúng
cho ngữ nghĩa "row có còn ai đụng không" (mọi UPDATE của module đều chạm nó). Quyết định đó đúng
cho đường hiện tại và vẫn giữ nguyên. B2 chỉ cần mở lại khi cả hai điều kiện sau cùng lúc đúng:
1. B1 phương án (1) đã được làm (scheduler claim trước XADD), VÀ
2. B1 phương án (1) được mở rộng sang listener (cả hai đường cùng claim).

Khi kích hoạt lại: thêm cột `claimed_at TIMESTAMPTZ` (claim set, `markQueued` clear) + migration,
tách lease (`claimed_at`, ~60s) khỏi "message mất" (`updated_at`, 15 phút).

## B3. Reclaimer lấy 50 PEL cũ nhất, không lọc idle ở Redis

**Trạng thái: ⏸ KỆ (2026-09-20) — traffic hiện tại thấp.** Trần PEL lý thuyết là 64
(8 workers × 8 consumer-batch-size), cửa sổ 50 bao trùm gần hết và entry kẹt thật luôn
nằm trong 50 cũ nhất (ID tăng dần). Kích hoạt lại fix khi: (1) `workers × consumer-batch-size`
vượt ~40, hoặc (2) `XPENDING findjob:event-queue findjob-workers` thường xuyên > 50.
Fix khi đó: đổi `50` → `200` tại `PendingReclaimer.java:74`, hoặc dùng overload
`pending(key, group, range, count, minIdleTime)` để lọc idle ở tầng Redis (cần xác minh
API với version spring-data-redis đang dùng trước khi viết).

**Bằng chứng.** `PendingReclaimer.reclaim`: `ops.pending(streamKey, consumerGroup, Range.unbounded(), 50)`
rồi mới lọc `reclaimIdleMs` **trong Java**. Với `workers=8` × `consumer-batch-size=8`
(`application.yml`), PEL có thể giữ tới 64 entry chưa ACK.

**Hệ quả.** Khi PEL > 50, phần vượt phải chờ lượt reclaim sau (30 giây) — chỉ là giới hạn tốc độ,
không phải mất message. Vì ID tăng dần nên entry kẹt thường nằm trong nhóm 50 cũ nhất, nên đây là
**giới hạn, không phải lỗi** — chỉ đáng sửa khi PEL thường xuyên > 50 (backlog hoặc crash hàng loạt).

**Hướng sửa.** Dùng `XPENDING ... IDLE <ms>` (Redis ≥ 6.2) để lọc ngay ở Redis thay vì kéo về rồi bỏ;
hoặc nâng limit và ưu tiên ID nhỏ nhất.

---

# Tier C — feature / việc lớn

## C1. Webhook là "ghi rồi để đó"

**Bằng chứng.** `EmailWebhookEventRepository.insertIfAbsent` chỉ được `BrevoWebhookService.storeEvent`
gọi, service chỉ được controller gọi. Không có chỗ nào **đọc** bảng `email_webhook_event`
(không repository read, không service, không admin endpoint). Bảng có `UNIQUE (message_id, event)`
(`V17__create_email_webhook_event.sql`) và `raw JSONB` để replay.

**Nguyên nhân.** Mục tiêu hiện tại mới là "nhận và lưu được event", chưa đặt ra việc dùng nó.

**Hệ quả.** `hard_bounce` / `blocked` / `invalid_email` / `spam` / `unsubscribed` (danh sách event
transactional của Brevo) không chặn được lần gửi kế tiếp: hệ thống vẫn gửi vào địa chỉ đã chết →
tốn quota Brevo (gói free có giới hạn ngày) và hại reputation domain. Với một hệ thống tuyển dụng
gửi mail hàng loạt, đây là mục có hại kép theo thời gian.

**Hướng sửa.** (1) Bảng hoặc tập hợp `email_suppression (email, reason, created_at)`; job 5 phút/lần
`INSERT INTO suppression SELECT DISTINCT email FROM email_webhook_event WHERE event IN ('hard_bounce','blocked','invalid_email','spam','unsubscribed')`
— chạy được ngay trên dữ liệu đang có, không cần đổi luồng gửi. (2) `EmailHandler`/`EmailService`
kiểm tra danh sách trước khi POST: có trong suppression → đánh `SENT` (hoặc `FAILED` với lý do rõ)
và ghi log, **không** gọi Brevo. (3) Metric + cảnh báo khi tỉ lệ bounce vượt ngưỡng.

## C2. Không lưu `message-id` Brevo

**Bằng chứng.** `HttpMailSender.java:66`: `client.post().body(body).retrieve().toBodilessEntity()`
— **vứt bỏ response body**, trong khi Brevo trả về `messageId` cho mỗi lần gửi thành công
(tài liệu `POST /v3/smtp/email`). Đây là "chỗ dòng chảy chưa khép kín #1" của `EMAIL_SYSTEM_PLAN.md:75`.

**Hệ quả.** Không nối được row `outbox` với event webhook của cùng một mail → không biết mail nào
bounce, không đối soát được "gửi 200 mail, Brevo báo delivered bao nhiêu". Nếu không làm C1 thì C2
cũng là điều kiện tiên quyết để biết *mail nào* có vấn đề.

**Hướng sửa.** `toEntity(Map.class)` → lấy `messageId`; thêm cột `outbox.provider_message_id`
(+ index) và ghi kèm trong `markSent`. Cách rẻ hơn không cần migration: gửi kèm `tags` chứa `outboxId`
(`HttpMailSender` đã có sẵn chỗ thêm field) — Brevo trả `tag` trong payload webhook, dùng làm khoá đối chiếu.
**SUY LUẬN (cần kiểm chứng khi làm):** `tags` được Brevo giữ và trả lại trong webhook; tài liệu
`transactional-webhooks` có field `tag`/`tags` trong payload mẫu.

## C3. `FAILED` và DLQ không có bước tiếp theo

**Bằng chứng.** `markFailed` chỉ ghi trạng thái; `sendToDlq` chỉ `XADD` sang `findjob:event-dlq`
với MAXLEN 10000. Không có endpoint/CLI requeue, không có metric, không cảnh báo. Là "chỗ chưa khép kín #3"
(`EMAIL_SYSTEM_PLAN.md:77`).

**Hệ quả.** Row `FAILED` là điểm kết thúc im lặng; message trong DLQ chỉ nằm đó. Với email OTP,
"im lặng" nghĩa là người dùng không đăng ký được và không ai biết.

**Hướng sửa.** Endpoint admin (`/api/v1/admin/outbox/{id}/requeue`) hoặc lệnh SQL có kiểm soát:
`FAILED → PENDING, retry_count = 0, next_retry_at = NULL`; cộng thêm gauge
`outbox_failed_total` / `outbox_queued_oldest_age_seconds` để có cảnh báo trước khi người dùng phàn nàn.

## C4. Không có retention

**Bằng chứng.** `V16__create_outbox_table.sql` và `V17__create_email_webhook_event.sql` không có
partition, không có job xoá; không có code nào `DELETE` hai bảng này.

**Hệ quả.** Bảng chỉ lớn dần. Chưa đau ở quy mô hiện tại, nhưng `idx_outbox_status_sent_created`
và việc backup sẽ ngày càng nặng.

**Hướng sửa.** Một job `@Scheduled` hằng ngày: `DELETE FROM outbox WHERE status IN ('SENT','FAILED')
AND updated_at < now() - interval '30 days'` (bảng `email_webhook_event` giữ lâu hơn — nó là nguồn
cho C1; hoặc giữ vĩnh viễn vì đã là append-only log).

**Trạng thái: ✅ ĐÃ SỬA (2026-09-19).**

Thêm `OutboxRetentionScheduler` (`common/outbox/scheduler/`):
- Cron `0 0 3 * * ?` (03:00 sáng, override được qua `app.outbox.retention-cron`), follow pattern
  của `JobExpiryScheduler` có sẵn.
- `outbox`: xoá `SENT`/`FAILED` cũ hơn **30 ngày** — SENT hết vai trò; FAILED đủ dài để soi
  `last_error` + requeue tay (liên quan C3).
- `email_webhook_event`: xoá cũ hơn **90 ngày** — giữ lâu hơn vì là nguồn nghiệp vụ C1
  (chặn hard_bounce).
- Xoá theo LÔ 10k (`DELETE ... WHERE id IN (SELECT ... LIMIT 10000)`), mỗi lô autocommit —
  không giữ lock lâu, không chặn web request; trần `MAX_BATCHES=1000` (10 triệu row/lần chạy)
  đề phòng lần chạy đầu trên bảng đã to.
- Lỗi DB chỉ log.error, không ném — scheduler thread không chết, ngày mai chạy lại (giống
  hành vi fail-safe của PendingReclaimer).
- Không cần thêm index: query DELETE dùng `idx_outbox_status_sent_created` (V16:18) và
  `created_at` của webhook table (quét tuần tự chấp nhận được cho job nền ban đêm).
- `@EnableScheduling` đã có sẵn ở `BoilerplateApplication` — không cần cấu hình thêm.
- Kiểm chứng: compile exit 0. Chạy thật cần DB: `INSERT` một row `SENT` với `created_at` cũ
  rồi gọi thủ công method, hoặc chờ 03:00 và xem log `[RETENTION]`.

## C5. Không có test nào cho outbox

**Bằng chứng.** `pom.xml` đã có `testcontainers`, `junit-jupiter`, `postgresql` (scope test) và
`spring-boot-starter-test`; nhưng repo chỉ có `BoilerplateApplicationTests`. Không test nào chạm
`common/outbox/**` hay `features/webhook/**`.

**Hệ quả.** Đây là module có race giữa nhiều luồng (poller, listener, worker, reclaimer) — sửa sai
thì không có gì phát hiện. Mọi mục Tier A/B ở trên muốn yên tâm đều cần test.

**Hướng sửa (3 test là đủ, không cần suite lớn).** Với Testcontainers Postgres:
(1) claim-first: hai transaction song song, chỉ một nhận được row;
(2) `markQueued` lỗi không làm `retry_count` tăng;
(3) `insertIfAbsent` gọi 2 lần cùng cặp `(message_id, event)` → 1 row.
Test cho A2 (entry rác) chỉ cần mock `MapRecord`.

## C6. Token webhook nằm trong query string

**Bằng chứng.** `BrevoWebhookController.receive` nhận `@RequestParam(name="token")` và so với
`mail.webhook-token` (`application.yml` cuối file). Brevo khuyến nghị bảo vệ webhook bằng
**allowlist IP** (<https://developers.brevo.com/docs/how-to-use-webhooks>, mục "Securing your webhooks"),
không phải token.

**Hệ quả.** Token nằm trong URL → xuất hiện trong access log/proxy log/`Referer` nếu có redirect.
Không phải lỗi logic; là bề mặt rò rỉ.

**Hướng sửa.** Giữ token (nó chặn được kẻ gọi mò), thêm allowlist dải IP Brevo ở nginx, và đảm bảo
log của proxy không ghi query string cho route `/api/v1/webhooks/**`.

---

# Những thứ **không** nên sửa (đang đúng, dễ bị xoá nhầm)

- `Idempotency-Key` sinh trong payload tại `savePending` và truyền tới Brevo
  (`EventStreamConsumer` → `EmailHandler` → `HttpMailSender`: `body.put("headers", Map.of("Idempotency-Key", ...))`).
  Đây là lớp chặn mail trùng **cuối cùng**; xoá nó là biến bản sao trong stream thành mail thật.
- Guard `dispatched` trong `EventStreamConsumer.pollLoop` (record trùng id trong cùng batch khi
  `parallel-batch=true`).
- `claimProcessingBatch` (UPDATE ... RETURNING) — claim atomic đúng chuẩn, chỉ cần chú ý
  `status IN ('PENDING','QUEUED')` không phủ `FAILED` (xem A3).
- Thứ tự `markSent` **trước**, `XACK` sau trong `processRecord`.
- `ON CONFLICT (message_id, event) DO NOTHING` — chống trùng đúng theo **cặp**, không phải theo
  `message_id` đơn (một mail có nhiều event).
- `requeueStaleProcessing` guard `status='PROCESSING'` + `updated_at` — không cướp việc của worker sống.

# Thứ tự làm đề xuất

1. A1 (try/catch pollLoop) — 5 dòng, chặn mất worker vĩnh viễn.
2. A2 (validate record rác) — đóng luôn P13.
3. A3 (tách try ở scheduler) — chặn `FAILED` oan và nguy cơ mất mail.
4. A4 (webhook trả 429 khi lỗi DB) — 10 dòng, đổi lấy retry 11 giờ của Brevo.
5. A5 + A8 + A6 + A7 — config, tài liệu, log, mail rỗng.
6. C5 (3 test) — trước khi đụng B1, để có lưới.
7. B1 phương án (3) → (2) hoặc (1) tuỳ mức chấp nhận rủi ro connection; kèm B2 nếu chọn (1).
8. C1/C2 (vòng phản hồi khép kín), C3, C4, B3, C6.

---

# 📌 Kiểm tra lại sau khi chủ repo tự sửa (2026-09-21)

Đã đọc trực tiếp lại code hiện tại, đối chiếu từng mục:

- **A1 ✅** — `EventStreamConsumer.pollLoop` đã bọc try/catch toàn thân while + sleep + interrupt;
  comment `OutboxStreamConfig` đã sửa đúng; test hồi quy `EventStreamConsumerTest` tồn tại.
- **A2 ✅** — root fix đúng: nhánh dummy entry đã xoá sạch khỏi `onAppReady`; defense `parseOutboxId`
  đã xoá theo quyết định của chủ repo (đã ghi tại mục A2). Lưu ý còn hiệu lực: entry rác tay qua
  redis-cli sẽ hỏng 1 lượt poll/reclaim và lặp vĩnh viễn tới khi XDEL tay — đã chấp nhận.
- **A3 ✅** — `OutboxPollingScheduler` đã tách 2 tầng try; lỗi `markQueued` chỉ log warn, không đụng retry_count.
- **A4 ✅** — `BrevoWebhookController` trả 429 khi storeEvent lỗi; giữ 401/400/200.
- **A5 ✅** — mặc định `OUTBOX_BATCH_PARALLELISM` đã về 16 (pool 21), comment cảnh báo tại chỗ.
- **A6 ✅** — nhánh else log warn ở CẢ scheduler và listener.
- **A7 ✅** — `EmailHandler`: `case "email/generic"` tách riêng, default throw IllegalStateException.
- **C4 ✅** — `OutboxRetentionScheduler` (outbox 30 ngày, webhook 90 ngày, xoá theo lô 10k).
- **A8 ❌ CHƯA SỬA** — dòng 3.5 của `EMAIL_SYSTEM_PLAN.md` vẫn ghi "Không trùng ... Không cần xử lý".
  Kèm 2 chỗ doc stale nữa cùng file: dòng 3.3 ("không log" — giờ A6 đã log) và mermaid
  (`false — không log`). Chưa có quyết định của chủ repo vì sao giữ — CHỜ GHI Decision Log.
- **C5 ⚠️ MỘT PHẦN** — chỉ có 1 test (A1 regression); 3 test Testcontainers đề xuất (claim song song,
  markQueued lỗi không tăng retry, insertIfAbsent idempotent) chưa có.
- **B1 / C1 / C2 / C3** — chưa làm (đúng như trạng thái open trong bảng; B2/B3 giữ ⏸ đình chỉ).
- **C6 — CẬP NHẬT TRẠNG THÁI:** token đã KHÔNG còn ở query string — controller giờ đọc
  `Authorization: Bearer` header (`BrevoWebhookController`). Bằng chứng cũ trong mục C6 đã stale.
  Cần xác minh Brevo có gửi được header này khi cấu hình webhook (nếu không, mọi callback sẽ 401).
- **SUY LUẬN (chưa xác minh):** worst-case connections = 16 task (semaphore) + 8 worker đang
  claimProcessingBatch + scheduler/reclaimer ≈ 24–26 > pool 21 — chỉ là chờ ngắn của Hikari,
  chấp nhận được; nếu thấy `connection is not available` trong log thì nâng DB_POOL_SIZE lên 31.

# 📌 NHẬT KÝ QUYẾT ĐỊNH (Decision Log)

- [2026-09-21] #1 — A8 (3 chỗ doc stale trong EMAIL_SYSTEM_PLAN.md: dòng 3.5 "Không cần xử lý", dòng 3.3 "không log", mermaid) → **BỎ** — chủ repo đánh giá "có can gì đâu", không đáng sửa. Lưu ý: rủi ro gốc của A8 (người sau đọc tin dòng 3.5 rồi xoá guard) vẫn tồn tại, mục này ghi lại để đối chiếu nếu sau này guard bị xoá oan. (Xem lại khi: có người mới vào dự án hoặc sửa guard `dispatched`/`Idempotency-Key`.)
- [2026-09-21] #2 — C6 (token webhook trong query string) → **ĐÃ GIẢI QUYẾT theo hướng header** — controller đã đọc `Authorization: Bearer`. Docs Brevo (`/docs/secured-webhooks`) xác nhận hỗ trợ chính thức bearer auth khi tạo webhook: `"auth": {"type": "bearer", "token": ...}` → Brevo tự gửi header này. VIỆC CÒN LẠI (phía dashboard, không phải code): tạo/cập nhật webhook trong Brevo với auth bearer, nếu đang cấu hình bằng token trong URL thì chuyển sang `auth.type=bearer`. Nếu không cấu hình được → mọi callback 401, mất event.
- [2026-09-21] #3 — C5 (3 test Testcontainers) → **ĐỌN LẠI** — chủ repo muốn test tay trước, chưa viết test tự động. (Xem lại khi: chuẩn bị làm B1 — khi đó cần lưới test trước.)
- [2026-09-21] #4 — B1 (claim-first ở tầng SQL) → **BỎ** — hệ thống chỉ chạy 1 instance, cửa sổ trùng listener↔poller là hiếm và 3 tầng chặn phía sau (claimProcessingBatch + dispatched + Idempotency-Key) gánh được; không đáng đổi code phức tạp thêm. Lưu ý: nếu sau này scale lên ≥ 2 instance, B1 phương án (3) là cái cần mở lại đầu tiên. (Xem lại khi: deploy instance thứ 2.)
- [2026-09-21] #5 — C1 (webhook ghi rồi để đó, không chặn hard_bounce) → **BỎ** — chủ repo chấp nhận xử lý thủ công, hệ thống nhỏ không cần suppression list tự động. (Xem lại khi: bounce/quota Brevo thành vấn đề thật.)
- [2026-09-21] #6 — C2 (không lưu message-id Brevo) → **ĐÃ SỬA + VERIFIED END-TO-END** — compile pass (`mvnw -o compile` exit 0, 2026-09-21). Test tay 50 mail (21:51:31): 50/50 BREVO OK attempt=1, 50/50 SENT+ACK, webhook events lưu hết, không ERROR/WARN. SQL đối chiếu: 10/10 event webhook có `X-Mailin-custom` chứa idempotencyKey, JOIN về outbox khớp 10/10 (cả event `request` lẫn `delivered`) → vòng đời mail ↔ webhook đã khép kín, không cần cột `provider_message_id`. `HttpMailSender` thêm header `X-Mailin-custom: <idempotencyKey>` vào body khi gửi. Docs Brevo (`/docs/transactional-webhooks`) xác nhận field `X-Mailin-custom` được echo lại trong MỌI event webhook → nối được event webhook với row outbox qua `idempotencyKey` đã có sẵn trong `outbox.payload`. Không thêm cột `provider_message_id`, không đổi schema. Giới hạn đã chấp nhận: JOIN webhook↔outbox phải parse JSON payload, không phải cột có index.
- [2026-09-25] #8 — TUTORIAL_OUTBOX_WEBHOOK.md: nhánh 8 (`PendingReclaimer`) là vòng chạy nền nhưng bị nhánh 4/5/6/7 trỏ tới trước khi được giải thích (6 tham chiếu xuôi: 8a · 8b · 8d) → **ĐỔI SỐ NHÁNH**: 8 → **5** (đưa lên ngay sau nhánh 4), các nhánh cũ 5/6/7 → 6/7/8, 8a–8d → 5a–5d; sơ đồ mermaid kéo khối `PendingReclaimer` lên trên nhánh 6–8; thêm bảng ánh xạ số cũ→mới ở đầu file. — Lý do: nhánh 4 vừa giới thiệu PEL + claim `PROCESSING` nên đó là chỗ message bắt đầu kẹt, mọi tham chiếu tới reclaimer trở thành tham chiếu ngược. PHẠM VI: **chỉ TUTORIAL** — `EMAIL_SYSTEM_PLAN.md` (bản mermaid riêng + mục "Chi tiết nhánh N") vẫn dùng số cũ, chưa đồng bộ; ở plan này chỉ có tham chiếu "nhánh 4", không đổi. (Xem lại khi: viết tiếp `EMAIL_SYSTEM_PLAN.md` tới nhánh 4 trở đi, hoặc trước khi đưa tài liệu cho người mới.)
- [2026-09-21] #7 — C3 (FAILED/DLQ không có bước tiếp theo) → **BỎ** — với OTP user tự resend là self-heal đủ dùng; các loại mail khác chấp nhận soi log tay. (Xem lại khi: có loại mail không có đường resend cho user, ví dụ mail ACCEPTED/REJECTED ứng tuyển.)
- [2026-10-31] #9 — PEL giữ message của row đã `SENT`/`FAILED` tới ~10 phút (message Redis chỉ bị ACK khi `findStaleStatusByIds` trả row, mà query lọc `updated_at < now - staleProcessingMinutes` cho **cả** SENT/FAILED) → **XÁC NHẬN CÓ TRONG CODE, CHƯA SỬA** — người dùng chỉ yêu cầu kiểm tra; hướng sửa (tách nhánh: SENT/FAILED ACK ngay sau 60 giây idle, chỉ QUEUED/PROCESSING mới cần ngưỡng 10 phút) là đổi hành vi reclaimer nên cần review riêng. Kèm nợ tài liệu: `TUTORIAL_OUTBOX_WEBHOOK.md` dòng 181/183/212–213 đang nói message hoàn thành chỉ nằm PEL thêm "60 giây" — sai, phải sửa cùng lúc với code. (Xem lại khi: PEL phình, hoặc có >50 entry kẹt.)
- [2026-11-09] #10 — Code đã refactor: `common/outbox/**` (đối tượng của #9) **không còn tồn tại**, thay bằng `features/email/outbox/**` → **#9 VẪN ĐÚNG VỀ HÀNH VI, SAI VỀ CHỖ DẪN** — cổng chặn không còn ở SQL (`findStaleStatusByIds` đã bị xoá) mà ở tầng Redis: `EmailOutboxPendingReclaimer` chỉ `XCLAIM` entry có idle ≥ `processing-lease` (10 phút), nên message của row đã `SENT` vẫn nằm PEL ~10 phút y như cũ; khác biệt duy nhất là bỏ được ~10 vòng `XCLAIM` lặp vô ích. Đồng thời phát sinh nợ mới: **không có `XTRIM`/`XDEL` nào trong code** → stream + DLQ tăng vô hạn. → **CHƯA SỬA** (người dùng yêu cầu dạy kiến thức Redis Stream, không yêu cầu đổi code). (Xem lại khi: sửa #9, hoặc khi Redis phình bộ nhớ.)
- [2026-11-10] #11 — Review comment `processRecord()` trong `features/email/outbox/consumer/EmailOutboxStreamConsumer.java`: 2 chỗ **SAI** (dòng 209–211 khẳng định "chỉ ACK sau khi DB commit" nhưng nhánh `claimed.isEmpty()` ACK mà không ghi DB; dòng 265–271 là nhánh `markEmailAsSent` trả `false` — tức Brevo **đã** accept — nhưng log warn không cảnh báo nguy cơ gửi trùng) + 3 chỗ **THIẾU** (dòng 211 "giữ ở trạng thái Pending" lẫn PEL-pending với DB `PENDING`; dòng 236–237 liệt kê thiếu lý do claim fail là `PROCESSING` có lease đã hết hạn / `PENDING` chưa tới `next_retry_at`; nhánh `claimEmail` ném exception — payload JSON hỏng — dẫn vòng relay→reclaimer→relay vô hạn vì `requeueAbandonedQueuedEmail` không tăng `retry_count`) → **ĐÃ SỬA COMMENT** — người dùng yêu cầu đưa ra comment đúng. Chỉ đụng comment/Javadoc, **không đổi hành vi**; `./mvnw -o compile` exit 0 (phải set `JAVA_HOME` sang JDK 21, JDK 11 mặc định báo "release version 21 not supported"). Hai chuỗi log `not ACKed` vẫn giữ nguyên text (đổi text = đổi output log) nên rủi ro gửi trùng hiện chỉ được nêu trong comment, chưa cảnh báo được người đọc log. (Xem lại khi: sửa #9, hoặc khi đổi wording 2 dòng `log.warn`.)
- [2026-11-10] #12 — Rà comment toàn class `EmailOutboxStreamConsumer`: 7 chỗ SAI/THIẾU (dòng 345 `acknowledge` nói "retention xử lý ở đợt sau" nhưng repo **không có** `XTRIM`/`XDEL` nào; dòng 318 "Nếu group đã tồn tại → tạo Consumer Group" vô nghĩa — `createGroup` gọi `xGroupCreate(..., mkstream=true)`, group đã có thì BUSYGROUP; dòng 172 "Ngủ 1 giây" hardcode trong khi dùng `consumer-reconnect-delay`; dòng 160 hardcode tên stream; javadoc `processRecordSafely` vẫn nói "ACK sau khi commit" + "trạng thái Pending"; dòng 213 "cuối cùng ACK"; dòng 254 "các ca đó đều còn entry khác" sai với SENT/FAILED) + 1 lỗi style (`/** */` đặt trước `if` trong method) + 2 chỗ thiếu (`stopWorkers` không chờ worker; group tạo lại từ 0-0 sẽ giao lại toàn bộ entry cũ) → **CHỈ ĐỀ XUẤT — KHÔNG SỬA** — mình đã lỡ sửa 13 chỗ comment rồi **revert theo yêu cầu của chủ repo** (file trở lại đúng 370 dòng như trước lượt đó; `./mvnw -o compile` exit 0 sau khi revert). Danh sách 8 chỗ sai/thiếu ở trên là việc cần làm nếu chủ repo muốn sửa. (Xem lại khi: chủ repo duyệt sửa, hoặc khi thêm XTRIM/retention.)
- [2026-11-10] #13 — Chủ repo **tự sửa** comment `ensureConsumerGroupExists` rồi nhờ review lại (`createGroup` có tự tạo Stream không) → **XÁC NHẬN ĐÚNG** — đã kiểm bằng bytecode: Boot 3.5.16 → `spring-data-bom 2025.0.13` → spring-data-redis **3.5.13**, `DefaultStreamOperations` gọi `xGroupCreate(..., iconst_1)` = `MKSTREAM true` nên Stream rỗng được tạo nếu chưa có; 2 bullet mới (chưa tồn tại → tạo stream+group; đã tồn tại → BUSYGROUP) khớp hành vi, còn `log.info("Created...")` nằm trong `try` nên không báo sai khi gặp BUSYGROUP; đồng thời 4 chỗ khác trong #12 cũng đã đúng (`acknowledge` không còn hứa "retention đợt sau", `pauseBeforeReconnect` ghi theo `consumer-reconnect-delay`, `/** */` lồng trong method đã thành `//`, nhánh `claimed.isEmpty()` liệt kê đúng 3 lý do + đích xử lý từng ca). Còn 3 chỗ **CHƯA SỬA, chỉ báo lại**: (a) dòng 246 còn marker lạ `(1)` không có chú thích cuối trang; (b) Javadoc `processRecord` dòng 209 vẫn nói "cuối cùng ACK entry trên Redis" (đoạn sau mới đính chính); (c) comment dòng 156 và 315 vẫn hardcode `findjob:email:outbox` / `findjob-email-workers` dù lấy từ `EmailOutboxProperties` → **KHÔNG SỬA** vì chủ repo đang tự biên tập comment, mình chỉ review; `./mvnw -o -q compile` với JDK 21 **exit 0** trên file user đã sửa. (Xem lại khi: chủ repo muốn dọn 3 chỗ cosmetic trên.)
- [2026-11-10] #14 — Yêu cầu "thêm comment vào mục **38. Bước 6 — Redis Stream consumer** trong `plan/EMAIL_OUTBOX_REDIS_BREVO_IMPLEMENTATION_GUIDE.md`, giống comment trong `EmailOutboxStreamConsumer.java"` → **ĐÃ THÊM** — chỉ thêm/sửa comment + tách tham số ra nhiều dòng để gắn comment được (`readAndProcessOneRecord`, `createGroup`), **không đổi cấu trúc** block Bước 6 (vẫn dùng `parseOutboxId(...)` nội bộ + `Optional` như thời điểm Bước 6, vì phần sau của guide mới tách `EmailOutboxRecordParser` — đổi sang bản cuối sẽ làm hướng dẫn "xóa method `parseOutboxId` cũ" ở phần sau thành vô nghĩa) — lý do: giữ tính nhất quán tài liệu với code thật. Verify: `javac` chính block trong doc (classpath `target/classes` + `dependency:build-classpath`, JDK 21, Lombok annotation processing bật) **exit 0**; số fence trong guide **242 (chẵn)**; các mục 39/40 + 4 mục `### Vì sao` còn nguyên; `diff` block vs file thật chỉ còn đúng 3 khác biệt cấu trúc đã biết (`OptionalLong`/`EmailOutboxRecordParser` thay `Long parseOutboxId`, và dòng trống thừa trong `runWorker` của file). (Xem lại khi: chủ repo muốn đồng bộ block Bước 6 lên bản cuối của file.)
- [2026-11-10] #15 — Chủ repo hỏi block mục 38 **đã đủ để xóa code trong IDE rồi gõ tay lại theo doc chưa** → **ĐỦ — đã kiểm bằng cách thay thật**: backup file (`md5 0bb77b0e…`), chép nguyên block doc vào đúng path `EmailOutboxStreamConsumer.java` rồi chạy `./mvnw -o -q test-compile` **exit 0** và `-Dtest=EmailOutboxStreamConsumerTest` **Tests run: 3, Failures: 0, Errors: 0** (`TEST_EXIT=0`); sau đó restore, `md5sum -c` **OK**. Lưu ý khi gõ lại: bản trong doc vẫn có `parseOutboxId` nội bộ nên `EmailOutboxRecordParser.java` sẽ thành dead code (không test/code nào khác tham chiếu) và nhánh malformed log khác 1 dòng (`Missing/Invalid/Malformed outboxId …: rawId` thay vì 1 dòng `Malformed outboxId …`). → **CẦN HỎI THÊM**: có đồng bộ block doc lên bản cuối trước khi chủ repo gõ lại không — ghi ở #16 khi có câu trả lời.
- [2026-11-10] #16 — Chủ repo chốt lại phạm vi: **chỉ so sánh** code `EmailOutboxStreamConsumer.java` với block mục 38 của guide (bỏ câu hỏi chọn bản ở #15) → **CHƯA GIỐNG, KHÔNG SỬA** — `diff --strip-trailing-cr` còn đúng 3 khác biệt: (1) code IDE dùng `EmailOutboxRecordParser.parseOutboxId` trả `OptionalLong` + import `OptionalLong`, doc giữ `private Long parseOutboxId(...)` nội bộ ~20 dòng; (2) code IDE có thêm `log.error("Malformed outboxId in Redis entry {}")` trong nhánh null; (3) code IDE có 1 dòng trống thừa trước `log.error("Email consumer {} cannot read Redis Stream"...)`. Toàn bộ comment/javadoc khớp từng dòng. Lý do không sửa: chủ repo chỉ yêu cầu kiểm tra, việc đồng bộ doc chờ quyết định riêng. (Xem lại khi: chủ repo chọn đồng bộ doc lên bản cuối.)
- [2026-11-10] #17 — Chủ repo yêu cầu **làm cho doc giống code** → **ĐÃ LÀM** — thay nguyên block mục 38 bằng đúng nội dung `EmailOutboxStreamConsumer.java` (CRLF→LF), 384 → **370 dòng**; `diff --strip-trailing-cr` block vs file = **DIFF_EXIT=0** (giống tuyệt đối). Kéo theo 2 chỉnh nhỏ ngoài block: (a) thêm ghi chú dưới tiêu đề mục 38 nói đây là bản cuối và `EmailOutboxRecordParser` được tạo ở mục 73 (vì mục 38 đứng trước mục 73, đọc/gõ tuần tự sẽ thiếu class này); (b) sửa câu "Sau đó xóa method `parseOutboxId(...)` cũ" (mục 73) thành đúng hiện trạng vì consumer đã không còn method đó. Fence vẫn **242 (chẵn)**, không mục nào bị mất. **KHÔNG SỬA (còn lệch 1 dòng, chỉ báo)**: block `EmailOutboxRecordParser.java` ở mục 73 javadoc để 3 dòng `/** */` trong khi file thật viết 1 dòng. (Xem lại khi: chủ repo muốn đồng bộ cả các block Java còn lại trong guide.)

# Nguồn đã kiểm chứng để viết tài liệu này

Code (đọc trực tiếp trong phiên này): toàn bộ `common/outbox/**` (14 file),
`features/webhook/**` (4 file), `infrastructure/mail/HttpMailSender.java`, `SecurityConfig.java`,
`AsyncConfig.java`, `application.yml`, `V16__create_outbox_table.sql`,
`V17__create_email_webhook_event.sql`, `pom.xml`.

Tài liệu ngoài:
- Brevo — Retry mechanism: <https://developers.brevo.com/docs/retry-mechanism> (nguồn cho A4).
- Brevo — Getting started / webhooks: <https://developers.brevo.com/docs/how-to-use-webhooks>
  (danh sách event transactional; khuyến nghị allowlist IP — nguồn cho C1, C6).

Tài liệu trong repo (đối chiếu, có chỗ sai đã ghi ở A8):
`plan/EMAIL_SYSTEM_PLAN.md`, `plan/EMAIL_SYSTEM_PLAN.before-rewrite.md`,
`plan/EMAIL_RECLAIM_DB_CHECK_PLAN.md`, `plan/EMAIL_IDEMPOTENCY_FIX_PLAN.md`,
`plan/EMAIL_PERFORMANCE_OPTIMIZATION_PLAN.md`, `plan/EMAIL_REDIS_STREAM_OUTBOX_PLAN.md`.
