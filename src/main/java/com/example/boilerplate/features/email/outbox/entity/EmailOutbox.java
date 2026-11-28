package com.example.boilerplate.features.email.outbox.entity;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Bản ghi nguồn sự thật cho một yêu cầu gửi email bất đồng bộ.
 *
 * <p>Row mới luôn bắt đầu ở trạng thái {@link EmailOutboxStatus#PENDING}.
 * Mọi chuyển trạng thái phải có điều kiện kiểm tra tại database để nhiều application
 * instance không cùng xử lý một row.</p>
 */
@Getter
@Entity
@Table(name = "outbox")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class EmailOutbox {

    /**
     * Khóa chính của row trong PostgreSQL.
     * Redis Stream chỉ cần mang ID này để consumer quay lại DB lấy payload và claim row.
     */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * Loại event dùng để định tuyến tới handler phù hợp, ví dụ {@code EMAIL}.
     * Đây không phải tên template; template cụ thể nằm trong {@link #payload}.
     */
    @Column(name = "event_type", nullable = false, length = 100)
    private String eventType;

    /**
     * Tên loại đối tượng nghiệp vụ đã phát sinh email, ví dụ {@code USER} hoặc {@code APPLICATION}.
     * Field này chỉ phục vụ truy vết, không phải foreign key và có thể {@code null}.
     */
    @Column(name = "aggregate_type", length = 50)
    private String aggregateType;

    /**
     * ID của đối tượng nghiệp vụ tương ứng với {@link #aggregateType}.
     * Dùng cùng aggregate type để tìm nguồn phát sinh email khi debug.
     */
    @Column(name = "aggregate_id")
    private Long aggregateId;

    /**
     * Snapshot email tại thời điểm business transaction được commit.
     * JSONB chứa người nhận, template, variables, idempotency key và thời hạn nếu có;
     * consumer luôn đọc payload từ DB thay vì tin dữ liệu copy trong Redis.
     */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "payload", nullable = false, columnDefinition = "jsonb")
    private JsonNode payload;

    /**
     * Trạng thái nghiệp vụ hiện tại của email trong state machine outbox.
     * Giá trị này nằm trong DB và không được suy ra từ Redis delivery count.
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private EmailOutboxStatus status;

    /**
     * Số attempt gửi qua provider đã thất bại.
     * Lỗi publish Redis không phải lỗi gửi email nên không tăng bộ đếm này.
     */
    @Column(name = "retry_count", nullable = false)
    private int retryCount;

    /**
     * Số business retry tối đa được phép trước khi chuyển sang {@code FAILED}.
     * Giới hạn này áp dụng cho lỗi provider, không áp dụng cho lỗi transport Redis.
     */
    @Column(name = "max_retries", nullable = false)
    private int maxRetries;

    /**
     * Giờ hẹn để row {@code PENDING} được đưa vào Redis Stream.
     *
     * <p>Chỉ đẩy row vào Redis khi thời gian hiện tại đã bằng hoặc vượt qua giờ hẹn:
     * {@code thời gian hiện tại >= nextRetryAt}. Ví dụ field này là 10:00:30 thì
     * lúc 10:00:20 chưa được đẩy; từ 10:00:30 trở đi mới được đẩy.</p>
     */
    @Column(name = "next_retry_at")
    private Instant nextRetryAt;

    /**
     * Mô tả lỗi gần nhất để debug và vận hành.
     * Field này không điều khiển state machine và không nên lưu toàn bộ stack trace quá dài.
     */
    @Column(name = "last_error", columnDefinition = "TEXT")
    private String lastError;

    /**
     * UUID chứng minh consumer nào đang sở hữu attempt {@code PROCESSING} hiện tại.
     * Mọi update hoàn tất attempt phải kèm token này để worker cũ không ghi đè worker mới.
     */
    @Column(name = "processing_token")
    private UUID processingToken;

    /**
     * Hạn sở hữu của {@link #processingToken}.
     * Sau thời điểm này, reclaimer có thể coi owner cũ đã chết và thu hồi row.
     */
    @Column(name = "lease_until")
    private Instant leaseUntil;

    /** Thời điểm row được tạo; dùng để audit, sắp xếp và đo tuổi event. */
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    /**
     * Thời điểm row thay đổi gần nhất.
     * Dùng để phát hiện row QUEUED/PROCESSING bị kẹt và phục vụ retention/monitoring.
     */
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /**
     * Tạo một outbox row mới với toàn bộ invariant của trạng thái PENDING.
     *
     * @param eventType loại event để consumer chọn handler
     * @param aggregateType loại business aggregate liên quan, có thể {@code null}
     * @param aggregateId ID business aggregate liên quan, có thể {@code null}
     * @param payload snapshot JSONB đã chứa idempotency key
     * @param maxRetries số business retry tối đa
     * @param now thời điểm event được tạo và có thể được relay lấy
     * @return outbox entity mới chưa persist
     * @throws NullPointerException nếu event type, payload hoặc thời điểm tạo là {@code null}
     * @throws IllegalArgumentException nếu event type blank hoặc max retries âm
     */
    public static EmailOutbox pending(
            String eventType,
            String aggregateType,
            Long aggregateId,
            JsonNode payload,
            int maxRetries,
            Instant now
    ) {
        Objects.requireNonNull(eventType, "eventType must not be null");
        Objects.requireNonNull(payload, "payload must not be null");
        Objects.requireNonNull(now, "now must not be null");

        if (eventType.isBlank()) {
            throw new IllegalArgumentException("eventType must not be blank");
        }
        if (maxRetries < 0) {
            throw new IllegalArgumentException("maxRetries must be greater than or equal to 0");
        }

        EmailOutbox outbox = new EmailOutbox();
        outbox.eventType = eventType;
        outbox.aggregateType = aggregateType;
        outbox.aggregateId = aggregateId;
        outbox.payload = payload;
        outbox.status = EmailOutboxStatus.PENDING;
        outbox.retryCount = 0;
        outbox.maxRetries = maxRetries;
        // Hẹn bằng "bây giờ" để row mới có thể được đưa vào Redis ngay lập tức.
        outbox.nextRetryAt = now;
        outbox.lastError = null;
        // Chỉ PROCESSING mới có owner; PENDING phải chưa thuộc consumer nào.
        outbox.processingToken = null;
        outbox.leaseUntil = null;
        return outbox;
    }

    /**
     * Xác nhận Redis entry đã được tạo và chuyển row sang trạng thái chờ consumer.
     *
     * <p>Method chỉ được gọi khi row PENDING đang bị relay giữ row lock.</p>
     *
     * @throws IllegalStateException nếu row không còn ở trạng thái PENDING
     */
    public void markQueued() {
        // đảm bảo lúc đánh dấu là Queued, trạng thái hiện tại của outbox là pending
        requireStatus(EmailOutboxStatus.PENDING);
        status = EmailOutboxStatus.QUEUED;
        nextRetryAt = null;
        lastError = null;
    }

    /**
     * Ghi nhận một lần XADD Redis thất bại và hẹn thời điểm thử XADD lại.
     *
     * <p>Row vẫn giữ trạng thái PENDING. Method chỉ đổi giờ hẹn và lưu thông báo lỗi;
     * retryCount không tăng vì email chưa được gửi tới Brevo.</p>
     *
     * @param nextPublishAt thời điểm sớm nhất được thử XADD lại
     * @param redisError mô tả lỗi Redis gần nhất
     * @throws IllegalStateException nếu row không còn ở trạng thái PENDING
     */
    public void markRedisPushFailed(Instant nextPublishAt, String redisError) {
        // đảm bảo trạng thái hiện tại của outbox vẫn là pending
        requireStatus(EmailOutboxStatus.PENDING);
        nextRetryAt = Objects.requireNonNull(nextPublishAt, "nextPublishAt must not be null");
        lastError = redisError;
    }

    /** Bảo vệ state machine khỏi transition sai trạng thái. */
    private void requireStatus(EmailOutboxStatus expected) {
        if (status != expected) {
            throw new IllegalStateException(
                    "Expected status " + expected + " but was " + status
            );
        }
    }

    /** Gán timestamp khi Hibernate insert entity lần đầu. */
    @PrePersist
    private void onCreate() {
        Instant now = Instant.now();
        if (createdAt == null) {
            createdAt = now;
        }
        updatedAt = now;
    }

    /** Cập nhật timestamp mỗi khi Hibernate flush một thay đổi của entity. */
    @PreUpdate
    private void onUpdate() {
        updatedAt = Instant.now();
    }
}
