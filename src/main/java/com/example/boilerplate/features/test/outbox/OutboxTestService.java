package com.example.boilerplate.features.test.outbox;

import com.example.boilerplate.common.outbox.entity.Outbox;
import com.example.boilerplate.common.outbox.event.OutboxSavedEvent;
import com.example.boilerplate.common.outbox.service.OutboxService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class OutboxTestService {

    private static final List<String> TEST_EMAILS = List.of(
            "hoangquoc@emalupe.com",
            "employee811@emalupe.com",
            "hoangnhat@emalupe.com",
            "quockhanh@emalupe.com",
            "fpt@emalupe.com",
            "mgm@emalupe.com",
            "28honest@web-library.net",
            "user1@emalupe.com",
            "user2@emalupe.com",
            "user3@emalupe.com",
            "user45@emalupe.com",
            "user5@emalupe.com",
            "user6@emalupe.com",
            "user7@emalupe.com",
            "user8@emalupe.com",
            "user9@emalupe.com",
            "user10@emalupe.com",
            "user11@emalupe.com",
            "user13@emalupe.com",
            "user14@emalupe.com",
            "user15@emalupe.com"
    );

    private final OutboxService outboxService;
    private final ApplicationEventPublisher eventPublisher;

    @Transactional
    public Map<String, Object> send(int count) {
        log.info("[TEST] Sending {} test emails...", count);
        List<Long> ids = new ArrayList<>();
        // Xoay vòng qua danh sách email test có sẵn (21 địa chỉ),
        // để tạo được số lượng lớn hơn danh sách (vd 200 mail từ 21 địa chỉ).
        for (int i = 0; i < count; i++) {

            Map<String, Object> payload = new HashMap<>();
            payload.put("to", TEST_EMAILS.get(i % TEST_EMAILS.size()));
            payload.put("templateName", "email/generic");
            payload.put("subject", "Test outbox #" + (i + 1));
            payload.put("htmlContent", "<h1>Test outbox " + (i + 1) + "</h1>");

            Outbox saved = outboxService.savePending(
                    "EMAIL_GENERIC", "TEST", null, payload);
            ids.add(saved.getId());
            if (i < 25 || i % 25 == 0) {   // log 25 mail đầu + mỗi 25 mail để đỡ spam log
                log.info("[TEST] Created outbox={} to={}", saved.getId(),
                        TEST_EMAILS.get(i % TEST_EMAILS.size()));
            }
            eventPublisher.publishEvent(new OutboxSavedEvent(saved.getId(), saved));
        }
        log.info("[TEST] Done! Created {} outbox(es): {}", ids.size(), ids);
        return Map.of("created", ids.size(), "outboxIds", ids);
    }
}
