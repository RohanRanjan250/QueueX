package dev.queuex.config;

import io.lettuce.core.resource.Delay;
import org.springframework.boot.autoconfigure.data.redis.ClientResourcesBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * Lettuce backs off up to 30 s between reconnect attempts by default. After a Redis restart that
 * left buyers waiting about 13 s after Redis was already back. Cap the backoff at 1 s.
 */
@Configuration
public class RedisConfig {

    @Bean
    public ClientResourcesBuilderCustomizer fastRedisReconnect() {
        return b -> b.reconnectDelay(
                Delay.exponential(Duration.ofMillis(100), Duration.ofSeconds(1), 2, TimeUnit.MILLISECONDS));
    }
}
