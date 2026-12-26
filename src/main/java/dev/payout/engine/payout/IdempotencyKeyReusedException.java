package dev.payout.engine.payout;

public class IdempotencyKeyReusedException extends RuntimeException {

	public IdempotencyKeyReusedException() {
		super("This idempotency key was already used for a different payout");
	}

}
