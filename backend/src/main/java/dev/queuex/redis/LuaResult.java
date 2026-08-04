package dev.queuex.redis;

import java.util.List;

/** A Lua reply: element 0 is always an integer code; the rest are read as strings or longs. */
public record LuaResult(List<?> raw) {
    public long code() { return asLong(0); }

    public String str(int i) {
        Object o = raw.get(i);
        return o == null ? null : o.toString();
    }

    public long asLong(int i) {
        Object o = raw.get(i);
        if (o instanceof Number n) return n.longValue();
        return Long.parseLong(o.toString());
    }
}
