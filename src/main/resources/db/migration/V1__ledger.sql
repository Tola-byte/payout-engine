-- All money is stored in kobo as a whole number. Never use FLOAT or DOUBLE for money.

CREATE TABLE accounts (
    id           BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    name         VARCHAR(100) NOT NULL,
    balance_kobo BIGINT       NOT NULL DEFAULT 0,
    created_at   TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
) ENGINE = InnoDB;

CREATE TABLE transfers (
    id              BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    idempotency_key VARCHAR(100) NOT NULL,
    from_account_id BIGINT       NOT NULL,
    to_account_id   BIGINT       NOT NULL,
    amount_kobo     BIGINT       NOT NULL,
    created_at      TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT uq_transfers_idempotency_key UNIQUE (idempotency_key),
    CONSTRAINT fk_transfers_from FOREIGN KEY (from_account_id) REFERENCES accounts (id),
    CONSTRAINT fk_transfers_to FOREIGN KEY (to_account_id) REFERENCES accounts (id),
    CONSTRAINT ck_transfers_amount CHECK (amount_kobo > 0)
) ENGINE = InnoDB;

-- Each transfer writes two rows: a negative one for the sender and a positive one
-- for the receiver, so every transfer sums to zero.
CREATE TABLE ledger_entries (
    id          BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    transfer_id BIGINT       NOT NULL,
    account_id  BIGINT       NOT NULL,
    amount_kobo BIGINT       NOT NULL,
    created_at  TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_entries_transfer FOREIGN KEY (transfer_id) REFERENCES transfers (id),
    CONSTRAINT fk_entries_account FOREIGN KEY (account_id) REFERENCES accounts (id)
) ENGINE = InnoDB;
