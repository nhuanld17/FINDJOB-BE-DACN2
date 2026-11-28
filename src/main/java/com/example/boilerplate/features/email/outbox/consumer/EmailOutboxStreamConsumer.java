package com.example.boilerplate.features.email.outbox.consumer;

import com.example.boilerplate.features.email.outbox.config.EmailOutboxProperties;
import com.example.boilerplate.features.email.outbox.handler.EmailOutboxMailHandler;
import com.example.boilerplate.features.email.outbox.model.ClaimedEmailTask;
import com.example.boilerplate.features.email.outbox.service.EmailOutboxAttemptService;
import io.lettuce.core.RedisBusyException;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Khởi động và quản lý các worker đọc và xử lý Email Outbox từ Redis Stream. */
@Slf4j
@Component
@RequiredArgsConstructor
public class EmailOutboxStreamConsumer {

    /** Client Redis dùng để XREADGROUP entry mới và XACK entry đã xử lý. */
    private final StringRedisTemplate redisTemplate;

    /** Tên group, consumer name, block timeout và số worker của instance này. */
    private final EmailOutboxProperties properties;

    /** Ghi trạng thái claim và kết quả attempt vào PostgreSQL. */
    private final EmailOutboxAttemptService attemptService;

    /** Chuyển payload thành lời gọi EmailService, nơi thật sự gọi Brevo. */
    private final EmailOutboxMailHandler mailHandler;

    // Tạo ExecutorService sử dụng Virtual Thread để thực thi mỗi task trên một thread riêng.
    // Các thread được đặt tên theo tiền tố "email-outbox-worker-" kèm số thứ tự tăng dần.
    private final ExecutorService workerExecutor = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("email-outbox-worker-", 1).factory()
    );

    /** Cho biết các worker còn được phép tiếp tục vòng lặp hay application đang dừng. */
    private final AtomicBoolean running = new AtomicBoolean();

    /** Cho biết consumer group đã được tạo hoặc đã tồn tại trong Redis hiện tại. */
    private volatile boolean consumerGroupReady;

    /**
     * Khởi động đúng số worker đã cấu hình sau khi Spring hoàn tất startup.
     *
     * <p>Mỗi worker có consumer name riêng để Redis PEL ghi nhận chính xác worker
     * nào đang sở hữu entry.</p>
     */
    @EventListener(ApplicationReadyEvent.class)
    public void startWorkers() {
        // Đảm bảo các worker chỉ được khởi động 1 lần
        // Đây là thao tác Atomic:
        // - Nếu running đang là false: chuyển thành true, trả về true và tiếp tục khởi động worker.
        // - Nếu running đã là true: không thay đổi giá trị, trả về false và thoát method.
        if (!running.compareAndSet(false, true)) {
            return;
        }

        // Khởi tạo các worker theo số lượng được cấu hình
        for (int workerNumber = 1;
             workerNumber <= properties.getConsumerWorkerCount();
             workerNumber++) {

            // Tạo consumer name riêng cho từng worker
            String consumerName = properties.getConsumerNamePrefix() + "-" + workerNumber;

            // Gửi task chạy worker vào ExecutorService
            workerExecutor.submit(() -> runWorker(consumerName));
        }

        log.info(
                "Started {} Email Outbox consumer worker(s)",
                properties.getConsumerWorkerCount()
        );
    }

    /**
     * Dừng các worker và yêu cầu interrupt những tác vụ đang chạy
     * khi Spring container thực hiện quá trình shutdown.
     */
    @PreDestroy
    public void stopWorkers() {
        // Đặt running = false để yêu cầu các worker kết thúc vòng lặp xử lý
        running.set(false);

        // Ngừng nhận task mới và gửi yêu cầu interrupt đến các task đang chạy
        workerExecutor.shutdownNow();
    }

    /**
     * Liên tục đọc và xử lý các entry từ Redis Stream bằng consumer name
     * được gán cho worker hiện tại.
     *
     * @param consumerName tên consumer duy nhất trong Redis Consumer Group
     */
    private void runWorker(String consumerName) {
        // Tiếp tục chạy khi ứng dụng chưa yêu cầu shutdown
        // và thread hiện tại chưa nhận được interrupt
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try {

                // Đảm bảo Redis Consumer Group đã tồn tại trước khi đọc message
                ensureConsumerGroupExists();

                // Đọc và xử lý một entry từ Redis Stream
                readAndProcessOneRecord(consumerName);
            } catch (RuntimeException exception) {
                // Redis có thể restart và làm mất group;
                // đánh dấu Consumer Group chưa sẵn sàng để lần lặp tiếp theo kiểm tra và tạo lại
                consumerGroupReady = false;


                log.error("Email consumer {} cannot read Redis Stream", consumerName, exception);

                // Tạm dừng trước khi thử kết nối lại Redis
                pauseBeforeReconnect();
            }
        }
    }

    /**
     * Đọc tối đa một entry mới từ Redis Stream và xử lý entry đó
     * để mỗi worker chỉ nhận một email mới trong mỗi lần đọc.
     *
     * <p>Sử dụng {@code ReadOffset.lastConsumed()} tương ứng với ký hiệu {@code >}
     * để chỉ đọc những entry mới chưa từng được giao cho Consumer Group.
     *
     * @param consumerName tên Consumer đại diện cho worker hiện tại
     */
    private void readAndProcessOneRecord(String consumerName) {
        // Đọc tối đa một entry mới từ Redis Stream bằng Consumer hiện tại
        List<MapRecord<String, String, String>> records = streamOperations().read(
                // Xác định Consumer Group và Consumer đang thực hiện việc đọc
                Consumer.from(properties.getConsumerGroup(), consumerName),

                // Cấu hình cách đọc message từ Redis Stream
                StreamReadOptions.empty()
                        // Mỗi lần đọc tối đa một entry
                        .count(1)
                        // Chờ tối đa thời gian được cấu hình nếu chưa có entry mới
                        .block(properties.getConsumerBlockTimeout()),

                // Xác định Redis Stream và vị trí bắt đầu đọc
                StreamOffset.create(
                        // Đọc từ Stream findjob:email:outbox
                        properties.getStreamKey(),
                        // Đọc các entry mới chưa từng được giao cho Consumer nào trong group.
                        ReadOffset.lastConsumed()
                )
        );

        if (records != null && !records.isEmpty()) {
            // Xử lý record vừa lấy ra từ Stream
            processRecordSafely(records.getFirst());
        }
    }

    /** Chờ ngắn sau lỗi Redis để các worker không tạo vòng lặp log liên tục. */
    private void pauseBeforeReconnect() {
        try {
            // Ngủ mặc định 1 giây (theo app.email-outbox.consumer-reconnect-delay)
            Thread.sleep(properties.getConsumerReconnectDelay().toMillis());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Cô lập lỗi trong quá trình xử lý từng record để một record gặp lỗi
     * không làm dừng vòng lặp hoạt động của worker.
     *
     * <p>Nếu xử lý ném exception, entry KHÔNG được XACK: nó vẫn nằm trong PEL
     * (row trong Database có thể đang PROCESSING hoặc đã SENT) và
     * {@code EmailOutboxPendingReclaimer} sẽ thu hồi sau khi lease hết hạn.</p>
     *
     * <p>Việc ACK nằm bên trong processRecord(): ACK sau khi kết quả đã commit,
     * hoặc ACK ngay khi không claim được row (không có gì để ghi).</p>
     *
     * @param record record được đọc từ Redis Stream cần xử lý
     */
    void processRecordSafely(MapRecord<String, String, String> record) {
        try {
            // Xử lý record
            processRecord(record);
        } catch (RuntimeException exception) {
            // Ghi log lỗi; KHÔNG XACK nên entry còn trong PEL để Reclaimer xử lý lại
            log.error(
                    "Cannot finish Redis entry {}; entry remains pending for recovery",
                    record.getId(),
                    exception
            );
        }
    }

    /**
     * Điều phối quá trình xử lý một Redis Stream entry:
     * lấy outboxId, claim bản ghi trong Database, gửi email,
     * ghi nhận kết quả xử lý và cuối cùng ACK entry trên Redis.
     *
     * <p>Entry chỉ được ACK khi không còn việc gì để làm với nó: hoặc không claim
     * được row (không có gì để ghi vào Database), hoặc kết quả xử lý đã commit
     * thành công. Mọi nhánh còn lại giữ entry trong PEL để
     * {@code EmailOutboxPendingReclaimer} thu hồi sau khi lease hết hạn.</p>
     *
     * @param record entry được đọc từ Redis Stream cần xử lý
     */
    private void processRecord(MapRecord<String, String, String> record) {

        // Dùng chung parser với reclaimer để hai bên hiểu "entry hợp lệ" theo cùng một định nghĩa.
        // Parser không log, không ACK: nó chỉ đổi field chuỗi thành số, còn policy xử lý entry rác
        // do từng caller tự quyết (ở đây là giữ PEL, ở reclaimer là DLQ rồi ACK).
        OptionalLong parsedOutboxId = EmailOutboxRecordParser.parseOutboxId(record);

        // Không xác định được outboxId: entry rác, không thể query DB nên cũng không có gì để ghi.
        if (parsedOutboxId.isEmpty()) {

            // Cố ý KHÔNG ACK. Entry nằm lại PEL; reclaimer sẽ thấy nó quá hạn, chép nguyên dữ liệu
            // gốc sang transport DLQ (kèm lý do MALFORMED_OUTBOX_ID) rồi mới ACK bản gốc. Nếu ACK
            // ngay tại đây thì entry rác biến mất không dấu vết, không còn gì để điều tra.
            log.error("Malformed outboxId in Redis entry {}", record.getId());
            return;
        }

        // Đã có ID dương và hợp lệ kiểu số, giờ mới được dùng để chạm vào PostgreSQL.
        Long outboxId = parsedOutboxId.getAsLong();

        // Claim email trong Database để xác lập quyền xử lý cho worker hiện tại
        Optional<ClaimedEmailTask> claimed = attemptService.claimEmail(outboxId);

        // Không claim được row: xem giải thích đầy đủ về 3 trạng thái và lý do ACK an toàn
        // ở EmailOutboxAttemptService#claimEmail.
        // Hệ quả tại đây: ACK entry đang cầm (bản trùng) rồi đi tiếp.
        if (claimed.isEmpty()) {
            acknowledge(record);
            return;
        }

        // Lấy thông tin email đã claim thành công
        ClaimedEmailTask attempt = claimed.orElseThrow();

        try {
            // Gửi email thông qua handler tương ứng với template trong payload
            mailHandler.send(attempt);
        } catch (RuntimeException sendFailure) {
            // Ghi nhận thất bại và lên lịch retry hoặc chuyển sang FAILED trong Database
            // Chỉ ACK nếu kết quả cập nhật Database thành công bằng đúng processing token
            // false = token đã mất (lease hết hạn, Reclaimer đã đưa row về PENDING):
            // lần gửi này không được ghi nhận và sẽ được gửi lại -> có thể trùng mail
            if (attemptService.recordEmailFailure(attempt, sendFailure)) {

                // ACK Redis entry sau khi kết quả thất bại đã được commit
                acknowledge(record);
            } else {
                log.warn(
                        "Cannot record failure for outboxId={}; Redis entry {} is not ACKed",
                        outboxId,
                        record.getId()
                );
            }
            return;
        }

        // Brevo đã accept (mailHandler.send không ném lỗi) nhưng chỉ ACK sau khi
        // SENT được commit bằng đúng processing token.
        // false = row không còn PROCESSING hoặc token đã bị Reclaimer xoá vì lease
        // hết hạn: Database không ghi nhận lần gửi này, row đã về PENDING và sẽ được
        // relay đẩy lại -> khách CÓ THỂ nhận email lần thứ hai (at-least-once, không
        // phải lỗi ở bước ACK). Log bên dưới chỉ báo "not ACKed", không phản ánh
        // rủi ro gửi trùng này.
        if (attemptService.markEmailAsSent(attempt)) {
            acknowledge(record);
        } else {
            log.warn(
                    "Cannot mark outboxId={} as SENT; Redis entry {} is not ACKed",
                    outboxId,
                    record.getId()
            );
        }
    }

    /**
     * Đảm bảo Redis Consumer Group tồn tại trước khi worker đọc message.
     *
     * <p>Sử dụng ReadOffset 0-0 để group bắt đầu đọc từ entry đầu tiên
     * trong Stream. Nếu nhiều worker đồng thời tạo cùng một group,
     * worker tạo sau sẽ nhận BUSYGROUP và xem group đã tồn tại là hợp lệ.</p>
     */
    private void ensureConsumerGroupExists() {

        // Nếu Consumer Group đã được xác nhận tồn tại thì không cần kiểm tra lại.
        // Đây là cờ đánh dấu trạng thái Consumer Group.
        // - true: worker đã xác nhận group tồn tại, không cần tạo lại.
        // - false: cần kiểm tra và tạo group nếu chưa tồn tại.
        if (consumerGroupReady) {
            return;
        }

        try {
            // Tạo Consumer Group findjob-email-workers trên Stream findjob:email:outbox
            // - Group chưa tồn tại → Redis tạo stream rỗng nếu chưa có, rồi tạo group.
            // - Group đã tồn tại → Redis trả BUSYGROUP, được bắt và coi là hợp lệ.
            streamOperations().createGroup(
                    // Tên Redis Stream để tạo Consumer Group.
                    properties.getStreamKey(),
                    // Vị trí bắt đầu đọc message của Consumer Group: Bắt đầu đọc từ entry đầu tiên hiện có
                    ReadOffset.from("0-0"),
                    // Đây là tên Consumer Group cần tạo.
                    properties.getConsumerGroup()
            );
            log.info(
                    "Created email consumer group {} on stream {}",
                    properties.getConsumerGroup(),
                    properties.getStreamKey()
            );
        } catch (RedisSystemException exception) {

            // Chỉ bỏ qua lỗi nếu nguyên nhân là Consumer Group đã tồn tại (BUSYGROUP)
            if (!hasCause(exception, RedisBusyException.class)) {
                throw exception;
            }
        }

        // Đánh dấu Consumer Group đã sẵn sàng để sử dụng
        consumerGroupReady = true;
    }

    /**
     * XACK entry khỏi PEL của group hiện tại; không XDEL nên entry vẫn nằm trong stream.
     */
    private void acknowledge(MapRecord<String, String, String> record) {
        streamOperations().acknowledge(
                properties.getStreamKey(),
                properties.getConsumerGroup(),
                record.getId()
        );
    }

    /** Kiểm tra một exception type trong toàn bộ cause chain. */
    private static boolean hasCause(Throwable error, Class<? extends Throwable> type) {
        Throwable current = error;
        while (current != null) {
            if (type.isInstance(current)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /** Giữ generic của StreamOperations rõ ràng tại một chỗ. */
    private StreamOperations<String, String, String> streamOperations() {
        return redisTemplate.opsForStream();
    }
}
