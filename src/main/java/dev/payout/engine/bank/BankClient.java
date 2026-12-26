package dev.payout.engine.bank;

import java.net.http.HttpClient;
import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

@Component
public class BankClient {

	private static final Logger log = LoggerFactory.getLogger(BankClient.class);

	private final RestClient http;

	public BankClient(@Value("${bank.base-url}") String baseUrl, @Value("${bank.timeout}") Duration timeout) {
		var requests = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(timeout).build());
		requests.setReadTimeout(timeout);
		this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(requests).build();
	}

	private record Answer(String status) {
	}

	public BankResult send(BankTransfer transfer) {
		try {
			return toResult(http.post()
				.uri("/transfers")
				.contentType(MediaType.APPLICATION_JSON)
				.body(transfer)
				.retrieve()
				.body(Answer.class));
		}
		catch (RestClientException ex) {
			return unknown(transfer.reference(), ex);
		}
	}

	public BankResult find(String reference) {
		try {
			return toResult(http.get().uri("/transfers/{reference}", reference).retrieve().body(Answer.class));
		}
		catch (HttpClientErrorException.NotFound ex) {
			return BankResult.NOT_FOUND;
		}
		catch (RestClientException ex) {
			return unknown(reference, ex);
		}
	}

	/** Only a clear PAID or FAILED counts as an answer. */
	private static BankResult toResult(Answer answer) {
		return switch (answer == null ? null : answer.status()) {
			case "PAID" -> BankResult.PAID;
			case "FAILED" -> BankResult.FAILED;
			case null, default -> BankResult.UNKNOWN;
		};
	}

	private static BankResult unknown(String reference, RestClientException ex) {
		log.warn("No clear answer from the bank for {}: {}", reference, ex.getMessage());
		return BankResult.UNKNOWN;
	}

}
