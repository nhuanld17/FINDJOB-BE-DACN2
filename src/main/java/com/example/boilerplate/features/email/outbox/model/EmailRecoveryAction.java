package com.example.boilerplate.features.email.outbox.model;

/**
 * Việc phải làm với một Redis PEL entry, sau khi đã đối chiếu xong với PostgreSQL.
 *
 * <p>Recovery phải trả lời hai câu hỏi cho mỗi entry: <i>row trong DB ra sao</i> và <i>entry Redis
 * nên bị xử lý thế nào</i>. Enum này là câu trả lời thứ hai. Service DB quyết định giá trị, còn
 * reclaimer là nơi duy nhất thực thi lệnh Redis tương ứng.</p>
 *
 * <p>Tách riêng khỏi {@code boolean} vì kết quả có ba khả năng, và hai trong số đó đều "không phải
 * lỗi": giữ entry lại để chờ và đẩy sang DLQ là hai hành động khác hẳn nhau. Nếu chỉ dùng
 * {@code true}/{@code false} thì người đọc rất dễ nhầm {@code false} là "thất bại, bỏ qua", và
 * entry có thể bị ACK mất trong khi DB chưa an toàn.</p>
 */
public enum EmailRecoveryAction {

    /**
     * DB đã ở trạng thái an toàn cho entry này, không còn kết quả nào cần ghi nhận.
     *
     * <p>ACK xảy ra ở hai nhóm tình huống, phân biệt theo việc row đã an toàn từ trước hay vừa
     * được reclaimer đưa về trạng thái an toàn:</p>
     *
     * <ul>
     *   <li><b>Row đã ở trạng thái an toàn khi đọc:</b> {@code SENT}/{@code FAILED} (kết thúc),
     *       hoặc {@code PENDING} (relay sẽ publish một entry mới khi tới {@code next_retry_at}).
     *       </li>
     *   <li><b>Reclaimer vừa requeue thành công:</b> row {@code QUEUED} (worker chết trước khi
     *       claim) hoặc {@code PROCESSING} đã hết lease, cả hai đều được đưa về {@code PENDING} —
     *       entry tiếp theo cũng do relay tạo.</li>
     * </ul>
     *
     * <p>Cả hai nhóm dẫn tới cùng kết luận: entry đang cầm không còn attempt nào cần ghi nhận kết
     * quả, nên ACK được. Lưu ý ACK chỉ xoá entry khỏi PEL, không {@code XDEL} khỏi stream.</p>
     */
    ACK,

    /**
     * Chưa quyết định được, phải giữ entry trong PEL và xét lại ở lần quét sau.
     *
     * <p>Trả về khi câu UPDATE của recovery sửa 0 dòng, vì một trong hai lý do khác nhau về bản
     * chất:</p>
     *
     * <ul>
     *   <li><b>Lease còn hạn</b> (chỉ với row {@code PROCESSING}): đây là trạng thái hợp lệ, không
     *       phải lỗi. Worker thật vẫn đang trong thời gian được phép xử lý — rất có thể đang gọi
     *       Brevo. Thu hồi lúc này sẽ khiến hai worker cùng gửi một email, nên phải chờ.</li>
     *   <li><b>Row vừa bị đổi trạng thái</b> (row {@code QUEUED} hoặc {@code PROCESSING}): một
     *       worker khác vừa claim hoặc vừa hoàn tất row trong khoảng giữa lúc {@code findById} và
     *       lúc chạy UPDATE, nên điều kiện {@code WHERE} không còn khớp. Lần quét sau đọc lại sẽ
     *       thấy trạng thái mới và quyết định đúng.</li>
     * </ul>
     *
     * <p><b>Lần quét sau không nhất thiết là chu kỳ kế tiếp.</b> Reclaimer chạy theo cursor: nếu
     * PEL còn nhiều entry hơn một batch, entry bị giữ lại phải chờ quét hết phần còn lại rồi quay
     * về đầu PEL mới được xét lại. Vì nó chưa bị ACK nên chắc chắn vẫn còn trong PEL để gặp lại.
     * </p>
     */
    KEEP_IN_PEL,

    /**
     * Entry trỏ tới một {@code outboxId} không có row trong PostgreSQL.
     *
     * <p>Không có gì để sửa trong DB, nhưng cũng không nên ACK im lặng: entry phải được chép sang
     * transport DLQ để còn dấu vết điều tra, rồi mới ACK bản gốc đúng thứ tự đó — XADD DLQ lỗi
     * thì giữ nguyên entry trong PEL.</p>
     *
     * <p><b>Đây là nhánh phòng ngừa, không phải đường đi bình thường.</b> Trong một môi trường,
     * code hiện tại không bao giờ xoá row {@code outbox} và bảng cũng không có FK để cascade, nên
     * hễ relay {@code XADD} được thì row chắc chắn còn. Nhánh này chỉ chạy khi entry và DB không
     * cùng nguồn gốc:</p>
     *
     * <ul>
     *   <li><b>Stream dùng chung giữa nhiều môi trường.</b> {@code app.email-outbox.stream-key}
     *       không kèm tên môi trường, nên một instance trỏ nhầm Redis của môi trường khác sẽ đọc
     *       entry trỏ tới {@code outboxId} chỉ tồn tại trong DB bên kia. Đây là nguyên nhân chính
     *       khiến nhánh này cần tồn tại.</li>
     *   <li><b>Entry được tạo ngoài relay</b> — XADD tay khi debug, hoặc test cố ý dùng
     *       {@code outboxId} không tồn tại để luyện chính nhánh này.</li>
     *   <li><b>DB được restore/PITR về mốc trước khi row tồn tại</b>, còn Redis giữ entry cũ; hoặc
     *       row bị xoá tay trên DB.</li>
     *   <li><b>Tương lai:</b> khi retention xoá row terminal theo tuổi (dự kiến Đợt 8, dùng index
     *       {@code idx_outbox_status_sent_created}), entry mồ côi sẽ trở thành trường hợp bình
     *       thường thay vì ngoại lệ.</li>
     * </ul>
     *
     * <p>Trường hợp "XADD thành công nhưng transaction tạo outbox rollback" <b>không</b> dẫn tới
     * đây: relay chỉ publish row đã đọc được, tức đã commit. Nếu lần XADD trước thành công mà
     * transaction đánh dấu {@code QUEUED} rollback thì row vẫn còn ở {@code PENDING} và rơi vào
     * nhánh {@link #ACK}.</p>
     */
    MOVE_TO_TRANSPORT_DLQ
}
