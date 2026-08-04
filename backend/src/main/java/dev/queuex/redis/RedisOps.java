package dev.queuex.redis;

import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/** Thin helpers over StringRedisTemplate for the few things the template does not do directly. */
@Component
public class RedisOps {
    private final StringRedisTemplate redis;
    private final Scripts scripts;

    public RedisOps(StringRedisTemplate redis, Scripts scripts) {
        this.redis = redis;
        this.scripts = scripts;
    }

    public StringRedisTemplate template() { return redis; }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public LuaResult run(RedisScript<List> script, List<String> keys, String... args) {
        List result = redis.execute(script, keys, (Object[]) args);
        return new LuaResult(result);
    }

    /** Redis server time in ms. Holds and the sale start use this single clock, not app clocks. */
    public long nowMs() {
        Long t = redis.execute((RedisCallback<Long>) c -> c.serverCommands().time());
        return t == null ? System.currentTimeMillis() : t;
    }

    public String runId() {
        Properties p = redis.execute((RedisCallback<Properties>) c -> c.serverCommands().info("server"));
        return p == null ? null : p.getProperty("run_id");
    }

    /** XGROUP CREATE ... MKSTREAM, ignoring "already exists". */
    public void ensureGroup(String stream, String group) {
        try {
            redis.execute((RedisCallback<Object>) c -> c.execute("XGROUP",
                    b("CREATE"), b(stream), b(group), b("0"), b("MKSTREAM")));
        } catch (Exception e) {
            if (!String.valueOf(e.getMessage()).contains("BUSYGROUP")
                    && !String.valueOf(e.getCause()).contains("BUSYGROUP")) throw e;
        }
    }

    /** Entries not yet delivered to the group plus delivered-but-unacknowledged ones. */
    public long streamBacklog(String stream, String group) {
        Long n = redis.execute(scripts.backlog, List.of(stream), group);
        return n == null ? 0 : n;
    }

    public List<String> scan(String pattern) {
        List<String> out = new ArrayList<>();
        try (Cursor<String> c = redis.scan(ScanOptions.scanOptions().match(pattern).count(1000).build())) {
            c.forEachRemaining(out::add);
        }
        return out;
    }

    public void deleteAll(List<String> keys) {
        for (int i = 0; i < keys.size(); i += 500) {
            redis.delete(keys.subList(i, Math.min(keys.size(), i + 500)));
        }
    }

    private static byte[] b(String s) { return s.getBytes(StandardCharsets.UTF_8); }
}
