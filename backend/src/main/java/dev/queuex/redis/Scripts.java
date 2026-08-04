package dev.queuex.redis;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Lua scripts, loaded once. Spring runs them with EVALSHA and falls back to EVAL on NOSCRIPT,
 * so a Redis restart (which empties the script cache) is handled transparently.
 */
@Component
@SuppressWarnings("rawtypes")
public class Scripts {
    public final RedisScript<List> reserve = load("reserve");
    public final RedisScript<List> transition = load("transition");
    public final RedisScript<List> join = load("join");
    public final RedisScript<List> claim = load("claim");
    public final RedisScript<List> admitTick = load("admit_tick");
    public final RedisScript<List> serving = load("serving");
    public final RedisScript<Long> backlog = RedisScript.of(new ClassPathResource("lua/backlog.lua"), Long.class);
    public final RedisScript<Long> lockRenew = RedisScript.of(new ClassPathResource("lua/lock_renew.lua"), Long.class);
    public final RedisScript<Long> lockRelease = RedisScript.of(new ClassPathResource("lua/lock_release.lua"), Long.class);

    private static RedisScript<List> load(String name) {
        return RedisScript.of(new ClassPathResource("lua/" + name + ".lua"), List.class);
    }
}
