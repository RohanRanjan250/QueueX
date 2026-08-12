package dev.queuex.admin;

import dev.queuex.bench.BenchService;
import dev.queuex.bench.StrategyName;
import dev.queuex.common.ApiException;
import dev.queuex.metrics.StatsService;
import dev.queuex.reconcile.Reconciler;
import dev.queuex.recovery.RecoveryService;
import dev.queuex.sale.Sale;
import dev.queuex.sale.SaleService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/admin/sales")
public class AdminController {
    private final SaleService sales;
    private final StatsService stats;
    private final BenchService bench;
    private final Reconciler reconciler;
    private final ReportService reports;
    private final RecoveryService recovery;

    public AdminController(SaleService sales, StatsService stats, BenchService bench, Reconciler reconciler,
                           ReportService reports, RecoveryService recovery) {
        this.sales = sales;
        this.stats = stats;
        this.bench = bench;
        this.reconciler = reconciler;
        this.reports = reports;
        this.recovery = recovery;
    }

    @PostMapping
    public Sale create(@RequestBody SaleService.CreateSale body) {
        return sales.create(body);
    }

    @GetMapping
    public List<Sale> list() {
        return sales.all();
    }

    @GetMapping("/{id}/stats")
    public Map<String, Long> stats(@PathVariable long id) {
        return stats.stats(id);
    }

    public record StrategyRequest(String strategy) {}

    @PostMapping("/{id}/strategy")
    public Map<String, Object> strategy(@PathVariable long id, @RequestBody StrategyRequest body) {
        StrategyName name;
        try {
            name = StrategyName.valueOf(body.strategy().toUpperCase());
        } catch (RuntimeException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "UNKNOWN_STRATEGY", "Use one of NAIVE, PESSIMISTIC, "
                    + "CONDITIONAL, OPTIMISTIC, REDIS_LUA, SHARDED");
        }
        bench.switchTo(id, name);
        return Map.of("saleId", id, "strategy", name.name());
    }

    @PostMapping("/{id}/bench/reset")
    public Map<String, Object> benchReset(@PathVariable long id) {
        bench.reset(id);
        return bench.report(id);
    }

    @GetMapping("/{id}/bench")
    public Map<String, Object> benchReport(@PathVariable long id) {
        return bench.report(id);
    }

    @PostMapping("/{id}/reconcile")
    public Reconciler.Report reconcile(@PathVariable long id) {
        return reconciler.run(id);
    }

    @GetMapping("/{id}/report")
    public Map<String, Object> report(@PathVariable long id) {
        return reports.report(id);
    }

    @PostMapping("/{id}/recover")
    public Map<String, Object> recover(@PathVariable long id) {
        sales.require(id);
        recovery.flag(id);
        if (!recovery.tryRecover(id)) throw ApiException.retryLater("RECOVERY_RUNNING", "Recovery already running", 2);
        return Map.of("saleId", id, "recovered", true);
    }
}
