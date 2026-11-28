package com.example.boilerplate.features.email.outbox.repository;

import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Truy cập bảng {@code outbox}.
 *
 * <p>Các thao tác lock, claim và chuyển trạng thái có cạnh tranh phải được thực hiện
 * bằng query có điều kiện tại database, không dựa vào việc đọc entity rồi kiểm tra
 * trạng thái trong memory.</p>
 */
public interface EmailOutboxRepository extends JpaRepository<EmailOutbox, Long> {

    /**
     * Lock một batch row PENDING đã tới giờ publish.
     *
     * <p>{@code SKIP LOCKED} cho phép nhiều application instance chạy relay đồng thời:
     * instance sau bỏ qua row đang bị instance trước giữ thay vì chờ lock.</p>
     *
     * @param now thời điểm dùng để xác định row đã tới giờ
     * @param batchSize số row tối đa cần lock
     * @return các row đã được transaction hiện tại giữ row lock
     */
    @Query(value = """
            SELECT *
            FROM outbox
            WHERE status = 'PENDING'
              AND (next_retry_at IS NULL OR next_retry_at <= :now)
            ORDER BY next_retry_at NULLS FIRST, created_at
            LIMIT :batchSize
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<EmailOutbox> findAndLockPendingEmailsReadyForRedis(
            @Param("now") Instant now,
            @Param("batchSize") int batchSize
    );

    /**
     * Claim đúng một outbox row có ID được consumer lấy từ Redis entry.
     *
     * <p>Method này không quét các row {@code PENDING} trong database. Nó chỉ cập nhật
     * row có ID bằng {@code outboxId} lấy từ redis. Vì vậy, row PENDING đã tới hạn nhưng chưa được
     * đưa vào Redis sẽ không bị claim; row đó vẫn do relay chịu trách nhiệm xử lý.</p>
     *
     * <p>Thông thường row phải có trạng thái {@code QUEUED}, nghĩa là relay đã đưa
     * entry vào Redis và commit trạng thái mới vào PostgreSQL.</p>
     *
     * <p>Row {@code PENDING} đã tới hạn cũng được phép claim để xử lý trường hợp:
     * outbox PENDING đã được commit từ transaction nghiệp vụ trước đó, sau đó relay
     * XADD vào Redis thành công nhưng transaction cập nhật row thành QUEUED bị rollback.
     * Khi đó Redis đã có entry trong khi PostgreSQL vẫn giữ trạng thái PENDING -> lấy outboxId từ
     * Redis Entry rồi tìm trong database. </p>
     *
     * <p>Claim thành công sẽ chuyển row sang {@code PROCESSING} và gắn processing token
     * để chỉ consumer sở hữu token mới được phép hoàn tất attempt.</p>
     *
     * @param outboxId ID row lấy từ Redis entry
     * @param processingToken token xác định consumer sở hữu attempt
     * @param leaseUntil thời điểm token hết quyền sở hữu
     * @param now thời điểm thực hiện claim
     * @return 1 nếu claim thành công; 0 nếu row không còn đủ điều kiện để claim
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE outbox
            SET status = 'PROCESSING',
                processing_token = :processingToken,
                lease_until = :leaseUntil,
                next_retry_at = NULL,
                last_error = NULL,
                updated_at = :now
            WHERE id = :outboxId
              AND (
                    status = 'QUEUED'
                    OR (
                        -- PENDING && thời điểm thử tiếp theo của outbox này đã qua
                        -- -> Do việc thêm outbox vào Stream thành công nhưng upate
                        -- status trong DB bị lỗi.
                        status = 'PENDING'
                        AND (next_retry_at IS NULL OR next_retry_at <= :now)
                    )
              )
            """, nativeQuery = true)
    int claimEmailForProcessing(
            @Param("outboxId") Long outboxId,
            @Param("processingToken") UUID processingToken,
            @Param("leaseUntil") Instant leaseUntil,
            @Param("now") Instant now
    );

    /**
     * Chuyển email từ {@code PROCESSING} sang {@code SENT} sau khi gửi thành công.
     *
     * <p>Chỉ worker đã claim email mới được phép hoàn tất nó. Vì vậy, câu lệnh chỉ
     * update row khi {@code processingToken} truyền vào trùng với token đang lưu
     * trong database. Nếu token không trùng, row không bị thay đổi.</p>
     *
     * <p>Khi update thành công, token, lease, lịch retry và lỗi cũ được xóa vì
     * email không còn cần xử lý lại.</p>
     *
     * <p>Cũng như {@code markProcessingEmailAsFailed}, câu update này chỉ guard bằng
     * {@code processing_token} mà không kiểm tra {@code lease_until} — xem giải thích đầy đủ
     * ở method đó.</p>
     *
     * @param outboxId ID email vừa gửi thành công
     * @param processingToken token được cấp khi worker claim email
     * @param now thời điểm hoàn tất việc gửi
     * @return 1 nếu email được chuyển sang SENT; 0 nếu row không còn PROCESSING
     * hoặc token không còn khớp
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE outbox
            SET status = 'SENT',
                processing_token = NULL,
                lease_until = NULL,
                next_retry_at = NULL,
                last_error = NULL,
                updated_at = :now
            WHERE id = :outboxId
              AND status = 'PROCESSING'
              AND processing_token = :processingToken
            """, nativeQuery = true)
    int markProcessingEmailAsSent(
            @Param("outboxId") Long outboxId,
            @Param("processingToken") UUID processingToken,
            @Param("now") Instant now
    );

    /**
     * Ghi một lần gửi thất bại và hẹn retry khi vẫn còn lượt.
     *
     * <p>Điều kiện {@code retry_count < max_retries} nghĩa là row vẫn còn quyền
     * tạo thêm một attempt sau lần thất bại hiện tại.</p>
     *
     * <p>Cũng như {@code markProcessingEmailAsFailed}, câu update này chỉ guard bằng
     * {@code processing_token} mà không kiểm tra {@code lease_until} — xem giải thích đầy đủ
     * ở method đó.</p>
     *
     * @return 1 nếu row được đưa về PENDING; 0 nếu hết lượt hoặc token không khớp
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE outbox
            SET status = 'PENDING',
                retry_count = retry_count + 1,
                next_retry_at = :nextRetryAt,
                last_error = :error,
                processing_token = NULL,
                lease_until = NULL,
                updated_at = :now
            WHERE id = :outboxId
              AND status = 'PROCESSING'
              AND processing_token = :processingToken
              AND retry_count < max_retries
            """, nativeQuery = true)
    int scheduleProcessingEmailForRetry(
            @Param("outboxId") Long outboxId,
            @Param("processingToken") UUID processingToken,
            @Param("nextRetryAt") Instant nextRetryAt,
            @Param("error") String error,
            @Param("now") Instant now
    );

    /**
     * Kết thúc attempt bằng trạng thái {@code FAILED}.
     *
     * <p>Service gọi method này khi lỗi permanent hoặc khi đã dùng hết business retry.
     * Processing token vẫn là guard bắt buộc để worker cũ không sửa attempt mới.</p>
     *
     * <p><b>Vì sao câu update này KHÔNG kiểm tra {@code lease_until}.</b> Lease là thời điểm
     * token hết quyền hợp lệ, nhưng hệ thống thi hành nó theo kiểu "lazy": worker chỉ mất quyền
     * khi có người khác thực sự lấy row, chứ không tự khoá mình khi đồng hồ trôi qua. Lý do:</p>
     *
     * <ul>
     *   <li>Trong toàn bộ các câu update, chỉ {@code requeueExpiredProcessingEmail} của reclaimer
     *       được xoá {@code processing_token} khi row còn {@code PROCESSING}, và nó bắt buộc kiểm
     *       tra {@code lease_until <= now} trước khi làm vậy. Nghĩa là nếu token vẫn khớp thì
     *       <b>chưa ai lấy được row</b> — token một mình đã là bằng chứng sở hữu đầy đủ.</li>
     *   <li>Nếu thêm {@code lease_until > :now} vào đây, một worker đang gọi Brevo bị chậm bất
     *       thường (lease hết hạn, reclaimer chưa kịp chạy) sẽ ghi 0 dòng, consumer không ACK,
     *       entry ở lại PEL, reclaimer requeue row về {@code PENDING} và hệ thống
     *       <b>gửi lại một email đã lỗi vĩnh viễn</b>.</li>
     *   <li>Với {@code processing-lease} mặc định 10 phút so với {@code read-timeout} 30 giây của
     *       Brevo, tình huống worker còn hợp lệ mà lease đã hết gần như không xảy ra, nên guard
     *       theo thời gian không mua thêm an toàn thực tế nào.</li>
     * </ul>
     *
     * <p>Đánh đổi được chấp nhận: nếu reclaimer không chạy, một worker treo rất lâu vẫn ghi được
     * kết quả dù lease đã hết. Điều đó vẫn an toàn, vì nó ghi kết quả thật của attempt mà nó đang
     * sở hữu, và điều kiện {@code status = 'PROCESSING'} + {@code processing_token = :token} bảo
     * đảm nó không thể ghi đè lên attempt mới hơn.</p>
     *
     * @param outboxId ID email cần kết thúc
     * @param processingToken token được cấp khi claim attempt
     * @param error mã và mô tả lỗi cuối cùng
     * @param now thời điểm kết thúc attempt, dùng cho cột {@code updated_at}
     * @return 1 nếu update thành công; 0 nếu row không còn {@code PROCESSING} hoặc token không
     *         còn sở hữu row
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE outbox
            SET status = 'FAILED',
                retry_count = retry_count + 1,
                next_retry_at = NULL,
                last_error = :error,
                processing_token = NULL,
                lease_until = NULL,
                updated_at = :now
            WHERE id = :outboxId
              AND status = 'PROCESSING'
              AND processing_token = :processingToken
            """, nativeQuery = true)
    int markProcessingEmailAsFailed(
            @Param("outboxId") Long outboxId,
            @Param("processingToken") UUID processingToken,
            @Param("error") String error,
            @Param("now") Instant now
    );

    /**
     * Thu hồi row {@code QUEUED} bị bỏ rơi: đưa về {@code PENDING} để relay publish lại.
     *
     * <p><b>Tình huống xảy ra lỗi:</b> relay đã {@code XADD} entry vào Redis và set row thành
     * {@code QUEUED}; một worker đã đọc entry đó bằng {@code XREADGROUP >} nên entry đã vào PEL;
     * rồi instance chết trước khi worker kịp claim row trong PostgreSQL. Row kẹt ở {@code QUEUED},
     * entry kẹt trong PEL — và không ai xử lý tiếp, vì cả hai phía đều không nhìn thấy nó nữa:
     * relay chỉ lấy row {@code PENDING}, còn {@code XREADGROUP >} chỉ giao entry chưa từng được
     * giao.</p>
     *
     * <p><b>Phân biệt với trường hợp tự lành.</b> Nếu instance chết khi <i>chưa worker nào đọc</i>
     * entry, entry vẫn ở trạng thái undelivered trong stream và <b>không</b> nằm trong PEL. Khi
     * instance mới khởi động, {@code XREADGROUP >} giao lại entry đó bình thường, worker claim
     * được row {@code QUEUED} và gửi mail — không cần reclaimer can thiệp. {@code XREADGROUP}
     * ghi entry vào PEL <i>ngay tại thời điểm giao</i>, nên khoảng nguy hiểm chỉ bắt đầu từ lúc
     * entry đã thuộc về một worker cụ thể.</p>
     *
     * <p><b>Vì sao không tăng {@code retry_count}:</b> chưa có bằng chứng Brevo từng được gọi. Tăng
     * bộ đếm ở đây sẽ khiến một sự cố hạ tầng (pod bị kill) ăn mất lượt retry nghiệp vụ của khách.</p>
     *
     * <p><b>Vì sao vẫn cần điều kiện {@code status = 'QUEUED'}:</b> giữa lúc reclaimer đọc trạng thái
     * và lúc chạy câu update, một worker có thể vừa claim row (thành {@code PROCESSING}) hoặc đã xử
     * lý xong (thành {@code SENT}). Trả 0 trong trường hợp đó là tín hiệu đúng — reclaimer hiểu là
     * "không phải mình giành được" và giữ entry lại, không ACK.</p>
     *
     * <p>{@code next_retry_at = :now} để relay thấy row này ngay ở lượt quét kế tiếp, không phải chờ
     * hết một khoảng backoff nào.</p>
     *
     * @param outboxId ID row lấy từ PEL entry
     * @param now thời điểm hòa giải
     * @return 1 nếu row được đưa về PENDING; 0 nếu row không còn ở trạng thái QUEUED
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE outbox
            SET status = 'PENDING',
                next_retry_at = :now,
                last_error = 'REDIS_ENTRY_ABANDONED_BEFORE_DB_CLAIM',
                processing_token = NULL,
                lease_until = NULL,
                updated_at = :now
            WHERE id = :outboxId
              AND status = 'QUEUED'
            """, nativeQuery = true)
    int requeueAbandonedQueuedEmail(
            @Param("outboxId") Long outboxId,
            @Param("now") Instant now
    );

    /**
     * Thu hồi row {@code PROCESSING} khi quyền xử lý (lease) đã hết hạn.
     *
     * <p><b>Tình huống xảy ra lỗi:</b> worker đã claim row và đang gọi Brevo thì bị kill hoặc treo.
     * Row kẹt ở {@code PROCESSING}, token vẫn còn đó nhưng không ai dùng. Đây là trạng thái nguy hiểm
     * nhất vì nó trông giống "đang xử lý bình thường" với mọi câu query khác.</p>
     *
     * <p><b>Điều kiện {@code lease_until <= :now} là chốt an toàn:</b> chỉ thu hồi khi worker đã thực
     * sự quá hạn. Lease còn hạn trả 0, nghĩa là "có thể worker thật vẫn đang gửi", và reclaimer giữ
     * entry lại. Thu hồi quá sớm sẽ khiến hai worker gửi cùng một email.</p>
     *
     * <p>{@code processing_token = NULL} là điểm mấu chốt chống ghi đè: worker cũ khi quay lại gọi
     * {@code markProcessingEmailAsSent} với token cũ sẽ sửa 0 dòng (vì row không còn token đó nữa), nên
     * nó không thể ghi {@code SENT} chồng lên attempt mới.</p>
     *
     * <p>Giống {@code requeueAbandonedQueuedEmail}, method không tăng {@code retry_count} vì không biết
     * worker cũ đã kịp gọi Brevo hay chưa. Lần gửi lại dùng lại đúng {@code idempotencyKey} của row,
     * nên Brevo có thể nhận ra và bỏ qua nếu mail đã được nhận trước đó.</p>
     *
     * @param outboxId ID row lấy từ PEL entry
     * @param now thời điểm hòa giải
     * @return 1 nếu lease đã hết và row được đưa về PENDING; 0 nếu lease còn hạn hoặc row đã đổi trạng
     *         thái
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE outbox
            SET status = 'PENDING',
                next_retry_at = :now,
                last_error = 'PROCESSING_LEASE_EXPIRED',
                processing_token = NULL,
                lease_until = NULL,
                updated_at = :now
            WHERE id = :outboxId
              AND status = 'PROCESSING'
              AND (lease_until IS NULL OR lease_until <= :now)
            """, nativeQuery = true)
    int requeueExpiredProcessingEmail(
            @Param("outboxId") Long outboxId,
            @Param("now") Instant now
    );
}
