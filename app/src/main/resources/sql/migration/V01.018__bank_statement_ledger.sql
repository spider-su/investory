CREATE TABLE investory.bank_ledger_account (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    profile_id bigint NOT NULL REFERENCES investory.portfolios(id) ON DELETE RESTRICT,
    external_account_id text NOT NULL CHECK (btrim(external_account_id) <> ''),
    currency varchar(3) NOT NULL REFERENCES investory.currencies(id),
    UNIQUE (profile_id, external_account_id)
);

CREATE TABLE investory.bank_ledger_statement (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    account_id bigint NOT NULL REFERENCES investory.bank_ledger_account(id) ON DELETE RESTRICT,
    source_sha256 varchar(64) NOT NULL CHECK (source_sha256 ~ '^[a-f0-9]{64}$'),
    period_start date NOT NULL,
    period_end date NOT NULL CHECK (period_end >= period_start),
    opening_balance numeric NOT NULL,
    closing_balance numeric NOT NULL,
    transaction_count integer NOT NULL CHECK (transaction_count >= 0),
    imported_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (account_id, source_sha256),
    EXCLUDE USING gist (account_id WITH =, daterange(period_start, period_end, '[]') WITH &&)
);

CREATE TABLE investory.bank_ledger_transaction (
    statement_id bigint NOT NULL REFERENCES investory.bank_ledger_statement(id) ON DELETE RESTRICT,
    source_ordinal integer NOT NULL CHECK (source_ordinal >= 1),
    booking_date date NOT NULL,
    operation_date date NOT NULL,
    description text NOT NULL,
    signed_amount numeric NOT NULL,
    balance_after numeric NOT NULL,
    PRIMARY KEY (statement_id, source_ordinal)
);

CREATE TRIGGER bank_ledger_account_immutable
    BEFORE DELETE OR UPDATE ON investory.bank_ledger_account
    FOR EACH ROW EXECUTE FUNCTION investory.shared_fn_reject_import_evidence_mutation();
CREATE TRIGGER bank_ledger_statement_immutable
    BEFORE DELETE OR UPDATE ON investory.bank_ledger_statement
    FOR EACH ROW EXECUTE FUNCTION investory.shared_fn_reject_import_evidence_mutation();
CREATE TRIGGER bank_ledger_transaction_immutable
    BEFORE DELETE OR UPDATE ON investory.bank_ledger_transaction
    FOR EACH ROW EXECUTE FUNCTION investory.shared_fn_reject_import_evidence_mutation();
