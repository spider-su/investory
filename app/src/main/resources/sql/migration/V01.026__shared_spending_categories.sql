CREATE TABLE investory.spending_category (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    portfolio_id bigint NOT NULL REFERENCES investory.portfolios(id) ON DELETE CASCADE,
    name varchar(120) NOT NULL,
    name_key text GENERATED ALWAYS AS (lower(btrim(name))) STORED NOT NULL,
    UNIQUE (portfolio_id, name_key),
    UNIQUE (portfolio_id, id)
);

CREATE FUNCTION investory.ensure_spending_category(scope_id bigint, category_name varchar)
RETURNS bigint LANGUAGE sql AS $$
    INSERT INTO investory.spending_category (portfolio_id, name)
    VALUES (scope_id, category_name)
    ON CONFLICT (portfolio_id, name_key) DO UPDATE SET name = spending_category.name
    RETURNING id;
$$;

ALTER TABLE investory.retirement_plans ADD UNIQUE (portfolio_id, id);
ALTER TABLE investory.retirement_annual_cost_years ADD COLUMN portfolio_id bigint;
UPDATE investory.retirement_annual_cost_years y SET portfolio_id = p.portfolio_id
FROM investory.retirement_plans p WHERE p.id = y.plan_id;
ALTER TABLE investory.retirement_annual_cost_years
    ALTER COLUMN portfolio_id SET NOT NULL,
    ADD UNIQUE (portfolio_id, id),
    ADD FOREIGN KEY (portfolio_id, plan_id)
        REFERENCES investory.retirement_plans (portfolio_id, id) ON DELETE CASCADE;

INSERT INTO investory.spending_category (portfolio_id, name)
SELECT DISTINCT ON (y.portfolio_id, lower(btrim(g.name))) y.portfolio_id, g.name
FROM investory.retirement_annual_cost_groups g
JOIN investory.retirement_annual_cost_years y ON y.id = g.year_id
ORDER BY y.portfolio_id, lower(btrim(g.name)), g.id;

ALTER TABLE investory.retirement_annual_cost_groups
    ADD COLUMN portfolio_id bigint,
    ADD COLUMN category_id bigint;
UPDATE investory.retirement_annual_cost_groups g
SET portfolio_id = y.portfolio_id, category_id = c.id
FROM investory.retirement_annual_cost_years y
JOIN investory.spending_category c ON c.portfolio_id = y.portfolio_id
WHERE y.id = g.year_id AND c.name_key = lower(btrim(g.name));
ALTER TABLE investory.retirement_annual_cost_groups
    ALTER COLUMN portfolio_id SET NOT NULL,
    ALTER COLUMN category_id SET NOT NULL,
    ADD FOREIGN KEY (portfolio_id, year_id)
        REFERENCES investory.retirement_annual_cost_years (portfolio_id, id) ON DELETE CASCADE,
    ADD FOREIGN KEY (portfolio_id, category_id)
        REFERENCES investory.spending_category (portfolio_id, id);

CREATE TABLE investory.bank_spending_rule (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    portfolio_id bigint NOT NULL,
    category_id bigint NOT NULL,
    account_match text,
    title_match text,
    treatment varchar(16) CHECK (treatment IN ('RECURRING', 'ANNUAL_EXTRA')),
    minimum_amount numeric CHECK (minimum_amount > 0),
    currency varchar(3) REFERENCES investory.currencies(id),
    active boolean NOT NULL DEFAULT true,
    UNIQUE (portfolio_id, category_id, id),
    FOREIGN KEY (portfolio_id, category_id)
        REFERENCES investory.spending_category (portfolio_id, id) ON DELETE CASCADE,
    CHECK (account_match IS NOT NULL OR title_match IS NOT NULL),
    CHECK (treatment IS NULL OR (account_match IS NOT NULL AND title_match IS NOT NULL)),
    CHECK (treatment IS DISTINCT FROM 'ANNUAL_EXTRA' OR minimum_amount IS NOT NULL),
    CHECK ((minimum_amount IS NULL) = (currency IS NULL))
);

CREATE TABLE investory.bank_spending_assignment (
    statement_id bigint NOT NULL,
    source_ordinal integer NOT NULL,
    portfolio_id bigint NOT NULL,
    category_id bigint,
    treatment varchar(16) CHECK (treatment IN ('RECURRING', 'ANNUAL_EXTRA')),
    rule_id bigint,
    PRIMARY KEY (statement_id, source_ordinal),
    FOREIGN KEY (statement_id, source_ordinal)
        REFERENCES investory.bank_ledger_transaction (statement_id, source_ordinal),
    FOREIGN KEY (portfolio_id, category_id)
        REFERENCES investory.spending_category (portfolio_id, id),
    FOREIGN KEY (portfolio_id, category_id, rule_id)
        REFERENCES investory.bank_spending_rule (portfolio_id, category_id, id),
    CHECK (category_id IS NOT NULL OR treatment IS NOT NULL),
    CHECK (rule_id IS NULL OR category_id IS NOT NULL)
);

CREATE FUNCTION investory.check_bank_spending_assignment_scope() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM investory.bank_ledger_statement s
        JOIN investory.bank_ledger_account a ON a.id = s.account_id
        WHERE s.id = NEW.statement_id AND a.profile_id = NEW.portfolio_id
    ) THEN
        RAISE EXCEPTION 'Bank spending assignment must belong to its statement portfolio'
            USING ERRCODE = '23503';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER bank_spending_assignment_scope
    BEFORE INSERT OR UPDATE ON investory.bank_spending_assignment
    FOR EACH ROW EXECUTE FUNCTION investory.check_bank_spending_assignment_scope();

CREATE INDEX ON investory.bank_spending_rule (portfolio_id) WHERE active;
CREATE INDEX ON investory.bank_spending_assignment (portfolio_id);
