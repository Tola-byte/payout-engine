package dev.payout.engine.bank;

/** One line of a provider's settlement report: a transfer it really paid. */
public record SettledTransfer(String reference, long amountKobo) {
}
