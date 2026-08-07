package dev.queuex.sale;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@RestController
public class SaleController {
    private final SaleService sales;

    public SaleController(SaleService sales) {
        this.sales = sales;
    }

    /** Server time for the countdown. The countdown is cosmetic: the server enforces the start. */
    @GetMapping("/api/time")
    public ResponseEntity<Map<String, Object>> time() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Map.of("serverTimeMs", System.currentTimeMillis()));
    }

    @GetMapping("/api/sales")
    public ResponseEntity<List<Map<String, Object>>> list() {
        List<Map<String, Object>> out = sales.active().stream().map(SaleController::view).toList();
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(5, TimeUnit.SECONDS).cachePublic()).body(out);
    }

    @GetMapping("/api/sales/{id}")
    public ResponseEntity<Map<String, Object>> sale(@PathVariable long id) {
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(5, TimeUnit.SECONDS).cachePublic())
                .body(view(sales.require(id)));
    }

    private static Map<String, Object> view(Sale s) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", s.id());
        body.put("name", s.name());
        body.put("pricePaise", s.pricePaise());
        body.put("initialStock", s.initialStock());
        body.put("holdSeconds", s.holdSeconds());
        body.put("startsAtMs", s.startsAt().toEpochMilli());
        if (s.endsAt() != null) body.put("endsAtMs", s.endsAt().toEpochMilli());
        body.put("status", s.status());
        return body;
    }
}
