CREATE TABLE investory.bank_review_external_rental_cash (
    portfolio_id bigint NOT NULL REFERENCES investory.portfolios(id) ON DELETE CASCADE,
    holding_id bigint NOT NULL REFERENCES investory.real_estate(id),
    cash_month date NOT NULL CHECK (EXTRACT(DAY FROM cash_month) = 1),
    purpose varchar(16) NOT NULL CHECK (purpose IN ('RECEIPT', 'OPERATING_COST', 'HOUSEHOLD_DRAW')),
    currency varchar(3) NOT NULL,
    amount numeric(30,12) NOT NULL CHECK (amount > 0),
    estimated boolean NOT NULL,
    evidence varchar(500) NOT NULL CHECK (btrim(evidence) <> ''),
    covered_statement_id bigint,
    covered_source_ordinal integer,
    PRIMARY KEY (portfolio_id, holding_id, cash_month, purpose, currency),
    UNIQUE (covered_statement_id, covered_source_ordinal),
    FOREIGN KEY (covered_statement_id, covered_source_ordinal)
        REFERENCES investory.bank_ledger_transaction(statement_id, source_ordinal) MATCH FULL
);
