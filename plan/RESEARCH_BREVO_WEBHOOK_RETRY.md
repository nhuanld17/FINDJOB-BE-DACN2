# Nghiên cứu: Policy retry của Brevo transactional webhook — đối chiếu với BrevoWebhookController (A4)

**Ngày:** 2026-09-19 · **Phạm vi:** xác minh chính sách retry của Brevo từ primary source và đối chiếu với code hiện tại. Đây là file nguồn tham khảo cho mục **A4** của `EMAIL_OUTBOX_WEBHOOK_FIX_PLAN.md` — hướng sửa đã ghi ở đó, file này chỉ chứa bằng chứng.

## 1. Nguồn chính — docs.brevo.com/docs/retry-mechanism (fetch trực tiếp ngày 2026-09-19)

Trích **nguyên văn** từ trang docs chính thức của Brevo:

> If the client's servers are unresponsive, webhook event requests are paused for 10 minutes and then resumed.

> `4xx` response codes, except for `429`, and any `5xx` response code stop all retry attempts and discard the webhook.

> There are 4 retry attempts, in addition to the original request.

> Each retry is sent with the following increments:
> * 1st attempt: 10 min
> * 2nd attempt: 1 hour
> * 3rd attempt: 2 hours
> * 4th attempt: 8 hours

Bảng runtime ví dụ của chính docs (T1 gốc + 4 retry, tổng 5 request):

| Attempt | Delay | Thời điểm ví dụ |
|---|---|---|
| T1 — original | 0 | 10:00 am |
| T1 + 10 min | 10 min | 10:10 am |
| T2 + 1 hour | 1 hour | 11:10 am |
| T3 + 2 hours | 2 hours | 1:10 pm |
| T4 + 8 hours | 8 hours | 9:10 pm |

**Bảng suy ra (tổng hợp, không phải trích nguyên văn):**

| Response trả ra | Brevo làm gì | Hệ quả với event |
|---|---|---|
| 2xx | Coi là đã giao, dừng | Không bao giờ gửi lại |
| 4xx khác 429 (vd 400, 401) | Dừng + discard | Đúng chủ đích cho payload rác |
| **429** | **Retry 4 lần** (10m/1h/2h/8h) | Event sống qua đệm ~11 giờ |
| 5xx | Dừng + discard | Event mất ngay |

## 2. Bối cảnh code hiện tại — BrevoWebhookController (đọc trực tiếp repo ngày 2026-09-19)

- Bước (3) của `receive()`: `service.storeEvent(event, rawBody)` trong `try`, `catch (Exception e)` **chỉ log.error rồi rơi xuống** — không return.
- Bước (4): `return ResponseEntity.ok().build();` — chạy cả khi `storeEvent` vừa ném exception.
- Comment tại chỗ (nguyên văn): *"Lỗi nội bộ (DB chết...) KHÔNG BAO GIỜ trả 5xx: policy Brevo = 5xx là hủy event vĩnh viễn không retry — trả 5xx còn mất event nhanh hơn server crash."*

## 3. Đối chiếu — comment sai ở đâu

Comment đúng về **5xx** (docs xác nhận 5xx discard). Nhưng kết luận "đừng trả 5xx → trả 200" là sai, vì theo bảng trên:

1. **200 (2xx)** — Brevo coi event đã giao, không bao giờ gửi lại → event lưu DB thất bại thì **mất vĩnh viễn**, và phía Brevo không có dấu hiệu gì bất thường.
2. **5xx** — cũng discard ngay (comment đúng), nên 200 chỉ "tốt hơn" 5xx về mặt không làm Brevo log lỗi — nhưng cả hai đều mất event.
3. **429** — phương án DUY NHẤT được Brevo retry. DB chết 30 giây là đủ để trả 429, 10 phút sau Brevo gửi lại khi DB đã sống → event được lưu, không mất gì.

Kết luận kỹ thuật: `catch` của `storeEvent` nên trả **429** thay vì để rơi xuống `ok()`. Phạm vi: chỉ khối này — `parse` lỗi vẫn phải trả 400 (để Brevo không retry payload rác 4 lần), token sai vẫn 401, nhánh payload thiếu `message-id` trong `BrevoWebhookService.storeEvent` vẫn để controller trả 200 như comment hiện tại đã ghi chú.

## 4. Nguồn bổ sung — event schema (developers.brevo.com/docs/transactional-webhooks, fetch ngày 2026-09-19)

- Các event transactional email: `request` (sent), `click`, `deferred`, `delivered`, `soft_bounce`, `hard_bounce`, `spam`, `unique_opened`, `opened`, `invalid_email`, `blocked`, `error`, `unsubscribed`, `proxy_open`, `unique_proxy_open`.
- Mỗi event có `message-id` (string) — chính là field dùng để dedupe theo cặp `(message_id, event)` trong `EmailWebhookEventRepository.insertIfAbsent`. Schema xác nhận `message-id` luôn có trong payload hợp lệ → payload thiếu field này là bất thường (controller/service hiện xử lý: log + trả 200).

## 5. Khoảng trống chưa xác minh được

- **Hành vi khi server "unresponsive" (timeout/connection refused)**: docs nói "paused for 10 minutes and then resumed" — tách biệt với bảng 4 retry theo status code; chưa rõ việc pause này có đếm vào 4 lượt retry hay không. Không ảnh hưởng phương án 429 nhưng ghi lại để đủ.
- **Brevo có honor header `Retry-After` khi nhận 429 không**: docs retry-mechanism không đề cập; các trang SDK (PHP/Node/Python) chỉ nói về phía client gọi API của Brevo, không phải phía webhook của họ. → `CHƯA XÁC MINH`, không đưa vào thiết kế.

## 6. Danh sách nguồn

1. https://developers.brevo.com/docs/retry-mechanism — fetch trực tiếp 2026-09-19 (nguồn quyết định).
2. https://developers.brevo.com/docs/transactional-webhooks — fetch trực tiếp 2026-09-19 (event schema, message-id).
3. `FINDJOB-BE/src/main/java/com/example/boilerplate/features/webhook/controller/BrevoWebhookController.java` — đọc trực tiếp 2026-09-19.
4. `FINDJOB-BE/src/main/java/com/example/boilerplate/features/webhook/service/BrevoWebhookService.java` — đọc trực tiếp 2026-09-19.
