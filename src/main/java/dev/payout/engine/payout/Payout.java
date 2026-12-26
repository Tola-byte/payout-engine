package dev.payout.engine.payout;

public record Payout(long id, String idempotencyKey, long accountId, long amountKobo, String bankCode,
		String bankAccountNumber, PayoutStatus status) {

	boolean matches(PayoutCommand command) {
		return accountId == command.accountId() && amountKobo == command.amountKobo()
				&& bankCode.equals(command.bankCode()) && bankAccountNumber.equals(command.bankAccountNumber());
	}

}
