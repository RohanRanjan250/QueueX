package dev.queuex.payment;

import dev.queuex.auth.AuthUser;
import dev.queuex.auth.RateLimiter;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/sales/{saleId}/reservations/{rid}")
public class ReservationController {
    private final PaymentService payments;
    private final RateLimiter limiter;

    public ReservationController(PaymentService payments, RateLimiter limiter) {
        this.payments = payments;
        this.limiter = limiter;
    }

    @GetMapping
    public Map<String, Object> status(@PathVariable long saleId, @PathVariable String rid, AuthUser user) {
        return payments.status(saleId, user.id(), rid);
    }

    @PostMapping("/checkout")
    public Map<String, Object> checkout(@PathVariable long saleId, @PathVariable String rid, AuthUser user) {
        limiter.check(user.id());
        return payments.checkout(saleId, user.id(), rid);
    }
}
