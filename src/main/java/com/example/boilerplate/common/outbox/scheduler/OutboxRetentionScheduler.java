package com.example.boilerplate.common.outbox.scheduler;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;

/**
 * Dọn dữ liệu outbox cũ (retention — plan EMAIL_OUTBOX_WEBHOOK_FIX_PLAN.md mục C4).
 *
 * Hai bảng outbox + email_webhook_event chỉ INSERT, không ai xóa (email_webhook_event
 * còn được khai báo append-only trong migration V17). Không dọn thì bảng tăng tuyến
 * tính vĩnh viễn: index phình, autovacuum không theo kịp, backup/migration chậm dần.
 * Redis side thì đã có MAXLEN tự trim (50k cho stream chính, 10k cho DLQ) — job này
 * bổ sung nửa còn lại phía Postgres.
 *
 * Chính sách giữ (đơn giản, đủ dùng cho volume hiện tại):
 * - outbox:      xóa row SENT/FAILED cũ hơn 30 ngày. SENT xong là hết vai trò;
 *                FAILED 30 ngày là đủ dài để soi last_error + requeue thủ công.
 * - webhook:     xóa event cũ hơn 90 ngày — giữ lâu hơn outbox vì nó phục vụ
 *                nghiệp vụ chặn hard_bounce (C1), user quay lại vẫn phải bị chặn đúng.
 *
 * Chạy lúc 03:00 sáng (giờ ít traffic). Xóa theo LÔ 10k row tự commit từng lệnh
 * (không bọc transaction lớn) — không giữ lock lâu, table to bao nhiêu cũng không
 * chặn web request quá vài trăm ms một lô.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class OutboxRetentionScheduler {

    private static final int BATCH_SIZE = 10_000;
    private static final int MAX_BATCHES = 1_000;   // van phòng an toàn: tối đa 10 triệu row/lần chạy

    private final NamedParameterJdbcTemplate jdbcTemplate;

    @Scheduled(cron = "${app.outbox.retention-cron:0 0 3 * * ?}")
    public void purgeOldRows() {
        int deletedOutbox = deleteInBatches("""
                DELETE FROM outbox
                WHERE id IN (
                    SELECT id FROM outbox
                    WHERE status IN ('SENT', 'FAILED')
                      AND created_at < :cutoff
                    LIMIT %d
                )
                """.formatted(BATCH_SIZE),
                OffsetDateTime.now().minusDays(30), "outbox");

        int deletedWebhook = deleteInBatches("""
                DELETE FROM email_webhook_event
                WHERE id IN (
                    SELECT id FROM email_webhook_event
                    WHERE created_at < :cutoff
                    LIMIT %d
                )
                """.formatted(BATCH_SIZE),
                OffsetDateTime.now().minusDays(90), "email_webhook_event");

        if (deletedOutbox + deletedWebhook > 0) {
            log.info("[RETENTION] Dọn xong: outbox={} row (SENT/FAILED > 30 ngày), webhook={} row (> 90 ngày)",
                    deletedOutbox, deletedWebhook);
        }
    }

    /**
     * Lặp DELETE cho tới khi không còn row quá hạn. Mỗi lượt là 1 autocommit
     * (không có @Transactional ở caller — jdbcTemplate tự commit từng lệnh),
     * nên lock chỉ giữ trong phạm vi 10k row.
     */
    private int deleteInBatches(String sql, OffsetDateTime cutoff, String tableName) {
        int total = 0;
        try {
            for (int i = 0; i < MAX_BATCHES; i++) {
                int deleted = jdbcTemplate.update(sql, new MapSqlParameterSource("cutoff", cutoff));
                if (deleted == 0) {
                    return total;
                }
                total += deleted;
            }
            log.warn("[RETENTION] {} chạm MAX_BATCHES={} — còn row quá hạn chưa dọn xong, lượt sau (ngày mai) làm tiếp",
                    tableName, MAX_BATCHES);
        } catch (Exception e) {
            // Lỗi DB không được làm chết scheduler thread (Spring @Scheduled sẽ tự chạy lại
            // đúng giờ ngày mai) — chỉ log, các lô đã xóa trước đó vẫn giữ nguyên.
            log.error("[RETENTION] Lỗi khi dọn {}: {} — các lô đã xóa trước đó vẫn giữ nguyên", tableName, e.getMessage());
        }
        return total;
    }
}
