package dev.queuex.bench;

public enum StrategyName {
    NAIVE,          // A: read then write. Broken on purpose.
    PESSIMISTIC,    // B: SELECT ... FOR UPDATE
    CONDITIONAL,    // C: UPDATE ... WHERE remaining > 0
    OPTIMISTIC,     // D: version column + retry
    REDIS_LUA,      // E: the production path
    SHARDED         // F: stock split across rows
}
