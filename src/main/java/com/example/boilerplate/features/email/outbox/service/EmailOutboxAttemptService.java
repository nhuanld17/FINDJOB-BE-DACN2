package com.example.boilerplate.features.email.outbox.service;

import com.example.boilerplate.features.email.outbox.config.EmailOutboxProperties;
import com.example.boilerplate.features.email.outbox.entity.EmailOutbox;
import com.example.boilerplate.features.email.outbox.model.ClaimedEmailTask;
import com.example.boilerplate.features.email.outbox.model.EmailOutboxPayload;
import com.example.boilerplate.features.email.outbox.repository.EmailOutboxRepository;
import com.example.boilerplate.infrastructure.mail.MailDeliveryException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Ghi ba trạng thái của một lần gửi email vào bảng {@code outbox}: claim, thành công, thất bại.
 *
 * <p><b>Vì sao tách riêng thành service này.</b> Consumer phải gọi Brevo qua HTTP, một lời gọi
 * mạng có thể mất vài giây hoặc timeout. Nếu mở transaction PostgreSQL rồi gọi Brevo bên trong,
 * connection bị giữ suốt thời gian chờ và row bị khoá; Brevo chậm là pool cạn theo. Vì vậy
 * consumer chia việc thành ba nhịp:</p>
 *
 * <ol>
 *   <li>claim row (transaction 1) — commit ngay, không giữ connection trong lúc gửi mail;</li>
 *   <li>gọi Brevo — hoàn toàn ngoài transaction;</li>
 *   <li>ghi kết quả (transaction 2) — commit ngay.</li>
 * </ol>
 *
 * <p>Mỗi method ở đây đúng là một nhịp như vậy. Chúng dùng {@link Propagation#REQUIRES_NEW} để
 * luôn chạy trong transaction riêng và commit độc lập, không bị treo theo transaction của nơi
 * gọi nếu nơi đó đang mở transaction.</p>
 *
 * <p><b>Vì sao mọi câu update đều kèm {@code processingToken}.</b> Giữa lúc claim và lúc ghi
 * kết quả, lease có thể hết hạn và worker khác (hoặc PendingReclaimer) đã lấy lại row. Token là
 * bằng chứng "row này vẫn thuộc về tôi". Câu update nào không khớp token sẽ sửa 0 dòng, nhờ đó
 * worker cũ không ghi đè được trạng thái của worker mới.</p>
 */
@Service
@RequiredArgsConstructor
public class EmailOutboxAttemptService {

    private final EmailOutboxRepository repository;
    private final EmailOutboxProperties properties;
    private final ObjectMapper objectMapper;

    /**
     * Xin quyền xử lý một row và trả về ảnh chụp dữ liệu cần để gửi mail.
     *
     * <p>Bước này phải nguyên tử. Hai worker có thể gọi method này với cùng {@code outboxId}
     * khi có entry trùng (relay publish lại, hoặc lần XADD trước đã ghi Redis nhưng update
     * QUEUED bị rollback). Không có kiểu "đọc trạng thái rồi mới update": quyết định thắng thua
     * nằm trong một câu UPDATE duy nhất ({@code claimEmailForProcessing}) với điều kiện trạng
     * thái đặt ngay trong mệnh đề {@code WHERE}. PostgreSQL bảo đảm chỉ một câu sửa được row,
     * nên chỉ một worker nhận 1, worker còn lại nhận 0.</p>
     *
     * @param outboxId ID lấy từ Redis entry
     * @return attempt đã claim; {@link Optional#empty()} nếu row không còn nhận claim
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<ClaimedEmailTask> claimEmail(Long outboxId) {
        Instant now = Instant.now();

        // Token ngẫu nhiên đóng vai "chứng minh chủ sở hữu" của lần claim này. Nó được ghi vào
        // cột processing_token và phải xuất hiện lại y nguyên ở mọi câu update sau đó. Dùng
        // UUID thay vì worker id để hai lần claim khác nhau của cùng một worker vẫn phân biệt.
        UUID token = UUID.randomUUID();

        // Hạn chót mà token còn giá trị. Quá mốc này, PendingReclaimer được phép coi row là bị
        // bỏ rơi và trả về PENDING cho worker khác. Vì vậy processing-lease phải dài hơn timeout
        // xấu nhất của lời gọi Brevo; nếu ngắn hơn, worker đang gửi dở sẽ bị tước quyền trước
        // khi kịp ghi kết quả.
        Instant leaseUntil = now.plus(properties.getProcessingLease());

        // Một câu UPDATE quyết định: QUEUED -> PROCESSING, hoặc PENDING đã tới hạn -> PROCESSING
        // (nhánh thứ hai cứu trường hợp Redis đã có entry nhưng lần update QUEUED trước rollback).
        // Trả 1 là thắng, 0 là thua.
        int claimed = repository.claimEmailForProcessing(outboxId, token, leaseUntil, now);

        // ===== Claim thất bại là kết quả bình thường, không phải sự cố =====
        // claimEmailForProcessing trả 0 dòng khi row không còn nhận claim. Cả hai tầng đều KHÔNG
        // throw, vì đó chỉ có nghĩa "row này không còn thuộc về attempt hiện tại". Ba trạng thái:
        //
        //   SENT / FAILED        : row đã kết thúc, không còn gì để làm.
        //   PROCESSING           : attempt khác đang giữ row — bất kể lease còn hạn hay đã hết, vì
        //                          câu claim không kiểm tra lease_until. Entry ta đang cầm là BẢN
        //                          TRÙNG, không phải entry của owner: entry của owner là record ID
        //                          khác và vẫn nằm trong PEL, do Reclaimer XCLAIM rồi requeue row
        //                          về PENDING khi lease hết hạn. Nên ACK entry trùng không làm mất
        //                          entry của owner.
        //   PENDING chưa tới hạn : đang chờ backoff. Relay sẽ publish lại khi tới next_retry_at.
        //
        // Vì sao chắc entry đang cầm là bản trùng: XREADGROUP ">" chỉ giao mỗi entry đúng một lần
        // cho group, và Relay chỉ XADD row PENDING. Entry dư sinh ra khi lần XADD trước đã tới Redis
        // nhưng row không thành QUEUED — hoặc transaction đánh dấu QUEUED bị rollback, hoặc client
        // timeout sau khi Redis đã nhận (Relay catch DataAccessException rồi hẹn publish lại).
        //
        // Hệ quả tại đây: trả Optional.empty() để consumer ACK entry trùng và đi tiếp.
        if (claimed == 0) {
            return Optional.empty();
        }

        // Claim đã commit nên row chắc chắn tồn tại và đang PROCESSING với token vừa cấp. Đọc lại
        // trong chính transaction này để lấy payload/retryCount tại đúng thời điểm claim.
        EmailOutbox outbox = repository.findById(outboxId)
                .orElseThrow(() -> new IllegalStateException(
                        "Claimed outbox row disappeared: " + outboxId
                ));

        // Trả snapshot thay vì entity: khi method return, transaction đóng và entity thành
        // detached, mọi truy cập lazy sau đó sẽ ném exception. Snapshot cũng chốt dữ liệu tại
        // thời điểm claim nên payload không thể đổi giữa chừng.
        return Optional.of(new ClaimedEmailTask(
                outbox.getId(),
                outbox.getEventType(),
                readPayload(outbox),
                token,
                outbox.getRetryCount(),
                outbox.getMaxRetries()
        ));
    }

    /**
     * Ghi nhận lần gửi đã thành công: {@code PROCESSING -> SENT}.
     *
     * <p>Gọi method này nghĩa là Brevo đã trả 2xx và nhận mail. Method không tự gửi mail, chỉ
     * chốt trạng thái trong DB.</p>
     *
     * <p>Câu update có điều kiện {@code status = 'PROCESSING' AND processing_token = :token},
     * nên {@code false} nghĩa là: mail ĐÃ gửi nhưng row không còn thuộc worker này — thường do
     * lease hết hạn và Reclaimer đã trả row về PENDING, hoặc worker khác đã claim lại. Khi đó DB
     * không ghi nhận lần gửi này, row sẽ được đẩy lại và người nhận có thể nhận email lần hai.
     * Đây là đánh đổi at-least-once đã biết, không phải nhánh bị bỏ sót.</p>
     *
     * <p>Cố tình KHÔNG bỏ điều kiện token để "chắc chắn row thành SENT": update mù sẽ cho worker
     * cũ ghi đè trạng thái mà worker mới đang xử lý.</p>
     *
     * @param attempt attempt đã claim trước khi gọi Brevo, mang token của lần claim đó
     * @return {@code true} nếu SENT đã commit; {@code false} nếu token không còn sở hữu row
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markEmailAsSent(ClaimedEmailTask attempt) {
        // == 1: câu UPDATE sửa đúng 1 dòng. Sửa 0 dòng là status/token không còn khớp; consumer
        // dùng kết quả này để quyết định có ACK Redis entry hay không.
        return repository.markProcessingEmailAsSent(
                attempt.outboxId(),
                attempt.processingToken(),
                Instant.now()
        ) == 1;
    }

    /**
     * Ghi nhận lần gửi thất bại và quyết định bước tiếp theo của row.
     *
     * <p>Ba nhánh, xét theo thứ tự:</p>
     *
     * <ol>
     *   <li><b>Lỗi permanent</b> (Brevo trả 400, địa chỉ sai, template hỏng...) → row thành
     *       {@code FAILED}. Gửi lại đúng payload đó cũng hỏng y như vậy.</li>
     *   <li><b>Retryable nhưng đã hết lượt</b> ({@code retryCount >= maxRetries}) → {@code FAILED}.
     *       {@code retryCount} là số lần thất bại đã ghi nhận TRƯỚC lần này, nên bằng
     *       {@code maxRetries} nghĩa là lần vừa rồi đã là lần thử cuối.</li>
     *   <li><b>Retryable còn lượt</b> → row về {@code PENDING} kèm {@code next_retry_at} trong
     *       tương lai; relay scheduler đẩy lại khi tới giờ.</li>
     * </ol>
     *
     * <p>Method không {@code Thread.sleep()}: chỉ tính mốc thời gian rồi commit, worker quay về
     * đọc Redis tiếp. Việc chờ nằm ở đồng hồ, không chiếm thread.</p>
     *
     * @param attempt attempt đã claim, mang token và bộ đếm retry tại thời điểm claim
     * @param failure lỗi do handler hoặc provider ném ra
     * @return {@code true} nếu kết quả đã commit; {@code false} nếu token không còn hợp lệ
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean recordEmailFailure(ClaimedEmailTask attempt, RuntimeException failure) {
        // Chuẩn hoá trước để phần còn lại chỉ phải xử lý một kiểu exception duy nhất.
        MailDeliveryException deliveryFailure = normalize(failure);
        Instant now = Instant.now();
        String error = describe(deliveryFailure);

        // Nhánh 1 và 2 gộp lại: dù vì lý do gì mà lần sau cũng không thể thành công thì kết thúc.
        if (!deliveryFailure.isRetryable()
                || attempt.retryCount() >= attempt.maxRetries()) {
            return markFailed(attempt, error, now);
        }

        // Nhánh 3: còn lượt. Lần thất bại này là lần thứ (retryCount + 1), dùng số đó để chọn
        // bậc backoff cấu hình (30s, 1m, 2m, 5m...). Bậc cuối được lặp lại nếu danh sách hết.
        int failedAttemptNumber = attempt.retryCount() + 1;
        Duration delay = properties.retryDelayFor(failedAttemptNumber);

        // Provider có quyền đòi chờ lâu hơn cấu hình (Brevo 429 kèm Retry-After). Lấy mốc lớn hơn
        // trong hai mốc để không thử lại sớm hơn điều provider yêu cầu.
        if (deliveryFailure.retryAfter() != null
                && deliveryFailure.retryAfter().compareTo(delay) > 0) {
            delay = deliveryFailure.retryAfter();
        }

        Instant nextRetryAt = now.plus(delay);

        // OTP chỉ còn giá trị tới expiresAt. Nếu mốc thử lại rơi vào hoặc sau mốc đó thì gửi lại
        // cũng vô nghĩa (người dùng nhận mã đã hết hạn), nên đóng row FAILED thay vì hẹn retry.
        if (otpExpiresBeforeRetry(attempt.payload(), nextRetryAt)) {
            return markFailed(
                    attempt,
                    "OTP_EXPIRES_BEFORE_RETRY: OTP would expire before the next attempt",
                    now
            );
        }

        // Ghi PENDING + retry_count + 1 + next_retry_at. Câu update có guard token và
        // "retry_count < max_retries" ở phía DB, nên kể cả snapshot đã cũ cũng không vượt trần
        // retry. Trả 0 = token đã mất quyền, consumer không ACK entry.
        return repository.scheduleProcessingEmailForRetry(
                attempt.outboxId(),
                attempt.processingToken(),
                nextRetryAt,
                error,
                now
        ) == 1;
    }

    /**
     * Quy mọi lỗi về {@link MailDeliveryException}.
     *
     * <p>Lỗi đã được provider phân loại (retryable/permanent) thì giữ nguyên. Lỗi không rõ nguồn
     * gốc — thường là bug trong handler: thiếu biến template, dữ liệu sai kiểu, NPE — được coi
     * là permanent, vì gửi lại cùng payload sẽ hỏng y hệt. Nếu coi là retryable, một bug sẽ bị
     * retry đủ số lượt và tạo ra hàng loạt lần gửi vô ích.</p>
     */
    private static MailDeliveryException normalize(RuntimeException failure) {
        if (failure instanceof MailDeliveryException deliveryFailure) {
            return deliveryFailure;
        }
        return MailDeliveryException.permanent(
                "EMAIL_HANDLER_ERROR",
                failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage(),
                failure
        );
    }

    /**
     * Kiểm tra mốc thử lại có rơi vào lúc OTP đã hết giá trị hay không.
     *
     * <p>{@code !nextRetryAt.isBefore(expiresAt)} đọc là "thời điểm thử lại không sớm hơn thời
     * điểm hết hạn", tức bằng hoặc sau mốc hết hạn — cả hai đều quá muộn. Chỉ khi thử lại còn
     * TRƯỚC lúc hết hạn thì mới đáng giữ row để gửi lại.</p>
     *
     * <p>Chỉ áp dụng cho template OTP; template khác không có {@code expiresAt} nên bỏ qua.</p>
     */
    private static boolean otpExpiresBeforeRetry(
            EmailOutboxPayload payload,
            Instant nextRetryAt
    ) {
        return "otp".equals(payload.templateName())
                && payload.expiresAt() != null
                && !nextRetryAt.isBefore(payload.expiresAt());
    }

    /**
     * Kết thúc row ở trạng thái {@code FAILED}, vẫn bằng đúng processing token.
     *
     * <p>Trả {@code false} khi token đã mất quyền: kết quả thất bại của worker này không được ghi
     * và consumer giữ nguyên Redis entry để Reclaimer xử lý tiếp.</p>
     */
    private boolean markFailed(ClaimedEmailTask attempt, String error, Instant now) {
        return repository.markProcessingEmailAsFailed(
                attempt.outboxId(),
                attempt.processingToken(),
                error,
                now
        ) == 1;
    }

    /**
     * Chuyển cột JSONB {@code outbox.payload} thành record có kiểu để handler dùng.
     *
     * <p>Payload coi như bất biến: mỗi attempt đọc lại từ DB chứ không giữ trong bộ nhớ giữa các
     * lần retry, và {@code idempotencyKey} bên trong phải y nguyên để Brevo nhận ra đây là cùng
     * một email.</p>
     *
     * @param outbox row vừa claim, còn nằm trong transaction hiện tại
     * @return payload đã deserialize
     * @throws IllegalStateException khi payload không khớp schema — dữ liệu hỏng thì lỗi ngay
     *         thay vì để handler nhận object rỗng
     */
    private EmailOutboxPayload readPayload(EmailOutbox outbox) {
        try {
            return objectMapper.treeToValue(outbox.getPayload(), EmailOutboxPayload.class);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException(
                    "Cannot deserialize payload for outboxId=" + outbox.getId(),
                    exception
            );
        }
    }

    /**
     * Tạo chuỗi lưu vào cột {@code last_error}.
     *
     * <p>Dạng {@code CODE: message}. Mã đứng trước để có thể group và thống kê lỗi theo mã ổn
     * định; phần message chỉ để đọc khi debug.</p>
     */
    private static String describe(MailDeliveryException failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank()
                ? failure.code()
                : failure.code() + ": " + message;
    }
}
