package com.example.boilerplate.common.outbox.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties cho outbox module (prefix: app.outbox).
 * Tất cả giá trị đều có thể override qua biến môi trường hoặc command line.
 *
 * Các giá trị mặc định được định nghĩa trong application.yml.
 */
@ConfigurationProperties(prefix = "app.outbox")
public record OutboxStreamProperties(
        /**
         * Tên Redis Stream chính — nơi producer XADD entry vào.
         * Mặc định: findjob:event-queue
         */
        String streamKey,

        /**
         * Tên Redis Stream DLQ (Dead Letter Queue) — các entry đã được thử gửi mail
         * vượt quá số lần cho phép (maxRetries) sẽ được move vào đây để debug và xử lý thủ công.
         * Số lần thử là deliveryCount do Redis quản lý, không phải retry_count trong DB.
         * Mặc định: findjob:event-dlq
         */
        String dlqStreamKey,

        /**
         * Tên consumer group — tất cả instance trong cùng group chia sẻ việc
         * consume entry (mỗi entry chỉ 1 consumer nhận).
         * Mặc định: findjob-workers
         */
        String consumerGroup,

        /**
         * Số lượng worker consumer xử lý đồng thời (container receive trong group).
         * Xác định corePoolSize/maxPoolSize của ThreadPoolTaskExecutor và số lần
         * registerReceive đăng ký consumer (-w0..-w(N-1)).
         * Mặc định: 8
         */
        int workers,

        /**
         * Chu kỳ polling scheduler (đường fallback) — đơn vị ms.
         * Mặc định: 10000 (10 giây)
         * Lưu ý: @Scheduled dùng placeholder trực tiếp, field này chỉ để document.
         */
        long pollIntervalMs,

        /**
         * Thời gian BLOCK của XREADGROUP khi stream trống — container chờ tối đa
         * bao lâu trước khi poll lại.
         * Mặc định: 2000 (2 giây)
         */
        long pollTimeoutMs,

        /**
         * Số lượng row PENDING tối đa được lấy mỗi vòng polling.
         * Mặc định: 100
         */
        int batchSize,

        /**
         * Giới hạn số entry tối đa trong stream chính (MAXLEN ~).
         * Trim xấp xỉ để giữ RAM Redis có giới hạn.
         * Mặc định: 50000
         */
        long maxlen,

        /**
         * Ngưỡng (phút) để janitor phát hiện row QUEUED bị kẹt.
         * Row QUEUED có updated_at cũ hơn giá trị này sẽ được đưa về PENDING.
         * Mặc định: 15 phút
         */
        int staleQueuedMinutes,

        /**
         * Chu kỳ quét PEL (Pending Entries List) của PendingReclaimer — đơn vị ms.
         * Mặc định: 30000 (30 giây)
         * Lưu ý: @Scheduled dùng placeholder trực tiếp, field này chỉ để document.
         */
        long reclaimIntervalMs,

        /**
         * Thời gian idle tối thiểu (ms) để reclaimer claim một entry từ PEL.
         * Dưới ngưỡng này, entry được coi là đang được consumer xử lý hợp lệ.
         * Đồng thời là khoảng thời gian tối thiểu giữa các lần retry phía consume.
         * Mặc định: 60000 (60 giây)
         */
        long reclaimIdleMs,

        /**
         * Số message tối đa mà 1 consumer poll về.
         */
        int consumerBatchSize,

        /**
         * Bật đường xử lý song song trong worker (nhánh B §4.3).
         * false = giữ đường tuần tự hiện tại (COUNT=1) — rollback nhanh bằng cách đổi false.
         * Env: OUTBOX_PARALLEL_BATCH. Mặc định: false.
         */
        boolean parallelBatch,

        /**
         * Số permit của semaphore chặn trước phần đụng DB/Redis trong task song song.
         * Quy tắc: batchParallelism < DB_POOL_SIZE (chừa web + scheduler còn connection dự phòng).
         * Env: OUTBOX_BATCH_PARALLELISM. Mặc định: 16.
         */
        int batchParallelism,

        /**
         * Thời gian (phút) một row PROCESSING bị coi là bỏ rơi: tính từ lần UPDATE cuối
         * của row (updated_at — với row PROCESSING thường là lúc claimProcessing chuyển
         * nó sang trạng thái này) tới hiện tại mà không có UPDATE nào chạm tới,
         * nghĩa là worker giữ row đã chết thật → reclaimer reclaim.
         * Phải lớn hơn reclaimIdleMs/60 đủ nhiều để có đệm (worker sống sleep chờ Brevo
         * không bị cướp việc). Mặc định: 10 phút (env OUTBOX_STALE_PROCESSING_MIN).
         */
        int staleProcessingMinutes
) {}
