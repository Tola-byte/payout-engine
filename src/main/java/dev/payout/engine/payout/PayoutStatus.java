package dev.payout.engine.payout;

public enum PayoutStatus {

	/** The money is held, but we don't know the bank's final answer yet. */
	PENDING,

	SUCCEEDED,

	FAILED

}
