package dev.queuex.reserve;

import dev.queuex.auth.AuthUser;
import dev.queuex.auth.RateLimiter;
import org.springframework.web.bind.annotation.*;

@RestController
public class ReserveController {
    private final ReserveService reserve;
    private final RateLimiter limiter;

    public ReserveController(ReserveService reserve, RateLimiter limiter) {
        this.reserve = reserve;
        this.limiter = limiter;
    }

    @PostMapping("/api/sales/{saleId}/reserve")
    public ReserveService.Reservation reserve(@PathVariable long saleId, AuthUser user,
                                              @RequestHeader(value = "X-Purchase-Token", required = false) String token,
                                              @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        limiter.check(user.id());
        return reserve.reserve(saleId, user.id(), token, key);
    }
}
