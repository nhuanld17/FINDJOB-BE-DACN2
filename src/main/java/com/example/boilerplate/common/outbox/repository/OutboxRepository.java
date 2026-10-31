package com.example.boilerplate.common.outbox.repository;

import com.example.boilerplate.common.outbox.entity.Outbox;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface OutboxRepository extends JpaRepository<Outbox,Long> {

    /**
     * Polling batch: SELECT các row PENDING để push vào stream
     * Chỉ lấy các event có status PENDING, số lần retry chưa đạt ngưỡng
     * và đã đến hạn retry
     */
    @Query(value = """
    SELECT * FROM outbox
    WHERE status = 'PENDING'
        AND retry_count < max_retries
        AND (next_retry_at IS NULL OR next_retry_at <= NOW())
    ORDER BY created_at
    LIMIT :limit
    FOR UPDATE SKIP LOCKED
    """, nativeQuery = true)
    List<Outbox> lockPendingBatch(@Param("limit") int limit);

    /**
     * Đổi status từ PENDING -> QUEUED. Chỉ đổi khi status đang là PENDING
     */
    @Modifying
    @Query(value = """
        UPDATE outbox SET status = 'QUEUED', next_retry_at = NULL, last_error = NULL,
                          updated_at = NOW()
        WHERE id = :id AND status = 'PENDING'
    """, nativeQuery = true)
    int markQueued(@Param("id") Long id);

    /**
     * Event QUEUED quá N phút chưa được xử lí -> khả năng message đã bị mất trong redis
     * -> Đưa về PENDING để polling đẩy vào Stream lại.
     */
    @Modifying
    @Query(value = """
        UPDATE outbox SET status = 'PENDING', next_retry_at = NOW(), updated_at = NOW()
        WHERE status = 'QUEUED' and updated_at < NOW() - (:minutes * interval '1 minutes')
    """, nativeQuery = true)
    int requeueStaleQueued(@Param("minutes")int minutes);

    /**
     * Push vào Redis thất bại → đếm 1 lần hỏng (retry_count + 1), lưu lỗi,
     * hẹn giờ thử lại xa dần (30s → 1p → 2p → 4p...). Hỏng đủ max_retries
     * lần (mặc định 5) → chuyển FAILED, thôi thử.
     *
     * Chỉ đếm khi row còn PENDING: row đã QUEUED nghĩa là thằng khác đẩy
     * thành công rồi — không tính hỏng oan.
     *
     * retry_count được dùng CHUNG cho cả lỗi đẩy và lỗi gửi mail
     * (recordHandlerFailure) — nó là tổng số lần thử hỏng, để một event không
     * thể bị thử mãi mãi qua bất kỳ đường nào.
     */
    @Modifying
    @Query(value = """
        UPDATE outbox
        SET retry_count = retry_count + 1,
            last_error = :error,
            updated_at = NOW(),
            next_retry_at = CASE WHEN retry_count + 1 >= max_retries THEN NULL
                            ELSE now() + least(power(2, retry_count) * interval '30 seconds',
                                                interval '10 minutes') END,
            status = CASE WHEN retry_count + 1 >= max_retries THEN 'FAILED' ELSE status END
        WHERE id = :id AND status = 'PENDING'
    """, nativeQuery = true)
    int registerPushFailure(@Param("id") Long id, @Param("error") String error);

    /**
     * Claim quyền xử lí 1 event
     * Chỉ 1 luồng giành được quyền này:
     * - affected = 1; giành được quyền xử lí event
     * - affected = 0; luồng khác giành được quyền, bỏ qua
     */
    @Modifying
    @Query(value = """
        UPDATE Outbox o SET o.status = 'PROCESSING', o.updatedAt = CURRENT_TIMESTAMP
        WHERE o.id = :id AND o.status IN ('PENDING', 'QUEUED')
    """)
    int claimProcessing(@Param("id") Long id);

    /**
     * PROCESSING -> SENT, chỉ consumer được gọi sau khi event được xử lí thành công,
     * và chỉ luồng đã ở trạng thái PROCESSING mới được cập nhật qua SENT.
     */
    @Modifying
    @Query("""
        UPDATE Outbox o SET o.status = 'SENT', o.lastError = NULL,
                            o.updatedAt = CURRENT_TIMESTAMP
        WHERE o.id = :id AND o.status = 'PROCESSING'
    """)
    int markSent(@Param("id") Long id);

    /**
     * Xử lí event thất bại: revert PROCESSING -> PENDING + ghi lỗi vào last_error
     * trong CÙNG 1 lệnh UPDATE — tự atomic trong DB.
     *
     * ĐỒNG THỜI cộng vào retry_count và hẹn thử lại xa dần; hỏng đủ max_retries
     * lần → FAILED, thôi thử (giống nhánh đẩy vào Redis hỏng).
     *
     * Vì sao phải đếm ở đây chứ không dựa vào deliveryCount của Redis:
     * row về PENDING → polling scheduler đẩy lại thành một message MỚI →
     * deliveryCount của Redis đếm lại từ 1. Chỉ dựa vào deliveryCount thì một
     * mail lỗi cố định sẽ được gửi lại mãi mãi (10 giây một lần), ngưỡng DLQ
     * không bao giờ chạm. retry_count là bộ đếm duy nhất xuyên được các lượt đẩy
     * nên nó chính là cái chặn retry vô hạn.
     *
     * Guard WHERE status = 'PROCESSING': nếu row đã SENT (luồng khác gửi thành
     * công đúng lúc) thì thôi — không ghi đè kết quả cuối bằng lỗi.
     */
    @Modifying
    @Query(value = """
        UPDATE outbox
        SET retry_count = retry_count + 1,
            last_error = :error,
            updated_at = NOW(),
            next_retry_at = CASE WHEN retry_count + 1 >= max_retries THEN NULL
                            ELSE now() + least(power(2, retry_count) * interval '30 seconds',
                                                interval '10 minutes') END,
            status = CASE WHEN retry_count + 1 >= max_retries THEN 'FAILED' ELSE 'PENDING' END
        WHERE id = :id AND status = 'PROCESSING'
    """, nativeQuery = true)
    int recordHandlerFailure(@Param("id") Long id, @Param("error") String error);

    /**
     * Hết lượt thử (message đã vào DLQ) -> đánh status là FAILED + lưu lí do
     * WHERE status <> 'SENT': nếu consumer vừa gửi mail thành công đúng
     * lúc này thì thôi — SENT là kết quả cuối, không ghi đè.
     */
    @Modifying
    @Query("UPDATE Outbox o SET o.status = 'FAILED', o.lastError = :reason,"
            + " o.updatedAt = CURRENT_TIMESTAMP WHERE o.id = :id AND o.status <> 'SENT'")
    int markFailed(@Param("id") Long id, @Param("reason") String reason);

    /**
     * Lưới cứu cho row PROCESSING bị worker chết bỏ rơi (crash/kill -9 giữa chừng):
     * PROCESSING đứng yên quá staleMinutes → PENDING để polling scheduler
     * và đường claim bình thường nhặt lại xử lý.
     *
     * Guard status = 'PROCESSING': row vừa được worker sống markSent → là SENT,
     * query không đụng — không ghi đè kết quả thành công.
     *
     * Guard updated_at: MỌI câu UPDATE trong file này đều tự set updated_at = now()
     * (KHÔNG dựa vào @UpdateTimestamp — annotation đó chỉ chạy khi entity bị dirty
     * flush, còn các query ở đây là bulk update nên không đi qua đường đó).
     * Nhờ vậy claim ghi updated_at mới, và row chỉ bị coi là bỏ hoang khi không
     * câu UPDATE nào chạm tới nó trong staleMinutes phút.
     */
    @Modifying
    @Query(value = """
        UPDATE outbox SET status = 'PENDING', last_error = 'reclaimed: stale PROCESSING',
                          updated_at = NOW()
        WHERE status = 'PROCESSING'
          AND updated_at < NOW() - (:minutes * interval '1 minutes')
    """, nativeQuery = true)
    int requeueStaleProcessing(@Param("minutes") int minutes);

    /**
     * Trong danh sách ids vừa XCLAIM từ PEL, trả về (id, status) của những row
     * mà reclaimer có thể xử lý:
     * - SENT/FAILED: đã kết thúc → ACK dọn PEL ngay.
     * - QUEUED/PROCESSING: chỉ trả về khi đã đứng yên quá staleMinutes.
     * Id vắng mặt = worker còn sống, row PENDING hoặc row không tồn tại.
     *
     * Từng trạng thái nghĩa là gì:
     * - QUEUED: entry trong stream có thể đã bị trim (MAXLEN) hoặc đẩy thất bại
     *   âm thầm → xử lý lại từ đầu.
     * - PROCESSING: worker cầm row đã chết thật (crash/kill -9 giữa chừng)
     *   → không ai sẽ markSent nữa → gửi lại mail.
     * - SENT/FAILED: crash giữa markSent/markFailed và XACK → message thừa
     *   nằm lại PEL → chỉ cần ACK dọn dẹp, không xử lý lại.
     *
     * Dùng updated_at làm mốc đo: mọi câu UPDATE của module outbox đều TỰ set
     * updated_at = now() trong chính câu SQL (claim, markSent, revert, requeue...).
     * Lưu ý KHÔNG dựa vào @UpdateTimestamp của Hibernate: annotation đó chỉ chạy khi
     * entity bị dirty flush, còn toàn bộ query đổi trạng thái ở đây là bulk update
     * (JPQL/native) nên Hibernate không đụng tới updated_at. Thiếu bước set tay này
     * là updated_at đứng nguyên ở thời điểm INSERT → mọi phép đo "row đứng yên" sai.
     *
     * Row QUEUED/PROCESSING "đứng yên" quá staleMinutes nghĩa là không còn ai giữ nó.
     */
    @Query(value = """
        SELECT id, status FROM outbox
        WHERE id IN (:ids)
          AND (
              status IN ('SENT', 'FAILED')
              OR (
                  status IN ('QUEUED', 'PROCESSING')
                  AND updated_at < NOW() - (:staleMinutes * interval '1 minutes')
              )
          )
    """, nativeQuery = true)
    List<Object[]> findReclaimableStatusesByIds(@Param("ids") List<Long> ids,
                                                 @Param("staleMinutes") int staleMinutes);
}
