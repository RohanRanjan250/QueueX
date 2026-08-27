package dev.queuex.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * With virtual threads on, Spring Boot's default scheduler runs every fixed-delay job on one
 * thread, so a reconciler waiting on a busy connection pool delays the leader renewal and the
 * lease lapses. A pool lets each job run on its own thread.
 */
@Configuration
@EnableScheduling
public class SchedulingConfig {

    @Bean
    public ThreadPoolTaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler s = new ThreadPoolTaskScheduler();
        s.setPoolSize(12);
        s.setThreadNamePrefix("jobs-");
        s.setWaitForTasksToCompleteOnShutdown(false);
        return s;
    }
}
