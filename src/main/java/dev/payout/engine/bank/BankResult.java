package dev.payout.engine.bank;

public enum BankResult {

	PAID,

	FAILED,

	/** The bank has no record of the reference yet. The request may still arrive. */
	NOT_FOUND,

	/** We never connected, so this request cannot have reached the bank. */
	NOT_SENT,

	/** Timeout, error or unexpected answer: the bank may or may not have paid. */
	UNKNOWN

}
