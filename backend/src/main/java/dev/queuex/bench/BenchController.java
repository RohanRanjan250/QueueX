package dev.queuex.bench;

import dev.queuex.auth.AuthUser;
import dev.queuex.common.ApiException;
import dev.queuex.config.QueueXProperties;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * Load-test entry point that skips the queue and goes straight to the selected strategy.
 * Exists only when test auth is enabled; otherwise it answers 404.
 */
@RestController
public class BenchController {
    private final BenchService bench;
    private final QueueXProperties props;

    public BenchController(BenchService bench, QueueXProperties props) {
        this.bench = bench;
        this.props = props;
    }

    @PostMapping("/api/bench/sales/{saleId}/reserve")
    public Map<String, Object> reserve(@PathVariable long saleId, AuthUser user) {
        if (!props.testAuthEnabled()) throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Not found");
        return bench.reserve(saleId, user.id());
    }
}
