package dev.payout.engine.payout;

/** A request to send money to a bank account. The amount is in kobo. */
public record PayoutCommand(String idempotencyKey, long accountId, long amountKobo, String bankCode,
		String bankAccountNumber) {

	public PayoutCommand {
		if (idempotencyKey == null || idempotencyKey.isBlank()) {
			throw new IllegalArgumentException("idempotencyKey is required");
		}
		if (amountKobo <= 0) {
			throw new IllegalArgumentException("amountKobo must be positive");
		}
	}

}
