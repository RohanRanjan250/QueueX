package dev.queuex.bench;

/** One way to take a unit of stock. Every implementation except NAIVE must never oversell. */
public interface InventoryStrategy {
    StrategyName name();

    Result reserve(long saleId, long userId);

    record Result(boolean ok, int retries) {
        public static Result ok(int retries) { return new Result(true, retries); }
        public static Result soldOut(int retries) { return new Result(false, retries); }
    }
}
