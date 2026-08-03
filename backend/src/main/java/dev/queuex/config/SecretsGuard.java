package dev.queuex.config;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Refuses to start with weak or default secrets when strict-secrets is on (production). */
@Component
public class SecretsGuard {
    private static final Logger log = LoggerFactory.getLogger(SecretsGuard.class);
    private final QueueXProperties props;

    public SecretsGuard(QueueXProperties props) {
        this.props = props;
    }

    @PostConstruct
    void check() {
        boolean weak = weak(props.tokenSecret()) || weak(props.webhookSecret()) || weak(props.adminKey());
        if (props.strictSecrets()) {
            if (weak) throw new IllegalStateException("strict-secrets: secrets must be at least 32 chars and not dev defaults");
            if (props.testAuthEnabled() || props.chaosEnabled())
                throw new IllegalStateException("strict-secrets: test auth and chaos must be off");
        } else if (weak) {
            log.warn("Running with development secrets. Set QUEUEX_STRICT_SECRETS=true in production.");
        }
    }

    private static boolean weak(String s) {
        return s == null || s.length() < 32 || s.startsWith("dev-");
    }
}
