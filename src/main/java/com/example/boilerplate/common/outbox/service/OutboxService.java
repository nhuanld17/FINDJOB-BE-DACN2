package com.example.boilerplate.common.outbox.service;

import com.example.boilerplate.common.outbox.entity.Outbox;
import com.example.boilerplate.common.outbox.entity.OutboxStatus;
import com.example.boilerplate.common.outbox.repository.OutboxRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class OutboxService {

    private final OutboxRepository outboxRepository;
    private final ObjectMapper objectMapper;
    private final NamedParameterJdbcTemplate jdbcTemplate;

    /**
     * Ghi 1 event cần xử lí vào bảng outbox (trạng thái PENDING)
     *
     * Copy payload sang map mới trước khi thêm idempotencyKey: KHÔNG sửa map của
     * caller (caller có thể tái sử dụng nó, và Map.of()/immutable map sẽ ném
     * UnsupportedOperationException ngay tại đây).
     */
    @Transactional
    public Outbox savePending(String eventType, String aggregateType,
                                   Long aggregateId, Map<String, Object> payload) {
        try {

            Map<String, Object> body = new HashMap<>(payload);
            body.put("idempotencyKey", UUID.randomUUID().toString());

            return outboxRepository.save(Outbox.builder()
                            .eventType(eventType)
                            .aggregateType(aggregateType)
                            .aggregateId(aggregateId)
                            .payload(objectMapper.writeValueAsString(body))
                            .status(OutboxStatus.PENDING)
                            .retryCount(0)
                            .maxRetries(5)
                    .build());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Serial payload failed: " + eventType, e);
        }
    }

    /**
     *  Đổi status PENDING -> QUEUED. Gọi ngay sau khi đẩy event vào Redis thành công
     * (listener sau commit hoặc polling mỗi 10 giây).
     *
     * @return false = thằng khác đã chuyển QUEUED trước rồi (2 đường cùng
     *         đẩy 1 event) — bình thường, bỏ qua.
     *
     * Cần @Transactional riêng: method được gọi từ listener AFTER_COMMIT,
     * lúc đó TX cũ đã đóng - thiếu annotation thì @Modifying UPDATE lỗi
     * TransactionRequiredException.
     */
    @Transactional
    public boolean markQueued(Long id) {
        return outboxRepository.markQueued(id) > 0;
    }

    /**
     * Claim quyền gửi mail - ATOMIC, chống trùng.
     * PENDING/QUEUED → PROCESSING. Chỉ 1 luồng (trong 8 worker + reclaimer) giành được:
     *   affected = 1 → giành được → gửi mail
     *   affected = 0 → thua (luồng khác đang gửi) → bỏ qua
     */
    @Transactional
    public boolean claimProcessing(Long id) {
        return outboxRepository.claimProcessing(id) > 0;
    }

    /**
     * PROCESSING → SENT. CHỈ consumer được gọi — sau khi mail gửi THẬT thành công.
     *
     * Thứ tự bắt buộc: markSent() TRƯỚC, XACK Redis SAU.
     * Nếu app crash giữa 2 bước → Redis giao lại message → consumer thấy
     * row đã SENT → chỉ ACK, không gửi mail lần nữa. Đảo ngược thứ tự
     * (ACK trước) mà crash = mail mất trắng, không ai giao lại nữa.
     *
     * @Transactional riêng: consumer gọi từ thread riêng, cần TX cho @Modifying.
     */
    @Transactional
    public boolean markSent(Long id) {
        return outboxRepository.markSent(id) > 0;
    }

    /**
     * Ghi nhận 1 lần XỬ LÍ (gửi mail) hỏng: PROCESSING → PENDING để retry + ghi
     * lỗi vào last_error, cộng vào retry_count và hẹn thử lại xa dần — tất cả
     * trong cùng 1 câu UPDATE atomic trong DB.
     *
     * Hỏng đủ max_retries lần → FAILED, thôi thử. Đây là chỗ chặn retry vô hạn:
     * nếu chỉ dựa vào deliveryCount của Redis thì mỗi lượt polling đẩy lại là một
     * message mới, deliveryCount đếm lại từ 1, mail lỗi cố định bị gửi lại mãi.
     *
     * Chỉ áp dụng khi row vẫn PROCESSING (đã SENT thì thôi — không ghi đè kết quả
     * cuối bằng lỗi).
     *
     * @Transactional riêng: consumer gọi từ thread riêng, cần TX cho @Modifying.
     */
    @Transactional
    public void recordHandlerFailure(Long id, String error) {
        // Chuẩn hoá trước khi bind vào SQL native: exception có thể có getMessage()
        // = null (NPE trần...), bind null vào :error dễ lỗi "could not determine
        // data type of parameter" ở Postgres.
        outboxRepository.recordHandlerFailure(id, normalizeError(error));
    }

    private String normalizeError(String error) {
        return (error == null || error.isBlank()) ? "unknown error" : error;
    }

    /**
     * → FAILED. Consumer (hết lượt: deliveryCount >= maxRetries) hoặc reclaimer
     * gọi sau khi message đã bị chuyển vào DLQ — thử đủ lượt vẫn hỏng.
     *
     * Guard WHERE status <> 'SENT': consumer vừa gửi mail thành công đúng lúc
     * thằng kia quyết định đưa message xuống DLQ → SENT luôn thắng, không
     * ghi đè kết quả thành công bằng thất bại.
     *
     * @Transactional riêng: consumer/reclaimer gọi từ thread riêng, cần TX cho @Modifying.
     */
    @Transactional
    public void markFailed(Long id, String reason) {
        outboxRepository.markFailed(id, reason);
    }

    /**
     * Ghi nhận 1 lần ĐẨY VÀO REDIS hỏng - polling scheduler gọi khi push lỗi.
     * Chi tiết nằm trong 1 câu UPDATE ở repository: retry_count + 1,
     * lưu lỗi, hẹn giờ thử lại xa dần (30s → 1p → 2p → 4p).
     * Hỏng đủ 5 lần → row FAILED, thôi thử.
     *
     * @Transactional riêng: polling scheduler gọi từ thread scheduling-1,
     * không có transaction context sẵn — cần TX cho @Modifying UPDATE query.
     */
    @Transactional
    public void registerPushFailure(Long id, String error) {
        outboxRepository.registerPushFailure(id, normalizeError(error));
    }

    /**
     * Lấy tối đa limit row PENDING (mail cũ trước) đem đi đẩy vào Redis.
     * Polling scheduler gọi mỗi 10 giây.
     */
    @Transactional
    public List<Outbox> lockPendingBatch(int limit) {
        return outboxRepository.lockPendingBatch(limit);
    }

    /**
     * Chuyển row QUEUED bị kẹt quá N phút về PENDING.
     * Phải có transaction vì là @Modifying @Query (UPDATE).
     */
    @Transactional
    public int requeueStaleQueued(int minutes) {
        return outboxRepository.requeueStaleQueued(minutes);
    }

    /**
     * Lưới cứu: row PROCESSING bị worker chết bỏ rơi (crash/kill -9 giữa chừng)
     * → PENDING, để các đường cứu bình thường (polling scheduler, claimProcessing)
     * retry lại. Guard updated_at + status nằm trong query — worker sống không bị cướp việc.
     */
    @Transactional
    public int requeueStaleProcessing(int minutes) {
        return outboxRepository.requeueStaleProcessing(minutes);
    }

    /**
     * Update status của outbox event hàng loạt , trả về danh sách
     * id được update thành công.
     */
    @Transactional
    public List<Long> claimProcessingBatch(List<Long> ids) {
        if (ids.isEmpty()) return List.of();
        // Postgres: UPDATE ... RETURNING id trả CHÍNH XÁC các id được UPDATE thành công.
        // PHẢI tự set updated_at = NOW() ở đây: đây là lúc lease (kỳ hạn PROCESSING)
        // bắt đầu tính — @UpdateTimestamp không chạy với bulk update qua JdbcTemplate.
        // Quên set => lease chạy từ giờ INSERT, worker sống xử lý lâu vẫn bị reclaimer
        // coi là chết và cướp row => gửi mail trùng.
        return jdbcTemplate.queryForList(
                """
                UPDATE outbox SET status = 'PROCESSING', updated_at = NOW()
                WHERE id IN (:ids) AND status IN ('PENDING', 'QUEUED')
                RETURNING id
                """,
                Map.of("ids", ids),
                Long.class);
    }

    /**
     * Query trạng thái các row mà reclaimer có thể xử lý: SENT/FAILED để ACK
     * dọn PEL ngay; QUEUED/PROCESSING chỉ khi đã đứng yên quá staleMinutes.
     */
    @Transactional(readOnly = true)
    public Map<Long, String> findReclaimableStatusesByIds(List<Long> ids, int staleMinutes) {
        if (ids.isEmpty()) return Map.of();

        Map<Long, String> result = new HashMap<>();

        List<Object[]> queryResult = outboxRepository.findReclaimableStatusesByIds(ids, staleMinutes);

        for (Object[] row : queryResult) {
            // Postgres bigint trả về BigInteger — phải qua Number, cast thẳng (Long) sẽ crash
            result.put(((Number) row[0]).longValue(), (String) row[1]);
        }

        return result;
    }
}
