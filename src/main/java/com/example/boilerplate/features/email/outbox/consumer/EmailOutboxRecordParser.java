package com.example.boilerplate.features.email.outbox.consumer;

import org.springframework.data.redis.connection.stream.MapRecord;

import java.util.OptionalLong;

/**
 * Đọc {@code outboxId} từ một Redis Stream entry của Email Outbox.
 *
 * <p><b>Vì sao là class riêng chứ không phải method trong consumer.</b> Có hai nơi phải đọc cùng
 * một entry với hai cách xử lý khác nhau:</p>
 *
 * <ul>
 *   <li>{@code EmailOutboxStreamConsumer}: entry hỏng thì giữ nguyên trong PEL, để reclaimer xử lý;</li>
 *   <li>{@code EmailOutboxPendingReclaimer}: entry hỏng thì chép sang transport DLQ rồi ACK.</li>
 * </ul>
 *
 * <p>Nếu parser tự log hoặc tự ACK, nó sẽ áp đặt một policy cho cả hai nơi. Vì vậy parser chỉ làm
 * đúng một việc: đổi field chuỗi thành số, hoặc báo "không đọc được". Việc quyết định số phận entry
 * thuộc về caller.</p>
 *
 * <p>Class tiện ích thuần, không giữ state: constructor private để không ai khởi tạo nhầm, mọi method
 * là {@code static}.</p>
 */
public final class EmailOutboxRecordParser {

    private EmailOutboxRecordParser() {
    }

    /**
     * Lấy {@code outboxId} hợp lệ từ entry.
     *
     * <p>Ba trường hợp bị coi là không đọc được và trả {@link OptionalLong#empty()}:</p>
     *
     * <ol>
     *   <li>entry không có field {@code outboxId} — entry được tạo sai, hoặc do hệ thống khác ghi
     *       vào cùng stream;</li>
     *   <li>giá trị không phải số — dữ liệu bị hỏng hoặc bị ghi tay;</li>
     *   <li>số nhỏ hơn hoặc bằng 0 — ID PostgreSQL luôn dương, nên giá trị này chắc chắn không
     *       trỏ tới row nào và không nên đem đi query DB.</li>
     * </ol>
     *
     * <p>Dùng {@link OptionalLong} thay vì {@code Long} trả {@code null} để caller buộc phải xử lý
     * nhánh "không parse được" trước khi dùng giá trị, tránh NullPointerException ở tận nơi khác.</p>
     *
     * <p>{@link NumberFormatException} bị nuốt có chủ đích: một entry rác không phải sự cố cần
     * stack trace ngay tại đây. Nơi gọi đã biết phải làm gì với entry rác (log + DLQ hoặc log + giữ
     * PEL), và log ở đó mới có ngữ cảnh record ID.</p>
     *
     * @param record entry đọc từ Redis Stream
     * @return ID dương nếu đọc được; {@link OptionalLong#empty()} nếu entry không dùng được
     */
    public static OptionalLong parseOutboxId(
            MapRecord<String, String, String> record
    ) {
        // Field chỉ chứa định danh; payload và trạng thái vẫn nằm trong PostgreSQL. Nhờ vậy entry
        // nhỏ, và một lần retry luôn đọc lại dữ liệu mới nhất thay vì bản sao cũ trên Redis.
        String rawId = record.getValue().get("outboxId");
        if (rawId == null) {
            return OptionalLong.empty();
        }

        try {
            long outboxId = Long.parseLong(rawId);
            return outboxId > 0
                    ? OptionalLong.of(outboxId)
                    : OptionalLong.empty();
        } catch (NumberFormatException ignored) {
            return OptionalLong.empty();
        }
    }
}
