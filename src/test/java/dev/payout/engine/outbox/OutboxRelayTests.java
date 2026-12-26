package dev.payout.engine.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import dev.payout.engine.TestcontainersConfiguration;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

@Import(TestcontainersConfiguration.class)
@SpringBootTest
@Timeout(60)
class OutboxRelayTests {

	@Autowired
	OutboxRelay relay;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	TransactionTemplate transaction;

	@Autowired
	ConsumerFactory<String, String> consumers;

	@BeforeEach
	void emptyOutbox() {
		jdbc.sql("DELETE FROM outbox").update();
	}

	@Test
	void publishesEachMessageOnceInOrder() {
		String topic = "test-" + UUID.randomUUID();
		addMessage(topic, "7");
		addMessage(topic, "8");

		assertThat(relay.publishBatch()).isEqualTo(2);
		assertThat(relay.publishBatch()).isZero();

		try (var consumer = consumers.createConsumer(topic, "")) {
			consumer.subscribe(List.of(topic));
			assertThat(KafkaTestUtils.getRecords(consumer, Duration.ofSeconds(20), 2))
				.extracting(ConsumerRecord::value)
				.containsExactly("7", "8");
		}
	}

	@Test
	void keepsTheMessageWhenKafkaIsDown() {
		addMessage("any", "7");
		KafkaTemplate<String, String> brokenKafka = mock();
		when(brokenKafka.send(anyString(), anyString(), anyString()))
			.thenReturn(CompletableFuture.failedFuture(new IllegalStateException("Kafka is down")));
		var brokenRelay = new OutboxRelay(jdbc, brokenKafka);

		assertThatThrownBy(() -> transaction.executeWithoutResult(status -> brokenRelay.publishBatch()))
			.hasRootCauseMessage("Kafka is down");

		assertThat(jdbc.sql("SELECT COUNT(*) FROM outbox WHERE published_at IS NULL").query(Long.class).single())
			.isEqualTo(1);
	}

	private void addMessage(String topic, String payload) {
		jdbc.sql("INSERT INTO outbox (topic, message_key, payload) VALUES (?, '058', ?)")
			.params(topic, payload)
			.update();
	}

}
