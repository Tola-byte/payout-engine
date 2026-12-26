package dev.payout.engine.payout;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** Checks for due payouts every second. */
@Configuration
@EnableScheduling
@ConditionalOnProperty("payouts.worker.enabled")
public class PayoutWorker {

	private final PayoutProcessor processor;

	public PayoutWorker(PayoutProcessor processor) {
		this.processor = processor;
	}

	@Scheduled(fixedDelay = 1000)
	public void processDuePayouts() {
		while (processor.processNext()) {
			// keep going until nothing is due
		}
	}

}
