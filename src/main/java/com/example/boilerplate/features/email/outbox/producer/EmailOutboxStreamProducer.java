package com.example.boilerplate.features.email.outbox.producer;

import com.example.boilerplate.features.email.outbox.config.EmailOutboxProperties;
import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StringRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Ghi entry vào Redis Stream của hệ Email Outbox.
 *
 * <p>Class có hai nhiệm vụ tách biệt và không được lẫn vào nhau:</p>
 *
 * <ul>
 *   <li>{@link #pushEmailToRedis}: đưa một row còn sống vào stream chính để worker gửi mail;</li>
 *   <li>{@link #pushToTransportDlq}: chép một entry hỏng sang stream DLQ để lưu dấu vết.</li>
 * </ul>
 *
 * <p>Producer chỉ XADD. Nó không XACK, không claim, không quyết định entry nào bị bỏ. Nhờ vậy thứ tự
 * "ghi xong rồi mới xử lý tiếp" luôn nằm ở caller, nơi nhìn thấy được cả hai bước.</p>
 */
@Component
@RequiredArgsConstructor
public class EmailOutboxStreamProducer {

    /** Client Redis dùng để XADD entry vào Stream. */
    private final StringRedisTemplate redisTemplate;

    /** Cấu hình chứa stream key của outbox. */
    private final EmailOutboxProperties properties;

    /**
     * Tạo một Redis Stream entry cho outbox row đã persist.
     *
     * <p>Entry chỉ mang định danh. Payload, retry policy và trạng thái vẫn được đọc
     * từ PostgreSQL để Redis không trở thành nguồn sự thật thứ hai.</p>
     *
     * @param outbox row cần đưa sang Stream
     * @return Redis record ID do XADD tạo
     * @throws NullPointerException nếu outbox chưa có database ID
     * @throws IllegalStateException nếu Redis không trả record ID
     */
    public RecordId pushEmailToRedis(EmailOutbox outbox) {
        Objects.requireNonNull(outbox, "outbox must not be null");
        Long outboxId = Objects.requireNonNull(outbox.getId(), "outbox.id must not be null");

        // Record chỉ mang hai trường định danh, không mang nội dung email. Payload thật nằm trong
        // cột payload của PostgreSQL, nên nếu ai đó sửa row giữa hai lần thử thì lần sau tự động
        // dùng bản mới. Nếu chép nội dung vào Redis, bản sao trong stream sẽ cũ dần và trở thành
        // nguồn sự thật thứ hai. withStreamKey gắn luôn key đích để lần add() bên dưới không cần
        // truyền lại.
        StringRecord record = StringRecord.of(Map.of(
                "outboxId", outboxId.toString(),
                "eventType", outbox.getEventType()
        )).withStreamKey(properties.getStreamKey());

        // XADD. Trả về null nghĩa là Redis không cấp được ID — coi là thất bại, không được im lặng
        // cho qua vì caller dựa vào việc "có ID" để biết row đã thực sự vào stream hay chưa.
        RecordId recordId = redisTemplate.opsForStream().add(record);

        if (recordId == null) {
            throw new IllegalStateException("Redis ADD returned no record ID");
        }

        return recordId;
    }

    /**
     * Chép một entry không thể xử lý sang transport DLQ.
     *
     * <p>"Transport DLQ" là nơi chứa lỗi thuộc lớp vận chuyển: entry không đọc được
     * {@code outboxId}, hoặc đọc được nhưng không còn row PostgreSQL nào để đối chiếu. Nó <b>không</b>
     * phải nơi chứa lỗi gửi mail của Brevo — lỗi gửi đã có trạng thái {@code FAILED} trong DB và
     * không phải việc của Redis.</p>
     *
     * <p><b>Caller chỉ được ACK entry gốc sau khi method này trả về bình thường.</b> Nếu XADD DLQ
     * ném lỗi mà caller vẫn ACK thì entry biến mất khỏi PEL và không còn dấu vết ở bất kỳ đâu.</p>
     *
     * <p>Entry DLQ giữ cả định danh nguồn lẫn toàn bộ field gốc, nên khi điều tra chỉ cần đọc DLQ là
     * đủ — không phải đi tìm lại stream gốc, vốn có thể đã bị trim mất.</p>
     *
     * @param original entry PEL đang bị coi là không xử lý được
     * @param reason mã lý do ngắn, ghi vào field {@code reason} để lọc và thống kê
     * @return ID của record DLQ vừa tạo
     * @throws IllegalArgumentException nếu {@code reason} rỗng
     * @throws IllegalStateException nếu Redis không trả về record ID
     */
    public RecordId pushToTransportDlq(
            MapRecord<String, String, String> original,
            String reason
    ) {
        Objects.requireNonNull(original, "original must not be null");
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("reason must not be blank");
        }

        // LinkedHashMap giữ thứ tự field: metadata trước, dữ liệu gốc sau. Thứ tự không ảnh hưởng
        // logic nhưng làm entry dễ đọc khi soi bằng redis-cli hoặc XRANGE.
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("originalStream", original.getRequiredStream());
        fields.put("originalRecordId", original.getId().getValue());
        fields.put("reason", reason);
        fields.put("failedAt", Instant.now().toString());

        // Chép field gốc với tiền tố "original." để không đè lên metadata phía trên (nếu entry gốc
        // cũng có field "reason" thì ở đây thành "original.reason").
        original.getValue().forEach(
                (name, value) -> fields.put("original." + name, value)
        );

        StringRecord dlqRecord = StringRecord.of(fields)
                .withStreamKey(properties.getTransportDlqStreamKey());
        RecordId dlqRecordId = redisTemplate.opsForStream().add(dlqRecord);

        // XADD không cấp được ID là lỗi thật: caller sẽ không ACK, và entry gốc vẫn nằm trong PEL.
        if (dlqRecordId == null) {
            throw new IllegalStateException("Redis DLQ XADD returned no record ID");
        }
        return dlqRecordId;
    }
}
