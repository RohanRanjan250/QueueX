package dev.queuex.queue;

import dev.queuex.auth.AuthUser;
import dev.queuex.auth.RateLimiter;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.concurrent.TimeUnit;

@RestController
@RequestMapping("/api/sales/{saleId}/queue")
public class QueueController {
    private final QueueService queue;
    private final RateLimiter limiter;

    public QueueController(QueueService queue, RateLimiter limiter) {
        this.queue = queue;
        this.limiter = limiter;
    }

    @GetMapping("/challenge")
    public Map<String, Object> challenge(@PathVariable long saleId, AuthUser user) {
        return queue.challenge(saleId, user.id());
    }

    @PostMapping("/join")
    public QueueService.JoinResponse join(@PathVariable long saleId, AuthUser user,
                                          @RequestBody(required = false) QueueService.JoinRequest body) {
        limiter.check(user.id());
        return queue.join(saleId, user.id(), body);
    }

    /** Same answer for everyone and no auth, so Nginx can cache it for one second. */
    @GetMapping("/serving")
    public ResponseEntity<QueueService.Serving> serving(@PathVariable long saleId) {
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(1, TimeUnit.SECONDS).cachePublic())
                .body(queue.serving(saleId));
    }

    public record AdmitRequest(String queueToken) {}

    @PostMapping("/admit")
    public QueueService.Admit admit(@PathVariable long saleId, AuthUser user, @RequestBody AdmitRequest body) {
        limiter.check(user.id());
        return queue.admit(saleId, user.id(), body.queueToken());
    }
}
