package com.example.boilerplate.common.outbox.reclaimer;

import com.example.boilerplate.common.outbox.config.OutboxStreamConfig;
import com.example.boilerplate.common.outbox.config.OutboxStreamProperties;
import com.example.boilerplate.common.outbox.consumer.EventStreamConsumer;
import com.example.boilerplate.common.outbox.service.OutboxService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.RedisSystemException;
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

@Component
@RequiredArgsConstructor
@Slf4j
public class PendingReclaimer {

    /**
     * Tên consumer Redis của reclaimer — dùng chung định danh instance (xem
     * OutboxStreamConfig.INSTANCE_NAME). XCLAIM tự tạo consumer này nếu chưa
     * tồn tại; tách khỏi workerName (-wN) để PEL của reclaimer dễ truy vết.
     */
    private static final String RECLAIMER_CONSUMER_NAME = OutboxStreamConfig.INSTANCE_NAME;
    private final StringRedisTemplate stringRedisTemplate;
    private final OutboxStreamProperties outboxStreamProperties;
    private final EventStreamConsumer eventStreamConsumer;
    private final OutboxService outboxService;

    // Chạy nền mỗi 30 giây
    @Scheduled(fixedDelayString = "${app.outbox.reclaim-interval-ms:30000}")
    public void reclaim() {
        // Lưới cứu: row PROCESSING bị worker chết bỏ rơi (crash/kill -9 giữa chừng)
        // → PENDING, để polling scheduler đẩy lại stream. Phải chạy TRƯỚC quét PEL:
        // row vừa về PENDING thì đường claim bình thường xử lý được, không cần
        // đụng guard của claimProcessing.
        int requeued = outboxService.requeueStaleProcessing(
                outboxStreamProperties.staleProcessingMinutes());
        if (requeued > 0) {
            log.warn("[RECLAIM] Requeue {} row PROCESSING stale → PENDING (worker chết)", requeued);
        }

        var ops = stringRedisTemplate.opsForStream();
        String streamKey = outboxStreamProperties.streamKey();
        String consumerGroup = outboxStreamProperties.consumerGroup();

        // Lấy tối đa 50 message đang nằm trong PEL (không giới hạn khoảng ID).
        // Spring API không hỗ trợ lọc theo idle trực tiếp — lấy toàn bộ rồi lọc
        // ở vòng lặp bên dưới theo reclaimIdleMs (mặc định 60 giây).
        PendingMessages pendings;
        try {
            pendings = ops.pending(
                    // tên Redis Stream mà ta muốn kiểm tra.
                    streamKey,
                    // Consumer Group cần kiểm tra Pending.
                    consumerGroup,
                    // phạm vi ID của message cần lấy: Không giới hạn khoảng ID.
                    // lấy Pending Entry từ đầu đến cuối, thay vì: Range.closed("1000-0", "2000-0")
                    Range.unbounded(),
                    50                  // số lượng Pending Entry tối đa muốn lấy.
            );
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

        // Các record vừa XCLAIM thành công (đã ép Map<Object,Object> → Map<String,String>).
        // Phải claim TRƯỚC rồi mới đọc payload: XPENDING chỉ trả metadata
        // (ID, consumer, idle time, delivery count) chứ không trả body,
        // nên muốn đọc outboxId thì bắt buộc phải claim (hoặc XRANGE) trước.
        List<MapRecord<String, String, String>> claimed = new ArrayList<>();

        for(PendingMessage pendingMessage : pendings) {

            // nếu PendingMessage chưa chờ đủ lâu để reclaim thì bỏ qua
            if (pendingMessage.getElapsedTimeSinceLastDelivery().toMillis() < outboxStreamProperties.reclaimIdleMs()) {
                continue; // chưa đủ thời gian chờ
            }

            // XCLAIM: giành quyền sở hữu message pending này về PEL của
            // RECLAIMER_CONSUMER_NAME (Redis tự tạo consumer nếu chưa tồn tại —
            // không cần đăng kí trước). min-idle-time là điều kiện để claim:
            // message phải idle quá reclaimIdleMs thì Redis mới cho chuyển quyền.
            // Sau lệnh này message thuộc reclaimer — thread @Scheduled bên dưới
            // xử lý + XACK luôn, workerName (-wN) không bao giờ đụng lại nó vì
            // XREADGROUP chỉ đọc message mới (" > "), không đọc PEL.
            List<MapRecord<String, Object, Object>> reclaimed = ops.claim(
                    streamKey, consumerGroup, RECLAIMER_CONSUMER_NAME,
                    Duration.ofMillis(outboxStreamProperties.reclaimIdleMs()),
                    pendingMessage.getId());

            if (reclaimed.isEmpty()) {
                continue;
            }

            // Ép kiểu của record về string và thêm vào danh sách claimed
            claimed.add(reclaimed.getFirst()
                    .mapEntries(entry -> Map.entry(
                            String.valueOf(entry.getKey()),
                            String.valueOf(entry.getValue())))
                    .withId(reclaimed.getFirst().getId()));
        }

        if (claimed.isEmpty()) {
            return;
        }

        // Tập outboxId của các record vừa claim, dùng để tra DB.
        // XCLAIM chỉ cho biết message đã idle quá lâu trong Redis, nhưng KHÔNG
        // chắc worker đã chết: worker có thể chỉ đang xử lý chậm (SMTP chậm,
        // GC pause...) trong khi DB vẫn được cập nhật. Nên bước tiếp theo phải
        // hỏi DB xem row nào reclaimer có thể xử lý: SENT/FAILED thì ACK dọn
        // ngay; QUEUED/PROCESSING chỉ xử lý khi đã đứng yên quá
        // staleProcessingMinutes.
        //
        // Entry thiếu/không parse được outboxId sẽ ném NumberFormatException ở đây
        // và hủy lượt reclaim — chấp nhận: stream được giữ sạch (không XADD rác;
        // thao tác tay qua redis-cli ngoài luồng bình thường phải tự chịu).
        List<Long> idsOfClaimRecords = claimed.stream()
                .map(r -> Long.parseLong(r.getValue().get("outboxId")))
                .toList();

        // Map<OutboxId, Status>
        Map<Long, String> reclaimableStatuses;

        try {
            // Truy DB: SENT/FAILED được trả về ngay để ACK dọn PEL;
            // QUEUED/PROCESSING chỉ được trả về khi đã đứng yên quá
            // staleProcessingMinutes. Id KHÔNG có trong Map = row active còn mới,
            // row PENDING hoặc row không tồn tại → bỏ qua ở lượt này.
            // Xử lý theo status:
            // - QUEUED: row chưa từng được cầm (entry stream có thể đã bị trim
            //   MAXLEN hoặc đẩy thất bại âm thầm) → xử lý lại từ đầu.
            // - PROCESSING: worker cầm row đã chết thật (crash/kill -9 giữa chừng)
            //   → không ai sẽ markSent nữa → xử lý lại (processRecord tự check
            //   deliveryCount → DLQ nếu hết lượt).
            // - SENT/FAILED: crash giữa markSent/markFailed và XACK → message
            //   thừa nằm lại PEL → chỉ cần ACK dọn dẹp, KHÔNG xử lý lại.
            reclaimableStatuses = outboxService.findReclaimableStatusesByIds(idsOfClaimRecords,
                    outboxStreamProperties.staleProcessingMinutes());
        } catch (Exception ex) {
            // DB lỗi -> hủy, chờ reclaim ở lượt sau
            log.warn("DB lỗi, bỏ qua lượt reclaim: {}", ex.getMessage());
            return;
        }

        // lặp qua danh sách từng Record cần được XCLAIM
        for (MapRecord<String, String, String > record : claimed) {
            long outboxId = Long.parseLong(record.getValue().get("outboxId"));
            String status = reclaimableStatuses.get(outboxId);

            if (status == null) {
                // Row active còn mới, đang PENDING hoặc không còn trong DB → bỏ qua.
                // (Cả row PROCESSING vừa được requeueStaleProcessing về PENDING
                // cũng rơi vào đây — row đã được nhặt bởi polling, message PEL
                // này sẽ được ACK dọn ở lượt reclaim sau khi row kịp SENT.)
                // Không đụng gì: nếu worker sống, nó tự markSent + XACK khi xong
                // (XACK chỉ cần id, không cần đúng consumer). Nếu thật ra worker
                // đã chết: idle tăng lại sau lần claim này (bị reset về 0) →
                // lượt reclaim sau claim lần nữa, lúc đó DB stale → xử lý/ACK.
                // ACK luôn thì worker chết sau đó là mất event (đã rời PEL).
                log.debug("Outbox={} idle quá hạn nhưng DB cập nhật gần đây — worker sống, bỏ qua",
                        outboxId);
            }

            // Nếu các event đã được xử lí hoặc fail mà vẫn còn nằm ở PEL
            // -> sau khi xử lí, lưu db nhưng ko kịp ack message -> ack ở đây lại
            else if (status.equals("SENT") || status.equals("FAILED")) {
                ops.acknowledge(streamKey, consumerGroup, record.getId());
                log.info("Outbox={} đã {} trước đó — ACK dọn PEL", outboxId, status);
            } else {
                // QUEUED: worker chưa từng cầm row (entry bị trim MAXLEN hoặc đẩy hụt âm thầm)
                //   → claimProcessing nhận được → chạy lại handler.
                // PROCESSING: claimProcessing CHỈ nhận PENDING/QUEUED, nên với row đang PROCESSING
                //   nó LUÔN thất bại → lượt này không chạy handler và KHÔNG ACK (onMessage không
                //   còn ACK mù) → message ở lại PEL để lượt sau xét lại, còn row sẽ được bước 1
                //   (requeueStaleProcessing) đưa về PENDING sau staleProcessingMinutes.
                // processRecord tự check deliveryCount → DLQ nếu hết lượt.
                boolean handled = eventStreamConsumer.onMessage(record);
                log.info("Reclaimed outbox {} (status {}) — {}", outboxId, status,
                        handled ? "đã claim và xử lý lại" : "không claim được, giữ nguyên PEL");
            }
        }
    }
}
