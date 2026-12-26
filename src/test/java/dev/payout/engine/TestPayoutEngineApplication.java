package dev.payout.engine;

import org.springframework.boot.SpringApplication;

public class TestPayoutEngineApplication {

	public static void main(String[] args) {
		SpringApplication.from(PayoutEngineApplication::main).with(TestcontainersConfiguration.class).run(args);
	}

}
