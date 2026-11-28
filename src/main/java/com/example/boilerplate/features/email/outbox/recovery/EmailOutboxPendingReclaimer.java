package com.example.boilerplate.features.email.outbox.recovery;

import com.example.boilerplate.features.email.outbox.config.EmailOutboxProperties;
import com.example.boilerplate.features.email.outbox.consumer.EmailOutboxRecordParser;
import com.example.boilerplate.features.email.outbox.model.EmailRecoveryAction;
import com.example.boilerplate.features.email.outbox.producer.EmailOutboxStreamProducer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;

/**
 * Quét PEL (Pending Entries List) của consumer group và thu hồi những entry bị bỏ rơi.
 *
 * <p><b>Vì sao phải có.</b> Trong Redis Stream, khi một worker đọc entry bằng {@code XREADGROUP >},
 * entry chuyển vào PEL của group chứ chưa biến mất. Nó chỉ rời PEL khi worker đó {@code XACK} hoặc
 * khi bị process khác {@code XCLAIM} về. Nếu worker chết giữa chừng — JVM bị kill, mất mạng, pod bị
 * evict — entry nằm lại PEL vĩnh viễn và không worker nào đọc lại, vì {@code >} chỉ giao entry mới.
 * Đây chính là kiểu mất mail âm thầm: DB còn row {@code PROCESSING} hoặc {@code QUEUED} nhưng không
 * ai gửi tiếp.</p>
 *
 * <p>Reclaimer giải quyết bằng cách định kỳ đọc PEL theo từng trang, tìm entry có thời gian chờ đủ
 * lâu, {@code XCLAIM} về tên consumer riêng của nó, rồi hỏi PostgreSQL phải làm gì tiếp.</p>
 *
 * <p><b>Vì sao không gửi mail trực tiếp ở đây.</b> Reclaimer chạy như một scheduler độc lập; nếu nó
 * gọi Brevo thì sẽ có thêm một luồng gửi song song, phải tự lo lease, token, backoff — trùng lặp
 * toàn bộ logic của attempt. Thay vào đó nó chỉ trả row về {@code PENDING}; relay scheduler thấy row
 * tới hạn thì publish lại, và worker bình thường xử lý tiếp với đầy đủ retry policy.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EmailOutboxPendingReclaimer {

    private final StringRedisTemplate redisTemplate;
    private final EmailOutboxProperties properties;
    private final EmailOutboxRecoveryService recoveryService;
    private final EmailOutboxStreamProducer streamProducer;

    /**
     * ID cuối của trang {@code XPENDING} vừa đọc, dùng làm mốc cho trang kế tiếp.
     *
     * <p>Nếu luôn gọi {@code XPENDING - + COUNT batch}, mỗi chu kỳ lại đọc đúng
     * {@code batch} entry đầu tiên. Khi số entry kẹt nhiều hơn một batch, các entry phía sau không
     * bao giờ được nhìn tới — PEL "mắc kẹt ở trang đầu". Cursor buộc lần quét sau bắt đầu sau ID
     * cuối của lần trước.</p>
     *
     * <p>Chỉ giữ trong bộ nhớ: mất khi restart. Điều đó chấp nhận được vì quét lại từ đầu chỉ tốn
     * thêm vài vòng lặp, còn tính đúng đắn vẫn được bảo đảm bởi điều kiện trong câu UPDATE
     * PostgreSQL và bởi {@code XACK}. Cursor {@code null} nghĩa là "bắt đầu một vòng mới".</p>
     */
    private String pendingCursor;

    /**
     * Điểm vào của scheduler: mỗi lần chạy quét đúng một trang PEL.
     *
     * <p>Chạy một trang mỗi chu kỳ thay vì quét sạch cả PEL trong một lần để mỗi lượt giữ thời gian
     * chạy ngắn — scheduler không bị chiếm thread quá lâu khi PEL đang tồn đọng lớn, và các scheduler
     * khác (relay) vẫn có cơ hội chạy.</p>
     *
     * <p>{@code try/catch} bao quanh cả lượt quét là cố ý: Redis hoặc PostgreSQL có thể tạm thời
     * không truy cập được. Nếu để exception thoát ra, Spring sẽ log lỗi nhưng chu kỳ sau vẫn chạy;
     * điều quan trọng là <b>không</b> ACK gì trong trường hợp đó — entry còn trong PEL nên lần sau
     * vẫn được thấy. Bắt lỗi ở đây chỉ để log có ngữ cảnh và tránh stack trace lặp lại quá dày.</p>
     */
    @Scheduled(fixedDelayString = "${app.email-outbox.reclaimer-interval-ms:5000}")
    public void runRecoveryTask() {
        try {
            int recovered = recoverOnePage();
            if (recovered > 0) {
                log.info("Recovered {} abandoned Email Outbox entry(s)", recovered);
            }
        } catch (RuntimeException exception) {
            // Không ACK gì ở nhánh này: entry vẫn nằm trong PEL và sẽ được xét lại ở chu kỳ sau.
            log.error("Cannot scan Email Outbox pending entries", exception);
        }
    }

    /**
     * Đọc page PEL kế tiếp, XCLAIM các entry đủ idle rồi hòa giải từng entry.
     *
     * @return số entry đã được hòa giải và ACK thành công
     */
    int recoverOnePage() {
        // XPENDING trả về metadata (ID, consumer đang giữ, thời gian chờ) chứ không trả payload.
        // Nhờ vậy bước lọc "entry nào đủ lâu để thu hồi" rẻ, chưa cần XCLAIM.
        PendingMessages page = streamOperations().pending(
                properties.getStreamKey(),
                properties.getConsumerGroup(),
                pendingRange(),
                properties.getReclaimerBatchSize()
        );

        // Hết PEL: đóng vòng quét, chu kỳ sau bắt đầu lại từ đầu.
        if (page.isEmpty()) {
            pendingCursor = null;
            return 0;
        }

        // Ghi cursor TRƯỚC khi xử lý từng entry: một entry lỗi không được làm cả trang bị xét lại
        // mãi (page sau vẫn đi tiếp). Entry lỗi sẽ gặp lại khi cursor quay về đầu PEL, vì nó chưa
        // được ACK nên vẫn còn đó.
        pendingCursor = page.get(page.size() - 1).getIdAsString();

        // Trang ngắn hơn batch = đã tới cuối PEL; vòng sau quay lại từ đầu.
        if (page.size() < properties.getReclaimerBatchSize()) {
            pendingCursor = null;
        }

        // Chỉ entry đã chờ ít nhất bằng processingLease mới bị coi là bỏ rơi. Dùng chính lease của
        // business thay vì một ngưỡng riêng: worker vẫn còn quyền xử lý trong khoảng đó, thu hồi
        // sớm hơn sẽ khiến hai worker cùng gửi một email.
        List<RecordId> idleIds = new ArrayList<>();

        for (PendingMessage pending : page) {
            if (pending.getElapsedTimeSinceLastDelivery().compareTo(properties.getProcessingLease()) >= 0) {
                idleIds.add(pending.getId());
            }
        }

        // Cả trang còn quá mới: không XCLAIM, không đụng gì tới Redis ngoài lần XPENDING ở trên.
        if (idleIds.isEmpty()) {
            return 0;
        }

        // XCLAIM chuyển quyền giữ entry sang consumer riêng của reclaimer. minIdle truyền lại lease
        // để Redis tự kiểm tra lần nữa — phòng trường hợp entry vừa được worker thật ACK hoặc
        // redeliver ngay giữa lúc ta đọc XPENDING và lúc gọi XCLAIM.
        List<MapRecord<String, String, String>> claimed = streamOperations().claim(
                properties.getStreamKey(),
                properties.getConsumerGroup(),
                properties.getReclaimerConsumerName(),
                properties.getProcessingLease(),
                idleIds.toArray(RecordId[]::new)
        );

        // XCLAIM chỉ trả về những entry thực sự lấy được, nên danh sách có thể ngắn hơn idleIds.
        // Xử lý từng entry độc lập: một entry lỗi không chặn các entry còn lại.
        int recovered = 0;
        for (MapRecord<String, String, String> record : claimed) {
            if (recoverSafely(record)) {
                recovered++;
            }
        }

        return recovered;
    }

    /**
     * Dựng khoảng ID cho lần {@code XPENDING} kế tiếp.
     *
     * <p>Trang đầu dùng {@link Range#unbounded()} (ID {@code -} đến {@code +}). Các trang sau dùng
     * {@link Range#leftOpen} — mở bên trái nghĩa là <b>không</b> bao gồm mốc, nên ID cuối của trang
     * trước không bị đọc lại. Nếu dùng {@code leftClosed} thì mỗi trang sẽ lặp lại một entry và cứ
     * thế trôi chậm dần.</p>
     */
    private Range<String> pendingRange() {
        return pendingCursor == null
                ? Range.unbounded()
                : Range.leftOpen(pendingCursor, "+");
    }

    /**
     * Chạy recovery cho một entry, nuốt lỗi để các entry còn lại trong trang vẫn được xử lý.
     *
     * <p>Trả {@code false} khi có exception: entry chưa được ACK nên vẫn nằm trong PEL và sẽ gặp
     * lại ở vòng quét sau (cursor sẽ quay về đầu PEL khi tới cuối trang).</p>
     */
    private boolean recoverSafely(MapRecord<String, String, String> record) {
        try {
            return recover(record);
        } catch (RuntimeException exception) {
            // Không ACK: entry vẫn nằm trong PEL và sẽ được gặp lại sau khi cursor quay vòng.
            log.error("Cannot recover Email Outbox entry {}", record.getId(), exception);
            return false;
        }
    }

    /**
     * Xử lý một entry: đọc ID, hỏi PostgreSQL, rồi thực hiện đúng một hành động Redis.
     *
     * <p>Entry không đọc được ID bị coi là entry rác: không thể hỏi DB, cũng không nên ACK im lặng.
     * Nó được chép sang DLQ để còn bằng chứng, sau đó mới ACK bản gốc.</p>
     *
     * @return {@code true} nếu entry đã được ACK (dù qua DLQ hay không); {@code false} nếu phải giữ
     *         lại PEL
     */
    private boolean recover(MapRecord<String, String, String> record) {
        OptionalLong parsedOutboxId = EmailOutboxRecordParser.parseOutboxId(record);
        if (parsedOutboxId.isEmpty()) {
            moveToDlqThenAcknowledge(record, "MALFORMED_OUTBOX_ID");
            return true;
        }

        EmailRecoveryAction action = recoveryService.reconcile(
                parsedOutboxId.getAsLong()
        );
        return switch (action) {
            case ACK -> {
                // DB đã ở trạng thái an toàn; entry cũ hết giá trị.
                acknowledge(record);
                yield true;
            }
            case KEEP_IN_PEL -> {
                // Chưa quyết định được: lease còn hạn, hoặc row vừa bị worker khác đổi trạng thái
                // nên UPDATE sửa 0 dòng. Không ACK; entry vẫn trong PEL và gặp lại ở lần quét sau.
                // Chi tiết hai lý do: xem EmailRecoveryAction#KEEP_IN_PEL.
                yield false;
            }
            case MOVE_TO_TRANSPORT_DLQ -> {
                // Không có row để đối chiếu: giữ dấu vết entry rồi mới bỏ khỏi PEL.
                moveToDlqThenAcknowledge(record, "OUTBOX_ROW_NOT_FOUND");
                yield true;
            }
        };
    }

    /**
     * Chép entry sang transport DLQ rồi ACK bản gốc — đúng thứ tự này.
     *
     * <p>Nếu ACK trước rồi XADD sau mà XADD lỗi, entry đã rời PEL và dữ liệu mất hẳn. Làm ngược lại
     * thì trường hợp xấu nhất chỉ là entry bị chép hai lần vào DLQ (khi XADD thành công nhưng
     * XACK lỗi) — thừa dữ liệu, không mất dữ liệu.</p>
     */
    private void moveToDlqThenAcknowledge(
            MapRecord<String, String, String> record,
            String reason
    ) {
        streamProducer.pushToTransportDlq(record, reason);
        acknowledge(record);
    }

    /**
     * XACK entry khỏi PEL của consumer group hiện tại.
     *
     * <p>Cố ý không gọi {@code XDEL}: entry vẫn nằm trong stream gốc cho tới khi có ai đó trim
     * {@code MAXLEN}. Xoá entry khỏi stream sẽ làm mất khả năng điều tra và khiến các consumer khác
     * trong group đọc lại lịch sử bị hụt dữ liệu.</p>
     */
    private void acknowledge(MapRecord<String, String, String> record) {
        streamOperations().acknowledge(
                properties.getStreamKey(),
                properties.getConsumerGroup(),
                record.getId()
        );
    }

    /** Gom một chỗ tạo thao tác stream để các method trên không phải lặp lại. */
    private StreamOperations<String, String, String> streamOperations() {
        return redisTemplate.opsForStream();
    }
}
