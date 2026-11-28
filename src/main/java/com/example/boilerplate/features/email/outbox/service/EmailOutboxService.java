package com.example.boilerplate.features.email.outbox.service;

import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import com.example.boilerplate.features.email.outbox.model.CreateEmailOutboxCommand;
import com.example.boilerplate.features.email.outbox.model.EmailOutboxPayload;
import com.example.boilerplate.features.email.outbox.repository.EmailOutboxRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Tạo email outbox event trong cùng transaction với thay đổi nghiệp vụ.
 *
 * <p>Service này chỉ ghi PostgreSQL. Nó cố ý không gọi Redis hoặc Brevo để nếu
 * transaction rollback thì cả business data và outbox event cùng rollback.</p>
 */
@Service
@RequiredArgsConstructor
public class EmailOutboxService {

    private final EmailOutboxRepository repository;
    private final ObjectMapper objectMapper;

    /**
     * Tạo một outbox row PENDING và tham gia transaction hiện tại của caller.
     *
     * <p>{@link Propagation#MANDATORY} làm method fail ngay nếu caller chưa mở
     * transaction, nhờ đó không thể vô tình commit outbox tách khỏi business data.</p>
     *
     * @param command snapshot dữ liệu email cần lưu
     * @return entity vừa được persist
     * @throws IllegalTransactionStateException nếu không có transaction hiện hành
     * @throws NullPointerException nếu command là {@code null}
     * @throws IllegalArgumentException nếu field bắt buộc blank hoặc max retries âm
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public EmailOutbox enqueue(CreateEmailOutboxCommand command) {
        Objects.requireNonNull(command, "command must not be null");

        // Validate trước khi sinh key hoặc chạm DB để input sai không tạo side effect.
        String eventType = requireNotBlank(command.eventType(), "eventType");
        String to = requireNotBlank(command.to(), "to");
        String templateName = requireNotBlank(command.templateName(), "templateName");

        if (command.maxRetries() < 0) {
            throw new IllegalArgumentException("maxRetries must be greater than or equal to 0");
        }

        // Copy map để caller không thể sửa snapshot sau khi gọi enqueue().
        Map<String, Object> variables = command.variables() == null
                ? Map.of()
                : Map.copyOf(command.variables());

        // Key sinh đúng một lần cho event và được lưu trong DB để mọi retry reuse.
        EmailOutboxPayload payload = new EmailOutboxPayload(
                to,
                templateName,
                variables,
                UUID.randomUUID(),
                command.expiresAt()
        );

        // Entity lưu JsonNode để Hibernate map trực tiếp sang PostgreSQL JSONB.
        JsonNode payloadJson = objectMapper.valueToTree(payload);
        Instant now = Instant.now();

        EmailOutbox outbox = EmailOutbox.pending(
                eventType,
                command.aggregateType(),
                command.aggregateId(),
                payloadJson,
                command.maxRetries(),
                now
        );

        return repository.save(outbox);
    }

    /** Trả về chuỗi hợp lệ hoặc ném lỗi với tên field rõ ràng. */
    private static String requireNotBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return value;
    }
}
