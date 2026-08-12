package dev.queuex.jobs;

import dev.queuex.auth.RateLimiter;
import dev.queuex.cluster.LeaderElection;
import dev.queuex.expiry.ExpirySweeper;
import dev.queuex.metrics.StatsService;
import dev.queuex.payment.RefundWorker;
import dev.queuex.queue.AdmissionService;
import dev.queuex.reconcile.Reconciler;
import dev.queuex.recovery.RecoveryService;
import dev.queuex.sale.Sale;
import dev.queuex.sale.SaleService;
import dev.queuex.stream.OrderWriter;
import dev.queuex.stream.QueueEventWriter;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.function.Consumer;

/**
 * All background loops. Admission ticks, health checks and stats run on every instance;
 * the rest run on the leader only. Every loop is safe to run twice, so a brief overlap during a
 * leader change cannot break anything.
 */
@Component
@ConditionalOnProperty(name = "queuex.workers-enabled", havingValue = "true", matchIfMissing = true)
public class BackgroundJobs {
    private static final Logger log = LoggerFactory.getLogger(BackgroundJobs.class);

    private final LeaderElection leader;
    private final SaleService sales;
    private final AdmissionService admission;
    private final ExpirySweeper sweeper;
    private final OrderWriter orders;
    private final QueueEventWriter queueEvents;
    private final Reconciler reconciler;
    private final RefundWorker refunds;
    private final RecoveryService recovery;
    private final StatsService stats;
    private final RateLimiter limiter;

    public BackgroundJobs(LeaderElection leader, SaleService sales, AdmissionService admission, ExpirySweeper sweeper,
                          OrderWriter orders, QueueEventWriter queueEvents, Reconciler reconciler, RefundWorker refunds,
                          RecoveryService recovery, StatsService stats, RateLimiter limiter) {
        this.leader = leader;
        this.sales = sales;
        this.admission = admission;
        this.sweeper = sweeper;
        this.orders = orders;
        this.queueEvents = queueEvents;
        this.reconciler = reconciler;
        this.refunds = refunds;
        this.recovery = recovery;
        this.stats = stats;
        this.limiter = limiter;
        leader.onStepDown(orders::stepDown);
        leader.onStepDown(queueEvents::stepDown);
    }

    @Scheduled(fixedDelay = 1000)
    public void leadership() { safe("leader", leader::tick); }

    @Scheduled(fixedDelay = 2000)
    public void saleCache() {
        safe("sales", () -> {
            sales.refresh();
            if (leader.isLeader()) sales.updateStatuses();
        });
    }

    @Scheduled(fixedRate = 250)
    public void admit() {
        long now = System.currentTimeMillis();
        eachSale("admission", s -> { if (s.started(now) && !s.ended(now)) admission.tick(s); });
    }

    @Scheduled(fixedDelay = 500)
    public void health() {
        safe("recovery-check", () -> recovery.checkHealth(sales.active()));
        safe("recovery-run", () -> recovery.runPending(sales.active()));
    }

    @Scheduled(fixedDelay = 100)
    public void writers() {
        if (!leader.isLeader()) return;
        eachSale("order-writer", s -> orders.drain(s.id(), 20));
        eachSale("queue-writer", s -> queueEvents.drain(s.id(), 20));
    }

    @Scheduled(fixedDelay = 1000)
    public void sweep() {
        if (leader.isLeader()) eachSale("sweeper", s -> sweeper.runOnce(s.id()));
    }

    @Scheduled(fixedDelay = 10_000, initialDelay = 5000)
    public void reconcile() {
        if (leader.isLeader()) eachSale("reconciler", s -> reconciler.run(s.id()));
    }

    @Scheduled(fixedDelay = 2000)
    public void refund() {
        if (leader.isLeader()) safe("refunds", refunds::runOnce);
    }

    @Scheduled(fixedDelay = 1000)
    public void statsPoll() { safe("stats", stats::poll); }

    @Scheduled(fixedDelay = 10_000)
    public void limiterCleanup() { limiter.cleanup(); }

    @PreDestroy
    public void shutdown() { leader.release(); }

    private void eachSale(String name, Consumer<Sale> job) {
        for (Sale s : sales.active()) safe(name + ":" + s.id(), () -> job.accept(s));
    }

    private void safe(String name, Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            log.warn("Job {} failed: {}", name, e.toString());
        }
    }
}
