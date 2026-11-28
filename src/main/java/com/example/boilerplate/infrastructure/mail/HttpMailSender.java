package com.example.boilerplate.infrastructure.mail;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Adapter HTTP gửi transactional email qua Brevo.
 *
 * <p>Mỗi lần gọi {@link #sendHtmlEmail} tương ứng đúng một Outbox attempt và đúng
 * một HTTP request. Class này không sleep và không retry: retry thuộc tầng Outbox,
 * nơi PostgreSQL ghi {@code next_retry_at}. Nhờ vậy worker được giải phóng trong
 * lúc chờ backoff thay vì giữ thread.</p>
 *
 * <p>Nhiệm vụ chính ở đây là dịch kết quả HTTP thành hai loại lỗi mà tầng trên hiểu
 * được: lỗi tạm thời ({@code retryable}) và lỗi vĩnh viễn ({@code permanent}).
 * Nhờ vậy consumer không phải đọc message text của Brevo để đoán xem có nên thử lại.</p>
 */
@Slf4j
@Component
public class HttpMailSender implements MailSender {

    /** Cấu hình endpoint, credential, timeout và trần retry-after của Brevo. */
    private final MailHttpProperties properties;

    /** Dùng để parse error JSON của Brevo; chỉ đọc hai field code và message. */
    private final ObjectMapper objectMapper;

    /** HTTP client dùng chung để tái sử dụng connection pool và TLS session. */
    private final RestClient client;

    /**
     * Constructor dùng trong application thật.
     *
     * <p>Dựng {@link RestClient} đúng một lần lúc bean khởi tạo, không dựng lại cho
     * từng email, để mỗi lần gửi không phải mở TCP và bắt tay TLS mới.</p>
     */
    @Autowired
    public HttpMailSender(MailHttpProperties properties, ObjectMapper objectMapper) {
        this(properties, objectMapper, buildClient(properties));
    }

    /**
     * Constructor package-private để unit test truyền vào một {@link RestClient}
     * trỏ tới mock HTTP server thay vì Brevo thật.
     */
    HttpMailSender(
            MailHttpProperties properties,
            ObjectMapper objectMapper,
            RestClient client
    ) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.client = client;
    }

    /**
     * Gửi email không kèm idempotency key.
     *
     * <p>Chỉ dùng cho luồng không cần chống gửi trùng. Outbox luôn gọi bản bốn tham
     * số bên dưới để giữ nguyên key qua mọi lần retry.</p>
     */
    @Override
    public void sendHtmlEmail(String to, String subject, String htmlContent) {
        sendHtmlEmail(to, subject, htmlContent, null);
    }

    /**
     * Gửi đúng một HTTP request tới Brevo và chuyển lỗi provider thành typed failure.
     *
     * <p>Không sleep, không retry. Retry dài hạn thuộc PostgreSQL Outbox để worker
     * không bị giữ trong lúc chờ backoff.</p>
     *
     * @param to              địa chỉ người nhận
     * @param subject         tiêu đề mail
     * @param htmlContent     nội dung HTML đã render
     * @param idempotencyKey  key ổn định qua mọi attempt của cùng một outbox row;
     *                        {@code null} nếu caller không cần chống gửi trùng
     * @throws MailDeliveryException lỗi tạm thời (retryable) hoặc vĩnh viễn (permanent)
     */
    @Override
    public void sendHtmlEmail(
            String to,
            String subject,
            String htmlContent,
            String idempotencyKey
    ) {
        // Dựng body JSON theo schema Brevo. Idempotency key nằm trong headers nên
        // phải được dựng cùng lúc với body, không phải thêm vào sau.
        Map<String, Object> body = requestBody(to, subject, htmlContent, idempotencyKey);

        // Mốc thời gian để log độ trễ thật của lời gọi provider.
        long startedAt = System.nanoTime();

        try {
            // Một POST duy nhất. Brevo trả 2xx kèm body rỗng nên chỉ cần đọc status,
            // không cần bind response thành object.
            client.post().body(body).retrieve().toBodilessEntity();

            long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;
            log.info("[BREVO] accepted to={} elapsed={}ms", to, elapsedMs);
        } catch (RestClientResponseException failure) {
            // Brevo trả 4xx/5xx: đọc code/message trong body để phân loại chính xác
            // thay vì chỉ nhìn status.
            BrevoErrorResponse response = readErrorResponse(failure);

            // 400 duplicate_parameter nghĩa là một lần gửi trước đã tới Brevo với đúng
            // idempotency key này. Đây là lần lặp do retry, không phải lỗi nghiệp vụ.
            // Coi là thành công: nếu ném lỗi, Outbox sẽ retry tiếp và có thể sinh thêm
            // bản gửi trùng thật.
            if (failure.getStatusCode().value() == 400
                    && "duplicate_parameter".equals(response.code())) {
                log.info(
                        "[BREVO] idempotent replay accepted to={} key={}",
                        to,
                        idempotencyKey
                );
                return;
            }

            // 408/429/5xx -> retryable; các 4xx còn lại -> permanent.
            throw classifyHttpFailure(failure, to, response);
        } catch (ResourceAccessException failure) {
            // Không có response từ Brevo: DNS lỗi, connect timeout, read timeout, TLS lỗi.
            // Có hai khả năng không phân biệt được: request chưa tới provider, hoặc đã
            // tới và Brevo đã gửi mail nhưng response không về. Vì không chắc, phải xem
            // là retryable và chấp nhận khả năng gửi trùng (at-least-once).
            throw MailDeliveryException.retryable(
                    "BREVO_NETWORK",
                    "Cannot reach Brevo for recipient " + to,
                    null,
                    failure
            );
        }
    }

    /**
     * Dựng body JSON theo schema {@code POST /v3/smtp/email} của Brevo.
     *
     * <p>{@code idempotencyKey} không phải field của schema mà được đặt trong
     * {@code headers} để Brevo nhận ra lần gửi lặp. {@code X-Mailin-custom} giữ cùng
     * giá trị để tiện tra cứu log phía Brevo.</p>
     */
    private Map<String, Object> requestBody(
            String to,
            String subject,
            String htmlContent,
            String idempotencyKey
    ) {
        Map<String, Object> body = new HashMap<>();

        // Người gửi hiển thị trong hộp thư của người nhận.
        body.put("sender", Map.of(
                "name", properties.getSenderName(),
                "email", properties.getSenderEmail()
        ));

        // Brevo nhận danh sách người nhận; luồng này gửi 1-1 nên chỉ có một phần tử.
        body.put("to", List.of(Map.of("email", to)));

        body.put("subject", subject);
        body.put("htmlContent", htmlContent);

        // Chỉ gắn key khi caller có nhu cầu chống gửi trùng.
        if (idempotencyKey != null) {
            body.put("headers", Map.of(
                    "idempotencyKey", idempotencyKey,
                    "X-Mailin-custom", idempotencyKey
            ));
        }

        return body;
    }

    /**
     * Phân loại HTTP status tại biên Brevo, để tầng Outbox không phải đọc message text.
     *
     * <ul>
     *   <li>408, 429, 5xx: provider hoặc đường truyền tạm thời có vấn đề -> retryable.</li>
     *   <li>4xx còn lại: payload, key hoặc credential sai -> permanent, retry không sửa được.</li>
     * </ul>
     */
    private MailDeliveryException classifyHttpFailure(
            RestClientResponseException failure,
            String recipient,
            BrevoErrorResponse response
    ) {
        int status = failure.getStatusCode().value();

        // Ưu tiên message của Brevo vì nó nói rõ field nào sai; nếu body rỗng hoặc
        // không parse được thì dùng thông báo tự dựng từ status.
        String message = response.message() == null || response.message().isBlank()
                ? "Brevo returned HTTP " + status + " for recipient " + recipient
                : "Brevo returned HTTP " + status + ": " + response.message();

        if (status == 408 || status == 429 || status >= 500) {
            return MailDeliveryException.retryable(
                    "BREVO_HTTP_" + status,
                    message,
                    providerRetryAfter(failure),
                    failure
            );
        }

        return MailDeliveryException.permanent(
                "BREVO_HTTP_" + status,
                message,
                failure
        );
    }

    /**
     * Parse error JSON của Brevo.
     *
     * <p>Body không đúng JSON không được làm hỏng luồng: khi đó trả về object rỗng
     * và phân loại cuối cùng vẫn dựa trên HTTP status.</p>
     */
    private BrevoErrorResponse readErrorResponse(RestClientResponseException failure) {
        try {
            return objectMapper.readValue(
                    failure.getResponseBodyAsByteArray(),
                    BrevoErrorResponse.class
            );
        } catch (IOException ignored) {
            return new BrevoErrorResponse(null, null);
        }
    }

    /**
     * Đọc thời gian chờ Brevo đề nghị khi trả 429.
     *
     * <p>Header {@code x-sib-ratelimit-reset} là số giây còn lại. Giá trị được kẹp bởi
     * {@code maxProviderRetryAfter} để header sai không đẩy lần retry ra quá xa.
     * Trả {@code null} khi không phải 429, thiếu header hoặc giá trị không hợp lệ —
     * lúc đó Outbox dùng backoff mặc định của mình.</p>
     */
    private Duration providerRetryAfter(RestClientResponseException failure) {
        if (failure.getStatusCode().value() != 429) {
            return null;
        }

        HttpHeaders headers = failure.getResponseHeaders();
        String rawSeconds = headers == null
                ? null
                : headers.getFirst("x-sib-ratelimit-reset");
        if (rawSeconds == null) {
            return null;
        }

        try {
            long seconds = Long.parseLong(rawSeconds);
            if (seconds <= 0) {
                return null;
            }
            Duration parsed = Duration.ofSeconds(seconds);
            return parsed.compareTo(properties.getMaxProviderRetryAfter()) > 0
                    ? properties.getMaxProviderRetryAfter()
                    : parsed;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /**
     * Dựng {@link RestClient} một lần cho cả vòng đời ứng dụng.
     *
     * <p>{@code connectTimeout} chặn trường hợp không mở được kết nối TCP/TLS;
     * {@code readTimeout} chặn trường hợp Brevo đã nhận request nhưng không trả lời.
     * Cả hai phải nhỏ hơn {@code processingLease} để worker kịp ghi kết quả về DB
     * trước khi lease hết hạn và Reclaimer lấy lại row.</p>
     */
    private static RestClient buildClient(MailHttpProperties properties) {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(properties.getConnectTimeout())
                .build();
        JdkClientHttpRequestFactory requestFactory =
                new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(properties.getReadTimeout());

        return RestClient.builder()
                .baseUrl(properties.getApiUrl())
                .requestFactory(requestFactory)
                .defaultHeader("api-key", properties.getApiKey())
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .build();
    }

    /**
     * Shape tối thiểu của error JSON Brevo: {@code {"code":"...","message":"..."}}.
     * Các field khác trong response bị bỏ qua.
     */
    private record BrevoErrorResponse(String code, String message) {}
}