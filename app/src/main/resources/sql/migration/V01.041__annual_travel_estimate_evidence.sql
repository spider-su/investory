CREATE TABLE investory.bank_review_annual_travel_estimate (
    portfolio_id bigint NOT NULL REFERENCES investory.portfolios(id) ON DELETE CASCADE,
    estimate_year integer NOT NULL CHECK (estimate_year BETWEEN 1900 AND 2200),
    source_account_id bigint NOT NULL REFERENCES investory.bank_ledger_account(id),
    amount numeric(20,2) NOT NULL CHECK (amount > 0),
    evidence varchar(500) NOT NULL CHECK (btrim(evidence) <> ''),
    PRIMARY KEY (portfolio_id, estimate_year)
);
