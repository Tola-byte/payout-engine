package dev.payout.engine.bank;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Picks a provider for each new payout. Every provider and bank pair has its own circuit
 * breaker, because a provider can lose its link to one bank while the others still work.
 */
public class BankRouter {

	private final List<BankClient> providers;

	private final int maxFailures;

	private final Duration wait;

	private final Map<String, CircuitBreaker> breakers = new ConcurrentHashMap<>();

	/** Providers are tried in the order given. */
	public BankRouter(List<BankClient> providers, int maxFailures, Duration wait) {
		this.providers = List.copyOf(providers);
		this.maxFailures = maxFailures;
		this.wait = wait;
	}

	/** The first provider that is not excluded and whose circuit allows a call to this bank. */
	public Optional<String> choose(String bankCode, Set<String> excluded) {
		return providers.stream()
			.map(BankClient::name)
			.filter(name -> !excluded.contains(name) && breaker(name, bankCode).allowsCall())
			.findFirst();
	}

	public BankResult send(String provider, BankTransfer transfer) {
		BankResult result = client(provider).send(transfer);
		CircuitBreaker breaker = breaker(provider, transfer.bankCode());
		// A declined transfer is still a healthy answer.
		if (result == BankResult.PAID || result == BankResult.FAILED) {
			breaker.recordSuccess();
		}
		else {
			breaker.recordFailure();
		}
		return result;
	}

	/** Ignores the circuit: we always need to know what happened to money already sent. */
	public BankResult find(String provider, String reference) {
		return client(provider).find(reference);
	}

	public List<String> providerNames() {
		return providers.stream().map(BankClient::name).toList();
	}

	public List<SettledTransfer> settledSince(String provider, Instant from) {
		return client(provider).settledSince(from);
	}

	private BankClient client(String name) {
		return providers.stream()
			.filter(provider -> provider.name().equals(name))
			.findFirst()
			.orElseThrow(() -> new IllegalStateException("No provider called " + name));
	}

	private CircuitBreaker breaker(String provider, String bankCode) {
		return breakers.computeIfAbsent(provider + "/" + bankCode,
				name -> new CircuitBreaker(name, maxFailures, wait, System::nanoTime));
	}

}
