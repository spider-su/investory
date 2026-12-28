ALTER TABLE investory.retirement_annual_cost_years
    ADD COLUMN category_budget boolean NOT NULL DEFAULT false,
    ADD COLUMN annual_extras numeric(30,12) CHECK (annual_extras >= 0),
    ADD COLUMN commitment_schedule jsonb;
