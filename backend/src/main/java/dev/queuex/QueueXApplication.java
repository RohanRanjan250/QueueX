package dev.queuex;

import dev.queuex.config.QueueXProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(QueueXProperties.class)
public class QueueXApplication {
    public static void main(String[] args) {
        SpringApplication.run(QueueXApplication.class, args);
    }
}
