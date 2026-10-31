package com.example.boilerplate.common.outbox.config;

import com.example.boilerplate.common.outbox.consumer.EventStreamConsumer;
import io.lettuce.core.RedisBusyException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.net.InetAddress;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Slf4j
@Configuration
@RequiredArgsConstructor
public class OutboxStreamConfig {

    /**
     * Định danh duy nhất của instance (JVM/pod) hiện tại: hostname + timestamp base36.
     * KHÔNG phải tên consumer của Redis.
     *
     * Được dùng làm PREFIX để tạo tên consumer thật:
     * - OutboxWorkerManager.start(): workerName = INSTANCE_NAME + "-w" + i
     * - PendingReclaimer: đăng kí consumer với chính tên INSTANCE_NAME (không hậu tố)
     */
    public static final String INSTANCE_NAME = buildInstanceName();
    private final StringRedisTemplate redisTemplate;
    private final ApplicationContext applicationContext;   // dùng để lấy OutboxWorkerManager
    private final OutboxStreamProperties outboxStreamProperties;

    private static String buildInstanceName() {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            host = "unknown";
        }

        return host + ":" + Long.toString(System.currentTimeMillis(), 36);
    }

    /**
     * Bean quản lý vòng đời N worker poll của outbox.
     *
     * Mỗi worker = 1 task chạy EventStreamConsumer.pollLoop(workerName) trên
     * 1 thread riêng, tự gọi XREADGROUP COUNT=N rồi xử lí lô.
     * Bean không tự nộp task: phải gọi start() (từ onAppReady, SAU khi XGROUP
     * CREATE) thì worker mới bắt đầu — như vậy worker không bao giờ XREADGROUP
     * trước khi group tồn tại (tránh NOGROUP race lúc startup).
     * destroyMethod = "stop" → Spring gọi stop() khi app shutdown.
     */
    @Bean(destroyMethod = "stop")
    OutboxWorkerManager outboxWorkerManager(EventStreamConsumer consumer,
                                            OutboxStreamProperties props) {
        return new OutboxWorkerManager(consumer, props);
    }

    /**
     * Chạy SAU KHI app ready (ApplicationReadyEvent).
     *
     * Thứ tự thực thi:
     * 1. Tạo consumer group (nếu đã có thì BUSYGROUP → bỏ qua)
     * 2. Start worker SAU KHI group đã tồn tại
     *
     * Lưu ý: XGROUP CREATE ... MKSTREAM tự tạo stream rỗng khi key chưa tồn tại,
     * nên KHÔNG cần tạo stream thủ công trước khi tạo group.
     * (Spring Data Redis luôn bật MKSTREAM — LettuceStreamCommands.xGroupCreate
     * gọi XGroupCreateArgs.Builder.mkstream(true).)
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onAppReady() {
        String streamKey = outboxStreamProperties.streamKey();
        String consumerGroup = outboxStreamProperties.consumerGroup();

        // 1. Tạo consumer group (MKSTREAM tự tạo stream rỗng nếu key chưa tồn tại;
        //    nếu đã có thì BUSYGROUP → bỏ qua)
        try {
            redisTemplate.opsForStream().createGroup(
                    streamKey, ReadOffset.from("0"), consumerGroup);
            log.info("Consumer group '{}' created on stream '{}'",
                    consumerGroup, streamKey);
        } catch (RedisSystemException ex) {
            if (ex.getCause() instanceof RedisBusyException) {
                log.info("Consumer group '{}' already exists", consumerGroup);
            } else {
                throw ex;
            }
        }

        // 2. Bật worker sau khi group đã chắc chắn tồn tại
        applicationContext.getBean(OutboxWorkerManager.class).start();
        log.info("Outbox workers started");
    }

    /**
     * Quản lý N worker poll: executor chạy pollLoop, start() nộp task sau khi
     * group đã tạo, stop() tắt cờ + shutdown khi app dừng.
     */
    static class OutboxWorkerManager {
        private final EventStreamConsumer consumer;
        private final OutboxStreamProperties props;
        private final ThreadPoolTaskExecutor executor;

        OutboxWorkerManager(EventStreamConsumer consumer, OutboxStreamProperties props) {
            this.consumer = consumer;
            this.props = props;
            int workers = props.workers();
            executor = new ThreadPoolTaskExecutor();
            executor.setCorePoolSize(workers);
            executor.setMaxPoolSize(workers);
            executor.setQueueCapacity(0);               // không xếp hàng: N worker = N task sống mãi
            executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
            executor.setThreadNamePrefix("outbox-worker-");
            executor.initialize();
        }

        /** Gọi từ onAppReady — SAU khi XGROUP CREATE xong. Idempotent. */
        public synchronized void start() {
            if (consumer.isRunning()) {
                return;
            }
            consumer.setRunning(true);                  // pollLoop bắt đầu vào vòng while
            for (int i = 0; i < props.workers(); i++) {
                String workerName = INSTANCE_NAME + "-w" + i;
                executor.execute(() -> {
                    try {
                        consumer.pollLoop(workerName);
                    } catch (Throwable t) {
                        // Lưới an toàn cuối: pollLoop tự try-catch TỪNG LƯỢT bên trong (lỗi Redis/DB
                        // chỉ hỏng lượt đó rồi tự thử lại), nên tới đây nghĩa là lỗi thoát ra ngoài
                        // vòng while — worker này mất cho tới khi restart app. Log mức ERROR để alert.
                        log.error("Outbox worker {} chết hẳn (task không được nộp lại)", workerName, t);
                    }
                });
            }
            log.info("Started {} outbox worker(s)", props.workers());
        }

        /** Spring gọi khi app shutdown (destroyMethod). */
        public void stop() {
            consumer.setRunning(false);                 // pollLoop thoát sau lượt XREADGROUP block
            executor.shutdown();                        // không nhận task mới
            try {
                // Worker đang block XREADGROUP tối đa pollTimeoutMs mới thấy cờ tắt,
                // + thời gian xử lí lô đang dở. 30s đủ cho mặc định (2s + vài ms/lô);
                // nếu SMTP chậm mà timeout bị chạm → giãn con số này.
                // ThreadPoolTaskExecutor không expose awaitTermination/shutdownNow
                // → đi qua ThreadPoolExecutor bên dưới
                if (!executor.getThreadPoolExecutor().awaitTermination(30, TimeUnit.SECONDS)) {
                    log.warn("Outbox workers chưa dừng sau 30s, shutdownNow");
                    executor.getThreadPoolExecutor().shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
