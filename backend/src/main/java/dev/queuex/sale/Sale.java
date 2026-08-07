package dev.queuex.sale;

import java.time.Instant;

public record Sale(long id, String name, long pricePaise, int initialStock, int perUserLimit,
                   int holdSeconds, Instant startsAt, Instant endsAt, String status, String benchStrategy) {

    public boolean started(long nowMs) { return nowMs >= startsAt.toEpochMilli(); }

    public boolean ended(long nowMs) { return endsAt != null && nowMs > endsAt.toEpochMilli(); }
}
