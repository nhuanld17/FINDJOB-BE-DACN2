package com.example.boilerplate.features.email.outbox.config;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Kiểm tra cách chọn backoff theo số lần gửi thất bại. */
class EmailOutboxPropertiesTest {

    @Test
    void retryDelayUsesConfiguredStepsThenKeepsTheLastStep() {
        EmailOutboxProperties properties = new EmailOutboxProperties();
        properties.setRetryDelays(List.of(
                Duration.ofSeconds(30),
                Duration.ofMinutes(1),
                Duration.ofMinutes(2),
                Duration.ofMinutes(5)
        ));

        assertThat(properties.retryDelayFor(1)).isEqualTo(Duration.ofSeconds(30));
        assertThat(properties.retryDelayFor(2)).isEqualTo(Duration.ofMinutes(1));
        assertThat(properties.retryDelayFor(3)).isEqualTo(Duration.ofMinutes(2));
        assertThat(properties.retryDelayFor(4)).isEqualTo(Duration.ofMinutes(5));
        assertThat(properties.retryDelayFor(5)).isEqualTo(Duration.ofMinutes(5));
    }
}
