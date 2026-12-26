package dev.payout.engine.outbox;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Copies messages from the outbox table to Kafka. */
@Component
public class OutboxRelay {

	private final JdbcClient jdbc;

	private final KafkaTemplate<String, String> kafka;

	public OutboxRelay(JdbcClient jdbc, KafkaTemplate<String, String> kafka) {
		this.jdbc = jdbc;
		this.kafka = kafka;
	}

	private record Message(long id, String topic, String messageKey, String payload) {
	}

	/**
	 * Publishes the oldest waiting messages and returns how many. Messages are marked
	 * only after Kafka confirms them. A crash in between sends them again, so consumers
	 * must cope with duplicates.
	 */
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public int publishBatch() {
		List<Message> messages = jdbc.sql("""
				SELECT id, topic, message_key, payload FROM outbox
				WHERE published_at IS NULL ORDER BY id LIMIT 100
				FOR UPDATE SKIP LOCKED
				""").query(Message.class).list();
		if (messages.isEmpty()) {
			return 0;
		}
		CompletableFuture.allOf(messages.stream()
			.map(message -> kafka.send(message.topic(), message.messageKey(), message.payload()))
			.toArray(CompletableFuture[]::new)).join();
		jdbc.sql("UPDATE outbox SET published_at = NOW(6) WHERE id IN (:ids)")
			.param("ids", messages.stream().map(Message::id).toList())
			.update();
		return messages.size();
	}

}
