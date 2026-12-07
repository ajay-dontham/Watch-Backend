package com.watchparty.backend.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * Threads for the {@code @Scheduled} jobs (closing rooms whose host stayed away, removing people
 * who stayed away, deleting old files), apart from the WebSocket broker's own scheduler.
 * <p>
 * Without a bean named {@code taskScheduler}, Spring would run these jobs on the broker's
 * scheduler, which also sends the heartbeats that keep connections alive: a slow job (a Redis
 * stall, a large file to delete) could then delay heartbeats until clients gave up and reconnected.
 */
@Configuration
public class SchedulingConfig {

    @Bean
    public ThreadPoolTaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("scheduled-");
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        return scheduler;
    }
}
