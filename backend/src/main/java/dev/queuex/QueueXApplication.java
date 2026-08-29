package dev.queuex;

import dev.queuex.config.QueueXProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(QueueXProperties.class)
public class QueueXApplication {
    public static void main(String[] args) {
        // A restarted Redis or Postgres container can come back on a new IP. The JDK caches a failed
        // lookup for 10 s (java.security), which kept the apps away from a Redis that was already up.
        // These are security properties, so -Dsun.net.inetaddr.* flags cannot override them.
        java.security.Security.setProperty("networkaddress.cache.ttl", "5");
        java.security.Security.setProperty("networkaddress.cache.negative.ttl", "0");
        SpringApplication.run(QueueXApplication.class, args);
    }
}
