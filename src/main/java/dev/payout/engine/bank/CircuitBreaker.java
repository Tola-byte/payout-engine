package dev.payout.engine.bank;

import java.time.Duration;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Stops calls after too many failures in a row. While it is open, it lets one trial call
 * through per waiting period, and one success closes it again.
 */
class CircuitBreaker {

	private static final Logger log = LoggerFactory.getLogger(CircuitBreaker.class);

	private final String name;

	private final int maxFailures;

	private final long waitNanos;

	private final LongSupplier nanoTime;

	private int failuresInARow;

	private long lastOpenedOrTried;

	CircuitBreaker(String name, int maxFailures, Duration wait, LongSupplier nanoTime) {
		this.name = name;
		this.maxFailures = maxFailures;
		this.waitNanos = wait.toNanos();
		this.nanoTime = nanoTime;
	}

	synchronized boolean allowsCall() {
		if (failuresInARow < maxFailures) {
			return true;
		}
		long now = nanoTime.getAsLong();
		if (now - lastOpenedOrTried < waitNanos) {
			return false;
		}
		// Restart the wait now, so only this caller gets to try.
		lastOpenedOrTried = now;
		return true;
	}

	synchronized void recordSuccess() {
		if (failuresInARow >= maxFailures) {
			log.info("Circuit for {} closed", name);
		}
		failuresInARow = 0;
	}

	synchronized void recordFailure() {
		failuresInARow++;
		if (failuresInARow >= maxFailures) {
			lastOpenedOrTried = nanoTime.getAsLong();
		}
		if (failuresInARow == maxFailures) {
			log.warn("Circuit for {} opened after {} failures in a row", name, maxFailures);
		}
	}

}
