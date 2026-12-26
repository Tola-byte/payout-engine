package dev.payout.engine.payout;

public class AccountNotFoundException extends RuntimeException {

	public AccountNotFoundException(long accountId) {
		super("No account with id " + accountId);
	}

}
