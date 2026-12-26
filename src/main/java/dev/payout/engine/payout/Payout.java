package dev.payout.engine.payout;

/** The failure reason is null unless the payout failed. */
public record Payout(long id, String idempotencyKey, long accountId, long amountKobo, String bankCode,
		String bankAccountNumber, PayoutStatus status, String failureReason) {

	boolean matches(PayoutCommand command) {
		return accountId == command.accountId() && amountKobo == command.amountKobo()
				&& bankCode.equals(command.bankCode()) && bankAccountNumber.equals(command.bankAccountNumber());
	}

}
