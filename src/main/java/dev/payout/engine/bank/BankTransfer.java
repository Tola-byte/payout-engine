package dev.payout.engine.bank;

/** What we send to the bank. It must pay a reference at most once, so retries reuse the same one. */
public record BankTransfer(String reference, long amountKobo, String bankCode, String accountNumber) {
}
