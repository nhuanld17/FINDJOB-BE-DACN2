package com.example.boilerplate.features.test.outbox;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** API thủ công để tạo Email Outbox thử; bean không tồn tại khi cấu hình đang tắt. */
@Slf4j
@Validated
@RestController
@RequestMapping("/api/test/outbox")
@RequiredArgsConstructor
@ConditionalOnProperty(
        prefix = "app.email-outbox",
        name = "test-endpoint-enabled",
        havingValue = "true"
)
public class OutboxTestController {

    private final OutboxTestService outboxTestService;

    /**
     * Tạo từ 1 đến 100 welcome email để theo dõi end-to-end.
     *
     * <p>Endpoint vẫn cần đăng nhập như các API không-public khác. Response chỉ xác nhận
     * row đã được commit; việc gửi mail diễn ra bất đồng bộ sau đó.</p>
     */
    @PostMapping("/send")
    public Map<String, Object> send(
            @RequestParam @NotBlank @Email String to,
            @RequestParam(defaultValue = "1") @Min(1) @Max(100) int count
    ) {
        List<Long> outboxIds = outboxTestService.enqueueWelcomeEmails(to, count);
        log.info("Created {} Email Outbox test row(s)", outboxIds.size());
        return Map.of(
                "created", outboxIds.size(),
                "outboxIds", outboxIds
        );
    }
}
