CREATE TABLE batches (
    id              BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    idempotency_key VARCHAR(100) NOT NULL,
    account_id      BIGINT       NOT NULL,
    -- SHA-256 of the items, to tell a retry from a different batch with the same key
    items_hash      CHAR(64)     NOT NULL,
    created_at      TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT uq_batches_idempotency_key UNIQUE (idempotency_key),
    CONSTRAINT fk_batches_account FOREIGN KEY (account_id) REFERENCES accounts (id)
) ENGINE = InnoDB;

ALTER TABLE payouts
    ADD COLUMN batch_id       BIGINT      NULL,
    ADD COLUMN failure_reason VARCHAR(40) NULL,
    ADD CONSTRAINT fk_payouts_batch FOREIGN KEY (batch_id) REFERENCES batches (id);
