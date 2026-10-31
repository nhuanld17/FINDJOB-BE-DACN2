---
title: Tutorial — Hệ thống Email Outbox + Webhook Brevo
date: 2026-09-21
tags: [email, outbox, webhook, brevo, redis-stream, tutorial]
status: sơ đồ + giải thích 12 nhánh (chức năng → vấn đề → ai chặn) · các mục vận hành chưa viết
---

# Tutorial: Email Outbox + Webhook Brevo

## 0. Mục đích

Hướng dẫn người mới tiếp nhận dự án đi từ số 0 đến vận hành được hệ thống email outbox +
webhook Brevo: hiểu nó chạy thế nào, chạy được nó, và biết chỗ nào không được đụng vào.

## 1. Kiến trúc

```mermaid
graph TD
    subgraph OUTBOUND["GỬI RA — hệ thống tự khởi tạo"]
        A["Nghiệp vụ<br/>(cần gửi mail)"] -->|"1. Ghi row PENDING vào outbox<br/>trong cùng TX với nghiệp vụ"| B[("outbox (Postgres)<br/>row PENDING")]
        B -->|"2. Listener đẩy message vào stream<br/>ngay sau khi TX commit"| C["Redis Stream<br/>findjob:event-queue"]
        B -->|"3. Scheduler đẩy lại row PENDING<br/>mỗi 10 giây (dự phòng)"| C
        C -->|"4. 8 worker XREADGROUP<br/>đọc message về"| D["EventStreamConsumer<br/>claim → dispatch"]
        C -.->|"5. Message xử lý lỗi<br/>không ACK, nằm lại PEL"| H2["PendingReclaimer<br/>30 giây/lần"]
        H2 -->|"5a. Worker chết thật<br/>(idle quá 60s + DB xác nhận row đứng yên)<br/>→ giành lại và xử lý tiếp"| D
        H2 -->|"5b. Cùng một Redis entry bị giao lại<br/>quá maxRetries → DLQ, row FAILED<br/>(lưới bảo vệ tầng Redis)"| DLQ[("findjob:event-dlq")]
        H2 -.->|"5c. Row đã SENT/FAILED<br/>→ chỉ XACK dọn PEL"| G[("outbox<br/>SENT / PENDING")]
        H2 -.->|"5d. requeueStaleProcessing:<br/>row PROCESSING bỏ rơi quá 10 phút → PENDING"| B
        D -->|"6. Route theo eventType,<br/>render template"| E["EmailHandler<br/>→ EmailService"]
        E -->|"7. POST sang Brevo<br/>kèm idempotencyKey"| F["Brevo API<br/>POST /v3/smtp/email"]
        D -->|"8. Ghi kết quả: SENT khi gửi được;<br/>PENDING khi lỗi, FAILED khi hết max_retries"| G
    end

    F -.->|"9. Brevo nhận mail,<br/>giữ trạng thái để báo về sau"| H((Brevo))

    subgraph INBOUND["NHẬN VỀ — Brevo gọi vào"]
        H ==>|"10. Brevo POST sự kiện về webhook<br/>kèm token: delivered / hard_bounce"| I["BrevoWebhookController<br/>verify token → parse"]
        I -->|"11. Verify token,<br/>parse body thành event"| J["BrevoWebhookService<br/>storeEvent"]
        J -->|"12. INSERT ON CONFLICT<br/>(message_id, event) DO NOTHING"| K[("email_webhook_event<br/>(Postgres)")]
        K -.->|"EmailHandler tra X-Mailin-custom<br/>trước khi gửi lại"| E
    end
```

## 2. Giải thích sơ đồ

Mũi tên được đánh số 1–12 theo thứ tự dòng dữ liệu chảy. Nhánh 1–8 là chiều gửi ra, do hệ thống
khởi tạo: nghiệp vụ ghi row vào outbox, worker đọc row đó, gửi mail qua Brevo. Nhánh 10–12 là chiều
nhận về, do Brevo khởi tạo: Brevo POST sự kiện vào webhook, hệ thống ghi vào bảng
email_webhook_event. Hai chiều gặp nhau ở hai chỗ: tại Brevo và tại bước chống gửi trùng trong
`EmailHandler`. Trước khi gửi lại, handler tra bảng `email_webhook_event` theo
`X-Mailin-custom = idempotencyKey`; đã có event thì bỏ qua POST vì mail đã từng tới Brevo.

Mỗi nhánh dưới đây ghi ba phần: **chức năng** nó làm gì, **vấn đề** chính nó gây ra và do đâu,
**nhánh nào xử lý** vấn đề đó — không nhánh nào xử lý thì ghi rõ là chưa có.

### Nhánh 1 — Ghi row PENDING vào outbox, trong cùng TX với nghiệp vụ

**Chức năng.** Khi 1 logic nghiệp vụ đã hoàn thành và muốn gửi mail, nó lưu 1 outbox row (event gửi mail) vào
database với status PENDING và publish `OutboxSavedEvent` ngay khi transaction nghiệp vụ vẫn đang chạy. Outbox row
dùng chung transaction với dữ liệu nghiệp vụ nên nếu transaction rollback thì cả hai cùng bị hủy; listener ở nhánh 2
cũng không chạy.

### Nhánh 2 — Đẩy message vào stream ngay sau khi Transaction commit

**Chức năng:** 
- `publishEvent()` đã được gọi bên trong transaction ở nhánh 1, nhưng `OutboxEventListener` dùng
  `@TransactionalEventListener(phase = AFTER_COMMIT)`, nên Spring chỉ gọi listener sau khi transaction commit thành
  công. Khi đó listener mới chạy async và đẩy message vào Redis Stream.

**Vấn đề:**
- Transaction đã commit nhưng app chết trước khi listener async đẩy xong, hoặc listener đẩy Redis thất bại → row
  trong DB vẫn ở trạng thái PENDING. Nhánh 3 `OutboxPollingScheduler` sẽ quét row PENDING và đẩy lại vào Redis Stream.

- Sau khi transaction commit, listener đẩy vào Redis thành công nhưng cập nhật trạng thái DB từ PENDING sang QUEUED
  thất bại → event đã nằm trong Stream nhưng row vẫn PENDING. Nhánh 3 cũng sẽ đẩy row này lại, chấp nhận có record
  trùng trong Stream; consumer xử lý trùng ở nhánh 4.

> Listener này được chạy async bằng Virtual Thread vì nghiệp vụ của nó là I/O Bound.

### Nhánh 3 — Scheduler đẩy lại các Event PENDING vào Stream mỗi 10 giây

**Chức năng:**
- `OutboxPollingScheduler` Chạy nền 10 giây 1 lần, gom các outbox event trong DB có status là PENDING, sau đó đưa các event outbox này vào Redis Stream.

**Vấn đề:** 
- `OutboxPollingScheduler` có thể giành nhau đẩy cùng 1 event vào Stream với `OutboxEventListener`: Sau khi transaction ở nhánh 1 vừa commit xong -> Outbox Event trong DB đang là PENDING, khi đó event này có khả năng sẽ được `OutboxEventListener` và `OutboxPollingScheduler` đẩy vào Stream -> 2 event trùng nhau (sau này sẽ có phần xử lí trùng)

### Nhánh 4 — 8 worker XREADGROUP đọc message từ Redis Stream

**Chức năng:**
- `EventStreamConsumer` chạy 8 worker (cấu hình `outbox.workers`), mỗi worker chạy 1 vòng lặp riêng: `XREADGROUP` theo consumer group `findjob-workers` đọc lô message mới từ `findjob:event-queue`, đọc không có message thì block chờ tới hết timeout rồi vòng lại.

- Với mỗi lô message đọc được: worker **claim cả lô một lần** bằng `claimProcessingBatch` — 1 câu `UPDATE ... WHERE status IN (PENDING, QUEUED) RETURNING id` đặt status = `PROCESSING`. Chỉ row nào được UPDATE thành công (có trong danh sách RETURNING) mới được xử lý → dù 2 record cùng outboxId nằm chung lô (do Nhánh 2 + Nhánh 3 đẩy trùng như đã nói ở trên) thì cũng chỉ 1 record được cầm việc, record thừa ACK bỏ qua luôn.

- Record claim được thì dispatch xử lý theo eventType (bật `parallelBatch` thì đẩy xuống virtual thread, semaphore giới hạn số task chạm DB/Redis cùng lúc). Thành công → `markSent` (PROCESSING → SENT) rồi `XACK`; thất bại → `recordHandlerFailure` (PROCESSING → PENDING kèm last_error, `retry_count + 1` và `next_retry_at` backoff xa dần — tất cả trong 1 câu UPDATE, 1 TX), **không ACK** — message nằm lại PEL.

**Vấn đề:**
- `XREADGROUP` với `>` chỉ trả message **chưa từng được giao**. Message xử lý fail không ACK → nằm lại PEL, không worker nào đọc lại được bằng đường này → cần `PendingReclaimer` XCLAIM nhặt lại (đường 5a — chi tiết ở mục Nhánh phụ sau nhánh 8).

- Worker crash/kill -9 giữa chừng (đã claim PROCESSING xong nhưng chưa kịp xử lý) → row đứng PROCESSING không ai đụng → cần `requeueStaleProcessing` về PENDING sau 10 phút để đường bình thường retry (đường 5d — chi tiết ở mục Nhánh phụ sau nhánh 8).

### Nhánh 5 — PendingReclaimer chạy 30 giây một lần

**Chức năng:**
- Chạy nền 30 giây mỗi lần. PendingReclaimer có 4 đường xử lý — 5a, 5b, 5c, 5d — trình bày chi tiết ở mục "Nhánh phụ 5a–5d" ngay sau nhánh 8. Ở đây chỉ trình bày phần máy móc chung mà cả 4 đường đều đi qua.

- Bước 2 — máy móc chung: làm việc với các message bị "kẹt": đã giao cho worker nhưng chưa được báo nhận (ACK). Chúng rơi vào danh sách này vì nhánh 4 chỉ ACK khi xử lý thành công — xử lý lỗi hay worker chết giữa chừng đều để message lại. Mà worker bình thường chỉ đọc message mới, không đọc lại message đã giao, nên nếu không ai nhặt thì chúng nằm đó mãi.
  Nhánh 5 nhặt như sau: mỗi lượt lấy tối đa 50 message cũ nhất, chỉ lấy message đã chờ quá 60 giây — chờ ít hơn thì khả năng cao worker vẫn đang gửi mail, chưa đủ cơ sở kết luận là kẹt. Sau đó chuyển quyền xử lý các message đó về cho mình để đọc được nội dung (danh sách chưa-ACK chỉ chứa định danh message, không chứa payload — không đọc được thì không biết message thuộc row outbox nào). Cuối cùng tra DB xem row của từng message đang ở trạng thái gì, để các đường 5a/5c (mục Nhánh phụ) quyết định gửi lại hay chỉ dọn. Vì sao phải tra DB: hiện tượng "giao lâu mà chưa ACK" có 2 nguyên nhân — worker chết (việc chưa xong, cần gửi lại) và worker xong việc nhưng bị ngắt trước khi báo nhận (việc đã xong, chỉ cần dọn). Redis không phân biệt được 2 ca này, chỉ DB mới biết.

**Vấn đề:**
- Mỗi vấn đề dưới đây ghi kèm **chỗ nào xử lý**; đọc kỹ để không nhầm thành nhánh 5 tự sửa được vấn đề của mình.

- **Các đường đều chỉ đoán, không biết chắc:** đường 5a và 5d (mục Nhánh phụ) kết luận "worker đã chết" chỉ qua dấu hiệu row đứng yên quá 10 phút, không hề hỏi trực tiếp worker còn sống hay đã tắt. Worker còn sống nhưng đang chờ thử lại khi gửi mail (nhánh 7) cũng không cập nhật row → cũng bị kết luận oan là chết. Đây là giới hạn thiết kế chấp nhận được — đền bù bằng 2 biện pháp: mọi thay đổi trạng thái đều ghi lại dấu vết thời gian để phép đo đứng-yên được chính xác, và ngưỡng 10 phút được đặt lớn hơn thời gian xử lý tệ nhất (xem nhánh 4, nhánh 7).

- **Vấn đề tiếp theo, nằm ở nhánh khác:** cần phân biệt 2 loại lỗi, vì chúng được cứu bằng 2 đường khác nhau:
  - Lỗi trước khi mail được gửi (đẩy vào Redis hỏng, worker chết giữa chừng, message bị mất khỏi stream) → đường cứu đi qua DB: row bị đưa về PENDING, rồi nhánh 3 quét PENDING mỗi 10 giây và đẩy lại vào stream. Riêng ca worker chết giữa chừng thì còn thêm nhánh 5 tham gia: message đã giao cho worker nên vẫn nằm trong PEL, nhánh 5 nhặt message đó lên để phối hợp với row trong DB (máy móc chung phía trên).
  - Lỗi khi đang gửi mail (Brevo trả lỗi, mail bị từ chối) → mail đã lỗi là do handler đã chạy và chạy thất bại, worker ghi row về PENDING. Từ đây mail retry bằng một lượt đẩy hoàn toàn mới: nhánh 3 đẩy lại vào stream, worker nhận lại, gửi lại. Nghĩa là đường retry của mail lỗi nằm ở nhánh 3, không phải nhánh 5.
  - Đường retry đó cần một quy tắc dừng, **nếu không mail lỗi cố định** (ví dụ địa chỉ email không tồn tại — gửi bao nhiêu lần cũng lỗi) **sẽ bị thử lại vĩnh viễn**, mỗi lượt lại tốn một lần gọi Brevo. Quy tắc dừng nằm ở **nhánh 3 và nhánh 8**: mỗi lần hỏng thì **lần thử sau bị lùi xa hơn** (30 giây, rồi 1 phút, 2 phút, 4 phút), và hỏng đủ 5 lần thì row chuyển FAILED — hết đường retry, nhánh 3 không đẩy lại nữa. Ai đọc nhánh 5 mà tìm "chỗ nào chặn retry vô hạn" thì chỗ đó không nằm ở đây.

- Lỗi ném ra ở đường 5d làm cả lượt dừng, phần còn lại không chạy. **Không phải bug thật:** scheduler tự chạy lượt kế tiếp sau 30 giây, cùng lắm chậm một lượt quét PEL chứ không mất message.

**Nhánh nào xử lý:**
- Đây là cơ chế xử lý lại duy nhất cho message nằm trong PEL; nhánh 2, 4 và 8 đều dựa vào nó.
- Vấn đề của chính nhánh 5 thì **không nhánh nào xử lý** — sửa ở trên là sửa trong nội bộ nhánh 5. Các tag trong mục **Vấn đề** ở các nhánh khác trỏ tới nhánh 5 nghĩa là "nhánh 5 là chỗ gây ra/là chỗ xử lý", không phải "đã có người lo hộ".

### Nhánh 6 — Route theo eventType, render và gửi mail

**Chức năng:**
- Nhận event từ Nhánh 4, tra `EventHandlerRegistry` theo eventType để tìm handler xử lý, hiện tại là `EmailHandler` nhận 5 loại event email — nó đọc payload rồi gọi `EmailService` để render template và gửi mail (chi tiết gửi ở nhánh 7).

**Vấn đề:**
- Event type không có handler, hoặc templateName lạ → ném lỗi và mail không được gửi. Đây là lỗi cố định: gửi lại bao nhiêu lần với cùng payload cũng ra cùng kết quả, nhưng hệ thống không phân biệt lỗi cố định với lỗi tạm thời — nó vẫn thử lại đủ 5 lượt (30 giây → 1 phút → 2 phút → 4 phút, rồi chuyển FAILED) trước khi bỏ cuộc. Một hệ thống phân biệt được 2 loại lỗi này có thể bỏ cuộc ngay lập tức, tiết kiệm 4 lượt gọi vô ích.

- Lỗi bất kỳ ở đây (lỗi render template, EmailService ném...) đều đi qua cùng một đường: worker ghi row về PENDING, tăng `retry_count` trong bảng outbox lên 1, không ACK — message nằm lại PEL. Mail fail và mail thành công đều đi qua đúng 1 đường này, không có nhánh riêng. (Mail fail retry thế nào đã ghi ở nhánh 8; message nằm lại PEL được dọn thế nào đã ghi ở nhánh 5.)

- `retry_count` là bộ đếm tổng: cộng dồn và không reset khi mail bị đẩy lại, dùng chung cho cả lỗi đẩy vào Redis (nhánh 3) lẫn lỗi gửi mail (nhánh này), nên đủ 5 (`max_retries`) là row FAILED bất kể lỗi thuộc đường nào — một event không thể thử vô hạn qua bất kỳ đường nào. Nhịp lùi xa dần 30 giây → 1 phút → 2 phút → 4 phút nằm ở cột `next_retry_at` cùng row; `last_error` lưu thông báo lỗi gần nhất để debug.

**Nhánh nào xử lý:**
- Trần thử lại của mail lỗi nằm ở nhánh 8: mỗi lượt gửi hỏng tăng `retry_count` lên 1, đủ 5 lần thì row thẳng FAILED, nhánh 3 không đẩy lại vào stream nữa. Đường **5b** của nhánh 5 chỉ là lưới bảo vệ bổ sung ở tầng Redis cho trường hợp cùng một Stream entry bị giao lại quá số lần cho phép; nó không phải bộ đếm retry tổng của outbox event.

### Nhánh 7 — POST sang Brevo kèm idempotencyKey

**Chức năng:**
- Gửi mail: `HttpMailSender` POST nội dung mail sang Brevo (`/v3/smtp/email`), xác thực bằng header `api-key` (Brevo dùng `api-key`, không phải `Bearer`).

- Chống gửi trùng: idempotencyKey lấy từ payload được nhét vào object `headers` của body dưới 2 tên — `idempotencyKey` để Brevo tự chặn gửi trùng, và `X-Mailin-custom` để key này xuất hiện kèm trong mọi sự kiện Brevo POST về webhook (nhánh 10–12). Sự kiện được lưu vào bảng `email_webhook_event` kèm key, nên sau này tra bảng là biết mail đã từng tới Brevo hay chưa — dùng khi phải gửi lại (xem Nhánh nào xử lý).

- Tự thử lại — **phía server mình, không phải Brevo**: gặp lỗi tạm thời của Brevo (bị giới hạn tần suất `429`, hoặc lỗi phía họ `5xx`) thì chờ rồi POST lại, tối đa 3 lần (`mail.http.max-retries`). Thời gian chờ lần đầu 500ms rồi nhân đôi mỗi lần (500ms → 1s → 2s); khi Brevo trả về header báo bao lâu nữa mới được gửi lại thì chờ đúng con số đó, nhưng mỗi lần chờ tối đa 30 giây — nếu header rác/không đọc được thì bỏ qua, dùng chờ thường. Brevo chỉ nhận request rồi trả lỗi — nó không gửi lại hộ mình, cũng không biết mình đã thử mấy lần.

- Đọc phản hồi của Brevo: trả mã `400` kèm báo key đã dùng (`duplicate_parameter`) nghĩa là mail này đã gửi thành công trước đó — coi như thành công, không thử nữa; các mã lỗi client khác (`4xx`) ném lỗi ngay, không thử lại.

**Vấn đề:**
- Vòng thử lại chạy ngay trong lúc gửi, nên trong suốt thời gian chờ rồi POST lại, worker chưa trả kết quả về và row vẫn đứng `PROCESSING` — thời điểm cập nhật không đổi. Mà nhánh 5 kết luận worker chết hay sống chính bằng dấu hiệu này: row đứng yên quá 10 phút. Worker còn sống nhưng đang chờ thử lại khi gửi mail cũng cho dấu hiệu y hệt, nhánh 5 không phân biệt được 2 ca, nên giữ worker càng lâu thì càng dễ bị kết luận oan là chết — row bị kéo về PENDING, nhánh 3 đẩy lại và mail chạy lần 2.

- Vấn đề kế tiếp là của 3 con số: **3 lần POST** (giới hạn thử lại của nhánh này), **30 giây** (chặn mỗi lần chờ giữa hai lần POST), và **10 phút** (ngưỡng của nhánh 5 — đứng yên lâu hơn thế là worker bị kết luận là chết). Quy tắc: tổng thời gian gửi một mail phải nhỏ hơn 10 phút, nếu không nhánh 5 tưởng worker chết và mail bị gửi 2 lần. Hiện tại vẫn an toàn: 3 lần POST với 2 lần chờ × 30 giây, cộng thời gian POST, cộng lại khoảng hơn 1 phút — nhỏ hơn nhiều so với 10 phút. Nhưng code không có chỗ nào buộc 3 con số này khớp nhau, chúng nằm rải rác ở 2 nhánh khác nhau: nếu một ngày ai đó tăng số lần POST hoặc tăng thời gian chờ lên quá lớn, quá trình gửi một mail có thể lâu hơn 10 phút, và khi đó mail sẽ bị gửi 2 lần — không có lỗi hay cảnh báo nào nhắc người đổi cấu hình nhớ tới con số 10 phút.

- Cũng cần biết: mail bị gửi 2 lần ở trên chỉ xảy ra khi lần POST thứ hai rơi vào khoảng 30 phút đầu, khi idempotencyKey của Brevo còn hiệu lực — Brevo trả `duplicate_parameter` (mã báo "key này đã dùng rồi") và lần POST này được coi như thành công, người nhận vẫn chỉ nhận 1 mail. Hại thật sự trong khoảng 30 phút đầu chỉ là mail bị chậm thêm khoảng 10 phút và log ghi ra dòng cảnh báo khiến người đọc log dễ nhầm là có sự cố. Mail trùng thật chỉ xảy ra ở trường hợp quá 30 phút — bullet cuối phần này.

- Các mã lỗi còn lại của Brevo (`4xx`, trừ `429` đã thử lại ở trên) ném ra ngay sau lần POST đầu, không thử lại trong vòng gửi — điều này hợp lý, vì nhóm này là lỗi do request của mình sai (api-key sai, nội dung mail sai định dạng), gửi lại cùng nội dung cũng nhận cùng lỗi. Vấn đề nằm ở chỗ: không có chỗ nào đánh dấu các lỗi này là "không sửa được", nên row vẫn đi đủ 5 lượt retry như lỗi thường (30 giây → 1 phút → 2 phút → 4 phút) rồi mới FAILED — tốn cả chục phút và nhiều lần gọi Brevo cho một mail mà biết chắc không bao giờ gửi được.

- Chống trùng không thể dựa một mình vào idempotencyKey vì key chỉ có hiệu lực 30 phút tại Brevo; quá 30 phút, POST lại cùng key thì Brevo coi là mail mới và không chặn nữa. Con đường rơi ra ngoài cửa sổ 30 phút: POST thành công nhưng app chết trước khi ghi `SENT` (kill -9, mất điện), nhánh 5d đẩy row về PENDING khi app sống lại, và nếu đến lúc gửi lại đã quá 30 phút kể từ lần đầu thì lần POST này thành mail mới — người nhận nhận 2 mail. Hiếm khi xảy ra vì phải chết đúng khoảnh khắc giữa POST và ghi `SENT` rồi chết đủ lâu, nhưng một khi xảy ra thì trùng với người nhận mà không có lỗi nào báo ra.

**Nhánh nào xử lý:**
- Worker bị giữ lâu và ngưỡng stale: không nhánh nào kiểm tra chủ động — chỉ trông vào việc các giá trị cấu hình khớp nhau (đã tính ở Vấn đề). Nếu lỡ vượt ngưỡng thì hậu quả được làm dịu 2 lớp có sẵn: TTL 30 phút của Brevo chặn POST trùng (chi tiết ở bullet TTL dưới), và consumer ghi log khi phát hiện nghi trùng. Còn lại là không có cảnh báo chủ động khi cấu hình bị đổi.

- Lỗi `4xx` không thử lại trong vòng gửi: đi đường chung như mọi lỗi khác — nhánh 8 đưa row về PENDING, nhánh 3 đẩy lại. Hệ quả: với lỗi không bao giờ gửi được (dữ liệu mail sai) hệ thống vẫn tốn đủ 5 lượt rồi mới FAILED, vì không có chỗ nào phân biệt lỗi sửa được với lỗi không sửa được (đã nêu ở Vấn đề).

- Tổng số lần gọi Brevo có trần: mỗi lượt retry của outbox gọi tối đa 3 lần POST (`mail.http.max-retries` đếm tổng số lần, gồm cả lần đầu, không phải 1 lần chính + 3 lần thử lại), và nhánh 8 chặn ở 5 lượt hỏng → tệ nhất 5 × 3 = **15 lần gọi Brevo cho một mail** rồi mới chịu dừng.

- Fail hẳn: nhánh 8 đưa row về PENDING, nhánh 3 đẩy lại stream, hỏng đủ 5 lần → row FAILED, không ai đẩy nữa. Message cũ trong PEL được nhánh 5c dọn. Row chuyển FAILED không có nghĩa là message tương ứng chắc chắn được đưa vào Redis DLQ: FAILED là điểm kết thúc chính của outbox event, còn DLQ là lưới bảo vệ phụ cho từng Redis entry.

- TTL của idempotencyKey: chặn bằng 2 lớp, mỗi lớp phủ một khoảng thời gian.
  - Dưới 30 phút: TTL của Brevo — POST lại cùng key trả `duplicate_parameter`, nhánh 7 coi như thành công (xem Chức năng). Không cần code gì thêm.
  - Từ 30 phút trở đi: trước khi POST, handler tra bảng `email_webhook_event` xem đã có sự kiện nào mang `X-Mailin-custom` trùng key chưa. Có = mail đã tới Brevo lần trước → bỏ qua gửi, return để consumer ghi `SENT` như gửi thành công; chưa có → POST như thường. Vì sao tra bảng này: mỗi sự kiện Brevo POST về đều mang key nên chỉ cần một tra cứu, không cần biết message-id hay lọc loại sự kiện; và sự kiện nằm trong DB của mình nên không bị giới hạn 30 phút như TTL của Brevo.
  - Khoảng hở còn lại: POST thành công xong app chết ngay, event webhook chưa kịp về DB thì guard chưa thấy gì, vẫn POST lại lần nữa — khoảng này không nhánh nào xử lý, được chấp nhận vì cần chết đúng khoảnh khắc đó.

### Nhánh 8 — Ghi kết quả: SENT khi gửi được, PENDING khi lỗi

**Chức năng:**
- Gửi thành công — nghĩa là Brevo đã nhận mail, gồm 2 trường hợp: handler POST sang Brevo ở lần chạy này và Brevo nhận; hoặc mail đã được Brevo nhận từ lần chạy trước nên lần này handler tra bảng `email_webhook_event` thấy key đã có, bỏ qua không POST lại (nhánh 7). Khi đó: update row sang `SENT` (xóa luôn `last_error`) rồi mới ACK message. Thứ tự này có chủ ý: update có guard `WHERE status = 'PROCESSING'`, đổi được dòng nghĩa là mình vẫn giữ quyền xử lý row, xong việc rồi mới ACK message. Nếu làm ngược lại (ACK trước, ghi sau), app chết giữa 2 bước thì Redis coi message đã xong, không ai nhặt lại, mà DB chưa ghi gì → row đứng vĩnh viễn `PROCESSING`, đường 5d kéo về gửi lại → người nhận nhận 2 mail. Lưu ý mức `SENT` chỉ tính tới cửa Brevo: mail sau đó có tới được hộp thư người nhận hay không do webhook `delivered` báo về (nhánh 10–12), lưu vào bảng riêng, không đổi được status của row.

- Gửi lỗi: KHÔNG ACK — message nằm lại PEL — và ghi kết quả lỗi vào row bằng một câu update duy nhất làm 4 việc cùng lúc: tăng `retry_count` lên 1; lưu `last_error`; đặt `next_retry_at` lùi xa dần theo số lần hỏng (30 giây × 2^n, tối đa 10 phút); quyết định trạng thái — hỏng đủ 5 lần (`max_retries`) thì `FAILED`, chưa đủ thì về `PENDING` để nhánh 3 đẩy lại vào stream. Gom một câu vì 4 việc phải xảy ra cùng lúc: thiếu một việc nào (ví dụ quên đặt `next_retry_at`) thì nhịp thử lại sai ngay — nhánh 3 đẩy mail lại vào stream sớm hơn dự tính, hoặc để `next_retry_at` kẹt ở tương lai thì nhánh 3 không bao giờ đẩy row đó đi nữa (nhánh 3 chỉ đẩy row `PENDING` đã tới hạn: `next_retry_at` là NULL hoặc đã qua).

- Trường hợp riêng: mail đã được Brevo nhận nhưng câu update `SENT` không đổi được dòng nào — nghĩa là row không còn `PROCESSING` → worker ghi log "nghi gửi trùng" và không ACK. "Không đổi được dòng nào" có 3 nghĩa: row đã `SENT` do luồng khác ghi trước, row đã `FAILED` do đường 5b, hoặc row vừa bị đường 5d kéo về `PENDING`. Đường đi cụ thể của ca "row đã `SENT`": worker A gửi mail chậm quá 10 phút → 5d kéo row về `PENDING` → nhánh 3 đẩy message mới → worker B claim và ghi `SENT` trước → A gửi xong, ghi `SENT` thì row đã `SENT` (markSent chỉ kiểm tra trạng thái row, không kiểm tra ai đang giữ). Muốn rơi vào ca này, row phải bị rời khỏi `PROCESSING` ngay trong lúc worker còn đang chạy — mà chỉ đường 5d làm được việc đó, nghĩa là 5d đã đoán oan worker chết (hoặc worker chạy một mail lâu hơn 10 phút). Redis tự giao lại message sau 60 giây không tạo ra ca này: đường chạy lại (5a) chỉ nhận row `PENDING`/`QUEUED`, gặp row `PROCESSING` là giành quyền thất bại nên giữ nguyên message trong PEL và không chạy handler lần hai (mục Nhánh phụ). Hậu quả: mail có thể đã bay 2 lần — TTL 30 phút của idempotencyKey (nhánh 7) chặn lần POST thứ hai trong khoảng đó; dòng log này là dấu hiệu duy nhất để người vận hành soi lại.

**Vấn đề:**
- Thứ tự "ghi `SENT` xong mới ACK" tạo ra một khoảng hở không tránh được: app chết đúng giữa 2 bước thì row đã `SENT` mà message còn nằm PEL. Mail không bị gửi lại vì đường chạy lại có tra DB trước (đường 5c, mục Nhánh phụ), nhưng message thừa phải chờ đủ 60 giây không ai nhận mới được dọn — chi phí chấp nhận được, không phải lỗi.

- Không ACK khi lỗi làm message cũ tiếp tục nằm trong PEL: mail lỗi được gửi lại bằng lượt đẩy mới của nhánh 3 (row về `PENDING` → XADD một Stream entry mới), còn message cũ không phải đường retry chính. Sau khi outbox row đạt `SENT`/`FAILED` và đủ điều kiện stale, message cũ thông thường được ACK dọn theo đường 5c. Nó chỉ đi vào DLQ theo đường 5b trong trường hợp đặc biệt: chính Redis entry đó được đưa lại vào consumer với `deliveryCount` đã đạt ngưỡng.

- Dễ gộp nhầm 2 bộ đếm "số lần": `retry_count` trong DB đếm số lượt outbox hỏng tổng cộng, dùng chung cho lỗi đẩy Redis (nhánh 3) lẫn lỗi gửi mail (nhánh này), trần 5 lần → `FAILED`; còn `deliveryCount` do Redis lưu riêng cho từng Stream entry và tăng khi entry đó được giao/XCLAIM lại. Cái chặn retry vô hạn của mail lỗi là `retry_count`: mỗi lượt polling retry dùng XADD tạo entry mới, nên `deliveryCount` của entry mới bắt đầu lại từ 1.

**Nhánh nào xử lý:**
- Khoảng hở "đã `SENT` nhưng message còn PEL" → đường **5c** dọn (chi tiết ở mục "Nhánh phụ 5a–5d" ngay dưới).
- Mail lỗi retry thế nào → nhánh 3 (lượt đẩy mới), không phải đường 5a; trần số lần và nhịp lùi xa dần đã ghi ở nhánh 6.
- Guard `WHERE status = 'PROCESSING'` nằm ở cả hai câu update (ghi `SENT` lẫn ghi lỗi) — luồng tới sau không ghi đè kết quả của luồng tới trước, kể cả chiều "luồng lỗi ghi đè lên row đã `SENT`". Case "ghi `SENT` không đổi được dòng" ở trên chính là ca guard chặn; hậu quả được làm dịu bởi TTL của Brevo (nhánh 7) và log tự phát hiện ở Chức năng.

### Nhánh phụ 5a–5d — bốn đường xử lý của PendingReclaimer

Nhánh 5 quét được message kẹt và tra được trạng thái row trong DB (máy móc chung ở nhánh 5). Từ trạng thái đó chia 4 đường xử lý. Trình bày lần lượt 5a → 5d; mỗi đường ghi: làm gì — vì sao — vấn đề của chính đường đó.

> **Hai bộ đếm có phạm vi khác nhau:** `retry_count` trong bảng `outbox` là bộ đếm retry chính của toàn bộ event và tồn tại xuyên các lần polling XADD lại message. `deliveryCount` là bộ đếm riêng của từng Redis Stream entry. Vì vậy mail lỗi thông thường kết thúc ở `outbox.status = FAILED`, không nhất thiết có entry trong Redis DLQ.

**5a — Row chưa xong việc: chạy lại từ đầu.**
- Row đang QUEUED hoặc PROCESSING và đứng yên quá 10 phút → worker chết thật, mail chưa được gửi → gọi lại handler chạy từ đầu, như event mới.
- Thực tế gần như chỉ gặp row QUEUED: row PROCESSING đứng yên 10 phút đã bị đường 5d (chạy trước) kéo về PENDING hết — muốn rơi vào ca PROCESSING phải đúng khoảng hở giữa 2 phần, trường hợp hiếm.
- Row mới được cập nhật trong 10 phút → không làm gì cả, không bỏ message khỏi PEL — vì sao: worker sống nhưng xử chậm thì message này là đường cứu duy nhất, bỏ bây giờ mà worker chết sau đó là mất mail.
- Vấn đề 1 — cứu không trọn ca PROCESSING: ca này là lý do 5a tồn tại, nhưng bước giành quyền chạy lại chỉ nhận row đang PENDING hoặc QUEUED, gặp row PROCESSING là thất bại — code hiện giữ nguyên message trong PEL khi giành quyền thất bại, nhờ vậy message không bị mất. Việc cứu ca PROCESSING phải vòng qua đường 5d: đưa row về PENDING rồi nhánh 3 đẩy lại.
- Vấn đề 2 — entry mồ côi: row không tìm thấy (đã bị job dọn dữ liệu cũ xóa) thì message không bao giờ được dọn, mỗi lượt chiếm một chỗ trong cửa sổ 50 của nhánh 5 (xem mục Còn lại).
- Nhánh nào xử lý: chưa đường nào xử lý 2 vấn đề trên — được chấp nhận, ghi ở mục Còn lại.

**5b — Cùng một Redis entry hết lượt giao: chuyển DLQ.**
- Redis lưu `deliveryCount` riêng cho từng Stream entry. Khi entry được đưa lại vào `EventStreamConsumer` và có `deliveryCount >= maxRetries`, consumer không chạy handler nữa: nó sao chép entry sang `findjob:event-dlq`, chuyển outbox row sang FAILED rồi ACK entry khỏi stream chính.
- Đây là lưới bảo vệ ở tầng vận chuyển Redis, không phải cơ chế retry chính của mail. Khi handler gửi mail thất bại, row về PENDING và nhánh 3 XADD một Stream entry mới; entry mới có `deliveryCount` bắt đầu lại từ 1. Bộ đếm ngăn mail lỗi cố định bị thử vô hạn là `retry_count` trong bảng `outbox`.
- Vì vậy không phải mọi outbox row FAILED đều có entry trong Redis DLQ. Khi điều tra hoặc cứu thủ công phải kiểm tra cả row `outbox.status = FAILED` và stream `findjob:event-dlq`.
- Nhánh nào xử lý: không — DLQ hiện chỉ để soi và xử lý thủ công, chưa có cơ chế tự replay hoặc tự sửa message.

**5c — Row đã có kết quả cuối (SENT/FAILED): chỉ dọn message.**
- Message còn nằm PEL chỉ vì worker bị ngắt đúng lúc chưa kịp ACK, còn row đã có kết quả cuối → mail đã gửi xong → chỉ bỏ message khỏi PEL, không gọi lại handler — nhờ vậy mail không bị gửi lần hai.
- Vấn đề: message phải chờ đủ 60 giây không ai nhận (nhánh 5) mới được nhặt, nên khoảng "đã ghi SENT rồi mới bị ngắt" để message nằm vô dụng trong PEL thêm khoảng 1 phút.
- Nhánh nào xử lý: không cần thêm — chờ 60 giây là chấp nhận được.

**5d — Row PROCESSING bị bỏ rơi quá 10 phút: kéo về PENDING.**
- Quét các row đang PROCESSING mà không được cập nhật lần nào trong 10 phút, đưa về PENDING để nhánh 3 đẩy lại vào stream và nhánh 4 nhận như event mới. Vì sao: worker còn sống thì row luôn có cập nhật (nhận việc → PROCESSING, xong → SENT, lỗi → PENDING/FAILED), nên đứng yên 10 phút là dấu hiệu worker đã chết giữa chừng — không ai đưa nó đi tiếp là mail không bao giờ được gửi.
- Vấn đề 1 — đoán sai: worker sống nhưng xử lý một mail lâu hơn 10 phút (đang chờ thử lại khi gửi — nhánh 7) cũng cho dấu hiệu y hệt → bị kết luận oan là chết → mail chạy lần 2. Với cấu hình hiện tại, tổng thời gian gửi một mail chỉ khoảng hơn 1 phút nên biên này chưa xảy ra; nhưng 3 con số (3 lần POST, cap chờ 30 giây, ngưỡng 10 phút) nằm rải rác ở 2 nhánh, không có code nào buộc chúng khớp (chi tiết nhánh 7).
- Hậu quả khi bị đoán oan: lần POST thứ hai rơi trong 30 phút đầu, idempotencyKey của Brevo còn hiệu lực nên Brevo trả `duplicate_parameter` và lần POST đó coi như thành công — người nhận vẫn chỉ nhận 1 mail. Hại thật sự: mail chậm thêm khoảng 10 phút và consumer ghi log nghi trùng. Consumer đã có chốt chặn: khi ghi SENT mà row không còn PROCESSING nghĩa là người khác đã xử xong trước — luồng này thôi nhận việc, không ACK.
- Vấn đề 2 — message cũ của row: row về PENDING nhưng message cũ của lượt trước vẫn nằm PEL; nó được các lượt sau của nhánh 5 dọn theo đường 5c khi row đạt SENT/FAILED.
- Nhánh nào xử lý: hậu quả được làm dịu bởi TTL của Brevo và chốt chặn của consumer (chi tiết nhánh 7); không có cảnh báo chủ động khi cấu hình bị đổi.

### Nhánh 9 — Brevo nhận mail, giữ trạng thái để báo về sau

**Chức năng.** Nhánh 7 POST sang Brevo và không đọc response body (`toBodilessEntity()`). Không có
bước nào lưu message-id Brevo trả về. Từ đây trạng thái mail nằm ở Brevo; Brevo gọi webhook khi có
sự kiện.

**Vấn đề.** Row outbox không có cột nào giữ message-id của Brevo, nên không có foreign key hay phép
join trực tiếp bằng message-id với row trong bảng email_webhook_event. Brevo dùng message-id để định
danh mail trong mọi payload webhook.

**Nhánh nào xử lý.** idempotencyKey gửi trong header `X-Mailin-custom` ở nhánh 7 được Brevo trả lại trong
payload webhook, và nằm trong cột raw do nhánh 12 lưu. `EmailHandler` đã nối hai chiều ở tầng logic:
trước khi POST lại, nó gọi `existsByCustomHeader(idempotencyKey)` để tra trường này trong cột `raw`;
có event thì bỏ qua gửi lại. Đây là correlation bằng idempotencyKey, không phải SQL JOIN bằng
message-id.

### Nhánh 10 — Brevo POST sự kiện về webhook

**Chức năng.** `BrevoWebhookController.receive` nhận `POST /api/v1/webhooks/brevo`, endpoint public
trong `SecurityConfig`. So sánh header Authorization với `"Bearer " + mail.webhook-token`. Body nhận
dạng String để lưu nguyên văn. Trả mã: 401 khi token sai hoặc thiếu, 400 khi parse body lỗi, 429
khi `storeEvent` ném exception, 200 khi lưu xong hoặc bỏ qua.

**Vấn đề.** Endpoint public nên bất kỳ ai biết URL đều POST được sự kiện, kể cả sự kiện sai sự thật
(`delivered` cho mail chưa gửi, `hard_bounce` cho mail đã tới). Mã trả về quyết định Brevo có gửi
lại hay không: theo docs Brevo, mọi 4xx trừ 429 và mọi 5xx dừng retry và hủy event; 429 là mã duy
nhất Brevo retry, theo lịch 10 phút → 1 giờ → 2 giờ → 8 giờ.

**Nhánh nào xử lý.** Token chặn request không phải Brevo. Nhánh 12 chặn sự kiện trùng. 429 là mã duy nhất
còn giữ được cơ hội lưu event khi database lỗi; trả 200 khi lưu thất bại làm event mất, trả 5xx
cũng vậy.

### Nhánh 11 — Parse body thành event

**Chức năng.** Jackson đọc body thành record `BrevoWebhookEvent(event, email, message-id,
ts_event)`, có `@JsonIgnoreProperties(ignoreUnknown = true)`. `storeEvent` kiểm tra message-id và
event: thiếu một trong hai thì log warn và return, không ném lỗi.

**Vấn đề.** Field Brevo thêm sau này không gây lỗi parse vì `ignoreUnknown`. Event thiếu message-id
hoặc event thì không có khoá để lọc trùng, nên không lưu được vào bảng có UNIQUE theo
(message_id, event).

**Nhánh nào xử lý.** Endpoint vẫn trả 200 cho event bị bỏ qua, nên Brevo không gửi lại 4 lần một event
không lưu được.

### Nhánh 12 — INSERT ON CONFLICT (message_id, event) DO NOTHING

**Chức năng.** `EmailWebhookEventRepository.insertIfAbsent` chạy một câu native
`INSERT … ON CONFLICT (message_id, event) DO NOTHING`, trả 0 khi cặp đã tồn tại. Cột raw lưu nguyên
body. Bảng append-only, UNIQUE theo (message_id, event); job retention xóa row cũ hơn 90 ngày.

**Vấn đề.** UNIQUE theo cặp (message_id, event) chứ không theo message_id, vì một mail sinh nhiều
loại event và Brevo chỉ cam kết at-least-once nên cùng một event có thể được gửi lại. Bảng
append-only: row đã ghi không sửa được, và chiều nhận về không có DLQ.

**Nhánh nào xử lý.** `ON CONFLICT` chặn sự kiện trùng và loại bỏ khoảng giữa SELECT và INSERT khi hai
request cùng xử lý một event. Trả 429 ở nhánh 10 cho phép Brevo gửi lại khi database lỗi. Nếu
database lỗi liên tục và hết cả 4 lần Brevo retry thì event bị mất; hiện chưa có cơ chế nào xử lý
trường hợp này.

## Còn lại (chưa làm)

Những điểm đã biết nhưng CHƯA sửa — đọc để biết, đừng nhầm là đã xong:

- **Outbox chưa được nối vào nghiệp vụ thật.** `savePending` + publish `OutboxSavedEvent` hiện chỉ có duy nhất `OutboxTestService` gọi. `AuthServiceImplement` (OTP dòng 284/606/1344, welcome dòng 480) và `ApplicationService` (accepted/rejected dòng 428/432) vẫn gọi `EmailService` trực tiếp, sync trong request — không outbox, không retry, không idempotencyKey. Nhánh 1–2 là đường duy nhất đang chạy thật, nhưng chỉ có test controller đi qua nó.

- **Quét PEL cố định 50 entry từ đầu, không con trỏ.** `PendingReclaimer` XPENDING `Range.unbounded()` limit 50 — trả theo ID tăng dần, entry đầu bị skip (chưa đủ idle / row chưa đủ stale) thì vòng sau lại xét đúng nó. ≥50 entry đầu không đủ điều kiện là phần sau không bao giờ được nhìn tới. Con số 50 cũng hard-code. Tệ hơn khi lẫn entry mồ côi (row đã bị retention xóa — không bao giờ được ACK, xem mục Nhánh phụ, đường 5a) vì chúng chiếm vĩnh viễn slot ở đầu cửa sổ.

- **`maxRetries = 5` hard-code 3 nơi** (`Outbox` entity, `OutboxService.savePending`, fallback `getOrDefault` trong consumer), không có key config trong `application.yml` — đổi 1 nơi là 3 chỗ lệch nhau.

- **Không có test cho `PendingReclaimer`** (XCLAIM + `findStaleStatus` + phân nhánh status) — test duy nhất của module là error-boundary của `pollLoop`.

- **Chưa có công cụ cứu mail thất bại bằng tay.** Mail hết lượt retry thông thường nằm trong bảng `outbox` với status FAILED; chỉ một số lỗi tầng Redis mới có entry trong `findjob:event-dlq`. Khi làm chức năng vận hành/replay phải đọc cả hai nguồn và có chốt tránh gửi lại mail đã được Brevo nhận.
