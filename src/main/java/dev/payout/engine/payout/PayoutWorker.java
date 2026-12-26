package dev.payout.engine.payout;

import dev.payout.engine.outbox.OutboxRelay;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** Starts payout attempts: new payouts arrive from Kafka, and unclear ones from the requery job. */
@Configuration
@EnableScheduling
@ConditionalOnProperty("payouts.worker.enabled")
public class PayoutWorker {

	private final OutboxRelay outbox;

	private final PayoutClaims claims;

	private final BankLanes lanes;

	public PayoutWorker(OutboxRelay outbox, PayoutClaims claims, BankLanes lanes) {
		this.outbox = outbox;
		this.claims = claims;
		this.lanes = lanes;
	}

	@Bean
	static NewTopic payoutRequestedTopic() {
		return TopicBuilder.name(PayoutService.PAYOUT_REQUESTED).partitions(3).replicas(1).build();
	}

	@Scheduled(fixedDelay = 200)
	public void publishOutbox() {
		while (outbox.publishBatch() > 0) {
			// keep going until the outbox is empty
		}
	}

	/** The key is the bank code and the value is the payout id. */
	@KafkaListener(topics = PayoutService.PAYOUT_REQUESTED)
	public void onPayoutRequested(ConsumerRecord<String, String> message) {
		lanes.submit(message.key(), Long.parseLong(message.value()));
	}

	@Scheduled(fixedDelay = 1000)
	public void requeryDuePayouts() {
		for (Payout payout : claims.findDue()) {
			lanes.submit(payout.bankCode(), payout.id());
		}
	}

}
