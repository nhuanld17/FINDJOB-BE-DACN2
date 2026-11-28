package com.example.boilerplate.features.email.outbox.config;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;
import java.util.List;

/** Cấu hình cho relay và consumer của hệ thống Email Outbox. */
@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "app.email-outbox")
public class EmailOutboxProperties {

    /** Bật API tạo email thử; mặc định tắt để production không lộ endpoint test. */
    private boolean testEndpointEnabled;

    /** Redis key của Stream chứa các email attempt đang chờ consumer. */
    @NotBlank
    private String streamKey = "findjob:email:outbox";

    /** Số row PENDING tối đa được lock và publish trong một transaction relay. */
    @Min(1)
    private int relayBatchSize = 100;

    /** Khoảng nghỉ trước khi thử publish lại sau lỗi Redis; không phải business backoff. */
    @NotNull
    private Duration relayFailureDelay = Duration.ofSeconds(5);

    /** Khoảng nghỉ giữa hai lần scheduler chạy relay. */
    @Min(100)
    private long relayIntervalMs = 1_000;

    /** Tên consumer group dùng chung cho tất cả worker gửi email. */
    @NotBlank
    private String consumerGroup = "findjob-email-workers";

    /** Tiền tố để tạo tên consumer: email-worker-local-1, -2, ... */
    @NotBlank
    private String consumerNamePrefix = "email-worker-local";

    /** Số consumer worker chạy đồng thời trong application instance hiện tại. */
    @Min(1)
    private int consumerWorkerCount = 4;

    /** Thời gian XREADGROUP chờ entry mới trước khi trả về danh sách rỗng. */
    @NotNull
    private Duration consumerBlockTimeout = Duration.ofSeconds(2);

    /** Thời gian worker chờ trước khi kết nối lại sau lỗi Redis. */
    @NotNull
    private Duration consumerReconnectDelay = Duration.ofSeconds(1);

    /**
     * Khoảng thời gian một processing token được quyền hoàn tất attempt.
     * Giá trị này phải dài hơn timeout xấu nhất của lời gọi Brevo hiện tại.
     */
    @NotNull
    private Duration processingLease = Duration.ofMinutes(10);

    /**
     * Stream lưu các entry không thể xử lý ở lớp vận chuyển.
     *
     * <p>Ba loại entry vào đây: {@code outboxId} thiếu/không phải số/không dương, và entry trỏ tới
     * một {@code outboxId} không còn row trong PostgreSQL. Đây là nơi lưu bằng chứng, không phải hàng
     * đợi để retry tự động — muốn gửi lại thì phải tạo outbox row mới hoặc thao tác tay.</p>
     *
     * <p>Tách khỏi stream chính để một entry hỏng không bị worker đọc lại vô hạn, và để việc đếm/giám
     * sát DLQ không lẫn với lưu lượng mail bình thường.</p>
     */
    @NotBlank
    private String transportDlqStreamKey = "findjob:email:outbox:dlq";

    /**
     * Tên consumer mà reclaimer dùng khi {@code XCLAIM} entry về mình.
     *
     * <p>Phải khác tên của các worker gửi mail. Nếu trùng, entry bị thu hồi sẽ đội lốt entry do một
     * worker bình thường giữ, và mọi số liệu "consumer nào đang ôm entry" trở nên vô nghĩa khi điều
     * tra sự cố.</p>
     *
     * <p>Không cần duy nhất toàn hệ thống như tên worker: reclaimer chỉ claim rồi ACK ngay trong cùng
     * một vòng xử lý, không giữ entry lâu dài.</p>
     */
    @NotBlank
    private String reclaimerConsumerName = "email-reclaimer-local";

    /**
     * Số entry PEL tối đa đọc trong một trang {@code XPENDING}.
     *
     * <p>Đây cũng là kích thước trang của cursor: đọc xong một trang thì lần sau bắt đầu sau ID cuối
     * của trang đó. Giá trị nhỏ làm mỗi chu kỳ chạy nhanh nhưng cần nhiều chu kỳ mới quét hết PEL lớn;
     * giá trị lớn quét nhanh hơn nhưng giữ thread lâu và tốn bộ nhớ cho danh sách ID.</p>
     */
    @Min(1)
    private int reclaimerBatchSize = 50;

    /**
     * Khoảng nghỉ giữa hai lần reclaimer chạy.
     *
     * <p>Đây là {@code fixedDelay}: khoảng nghỉ tính từ lúc lượt trước kết thúc, nên các lượt không
     * bao giờ chồng lên nhau dù một lượt chạy lâu hơn dự kiến. Không cần đặt quá nhỏ — entry chỉ đáng
     * thu hồi sau khi {@code processingLease} trôi qua, thường tính bằng phút.</p>
     */
    @Min(100)
    private long reclaimerIntervalMs = 5_000;

    /** Các khoảng chờ sau lần thất bại thứ 1, 2, 3... của provider. */
    @Size(min = 1)
    private List<@NotNull Duration> retryDelays = List.of(
            Duration.ofSeconds(30),
            Duration.ofMinutes(1),
            Duration.ofMinutes(2),
            Duration.ofMinutes(5)
    );

    /** Bảo đảm configuration không chứa delay bằng 0 hoặc âm. */
    @AssertTrue(message = "app.email-outbox.retry-delays must contain only positive durations")
    public boolean isRetryDelaysValid() {
        return retryDelays != null
                && !retryDelays.isEmpty()
                && retryDelays.stream().allMatch(
                delay -> delay != null && !delay.isZero() && !delay.isNegative()
        );
    }

    /**
     * Lấy delay cho lần thất bại hiện tại; nếu danh sách hết thì dùng phần tử cuối.
     *
     * @param failedAttemptNumber số thứ tự lần thất bại, bắt đầu từ 1
     * @return khoảng chờ trước attempt tiếp theo
     */
    public Duration retryDelayFor(int failedAttemptNumber) {
        if (failedAttemptNumber < 1) {
            throw new IllegalArgumentException("failedAttemptNumber must be at least 1");
        }
        int index = Math.min(failedAttemptNumber - 1, retryDelays.size() - 1);
        return retryDelays.get(index);
    }
}
