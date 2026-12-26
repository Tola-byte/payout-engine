# Payout Engine

Sends money to banks that can be slow, down or unclear about what happened, without losing a payout or paying one twice.

Work in progress. Java 25, Spring Boot, MySQL, Kafka.

## Run

Docker must be running. Gradle downloads Java 25 if you don't have it.

    docker compose up -d --wait
    ./gradlew bootRun
    curl localhost:8080/actuator/health

## Test

Tests start their own MySQL and Kafka containers.

    ./gradlew test

## Roadmap

- [x] Ledger transfers and payout API
- [x] Bank simulator, timeouts and requery
- [x] Outbox, Kafka and workers
- [x] Routing, circuit breakers and batches
- [x] Reconciliation and chaos test
