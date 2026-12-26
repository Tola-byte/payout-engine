package dev.payout.engine.reconciliation;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty("payouts.worker.enabled")
class ReconciliationJob {

	private final ReconciliationService reconciliation;

	ReconciliationJob(ReconciliationService reconciliation) {
		this.reconciliation = reconciliation;
	}

	@Scheduled(initialDelayString = "${payouts.reconciliation-interval}",
			fixedDelayString = "${payouts.reconciliation-interval}")
	void run() {
		reconciliation.reconcile();
	}

}
