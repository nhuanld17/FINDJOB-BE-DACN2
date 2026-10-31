package com.example.boilerplate.infrastructure.mail;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.net.http.HttpClient;
import java.util.List;
import java.util.Map;

@Slf4j
@Component
public class HttpMailSender implements MailSender {

    private final MailHttpProperties props;

    /**
     * RestClient build MỘT LẦN duy nhất — tái sử dụng connection pool + TLS session
     * qua các lần gửi. Trước đây build mới từng email → mỗi mail phải TCP connect
     * + TLS handshake lại từ đầu tới api.brevo.com (tốn vài trăm ms/mail).
     * RestClient bên dưới dùng connection pool của JDK HttpClient nên an toàn khi
     * gọi đồng thời từ nhiều worker thread.
     */
    private final RestClient client;

    public HttpMailSender(MailHttpProperties props) {
        this.props = props;

        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(props.getConnectTimeout())
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(props.getReadTimeout());

        this.client = RestClient.builder()
                .baseUrl(props.getApiUrl())
                .requestFactory(requestFactory)
                .defaultHeader("api-key", props.getApiKey()) // header xác thực Brevo (không phải Bearer)
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .build();
    }

    @Override
    public void sendHtmlEmail(String to, String subject, String htmlContent) {
        sendHtmlEmail(to, subject, htmlContent, null);   // delegate sang bản mới
    }

    @Override
    public void sendHtmlEmail(String to, String subject, String htmlContent, String idempotencyKey) {
        Map<String, Object> sender = Map.of(
                "name", props.getSenderName(),
                "email", props.getSenderEmail()
        );

        // Map.of cũ là immutable → dùng HashMap để put headers có điều kiện
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("sender", sender);
        body.put("to", List.of(Map.of("email", to)));
        body.put("subject", subject);
        body.put("htmlContent", htmlContent);
        if (idempotencyKey != null) {
            // Cả hai đều nằm trong BODY headers, KHÔNG phải HTTP header (docs Brevo).
            // - idempotencyKey: chặn gửi trùng ở tầng Brevo.
            // - X-Mailin-custom: Brevo echo lại header này trong MỌI event webhook
            //   (field "X-Mailin-custom" của payload — docs transactional-webhooks),
            //   → nối được event webhook với row outbox qua idempotencyKey có sẵn
            //   trong outbox.payload, KHÔNG cần migration cột provider_message_id (C2).
            body.put("headers", Map.of(
                    "idempotencyKey", idempotencyKey,
                    "X-Mailin-custom", idempotencyKey));
        }

        int attempts = 0;
        long backoff = props.getRetryBaseMs();
        long startNs = System.nanoTime();

        while (true) {
            attempts++;
            try {
                client.post().body(body).retrieve().toBodilessEntity();

                long elapsedMs = (System.nanoTime() - startNs) / 1_000_000;
                log.info("[BREVO] OK to={} total={}ms (attempt={})", to, elapsedMs, attempts);
                return;
            } catch (RestClientResponseException e) {
                int status = e.getStatusCode().value();

                // Key đã dùng trong TTL 30 phút = mail ĐÃ gửi thành công trước đó
                // → coi như THÀNH CÔNG. Coi là fail = đánh dấu mail đã-gửi thành FAILED (bug ngược).
                if (status == 400 && e.getResponseBodyAsString().contains("duplicate_parameter")) {
                    log.info("[BREVO] Idempotent replay — mail đã gửi trước đó, to={} key={}", to, idempotencyKey);
                    return;
                }

                boolean retryable = status == 429 || status >= 500;

                if (!retryable || attempts >= props.getMaxRetries()) {
                    throw new RuntimeException("Brevo send failed (HTTP " + status + ") to: " + to, e);
                }

                long wait;
                String resetHeader = e.getResponseHeaders().getFirst("x-sib-ratelimit-reset");
                try {
                    wait = resetHeader != null ? Long.parseLong(resetHeader) * 1000L : backoff;
                } catch (NumberFormatException nfe) {
                    // header rác/không parse được → dùng backoff thường thay vì crash oan mail
                    wait = backoff;
                }
                // Cap 30s: chặn 1 lần chờ treo quá lâu giữ chân worker.
                // Lưu ý: cap TỪNG lần chờ không khống chế được TỔNG thời gian xử lý —
                // tổng đó phải nhỏ hơn outbox.stale-processing-minutes, nếu không thì
                // nhánh 5d tưởng worker đã chết và đẩy row về PENDING → gửi trùng.
                wait = Math.min(wait, 30_000);
                log.warn("Brevo HTTP {} — retry {}/{} sau {}ms, to={}", status, attempts,
                        props.getMaxRetries(), wait, to);
                sleep(wait);
                backoff *= 2;
            }
        }
    }

    private void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while retrying Brevo send", ie);
        }
    }
}
