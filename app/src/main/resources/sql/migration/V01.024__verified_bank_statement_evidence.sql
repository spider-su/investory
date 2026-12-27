ALTER TABLE investory.bank_ledger_statement
    ADD COLUMN verified_coverage boolean NOT NULL DEFAULT false;

ALTER TABLE investory.bank_ledger_transaction
    ALTER COLUMN counterparty_account TYPE text,
    ADD COLUMN title text,
    ADD COLUMN counterparty_name text,
    ADD COLUMN counterparty_account_raw text;
