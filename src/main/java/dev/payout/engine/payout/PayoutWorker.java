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
import tools.jackson.databind.json.JsonMapper;

/** Starts payout attempts: new payouts arrive from Kafka, and unclear ones from the requery job. */
@Configuration
@EnableScheduling
@ConditionalOnProperty("payouts.worker.enabled")
public class PayoutWorker {

	private final OutboxRelay outbox;

	private final PayoutClaims claims;

	private final BankLanes lanes;

	private final JsonMapper json;

	public PayoutWorker(OutboxRelay outbox, PayoutClaims claims, BankLanes lanes, JsonMapper json) {
		this.outbox = outbox;
		this.claims = claims;
		this.lanes = lanes;
		this.json = json;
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

	/** If a message can't be read, the requery job still finds the payout within a minute or so. */
	@KafkaListener(topics = PayoutService.PAYOUT_REQUESTED)
	public void onPayoutRequested(ConsumerRecord<String, String> message) {
		var payout = json.readValue(message.value(), PayoutRequested.class);
		lanes.submit(payout.bankCode(), payout.payoutId());
	}

	@Scheduled(fixedDelay = 1000)
	public void requeryDuePayouts() {
		for (Payout payout : claims.findDue()) {
			lanes.submit(payout.bankCode(), payout.id());
		}
	}

}
