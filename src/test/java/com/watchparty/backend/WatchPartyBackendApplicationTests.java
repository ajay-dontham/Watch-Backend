package com.watchparty.backend;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

// Its own Redis database: a starting application discards the connection records it finds, and
// that must never happen to the database a developer's running copy of the app is using
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "spring.data.redis.database=8")
class WatchPartyBackendApplicationTests {

	@LocalServerPort
	private int port;

	@Autowired
	private ApplicationContext context;

	@Test
	void contextLoads() {
	}

	@Test
	void theAddressItselfSaysTheBackendIsRunningWithoutSigningIn() {
		ResponseEntity<Map<String, String>> home = client().get().uri("/")
				.exchange((request, response) -> ResponseEntity.status(response.getStatusCode())
						.body(response.bodyTo(new ParameterizedTypeReference<Map<String, String>>() {
						})));

		assertThat(home.getStatusCode()).isEqualTo(HttpStatus.OK);
		assertThat(home.getBody()).containsEntry("service", "Watch Party backend").containsEntry("status", "running");
	}

	@Test
	void everythingElseStillNeedsSigningIn() {
		HttpStatus status = client().get().uri("/api/rooms/ABCDEF")
				.exchange((request, response) -> HttpStatus.valueOf(response.getStatusCode().value()));

		assertThat(status).isEqualTo(HttpStatus.UNAUTHORIZED);
	}

	private RestClient client() {
		return RestClient.create("http://localhost:" + port);
	}

	@Test
	void scheduledJobsDoNotShareTheThreadsThatSendWebSocketHeartbeats() {
		Object jobs = context.getBean("taskScheduler");
		assertThat(jobs).isInstanceOf(ThreadPoolTaskScheduler.class)
				.isNotSameAs(context.getBean("messageBrokerTaskScheduler"));
		assertThat(((ThreadPoolTaskScheduler) jobs).getThreadNamePrefix()).isEqualTo("scheduled-");
	}

}
