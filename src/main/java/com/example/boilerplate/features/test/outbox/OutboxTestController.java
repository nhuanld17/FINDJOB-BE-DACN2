package com.example.boilerplate.features.test.outbox;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/api/test/outbox")
@RequiredArgsConstructor
public class OutboxTestController {

    private final OutboxTestService outboxTestService;

    // curl -X POST http://localhost:8080/api/test/outbox/send
    // curl -X POST "http://localhost:8080/api/test/outbox/send?count=200"
    @PostMapping("/send")
    public Map<String, Object> send(@RequestParam(defaultValue = "21") int count) {
        log.info("[TEST] POST /api/test/outbox/send called, count={}", count);
        return outboxTestService.send(count);
    }
}

