-- Money set aside for payouts that haven't finished. available = balance_kobo - held_kobo.
ALTER TABLE accounts
    ADD COLUMN held_kobo BIGINT NOT NULL DEFAULT 0,
    ADD CONSTRAINT ck_accounts_held CHECK (held_kobo >= 0);

CREATE TABLE payouts (
    id                  BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    idempotency_key     VARCHAR(100) NOT NULL,
    account_id          BIGINT       NOT NULL,
    amount_kobo         BIGINT       NOT NULL,
    bank_code           VARCHAR(6)   NOT NULL,
    bank_account_number CHAR(10)     NOT NULL,
    status              VARCHAR(20)  NOT NULL,
    created_at          TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT uq_payouts_idempotency_key UNIQUE (idempotency_key),
    CONSTRAINT fk_payouts_account FOREIGN KEY (account_id) REFERENCES accounts (id),
    CONSTRAINT ck_payouts_amount CHECK (amount_kobo > 0),
    CONSTRAINT ck_payouts_status CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED'))
) ENGINE = InnoDB;
