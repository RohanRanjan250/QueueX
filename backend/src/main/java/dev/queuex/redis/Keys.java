package dev.queuex.redis;

/**
 * Every key for one sale carries the hash tag {s:<id>}, so in Redis Cluster all of a sale's keys
 * live on one node and a single Lua script may touch them all.
 */
public final class Keys {
    private Keys() {}

    public static final String LEADER = "queuex:leader";
    public static final String EVENTS_GROUP = "writers";
    public static final String QEVENTS_GROUP = "qwriters";
    /** Shared consumer name: whichever instance is the writer re-reads the same pending list, in order. */
    public static final String WRITER_CONSUMER = "writer";

    public static String tag(long saleId) { return "{s:" + saleId + "}"; }

    public static String sale(long id) { return "sale:" + tag(id); }
    public static String stock(long id) { return "stock:" + tag(id); }
    public static String buyers(long id) { return "buyers:" + tag(id); }
    public static String holds(long id) { return "holds:" + tag(id); }
    public static String res(long id, String rid) { return "res:" + tag(id) + ":" + rid; }
    public static String resPattern(long id) { return "res:" + tag(id) + ":*"; }
    public static String events(long id) { return "events:" + tag(id); }
    public static String qevents(long id) { return "qevents:" + tag(id); }
    public static String idem(long id, long userId, String key) { return "idem:" + tag(id) + ":" + userId + ":" + key; }
    public static String paused(long id) { return "paused:" + tag(id); }
    public static String recover(long id) { return "recover:" + tag(id); }
    public static String soldout(long id) { return "soldout:" + tag(id); }
    public static String stats(long id) { return "stats:" + tag(id); }

    public static String seq(long id) { return "q:seq:" + tag(id); }
    public static String pos(long id) { return "q:pos:" + tag(id); }
    public static String serving(long id) { return "q:serving:" + tag(id); }
    public static String admitted(long id) { return "q:admitted:" + tag(id); }
    public static String ticks(long id) { return "q:ticks:" + tag(id); }
    public static String tickCount(long id) { return "q:tickcount:" + tag(id); }
    public static String tickClaims(long id) { return "q:tickclaims:" + tag(id); }
    public static String rate(long id) { return "q:rate:" + tag(id); }
    public static String tickGuard(long id) { return "q:tickguard:" + tag(id); }

    public static String benchOk(long id) { return "bench:ok:" + tag(id); }
    public static String benchRetries(long id) { return "bench:retries:" + tag(id); }
    public static String recoveryLock(long id) { return "lock:recovery:" + tag(id); }
    public static String reconcileReport(long id) { return "reconcile:" + tag(id); }
}
