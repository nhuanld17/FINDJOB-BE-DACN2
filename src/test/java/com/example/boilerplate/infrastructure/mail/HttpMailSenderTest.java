package com.example.boilerplate.infrastructure.mail;

import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

/** Kiểm tra phân loại response Brevo tại HTTP boundary. */
class HttpMailSenderTest {

    private static final String API_URL = "https://api.brevo.test/v3/smtp/email";

    private MockRestServiceServer server;
    private HttpMailSender sender;

    @BeforeEach
    void setUp() {
        MailHttpProperties properties = new MailHttpProperties();
        properties.setApiUrl(API_URL);
        properties.setApiKey("test-key");
        properties.setSenderEmail("no-reply@example.com");
        properties.setSenderName("Find Job");
        properties.setMaxProviderRetryAfter(Duration.ofMinutes(10));

        RestClient.Builder builder = RestClient.builder().baseUrl(API_URL);
        server = MockRestServiceServer.bindTo(builder).build();
        sender = new HttpMailSender(properties, JsonMapper.builder().build(), builder.build());
    }

    @Test
    void duplicateIdempotencyKeyIsTreatedAsSuccessfulReplay() {
        server.expect(once(), requestTo(API_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(org.hamcrest.Matchers.containsString(
                        "stable-idempotency-key"
                )))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("""
                                {"code":"duplicate_parameter","message":"duplicate key"}
                                """));

        assertThatCode(() -> sender.sendHtmlEmail(
                "alice@example.com",
                "Welcome",
                "<p>Hello</p>",
                "stable-idempotency-key"
        )).doesNotThrowAnyException();
        server.verify();
    }

    @Test
    void rateLimitIsRetryableAndCarriesProviderDelay() {
        server.expect(once(), requestTo(API_URL))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS)
                        .header("x-sib-ratelimit-reset", "120")
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("""
                                {"code":"too_many_requests","message":"slow down"}
                                """));

        assertThatThrownBy(() -> sender.sendHtmlEmail(
                "alice@example.com",
                "Welcome",
                "<p>Hello</p>",
                "stable-key"
        )).isInstanceOfSatisfying(MailDeliveryException.class, failure -> {
            assertThat(failure.code()).isEqualTo("BREVO_HTTP_429");
            assertThat(failure.isRetryable()).isTrue();
            assertThat(failure.retryAfter()).isEqualTo(Duration.ofSeconds(120));
        });
        server.verify();
    }

    @Test
    void badRequestIsPermanent() {
        server.expect(once(), requestTo(API_URL))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .body("""
                                {"code":"invalid_parameter","message":"invalid recipient"}
                                """));

        assertThatThrownBy(() -> sender.sendHtmlEmail(
                "not-an-email",
                "Welcome",
                "<p>Hello</p>",
                "stable-key"
        )).isInstanceOfSatisfying(MailDeliveryException.class, failure -> {
            assertThat(failure.code()).isEqualTo("BREVO_HTTP_400");
            assertThat(failure.isRetryable()).isFalse();
            assertThat(failure.retryAfter()).isNull();
        });
        server.verify();
    }
}
