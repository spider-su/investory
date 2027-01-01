CREATE TABLE investory.bond_reinvestment_draft (
  source_bond_id BIGINT PRIMARY KEY REFERENCES investory.bond(id),
  value NUMERIC(30,12) NOT NULL CHECK (value >= 0),
  interest_rate NUMERIC(20,12) NOT NULL CHECK (interest_rate >= 0),
  maturity_date DATE NOT NULL,
  state VARCHAR(16) NOT NULL DEFAULT 'DRAFT' CHECK (state IN ('DRAFT', 'CONFIRMED')),
  replacement_bond_id BIGINT REFERENCES investory.bond(id)
);
