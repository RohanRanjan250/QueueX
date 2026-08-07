package dev.queuex.queue;

import dev.queuex.config.QueueXProperties;
import dev.queuex.redis.Keys;
import dev.queuex.redis.LuaResult;
import dev.queuex.redis.RedisOps;
import dev.queuex.redis.Scripts;
import dev.queuex.sale.Sale;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Turns the spike into a steady flow. Every instance may call tick(); the script itself makes
 * sure only one tick per second happens cluster-wide, so there is no leader to lose.
 */
@Service
public class AdmissionService {
    private final RedisOps redis;
    private final Scripts scripts;
    private final QueueXProperties props;

    public AdmissionService(RedisOps redis, Scripts scripts, QueueXProperties props) {
        this.redis = redis;
        this.scripts = scripts;
        this.props = props;
    }

    public LuaResult tick(Sale sale) {
        long id = sale.id();
        var a = props.admission();
        return redis.run(scripts.admitTick, List.of(Keys.stock(id), Keys.holds(id), Keys.serving(id), Keys.seq(id),
                        Keys.admitted(id), Keys.soldout(id), Keys.paused(id), Keys.ticks(id), Keys.tickCount(id),
                        Keys.tickClaims(id), Keys.rate(id), Keys.tickGuard(id), Keys.sale(id)),
                Integer.toString(a.ratePerSecond()), Double.toString(a.overAdmitFactor()),
                Integer.toString(a.claimWindowSeconds()));
    }
}
