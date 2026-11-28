package com.example.boilerplate;

import com.example.boilerplate.features.email.outbox.consumer.EmailOutboxStreamConsumer;
import com.example.boilerplate.features.test.outbox.OutboxTestController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class BoilerplateApplicationTests {

	@Autowired
	private ApplicationContext applicationContext;

	/** Smoke test chỉ kiểm tra wiring; worker loop đã có integration test riêng. */
	@MockitoBean
	private EmailOutboxStreamConsumer emailOutboxStreamConsumer;

	@Container
	static final PostgreSQLContainer<?> POSTGRES =
			new PostgreSQLContainer<>("postgres:16-alpine")
					.withDatabaseName("findjob_context_test")
					.withUsername("test")
					.withPassword("test")
					.withUrlParam("currentSchema", "find-job");

	@Container
	static final GenericContainer<?> REDIS =
			new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
					.withExposedPorts(6379);

	/** Giữ smoke test tách khỏi PostgreSQL và Redis của môi trường phát triển. */
	@DynamicPropertySource
	static void configureContainers(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", POSTGRES::getUsername);
		registry.add("spring.datasource.password", POSTGRES::getPassword);

		registry.add("spring.data.redis.host", REDIS::getHost);
		registry.add("spring.data.redis.port", REDIS::getFirstMappedPort);
		registry.add("spring.data.redis.password", () -> "");
		registry.add("spring.data.redis.database", () -> 0);
	}

	@Test
	void contextLoads() {
		assertThat(applicationContext.getBeansOfType(OutboxTestController.class)).isEmpty();
	}

}
