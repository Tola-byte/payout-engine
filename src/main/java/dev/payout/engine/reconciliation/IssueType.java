package dev.payout.engine.reconciliation;

public enum IssueType {

	/** We released the customer's money, but the provider paid. We may have lost it. */
	PAID_BUT_WE_SAY_FAILED,

	/** We took the customer's money, but the provider has no payment. */
	MISSING_FROM_REPORT,

	/** Paid by a provider we didn't assign, so it may have been paid twice. */
	PAID_BY_WRONG_PROVIDER,

	AMOUNT_DIFFERS,

	/** A payment we have no payout for. */
	UNKNOWN_REFERENCE

}
