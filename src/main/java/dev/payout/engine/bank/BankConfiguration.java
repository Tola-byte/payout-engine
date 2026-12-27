package dev.payout.engine.bank;

import java.io.IOException;
import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(BankProperties.class)
public class BankConfiguration {

	@Bean
	BankRouter bankRouter(BankProperties properties) {
		var clients = properties.providers()
			.stream()
			.map(provider -> new BankClient(provider.name(), provider.baseUrl(), properties.timeout()))
			.toList();
		return new BankRouter(clients, 5, Duration.ofSeconds(30));
	}

	@Configuration
	@ConditionalOnProperty("bank.simulator.enabled")
	static class Simulators {

		private static final Duration DELAY = Duration.ofSeconds(8);

		@Bean
		BankSimulator providerASimulator(@Value("${bank.simulator.latency}") Duration latency) throws IOException {
			return new BankSimulator(8090, DELAY, latency);
		}

		@Bean
		BankSimulator providerBSimulator(@Value("${bank.simulator.latency}") Duration latency) throws IOException {
			return new BankSimulator(8091, DELAY, latency);
		}

	}

}
