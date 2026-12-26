package dev.payout.engine.bank;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

class CircuitBreakerTests {

	private final AtomicLong now = new AtomicLong();

	private final CircuitBreaker breaker = new CircuitBreaker("test", 2, Duration.ofSeconds(30), now::get);

	@Test
	void opensOnlyAfterFailuresInARow() {
		breaker.recordFailure();
		breaker.recordSuccess();
		breaker.recordFailure();
		assertThat(breaker.allowsCall()).isTrue();

		breaker.recordFailure();
		assertThat(breaker.allowsCall()).isFalse();
	}

	@Test
	void letsOneTrialCallThroughAfterTheWait() {
		open();
		wait(30);

		assertThat(breaker.allowsCall()).isTrue();
		assertThat(breaker.allowsCall()).isFalse();
	}

	@Test
	void failedTrialKeepsItOpenAndSuccessfulTrialClosesIt() {
		open();
		wait(30);
		breaker.allowsCall();
		breaker.recordFailure();
		wait(29);
		assertThat(breaker.allowsCall()).isFalse();

		wait(1);
		assertThat(breaker.allowsCall()).isTrue();
		breaker.recordSuccess();
		assertThat(breaker.allowsCall()).isTrue();
		assertThat(breaker.allowsCall()).isTrue();
	}

	private void open() {
		breaker.recordFailure();
		breaker.recordFailure();
	}

	private void wait(int seconds) {
		now.addAndGet(Duration.ofSeconds(seconds).toNanos());
	}

}
