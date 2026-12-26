package dev.payout.engine.payout;

/** The message sent to Kafka when a payout is requested. Its key is the payout id. */
record PayoutRequested(long payoutId, String bankCode) {
}
