package com.example.boilerplate.features.email.outbox.handler;

import com.example.boilerplate.features.email.outbox.model.ClaimedEmailTask;
import com.example.boilerplate.features.email.outbox.model.EmailOutboxPayload;
import com.example.boilerplate.infrastructure.mail.EmailService;
import com.example.boilerplate.infrastructure.mail.MailDeliveryException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** Kiểm tra validation xảy ra trước khi handler gọi dịch vụ gửi mail. */
@ExtendWith(MockitoExtension.class)
class EmailOutboxMailHandlerTest {

    @Mock
    private EmailService emailService;

    @Test
    void expiredOtpIsRejectedBeforeCallingMailProvider() {
        EmailOutboxMailHandler handler = new EmailOutboxMailHandler(emailService);
        ClaimedEmailTask attempt = otpAttempt(Instant.now().minusSeconds(1));

        assertThatThrownBy(() -> handler.send(attempt))
                .isInstanceOfSatisfying(MailDeliveryException.class, failure -> {
                    org.assertj.core.api.Assertions.assertThat(failure.code())
                            .isEqualTo("OTP_EXPIRED");
                    org.assertj.core.api.Assertions.assertThat(failure.isRetryable())
                            .isFalse();
                });
        verifyNoInteractions(emailService);
    }

    @Test
    void validOtpUsesStableOutboxIdempotencyKey() {
        EmailOutboxMailHandler handler = new EmailOutboxMailHandler(emailService);
        ClaimedEmailTask attempt = otpAttempt(Instant.now().plusSeconds(60));

        handler.send(attempt);

        verify(emailService).sendOtpEmail(
                "alice@example.com",
                "Alice",
                "123456",
                attempt.payload().idempotencyKey().toString()
        );
    }

    private static ClaimedEmailTask otpAttempt(Instant expiresAt) {
        EmailOutboxPayload payload = new EmailOutboxPayload(
                "alice@example.com",
                "otp",
                Map.of("username", "Alice", "otp", "123456"),
                UUID.randomUUID(),
                expiresAt
        );
        return new ClaimedEmailTask(42L, "EMAIL", payload, UUID.randomUUID(), 0, 3);
    }
}
