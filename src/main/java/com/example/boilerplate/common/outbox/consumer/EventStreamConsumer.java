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
 * 6. Thất bại -> recordHandlerFailure (revert PENDING + ghi lỗi + đếm retry_count,
 * cùng 1 câu UPDATE), ko ACK, để message ở lại PEL cho PendingReclaimer dọn sau.
 * Hỏng đủ max_retries lần (đếm xuyên các lượt đẩy lại, không phải deliveryCount
 * của từng message) -> row FAILED, thôi thử.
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

    // Vòng lặp poll của 1 worker - chạy trên thread riêng.
    //
    // ERROR BOUNDARY phải nằm TRONG while: task của worker chỉ được nộp 1 lần lúc app start
    // (OutboxWorkerManager.start), không ai nộp lại. Nếu exception thoát khỏi while thì pollLoop
    // return, worker đó ngừng poll vĩnh viễn cho tới khi restart app — một lần Redis/Hikari
    // chớp vài giây là mất 1/N năng lực gửi. Xem EMAIL_OUTBOX_WEBHOOK_FIX_PLAN.md mục A1.
    public void pollLoop(String workerName) {

        // Thời gian giờ để chạy tiếp lại consumer sau khi đọc message từ redis bị lỗi,
        // tránh
        long retryDelayMs = Math.max(1000, outboxStreamProperties.pollTimeoutMs());

        while (running) {
            try {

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
                // đồng thời cùng idempotencyKey, Brevo có thể không chặn được case này.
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

            } catch (Exception e) {
                // Lỗi tạm thời của dependency (Redis failover, Hikari cạn connection, timeout XACK)
                // chỉ được phép hỏng ĐÚNG lượt này. Không có catch ở đây thì exception thoát khỏi
                // while → task kết thúc → worker ngừng poll vĩnh viễn (không ai nộp lại task).
                // Message không bị mất: record chưa XACK vẫn nằm trong PEL, PendingReclaimer nhặt lại.
                log.error("[OUTBOX] worker={} lượt poll lỗi, thử lại sau {}ms",
                        workerName, retryDelayMs, e);
                try {
                    Thread.sleep(retryDelayMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;      // shutdown path: thoát ngay, không chờ hết backoff
                }
            }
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

    // ===== Đường 1 message — PendingReclaimer gọi (không còn ACK mù) =====
    //
    // Trả về true nếu đã claim được row và chạy handler xong (đã ACK khi thành công).
    // Trả về false nếu claim không được — lúc đó KHÔNG ACK, message nằm nguyên PEL.
    //
    // Vì sao không ACK khi claim fail: reclaimer gọi hàm này cho row QUEUED/PROCESSING.
    // - PROCESSING (worker đã claim rồi chết) → claimProcessing (chỉ nhận PENDING/QUEUED)
    //   LUÔN thất bại → ACK ở đây là vứt message khỏi PEL trong khi việc chưa xong,
    //   handler không chạy, và reclaimer không còn gì để nhặt ở lượt sau.
    // - QUEUED/PENDING → claim fail chỉ khi luồng khác vừa nhặt trước → cũng không được ACK.
    // Để nguyên PEL: idle reset về 0 nên lượt sau mới xét lại, và entry chỉ được ACK
    // dọn khi row đạt SENT/FAILED (nhánh 8).
    public boolean onMessage(MapRecord<String, String, String> mapRecord) {
        long outboxId = Long.parseLong(mapRecord.getValue().get("outboxId"));

        if (!outboxService.claimProcessing(outboxId)) {
            log.debug("[OUTBOX] Không claim được outbox={} (không ở PENDING/QUEUED) "
                    + "→ giữ nguyên PEL, không ACK", outboxId);
            return false;
        }

        if (processRecord(mapRecord)) {
            acknowledge(List.of(mapRecord.getId()));
        }
        return true;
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

            // đánh dấu đã xử lí record.
            // markSent là UPDATE có guard WHERE status = 'PROCESSING' → trả về false
            // nghĩa là row KHÔNG còn PROCESSING nữa (đã bị nhánh 5d kéo về PENDING rồi
            // luồng khác claim lại, hoặc đã SENT). Mail đã bay đi thật, nhưng việc ghi
            // "đã gửi" không thuộc về lượt này → đây là dấu hiệu gửi trùng, KHÔNG được
            // log SUCCESS và KHÔNG ACK để message còn lại PEL cho lượt sau quyết định.
            if (!outboxService.markSent(outboxId)) {
                log.error("[OUTBOX] outbox={} gửi xong nhưng markSent không đổi được dòng nào "
                        + "(row không còn PROCESSING) → nghi gửi trùng, KHÔNG ACK", outboxId);
                return false;
            }

            log.info("[OUTBOX] SUCCESS outbox={} → SENT + ACK", outboxId);

            return true;
        } catch (Exception e) {
            // Fail -> PROCESSING về PENDING + ghi lỗi + retry_count++ (1 lệnh UPDATE atomic).
            // Hỏng đủ max_retries lần -> row chuyển FAILED ngay trong lệnh đó, không thử nữa.
            // KHÔNG XACK — message nằm lại PEL chờ reclaimer dọn.
            log.error("Handle fail out={} - revert to PENDING (đếm retry_count), chờ reclaimer", outboxId, e);
            outboxService.recordHandlerFailure(outboxId, e.getMessage());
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
