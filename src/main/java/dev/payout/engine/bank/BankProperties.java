package dev.payout.engine.bank;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("bank")
public record BankProperties(Duration timeout, List<Provider> providers) {

	public record Provider(String name, String baseUrl) {
	}

}
