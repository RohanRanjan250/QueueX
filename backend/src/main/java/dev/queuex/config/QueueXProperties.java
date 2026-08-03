package dev.queuex.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "queuex")
public record QueueXProperties(
        String instanceId,
        String tokenSecret,
        String adminKey,
        String webhookSecret,
        boolean strictSecrets,
        String gatewayUrl,
        String gatewayApiKey,
        String toxiproxyUrl,
        boolean testAuthEnabled,
        boolean chaosEnabled,
        boolean workersEnabled,
        Admission admission,
        Queue queue,
        Payments payments,
        Limits limits,
        Bench bench) {

    public record Admission(int ratePerSecond, double overAdmitFactor, int purchaseTokenSeconds,
                            int claimWindowSeconds) {}

    public record Queue(int powDifficultyBits, int sessionHours) {}

    public record Payments(int minSecondsToPay, int processingGraceSeconds, int webhookToleranceSeconds) {}

    public record Limits(int perUserPerSecond) {}

    public record Bench(int naiveRaceWindowMicros) {}
}
