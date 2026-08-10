package dev.queuex.cluster;

import dev.queuex.config.QueueXProperties;
import dev.queuex.redis.Keys;
import dev.queuex.redis.RedisOps;
import dev.queuex.redis.Scripts;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * A Redis lease (SET NX PX + owner-checked renew). We treat ourselves as leader only for 3 s
 * after a successful renew while the key lives 6 s, so a slow instance gives up before another
 * can take over. This is an efficiency lock only: everything the leader does is also safe to
 * run twice (CAS scripts, idempotent writes, fenced Postgres writers).
 */
@Component
public class LeaderElection {
    private static final Logger log = LoggerFactory.getLogger(LeaderElection.class);
    private static final long TTL_MS = 6000, LEASE_MS = 3000;

    private final RedisOps redis;
    private final Scripts scripts;
    private final String me;
    private volatile long leaseUntil;
    private final List<Runnable> onStepDown = new java.util.concurrent.CopyOnWriteArrayList<>();

    public LeaderElection(RedisOps redis, Scripts scripts, QueueXProperties props) {
        this.redis = redis;
        this.scripts = scripts;
        this.me = props.instanceId() + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    public String id() { return me; }

    public boolean isLeader() { return System.currentTimeMillis() < leaseUntil; }

    public void onStepDown(Runnable r) { onStepDown.add(r); }

    public void tick() {
        boolean was = isLeader();
        long start = System.currentTimeMillis();
        boolean held;
        try {
            Long renewed = redis.template().execute(scripts.lockRenew, List.of(Keys.LEADER), me, Long.toString(TTL_MS));
            held = renewed != null && renewed == 1;
            if (!held) {
                held = Boolean.TRUE.equals(redis.template().opsForValue()
                        .setIfAbsent(Keys.LEADER, me, Duration.ofMillis(TTL_MS)));
            }
        } catch (RuntimeException e) {
            held = false;
        }
        leaseUntil = held ? start + LEASE_MS : 0;
        if (held && !was) log.info("{} became leader", me);
        if (!held && was) {
            log.info("{} is no longer leader", me);
            onStepDown.forEach(Runnable::run);
        }
    }

    public void release() {
        try {
            redis.template().execute(scripts.lockRelease, List.of(Keys.LEADER), me);
        } catch (RuntimeException ignored) {
            // the lease will simply expire
        }
        leaseUntil = 0;
    }
}
