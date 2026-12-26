-- Differences between our records and a provider's that a person must look into.
CREATE TABLE reconciliation_issues (
    id         BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    provider   VARCHAR(50)  NOT NULL,
    reference  VARCHAR(100) NOT NULL,
    type       VARCHAR(40)  NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT uq_reconciliation_issues UNIQUE (provider, reference, type)
) ENGINE = InnoDB;
