CREATE TABLE investory.bank_ledger_account_review (
    account_id bigint PRIMARY KEY REFERENCES investory.bank_ledger_account(id) ON DELETE RESTRICT,
    display_name text CHECK (btrim(display_name) <> ''),
    role text CHECK (role IN ('MAIN', 'EVERYDAY_SPENDING', 'SAVINGS', 'INVESTMENT', 'FAMILY', 'EXTERNAL')),
    expects_statements boolean NOT NULL DEFAULT true
);
