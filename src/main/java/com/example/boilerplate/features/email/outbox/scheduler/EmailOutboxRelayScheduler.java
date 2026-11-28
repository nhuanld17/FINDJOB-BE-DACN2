package com.example.boilerplate.features.email.outbox.scheduler;

import com.example.boilerplate.features.email.outbox.service.EmailOutboxRelayService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Kích hoạt relay theo chu kỳ cố định sau khi lần chạy trước hoàn tất. */
@Slf4j
@Component
@RequiredArgsConstructor
public class EmailOutboxRelayScheduler {

    private final EmailOutboxRelayService relayService;

    /**
     * Đẩy một batch email PENDING vào Redis theo chu kỳ.
     *
     * <p>{@code fixedDelay} được tính sau khi lần chạy trước kết thúc. Với giá trị
     * mặc định 1000 ms, method hoàn tất xong thì chờ 1 giây mới chạy lần tiếp theo.</p>
     */
    @Scheduled(fixedDelayString = "${app.email-outbox.relay-interval-ms:1000}")
    public void runRedisPushTask() {

        try {
            // Đẩy 1 batch outbox từ db vào redis stream
            int pushedCount = relayService.pushPendingEmailBatchToRedis();

            if (pushedCount > 0) {
                // Không log khi không có email cần publish, tránh tạo log không cần thiết mỗi lần Scheduler chạy.
                log.debug("Pushed {} pending email(s) to redis Stream", pushedCount);
            }
        } catch (Exception exception) {
            // Ghi lại lỗi của lần chạy hiện tại với ngữ cảnh Email Outbox.
            log.error("Cannot push pending email batch to Redis", exception);
        }
    }
}