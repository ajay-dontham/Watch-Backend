package com.watchparty.backend;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

// Its own Redis database: a starting application discards the connection records it finds, and
// that must never happen to the database a developer's running copy of the app is using
@SpringBootTest(properties = "spring.data.redis.database=8")
class WatchPartyBackendApplicationTests {

	@Test
	void contextLoads() {
	}

}
