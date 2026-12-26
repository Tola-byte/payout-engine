package dev.payout.engine.payout;

import java.util.Optional;

import dev.payout.engine.bank.BankClient;
import dev.payout.engine.bank.BankResult;
import dev.payout.engine.bank.BankTransfer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Sends pending payouts to the bank and chases the ones without a clear answer. */
@Component
public class PayoutProcessor {

	private static final Logger log = LoggerFactory.getLogger(PayoutProcessor.class);

	private final PayoutClaims claims;

	private final PayoutService payouts;

	private final BankClient bank;

	public PayoutProcessor(PayoutClaims claims, PayoutService payouts, BankClient bank) {
		this.claims = claims;
		this.payouts = payouts;
		this.bank = bank;
	}

	/**
	 * Makes one attempt at a payout. Returns false if it isn't due or is already finished,
	 * which makes duplicate messages harmless. No transaction is open during the bank
	 * call, so a slow bank never holds a lock.
	 */
	public boolean process(long payoutId) {
		Optional<PayoutClaims.Claim> claim = claims.claim(payoutId);
		claim.ifPresent(this::attempt);
		return claim.isPresent();
	}

	private void attempt(PayoutClaims.Claim claim) {
		long id = claim.payout().id();
		try {
			switch (askBank(claim)) {
				case PAID -> payouts.markSucceeded(id);
				case FAILED -> payouts.markFailed(id);
				case NOT_FOUND, UNKNOWN -> {
					if (claims.flagForReviewIfOverdue(id)) {
						log.error("Payout {} is still unclear after 24 hours and needs a person to check it", id);
					}
				}
			}
		}
		catch (RuntimeException ex) {
			log.error("Could not process payout {}", id, ex);
		}
	}

	private BankResult askBank(PayoutClaims.Claim claim) {
		Payout payout = claim.payout();
		// The same reference every time, so the bank can tell a retry from a new payout.
		var transfer = new BankTransfer("payout-" + payout.id(), payout.amountKobo(), payout.bankCode(),
				payout.bankAccountNumber());
		if (claim.firstAttempt()) {
			return bank.send(transfer);
		}
		BankResult result = bank.find(transfer.reference());
		return result == BankResult.NOT_FOUND ? bank.send(transfer) : result;
	}

}
