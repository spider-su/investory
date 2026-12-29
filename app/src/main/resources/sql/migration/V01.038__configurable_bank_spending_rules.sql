ALTER TABLE investory.bank_spending_rule
    ADD COLUMN direction varchar(8) NOT NULL DEFAULT 'OUTGOING'
        CHECK (direction IN ('OUTGOING', 'INCOMING', 'EITHER')),
    ADD COLUMN source_account_id bigint REFERENCES investory.bank_ledger_account(id),
    ADD COLUMN counterparty_match text,
    ADD COLUMN counterparty_mode varchar(12) NOT NULL DEFAULT 'EXACT'
        CHECK (counterparty_mode IN ('EXACT', 'STARTS_WITH', 'CONTAINS')),
    ADD COLUMN title_mode varchar(12) NOT NULL DEFAULT 'EXACT'
        CHECK (title_mode IN ('EXACT', 'STARTS_WITH', 'CONTAINS')),
    ADD COLUMN normalized_merchant boolean NOT NULL DEFAULT false,
    ADD COLUMN operation_match text,
    ADD COLUMN operation_mode varchar(12) NOT NULL DEFAULT 'EXACT'
        CHECK (operation_mode IN ('EXACT', 'STARTS_WITH', 'CONTAINS')),
    ADD COLUMN maximum_amount numeric CHECK (maximum_amount > 0),
    ADD COLUMN economic_kind varchar(24),
    ADD COLUMN rental_asset_id bigint REFERENCES investory.real_estate(id),
    ADD COLUMN funding_purpose varchar(16),
    ALTER COLUMN category_id DROP NOT NULL,
    DROP CONSTRAINT bank_spending_rule_check,
    DROP CONSTRAINT bank_spending_rule_check1,
    DROP CONSTRAINT bank_spending_rule_check2,
    DROP CONSTRAINT bank_spending_rule_check3,
    ADD CONSTRAINT bank_spending_rule_conditions_check CHECK (
        account_match IS NOT NULL OR title_match IS NOT NULL OR counterparty_match IS NOT NULL
        OR operation_match IS NOT NULL OR source_account_id IS NOT NULL
        OR minimum_amount IS NOT NULL OR maximum_amount IS NOT NULL OR currency IS NOT NULL
        OR direction <> 'EITHER'),
    ADD CONSTRAINT bank_spending_rule_outputs_check CHECK (
        category_id IS NOT NULL OR treatment IS NOT NULL OR economic_kind IS NOT NULL
        OR rental_asset_id IS NOT NULL OR funding_purpose IS NOT NULL),
    ADD CONSTRAINT bank_spending_rule_range_check CHECK (
        ((minimum_amount IS NULL AND maximum_amount IS NULL) OR currency IS NOT NULL)
        AND (minimum_amount IS NULL OR maximum_amount IS NULL OR minimum_amount <= maximum_amount)),
    ADD UNIQUE (portfolio_id, id),
    ADD FOREIGN KEY (portfolio_id) REFERENCES investory.portfolios(id) ON DELETE CASCADE;

ALTER TABLE investory.bank_spending_assignment
    DROP CONSTRAINT bank_spending_assignment_portfolio_id_category_id_rule_id_fkey,
    DROP CONSTRAINT bank_spending_assignment_check1,
    ADD FOREIGN KEY (portfolio_id, rule_id) REFERENCES investory.bank_spending_rule(portfolio_id, id);

ALTER TABLE investory.bank_review_decision
    ADD COLUMN spending_rule_id bigint REFERENCES investory.bank_spending_rule(id);

CREATE TABLE investory.bank_spending_rule_application (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    portfolio_id bigint NOT NULL REFERENCES investory.portfolios(id) ON DELETE CASCADE,
    statement_id bigint NOT NULL,
    source_ordinal integer NOT NULL,
    rule_ids text NOT NULL,
    outcome varchar(16) NOT NULL CHECK (outcome IN ('APPLIED', 'CONFLICT')),
    actor text NOT NULL,
    revision varchar(64),
    recorded_at timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY (statement_id, source_ordinal)
        REFERENCES investory.bank_ledger_transaction(statement_id, source_ordinal)
);

CREATE INDEX ON investory.bank_spending_rule_application (portfolio_id, statement_id, source_ordinal, id DESC);

CREATE TRIGGER bank_spending_rule_application_scope
    BEFORE INSERT ON investory.bank_spending_rule_application
    FOR EACH ROW EXECUTE FUNCTION investory.check_bank_spending_assignment_scope();
