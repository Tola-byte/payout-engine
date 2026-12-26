package dev.payout.engine.ledger;

/** A request to move money. Amounts are in kobo. */
public record TransferCommand(String idempotencyKey, long fromAccountId, long toAccountId, long amountKobo) {

	public TransferCommand {
		if (idempotencyKey == null || idempotencyKey.isBlank()) {
			throw new IllegalArgumentException("idempotencyKey is required");
		}
		if (amountKobo <= 0) {
			throw new IllegalArgumentException("amountKobo must be positive");
		}
		if (fromAccountId == toAccountId) {
			throw new IllegalArgumentException("Cannot transfer to the same account");
		}
	}

}
