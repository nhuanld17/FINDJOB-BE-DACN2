---
title: Fix A4 — Reclaimer check DB trước khi xử lý lại (XCLAIM trước, check DB sau)
date: 2026-09-13
tags:
  - plan
  - backend
  - email
  - outbox
  - reclaimer
status: approved-chua-trien-khai
aliases:
  - Fix reclaimer cướp message worker sống
related:
  - "[[EMAIL_REDIS_STREAM_OUTBOX_PLAN]]"
  - "[[EMAIL_IDEMPOTENCY_FIX_PLAN]]"
---

# EMAIL_RECLAIM_DB_CHECK_PLAN — Fix A4

## 0. Hai vấn đề đang giải quyết

### Vấn đề 1 (A4) — Reclaimer cướp + ACK message của worker còn SỐNG

**Mô tả:** `PendingReclaimer` quyết định một message là "bỏ hoang" chỉ dựa vào **idle-time của Redis** — idle quá `reclaimIdleMs` (60s) là XCLAIM. Nhưng idle của Redis chỉ tính từ *lần giao cuối* — nó **không biết** worker còn sống hay đã chết. Worker còn sống nhưng bị chặn > 60s (điển hình: sleep chờ retry Brevo 429 với `wait = x-sib-ratelimit-reset * 1000`, **không cap** — `HttpMailSender.java:87-89`; cũng có thể là GC pause, DB pool chờ) trông giống hệt worker chết.

**Kịch bản (timeline):**

1. Worker XREADGROUP nhận message → `claimProcessing` OK → row DB = `PROCESSING` → VT bắt đầu gọi Brevo.
2. Brevo trả 429 → VT vào `sleep(wait)` 90 giây (không cap). Message nằm trong PEL, idle tăng.
3. Sau 60s idle, reclaimer thấy "stale" → **XCLAIM** → ownership chuyển sang reclaimer. Worker không biết.
4. Reclaimer gọi `onMessage` → `claimProcessing(id)` **fail** (row đang `PROCESSING` — đúng thiết kế chống trùng) → theo code hiện tại (`EventStreamConsumer.onMessage`), nhánh "Skip ... -> ACK" → **XACK luôn**.
5. Message biến mất khỏi PEL **sau lưng worker đang cầm chạy**. VT vẫn đang gửi mail, XACK của worker sau đó vẫn hợp lệ (XACK không cần ownership) — nhưng mọi cơ chế cứu hộ phía Redis đã mất dấu message.

**Hậu quả:** luồng retry/rescue của Redis chết với message này. Nếu worker sau đó crash/deploy → rơi thẳng vào Vấn đề 2.

**Nguyên nhân gốc trong code:** (a) reclaimer phân biệt sống/chết bằng idle-time — nguồn thông tin sai; (b) `onMessage` gộp 2 ngữ cảnh trái nghĩa ("claim thua vì ai đó ĐANG xử lý" và "claim thua vì đã xong") vào một hành động: ACK.

### Vấn đề 2 — Row `PROCESSING` là ngõ cụt: process chết = mail mất vĩnh viễn

**Mô tả:** state machine 5 trạng thái có lưới cứu cho `PENDING` (polling), `QUEUED` (janitor 15 phút + polling) — nhưng **không có lưới nào cho `PROCESSING` khi process chết**. Đối chiếu grep toàn outbox module:

- `requeueStaleQueued` — chỉ cứu `QUEUED` (`OutboxRepository.java:42-47`)
- `lockPendingBatch` — chỉ lấy `PENDING` (`OutboxRepository.java:14-28`)
- `claimProcessing` — chỉ nhận từ `PENDING/QUEUED` (`OutboxRepository.java:78-83`)
- `revertToPendingWithError` — chỉ chạy khi consumer **còn sống** ném exception

**Kịch bản:** worker claim row (→ `PROCESSING`) → Brevo chấp nhận mail hoặc chưa gửi kịp → deploy/kill -9 → process chết, VT mất → row đứng yên ở `PROCESSING`. Polling không thấy (không phải PENDING), janitor không thấy (không phải QUEUED), claimProcessing không nhận (không phải PENDING/QUEUED) → **mãi mãi không ai cứu**. Mail chưa gửi đi = mất vĩnh viễn, mâu thuẫn trực tiếp với cam kết "không mất" của kiến trúc.

**Ghi chú:** bảng failure mode #1–10 trong `EMAIL_REDIS_STREAM_OUTBOX_PLAN` chỉ phủ "crash *sau khi* Brevo nhận" (redelivery thấy SENT → chỉ ACK) — không phủ "crash *trước khi* gửi khi row đang PROCESSING".

### Hai vấn đề liên hệ nhau thế nào

Vấn đề 1 (A4) là **vết thương bề mặt** — message bị ACK khỏi tay worker sống. Vấn đề 2 là **chảy máu trong** — row `PROCESSING` không có lưới cứu. Một mình mỗi vấn đề đều có thể sống sót: không có ACK-oan thì message còn trong PEL → reclaimer nhặt lại; có lưới cho PROCESSING thì ACK-oan vô hại → row về PENDING sau vài phút. **Cả hai cùng xảy ra = mất mail.** Phương án ở mục 2 đóng cả hai bằng một cơ chế: hỏi DB xem row có thật sự bỏ hoang không trước khi reclaim — row sống thì không đụng, row chết thì reclaim lại mỗi chu kỳ (có retry + DLQ), nên không cần janitor riêng cho `PROCESSING`.

## 1. Nguyên nhân gốc chung

Cả hai vấn đề cùng một gốc: **hệ thống phân biệt "worker sống / worker chết" bằng nguồn thông tin sai.** Redis PEL chỉ biết idle-time — không thấy được virtual thread đang bận; code consumer lại gộp nhánh claim-fail thành ACK. **DB (`updated_at`) là nguồn duy nhất phản ánh hoạt động thật gần nhất của row** — cùng nguyên tắc "DB là truth" mà cả kiến trúc outbox đã chọn.

Vậy: trước khi quyết định reclaim + xử lý, **hỏi DB** — row này có thực sự bỏ hoang không?

## 2. Phương án cuối (chốt 2026-09-13, bản sửa lần 2 cùng ngày)

Trong `PendingReclaimer.reclaim()`, thêm bước check DB **SAU KHI XCLAIM** — vì `outboxId` chỉ nằm trong payload, mà payload chỉ đọc được sau claim:

1. Quét PEL như hiện tại (XPENDING) → lọc record idle > `reclaimIdleMs`.
2. XCLAIM tất cả record đó (giữ nguyên logic claim hiện tại) → đọc `outboxId` từ payload.
3. **MỚI:** hỏi DB **một lần** với `WHERE id IN (ids)` → trả về `(id, status)` của row bỏ hoang (`updated_at < now() - ngưỡng`), gồm cả SENT/FAILED để dọn PEL.
4. Quyết định theo status: `QUEUED/PROCESSING` → xử lý lại; `SENT/FAILED` → chỉ ACK dọn PEL; id vắng mặt → worker sống, không đụng gì.

> Lịch sử: bản đầu của plan check DB TRƯỚC claim bằng global SELECT toàn bảng — bị thay vì 2 lý do: (1) query `id IN` là PK lookup, rẻ và chắc hơn quét theo `status + updated_at` (không index); (2) check sau claim đọc được status mới nhất tại thời điểm quyết định.

### 2.1 Vì sao phương án này đúng

- **Worker sống, sleep chờ Brevo** → row `PROCESSING` nhưng `updated_at` mới → **không** vào danh sách → reclaimer bỏ qua → không XCLAIM-oan, không ACK-sau-lưng.
- **Worker chết thật** → `updated_at` đứng yên quá ngưỡng → vào danh sách → reclaim đúng con chết → `onMessage` xử lý lại → `claimProcessing` **thành công** (worker chết không cầm row nữa) → mail được gửi, **không kẹt `PROCESSING` mãi nữa**.
- **Row `QUEUED` kẹt** (entry bị trim/flush khỏi stream, janitor 15p chưa tới) → vào danh sách → reclaim + `claimProcessing` từ `QUEUED` → vẫn đúng state machine.
- **Cả 2 mặt của A4 được đóng bởi 1 cơ chế:** sống thì không bị cướp; chết thì bị reclaim lại mỗi chu kỳ 30s (có retry, có `deliveryCount`, có DLQ) — không cần janitor riêng cho `PROCESSING`.

### 2.2 Vì sao không chọn phương án khác

| Phương án bị loại | Lý do |
|---|---|
| Janitor `requeueStaleProcessing` (UPDATE PROCESSING kẹt → PENDING, đề xuất 2026-09-13 trước khi thấy phương án check-DB) | Đơn giản hơn (1 câu UPDATE) nhưng **để mặc** message bị ACK khỏi tay worker sống — lệnh Redis sai vẫn chạy mỗi ngày, DB chỉ chữa hậu quả sau. Check-DB chặn sai tại nguồn. Janitor vẫn có thể làm lớp defense-in-depth sau này nếu cần — không loại trừ vĩnh viễn. |
| ACK có điều kiện trong `onMessage` (chỉ ACK khi row SENT/FAILED) | Chữa được nhánh ACK-oan nhưng không chữa được việc XCLAIM sai từ đầu — worker sống vẫn mất quyền sở hữu message, phải đợi redelivery. Rẻ hơn nhưng là giảm nhẹ, không phải fix gốc. |
| Cap sleep 429 trong `HttpMailSender` | Chỉ làm cửa sổ hẹp lại (worker ngủ < 60s) — không đóng cửa sổ. Worker vẫn có thể bị chặn > 60s vì lý do khác (GC pause, DB pool chờ...). Giữ lại như hygiene fix riêng, không phải fix A4. |
| Global SELECT toàn bảng stale TRƯỚC claim (bản đầu của plan này) | Vẫn đúng logic (giao của 2 tập: record PEL idle ∩ row DB bỏ hoang) nhưng: (1) query theo `status + updated_at` không có index — PK lookup với `id IN` rẻ hơn; (2) check trước claim → status đọc được có thể cũ hơn status lúc claim. Đã thay bằng query `id IN` SAU claim. |

## 3. Thay đổi (3 file)

### 3.1 `OutboxRepository` + `OutboxService` — query trạng thái row bỏ hoang theo `id IN`

```java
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

`OutboxService` bọc thêm (đổi `Object[]` thô thành map id → status cho reclaimer dùng):

```java
/**
 * Hỏi DB MỘT LẦN cho danh sách id vừa XCLAIM: row nào đang bỏ hoang
 * (updated_at cũ hơn staleMinutes phút mà chưa xong).
 * Map trả về CHỈ chứa row bỏ hoang — id vắng mặt = worker sống đang giữ
 * (updated_at còn mới) hoặc row không tồn tại.
 */
@Transactional(readOnly = true)
public Map<Long, String> findStaleStatus(List<Long> ids, int staleMinutes) {
    if (ids.isEmpty()) return Map.of();
    Map<Long, String> result = new HashMap<>();
    for (Object[] row : outboxRepository.findStaleStatusByIds(ids, staleMinutes)) {
        result.put(((Number) row[0]).longValue(), (String) row[1]);
    }
    return result;
}
```

> [!note] Ngưỡng `staleMinutes`
> Phải **lớn hơn** `reclaimIdleMs` một khoảng đệm hợp lý. Đề xuất: `staleMinutes = 2` (2 phút) với `reclaimIdleMs = 60s` — tức là reclaimer phải thấy idle > 60s **và** DB xác nhận row đứng yên > 2 phút mới reclaim. Cấu hình qua `OutboxStreamProperties` thêm field `staleProcessingMinutes` (default 2), đưa vào `application.yml` cùng nhóm `app.outbox`.

> [!warning] Vì sao không dùng `claimed_at` riêng
> Có thể thiết kế cột `claimed_at` chỉ do `claimProcessing` ghi để chính xác hơn `updated_at` — nhưng cần migration V17 + sửa entity + sửa 2 query claim. `updated_at` đã có sẵn (`Outbox.java:138-139`), mọi UPDATE của module đều chạm nó, và **không có UPDATE nào khác đụng row outbox ngoài module này** → `updated_at` đủ đúng cho mục đích "row có còn ai đụng không". Nếu sau này phát hiện UPDATE lạ từ module khác → chuyển sang `claimed_at` (upgrade path, không phải fix ngay).

### 3.2 `PendingReclaimer` — code đầy đủ (thay toàn bộ file)

```java
package com.example.boilerplate.common.outbox.reclaimer;

import com.example.boilerplate.common.outbox.config.OutboxStreamConfig;
import com.example.boilerplate.common.outbox.config.OutboxStreamProperties;
import com.example.boilerplate.common.outbox.consumer.EventStreamConsumer;
import com.example.boilerplate.common.outbox.service.OutboxService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.RedisStreamCommands;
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

/**
 * Reclaimer: mỗi 30s quét PEL, XCLAIM các record idle quá reclaimIdleMs,
 * rồi hỏi DB xem row tương ứng còn "ai giữ" không trước khi quyết định:
 * - worker sống (updated_at còn mới) → không đụng gì, worker tự XACK sau.
 * - row đã SENT/FAILED → chỉ XACK dọn PEL (crash giữa markSent và XACK).
 * - worker chết thật (QUEUED/PROCESSING đứng yên quá staleProcessingMinutes)
 *   → onMessage xử lý lại; deliveryCount/maxRetries/DLQ do processRecord lo.
 * - DB lỗi → không đụng gì cả (fail-safe), lượt sau quyết định đúng.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class PendingReclaimer {

    private static final String CONSUMER_NAME = OutboxStreamConfig.CONSUMER_NAME;
    private final StringRedisTemplate stringRedisTemplate;
    private final OutboxStreamProperties outboxStreamProperties;
    private final EventStreamConsumer eventStreamConsumer;
    private final OutboxService outboxService;

    // Chạy nền mỗi 30 giây
    @Scheduled(fixedDelayString = "${app.outbox.reclaim-interval-ms:30000}")
    public void reclaim() {
        var ops = stringRedisTemplate.opsForStream();
        String streamKey = outboxStreamProperties.streamKey();
        String consumerGroup = outboxStreamProperties.consumerGroup();

        // ===== GIAI ĐOẠN 0 — quét PEL =====
        // Lấy tối đa 50 message đang nằm trong PEL (không giới hạn khoảng ID).
        // Spring API không hỗ trợ lọc theo idle trực tiếp — lấy toàn bộ rồi lọc
        // ở vòng lặp bên dưới theo reclaimIdleMs (mặc định 60 giây).
        PendingMessages pendings;
        try {
            pendings = ops.pending(streamKey, consumerGroup, Range.unbounded(), 50);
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

        // ===== GIAI ĐOẠN 1 — XCLAIM mọi record idle quá hạn, gom lại =====
        List<MapRecord<String, String, String>> claimed = new ArrayList<>();

        for (PendingMessage pendingMessage : pendings) {
            // Bỏ qua nếu message vừa mới được deliver (idle < reclaimIdleMs)
            if (pendingMessage.getElapsedTimeSinceLastDelivery().toMillis()
                    < outboxStreamProperties.reclaimIdleMs()) {
                continue;   // mới được deliver — đang có người xử lý
            }

            List<MapRecord<String, Object, Object>> reclaimed = ops.claim(
                    streamKey, consumerGroup, CONSUMER_NAME,
                    Duration.ofMillis(outboxStreamProperties.reclaimIdleMs()),
                    pendingMessage.getId());
            if (reclaimed.isEmpty()) {
                continue;
            }

            // Ép kiểu <String, Object, Object> → <String, String, String>
            // (giá trị đều là chuỗi vì dùng StringRedisTemplate),
            // giữ nguyên ID để XACK dọn dẹp đúng entry
            claimed.add(reclaimed.getFirst()
                    .mapEntries(entry -> Map.entry(
                            String.valueOf(entry.getKey()),
                            String.valueOf(entry.getValue())))
                    .withId(reclaimed.getFirst().getId()));
        }

        if (claimed.isEmpty()) return;

        // ===== GIAI ĐOẠN 2 — hỏi DB MỘT LẦN cho tất cả id vừa claim =====
        // outboxId nằm sẵn trong payload của MapRecord (XADD đã ghi field "outboxId")
        List<Long> ids = claimed.stream()
                .map(r -> Long.parseLong(r.getValue().get("outboxId")))
                .toList();
        Map<Long, String> staleStatus;
        try {
            staleStatus = outboxService.findStaleStatus(ids,
                    outboxStreamProperties.staleProcessingMinutes());
        } catch (Exception ex) {
            // DB lỗi → không biết ai sống ai chết → KHÔNG đụng gì: không onMessage,
            // không ACK, không DLQ. Message nằm yên trong PEL (của reclaimer),
            // lượt sau (30s) khi DB sống lại sẽ được quyết định đúng.
            log.warn("DB lỗi, bỏ qua lượt reclaim: {}", ex.getMessage());
            return;
        }

        // ===== GIAI ĐOẠN 3 — quyết định theo status DB trả về =====
        // deliveryCount/maxRetries KHÔNG check ở đây: processRecord bên trong
        // onMessage đã tự check deliveryCount >= maxRetries → DLQ + markFailed + ACK.
        for (MapRecord<String, String, String> record : claimed) {
            long outboxId = Long.parseLong(record.getValue().get("outboxId"));
            String status = staleStatus.get(outboxId);

            if (status == null) {
                // id không có trong danh sách = worker còn sống: nó đã kịp đổi
                // status row (claimProcessing → PROCESSING, nên updated_at còn mới).
                // → Đừng đụng: worker sẽ tự markSent + XACK khi làm xong.
                log.debug("Outbox={} idle quá hạn nhưng DB cập nhật gần đây — worker sống, bỏ qua",
                        outboxId);

            } else if (status.equals("SENT") || status.equals("FAILED")) {
                // Crash giữa markSent/markFailed và XACK → message thừa trong PEL.
                // Chỉ ACK dọn dẹp, KHÔNG xử lý lại (mail đã gửi / đã bỏ cuộc rồi).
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

> [!important] Vì sao phải XCLAIM trước mới biết `outboxId`
> `outboxId` nằm trong payload, payload chỉ đọc được sau XCLAIM; PEL record (`PendingMessage`) không chứa payload. Đã cân nhắc:
>
> - **(a)** Đọc `outboxId` từ `XPENDING` (field `outboxId` đã có sẵn ở XADD) → **XPENDING không trả fields** → không được.
> - **(b)** Global SELECT toàn bảng stale TRƯỚC claim (bản đầu của plan) → đúng logic nhưng query `status + updated_at` không index, và status đọc trước claim có thể cũ → đã thay bằng `id IN` sau claim.
> - **(c) Claim trước, quyết định sau — bản chốt.** Worker sống bị "đổi chủ trên giấy" (XCLAIM-oan ownership) nhưng KHÔNG bị cướp việc xử lý, KHÔNG bị ACK sau lưng — luồng mail nguyên vẹn. Redis không có unclaim/un-ACK nên không có cách sạch hơn mà không đổi protocol.
>
> Nếu sau này muốn ownership sạch hoàn toàn → đổi protocol: nhét `outboxId` vào stream entry ID hoặc stream riêng cho retry — nâng cấp lớn, không đáng cho bài toán hiện tại.

### 3.3 `OutboxStreamProperties` — thêm config

```java
/**
 * Thời gian (phút) một row PROCESSING bị coi là bỏ rơi: tính từ lần UPDATE cuối
 * của row (updated_at — với row PROCESSING thường là lúc claimProcessing chuyển
 * nó sang trạng thái này) tới hiện tại mà không có UPDATE nào chạm tới,
 * nghĩa là worker giữ row đã chết thật → reclaimer reclaim.
 * Phải lớn hơn reclaimIdleMs/60 đủ nhiều để có đệm (worker sống sleep chờ Brevo
 * không bị cướp việc). Mặc định: 2 phút.
 */
int staleProcessingMinutes
```

`application.yml` thêm:

```yaml
app:
  outbox:
    stale-processing-minutes: ${OUTBOX_STALE_PROCESSING_MIN:2}
```

## 4. Ý nghĩa và giới hạn

- **Đóng mặt 1 của A4** — ACK-oan sau lưng worker sống: không còn xảy ra với case phổ biến nhất (worker sleep chờ Brevo).
- **Đóng mặt 2 của A4** — row `PROCESSING` kẹt mãi sau crash: row chết được reclaimer nhặt lại mỗi chu kỳ, có retry + DLQ, **không cần janitor riêng**.
- **Đóng lỗ hổng PEL treo:** crash giữa `markSent`/`markFailed` và XACK để lại message thừa trong PEL mãi — bản cũ loại SENT/FAILED khỏi query nên không ai ACK chúng. Giờ nhánh `SENT/FAILED` chỉ ACK dọn dẹp.
- **Cửa sổ race còn lại (nhỏ, chấp nhận):** giữa lúc query DB và lúc `onMessage`, worker sống có thể vừa xong việc (`markSent` → row đổi PROCESSING→SENT). Reclaimer gọi `onMessage` → `claimProcessing` fail → ACK. Đây là ACK *đúng* (mail đã gửi, chỉ dọn message thừa) — **không mất mail, không gửi trùng**. Chỉ cần biết: nó tồn tại, là trường hợp lành tính.
- **DB lỗi → fail-safe:** không biết ai sống ai chết thì không reclaim gì cả — ưu tiên an toàn hơn là ưu tiên throughput. Row chết vẫn được nhặt ở lượt sau.
- **Throughput chi phí:** +1 query SELECT mỗi chu kỳ 30s, và chỉ khi có record được claim — `WHERE id IN (≤50 id)` là PK lookup, không cần index mới, không cần lo full scan.

## 5. Kiểm chứng

- [ ] `mvnw compile` pass
- [ ] Unit test `findStaleStatusByIds`: row PROCESSING/QUEUED mới (updated_at gần) → không có trong kết quả; row kẹt > 2 phút → có với status đúng; row SENT kẹt > 2 phút → có (phục vụ ACK dọn PEL)
- [ ] Integration test / kill-test thủ công:
  - Worker giả lập sleep 90s (giả Brevo chậm) → reclaimer **không** `onMessage` message của nó, worker xong → SENT bình thường
  - Kill -9 process khi row PROCESSING → 2 phút sau reclaimer claim + gửi lại mail thành công
  - DB chết tạm thời → reclaimer bỏ lượt, log warn, không crash
  - Giả lập crash giữa `markSent` và XACK (row SENT, message còn PEL) → chu kỳ reclaimer sau ACK dọn, KHÔNG gửi lại mail

## 6. Trạng thái

| Bước | Việc | Trạng thái |
|---|---|---|
| 1 | Thiết kế phương án (check DB SAU claim, query `id IN`, có nhánh ACK dọn SENT/FAILED) | ✅ xong (2026-09-13, bản chốt) |
| 2 | Implement: query + reclaimer filter + config | ⏳ chờ |
| 3 | `mvnw compile` + unit test | ⏳ chờ |
| 4 | Kill-test thủ công (2 case: worker sống, worker chết) | ⏳ chờ |
