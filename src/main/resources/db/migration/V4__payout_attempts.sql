ALTER TABLE payouts
    ADD COLUMN attempts        INT          NOT NULL DEFAULT 0,
    ADD COLUMN next_attempt_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    -- Still unclear after the cutoff. The money stays held until a person checks with the bank.
    ADD COLUMN needs_review    BOOLEAN      NOT NULL DEFAULT FALSE,
    ADD INDEX ix_payouts_due (status, needs_review, next_attempt_at);
