package com.example.boilerplate.features.email.outbox.recovery;

import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import com.example.boilerplate.features.email.outbox.model.EmailRecoveryAction;
import com.example.boilerplate.features.email.outbox.repository.EmailOutboxRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;

/**
 * Đối chiếu một Redis PEL entry với trạng thái thật của row trong PostgreSQL.
 *
 * <p><b>Vì sao cần lớp này.</b> Redis không biết row đang ở trạng thái nào. Khi một entry nằm quá
 * lâu trong PEL, chỉ PostgreSQL mới trả lời được câu hỏi "attempt này đã xong chưa, hay thực sự bị
 * bỏ rơi?". Nếu đoán theo thời gian chờ thì sẽ có hai kiểu sai:</p>
 *
 * <ul>
 *   <li>ACK khi worker thật vẫn đang gọi Brevo → mất dấu entry, mail có thể không bao giờ được ghi
 *       nhận;</li>
 *   <li>requeue row đang được worker khác xử lý → hai worker cùng gửi một email.</li>
 * </ul>
 *
 * <p>Service này chỉ <b>quyết định</b>: đọc trạng thái, thực hiện transition có điều kiện nếu hợp
 * lệ, rồi trả về {@link EmailRecoveryAction}. Nó cố tình không inject producer hay handler — không
 * XADD, không XACK, không gửi mail. Nhờ vậy toàn bộ thao tác Redis nằm ở một chỗ duy nhất
 * ({@code EmailOutboxPendingReclaimer}), và có thể test phần quyết định bằng PostgreSQL thuần.</p>
 */
@Service
@RequiredArgsConstructor
public class EmailOutboxRecoveryService {

    private final EmailOutboxRepository repository;

    /**
     * Hòa giải một entry: kiểm tra row rồi trả về hành động Redis được phép làm.
     *
     * <p><b>Bảng quyết định theo trạng thái row:</b></p>
     *
     * <table border="1">
     *   <caption>Trạng thái row và hành động tương ứng</caption>
     *   <tr><th>Row</th><th>Ý nghĩa</th><th>Hành động</th></tr>
     *   <tr><td>không tồn tại</td><td>entry mồ côi</td><td>DLQ</td></tr>
     *   <tr><td>SENT / FAILED</td><td>đã kết thúc</td><td>ACK</td></tr>
     *   <tr><td>PENDING</td><td>đang chờ backoff, relay sẽ đẩy lại</td><td>ACK</td></tr>
     *   <tr><td>QUEUED</td><td>worker chết trước khi claim DB</td><td>requeue về PENDING → ACK</td></tr>
     *   <tr><td>PROCESSING</td><td>lease hết thì mới thu hồi được</td><td>requeue nếu lease hết</td></tr>
     * </table>
     *
     * <p>Ba trạng thái đầu không cần update gì: entry cũ đã hết giá trị. Chỉ {@code QUEUED} và
     * {@code PROCESSING} mới là "bị bỏ rơi", và cả hai đều đi qua câu UPDATE có điều kiện — nếu
     * worker khác vừa đổi trạng thái thì câu UPDATE sửa 0 dòng và ta giữ entry lại chờ xét tiếp.</p>
     *
     * <p>Mỗi entry một transaction ({@link Propagation#REQUIRES_NEW}) để một row lỗi không làm
     * rollback cả batch recovery; reclaimer gọi method này trong vòng lặp qua nhiều entry.</p>
     *
     * @param outboxId ID đọc được từ PEL entry
     * @return hành động reclaimer phải thực hiện trên Redis
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public EmailRecoveryAction reconcile(Long outboxId) {
        Instant now = Instant.now();

        // Đọc trạng thái hiện tại. Không khoá row: các câu UPDATE bên dưới đã tự kiểm tra trạng
        // thái trong mệnh đề WHERE nên không cần SELECT ... FOR UPDATE giữ lock qua lời gọi Redis.
        Optional<EmailOutbox> found = repository.findById(outboxId);

        // Không có row nghĩa là entry không thể dẫn tới việc gửi mail nào nữa, và cũng không có gì
        // để sửa trong DB. Trả DLQ thay vì ACK để entry còn được giữ lại làm bằng chứng điều tra.
        // Đây là nhánh phòng ngừa: trong một môi trường, relay chỉ XADD row đã đọc được (tức đã
        // commit) và code hiện tại không xoá row outbox, nên nó chỉ xảy ra khi entry và DB không
        // cùng nguồn gốc — ví dụ stream dùng chung giữa nhiều môi trường, hoặc XADD tay khi debug.
        if (found.isEmpty()) {
            return EmailRecoveryAction.MOVE_TO_TRANSPORT_DLQ;
        }

        EmailOutbox outbox = found.orElseThrow();
        return switch (outbox.getStatus()) {
            // Ba trạng thái này đều an toàn: SENT/FAILED là điểm kết thúc, PENDING đã có lịch riêng
            // do relay scheduler quản lý. Entry PEL hiện tại chỉ là attempt đã chết, ACK được.
            case SENT, FAILED, PENDING -> EmailRecoveryAction.ACK;

            // QUEUED = relay đã XADD và set QUEUED; một worker đã đọc entry (nên entry vào PEL) rồi
            // chết trước khi kịp claim row. Đưa về PENDING để relay publish lại. == 1 là update
            // thắng; 0 nghĩa là worker khác vừa claim mất rồi (row không còn QUEUED nữa), nên giữ
            // entry để lần quét sau đọc trạng thái mới.
            case QUEUED -> repository.requeueAbandonedQueuedEmail(outboxId, now) == 1
                    ? EmailRecoveryAction.ACK
                    : EmailRecoveryAction.KEEP_IN_PEL;

            // PROCESSING: câu UPDATE chỉ sửa khi lease_until <= now. Lease còn hạn thì trả 0 và ta
            // giữ nguyên PEL — worker thật có thể vẫn đang trong lời gọi Brevo.
            case PROCESSING -> repository.requeueExpiredProcessingEmail(outboxId, now) == 1
                    ? EmailRecoveryAction.ACK
                    : EmailRecoveryAction.KEEP_IN_PEL;
        };
    }
}
