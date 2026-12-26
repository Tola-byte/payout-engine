package dev.payout.engine.payout;

/** A batch and how many of its payouts are in each state. */
public record Batch(long id, long accountId, long total, long pending, long succeeded, long failed) {
}
