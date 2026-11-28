package com.example.boilerplate.features.test.outbox;

import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import com.example.boilerplate.features.email.outbox.model.CreateEmailOutboxCommand;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxService;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Tạo Email Outbox thử để kiểm tra toàn bộ pipeline trong môi trường dev/test. */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(
        prefix = "app.email-outbox",
        name = "test-endpoint-enabled",
        havingValue = "true"
)
public class OutboxTestService {

    private static final int MAX_RETRIES = 3;

    private final EmailOutboxService emailOutboxService;

    /**
     * Tạo các welcome email PENDING trong cùng một transaction.
     *
     * <p>Method không gọi Redis hoặc gửi mail. Relay và consumer đang chạy sẽ tiếp tục
     * xử lý các row sau khi transaction này commit.</p>
     *
     * @param to địa chỉ nhận email thử
     * @param count số email cần tạo, đã được controller giới hạn từ 1 đến 100
     * @return danh sách ID dùng để theo dõi trạng thái trong bảng outbox
     */
    @Transactional
    public List<Long> enqueueWelcomeEmails(String to, int count) {
        List<Long> outboxIds = new ArrayList<>(count);
        for (int index = 1; index <= count; index++) {
            EmailOutbox outbox = emailOutboxService.enqueue(new CreateEmailOutboxCommand(
                    "EMAIL",
                    "OUTBOX_TEST",
                    null,
                    to,
                    "welcome",
                    Map.of("username", "Outbox test " + index),
                    null,
                    MAX_RETRIES
            ));
            outboxIds.add(outbox.getId());
        }
        return List.copyOf(outboxIds);
    }
}
